package com.memoriaos

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.memoriaos.audio.SpeechSegment
import com.memoriaos.audio.Wav
import com.memoriaos.data.ProcessingStatus
import com.memoriaos.work.ProcessEpisodeWorker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Transcripción REAL de punta a punta: audio hablado en español (2 voces) cargado como si lo hubiera grabado
 * el micrófono, procesado por el mismo worker que en el teléfono (whisper.cpp local), con tiempos medidos.
 */
@RunWith(AndroidJUnit4::class)
class RealSttTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private fun log(msg: String) = println("MEMORIAN_STT $msg")

    @Test
    fun transcripcionReal() = runBlocking {
        val g = ctx.graph
        log("modelos copiados: " + g.models.installBundled() + " | perfil=" + g.profile.tier + " modelo=" + g.profile.whisperModel(g.models)?.name)
        val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
        val start = System.currentTimeMillis() - 120_000
        val epId = g.episodes.createEpisodeBlocking(start, "home")
        var t = start
        for (name in testAssets.list("test_audio")!!.sorted()) {
            val tmp = File(ctx.cacheDir, name)
            testAssets.open("test_audio/$name").use { i -> tmp.outputStream().use { i.copyTo(it) } }
            val pcm = Wav.read(tmp)
            val owner = name.contains("_Yo")
            val dur = pcm.size / 16L
            g.episodes.appendSegment(epId, SpeechSegment(t, t + dur, pcm, 0f, 0.9f, if (owner) 0.8f else 0.1f, owner, 0.1f))
            log("segmento $name ${dur} ms dueño=$owner")
            t += dur + 500
        }
        g.db.episodes().finishBlocking(epId, t, true, t - start, g.episodes.episodeDir(epId).absolutePath)

        val t0 = SystemClock.elapsedRealtime()
        val result = TestListenableWorkerBuilder<ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to epId)).build().doWork()
        val ms = SystemClock.elapsedRealtime() - t0
        val ep = g.db.episodes().byId(epId)!!
        log("resultado=$result en ${ms} ms (audio ${(t - start) / 1000} s) estado=${ep.processingStatus} decision=${ep.keepDecision}")
        log("error=" + g.settings.progressError(epId))
        log("transcripcion=" + ep.transcriptText?.replace('\n', ' '))
        log("resumen=" + ep.summaryMd?.replace('\n', ' '))
        log("que_dije=" + g.queryEngine.answer("¿Qué dije?").spokenText.replace('\n', ' '))
        assertEquals("la charla quedó procesada", ProcessingStatus.DONE.name, ep.processingStatus)
    }
}
