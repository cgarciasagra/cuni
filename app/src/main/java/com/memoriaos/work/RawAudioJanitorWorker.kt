package com.memoriaos.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.memoriaos.core.RetentionPolicy
import com.memoriaos.data.AudioDecision
import com.memoriaos.data.KeepDecision
import com.memoriaos.data.ProcessingStatus
import com.memoriaos.graph
import java.io.File
import java.util.concurrent.TimeUnit

/** Red de seguridad diaria del ciclo de borrado (ver EpisodeRepository). */
class RawAudioJanitorWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        val now = System.currentTimeMillis()
        val backlogLimit = g.settings.maxBacklogHours * 3_600_000L

        for (ep in g.db.episodes().withRawAudio()) {
            val processed = ep.keepDecision != KeepDecision.PENDING.name
            when {
                // "Conservar" del usuario gana sobre cualquier política automática.
                processed && ep.keepDecision == KeepDecision.KEEP.name && ep.audioDecision == AudioDecision.KEEP.name -> Unit
                processed && ep.audioDecision == AudioDecision.DELETE.name -> g.episodes.deleteRaw(ep.id)
                // Commit hecho pero el borrado no llegó a correr (kill en el medio).
                processed && ep.keepDecision != KeepDecision.KEEP.name -> g.episodes.deleteRaw(ep.id)
                processed && g.settings.retention == RetentionPolicy.DELETE_RAW_AFTER_TRANSCRIBE -> g.episodes.deleteRaw(ep.id)
                processed && g.settings.retention == RetentionPolicy.KEEP_RAW_7_DAYS && now - ep.startedAt > 7 * 86_400_000L -> g.episodes.deleteRaw(ep.id)
                // Nunca se pudo procesar a tiempo: privacidad > completitud.
                !processed && now - ep.startedAt > backlogLimit -> {
                    g.episodes.episodeDir(ep.id).deleteRecursively()
                    g.db.episodes().expire(ep.id)
                }
            }
        }
        // Carpetas huérfanas (episodio borrado por el usuario o crash antes del insert).
        val ids = g.db.episodes().allIds().toSet()
        g.traces.clean(ids, now)
        g.episodes.rawRoot.listFiles()?.forEach { dir ->
            val id = dir.name.removePrefix("ep_").toLongOrNull()
            if (id == null || id !in ids) dir.deleteRecursively()
        }
        File(g.episodes.rawRoot.path).walkTopDown().filter { it.name.endsWith(".tmp") && now - it.lastModified() > 3_600_000L }.forEach { it.delete() }

        g.episodes.enforceBudget()
        g.db.followUps().expire(now - 30 * 86_400_000L)   // seguimientos viejos sin preguntar: se archivan

        // Reencolar procesamiento perdido (p. ej. WorkManager limpiado por el OEM).
        g.db.episodes().pendingProcessing()
            .filter { it.processingStatus != ProcessingStatus.DONE.name && it.endedAt != null }
            .forEach { ProcessEpisodeWorker.enqueue(applicationContext, it.id, g.settings.processOnlyWhileCharging) }
        return Result.success()
    }

    companion object {
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "raw_audio_janitor", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<RawAudioJanitorWorker>(1, TimeUnit.DAYS).build()
            )
            ProactiveWorker.schedule(ctx)
        }
    }
}
