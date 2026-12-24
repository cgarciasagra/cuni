package com.memoriaos.service

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.memoriaos.audio.Wav
import com.memoriaos.core.DeviceTier
import com.memoriaos.graph
import com.memoriaos.stt.CloudflareStt
import com.memoriaos.stt.HybridStt
import com.memoriaos.stt.SttFactory
import com.memoriaos.stt.WhisperCppStt
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Transcripción ADELANTADA: mientras la charla sigue, cada bloque de frases ya grabadas se transcribe en segundo
 * plano. Al terminar de hablar sólo queda el último tramo, así que "¿Qué dije?" responde casi enseguida.
 *
 * Para no gastar batería ni calentar el teléfono, sólo corre si: hay Cloudflare (el trabajo lo hace la nube),
 * o el teléfono está cargando, o es de gama alta. Siempre con 2 hilos (la captura y los comandos tienen prioridad)
 * y nunca con el equipo caliente. El worker final saltea lo que ya quedó transcripto.
 */
class Pretranscriber(private val ctx: Context, private val charging: () -> Boolean) : AutoCloseable {
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "memorian-pretranscribe").apply { priority = Thread.MIN_PRIORITY } }
    private val queued = AtomicBoolean(false)
    private var stt: HybridStt? = null
    private var idleClose: ScheduledFuture<*>? = null

    fun enabledNow(): Boolean {
        val g = ctx.graph
        val cloud = SttFactory.cloudConfigured(g.settings, g.secrets) && SttFactory.online(ctx)
        val hot = ctx.getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        return !hot && (cloud || charging() || g.profile.tier == DeviceTier.HIGH) && g.models.whisperBase.exists()
    }

    /** Llamado cada vez que se escribe una frase nueva de la charla [episodeId]. */
    fun kick(episodeId: Long) {
        if (!queued.compareAndSet(false, true)) return
        exec.schedule({
            queued.set(false)
            runCatching { if (enabledNow()) work(episodeId) }
                .onFailure { android.util.Log.w("MemorianSTT", "transcripción adelantada: ${it.message}") }
        }, 2, TimeUnit.SECONDS)   // junta varias frases seguidas en un solo bloque
    }

    private fun work(episodeId: Long) {
        val g = ctx.graph
        val pending = g.episodes.listSegments(episodeId).filter { !it.transcriptFile.exists() && it.wav.exists() }
        if (pending.isEmpty()) return
        val total = pending.sumOf { it.durationMs }
        // Charla cerrada: la termina el worker (no cargar dos motores a la vez).
        val open = runBlocking { g.db.episodes().byId(episodeId) }?.processingStatus == com.memoriaos.data.ProcessingStatus.RECORDING.name
        // Bloques cortos rinden poco (Whisper procesa mínimo ~10 s): esperar a juntar ~12 s.
        if (!open || total < 12_000) return
        val s = stt ?: create()?.also { stt = it } ?: return
        idleClose?.cancel(false)
        var i = 0
        while (i < pending.size) {
            val batch = mutableListOf<Pair<com.memoriaos.data.SegmentMeta, FloatArray>>()
            var samples = 0
            while (i < pending.size) {
                val pcm = Wav.read(pending[i].wav)
                if (batch.isNotEmpty() && samples + pcm.size > 28 * 16_000) break
                batch += pending[i] to pcm; samples += pcm.size; i++
            }
            val t0 = SystemClock.elapsedRealtime()
            val texts = runBlocking { s.transcribeMany(batch.map { it.second }) }
            g.settings.recordSpeed(s.lastEngine, samples / 16_000.0, (SystemClock.elapsedRealtime() - t0) / 1000.0)
            batch.forEachIndexed { k, (seg, pcm) ->
                if (!seg.transcriptFile.exists()) seg.transcriptFile.writeText(texts.getOrElse(k) { "" })
                if (s.lastEngine == "cloudflare") g.settings.addCloudMinutes(pcm.size / 16_000.0 / 60.0)
            }
        }
        idleClose = exec.schedule({ stt?.close(); stt = null }, 90, TimeUnit.SECONDS)   // libera memoria si no hay más charla
    }

    private fun create(): HybridStt? {
        val g = ctx.graph
        val cloud = if (SttFactory.cloudConfigured(g.settings, g.secrets) && SttFactory.online(ctx))
            g.secrets.get(SttFactory.TOKEN_KEY)?.let { CloudflareStt(g.settings.cloudflareAccountId, it) } else null
        return HybridStt(cloud, { WhisperCppStt.load(g.models.whisperBase, threads = 2) }, onCloudError = { g.settings.lastCloudError = it.message })
    }

    override fun close() {
        exec.execute { stt?.close(); stt = null }
        exec.shutdown()
    }
}
