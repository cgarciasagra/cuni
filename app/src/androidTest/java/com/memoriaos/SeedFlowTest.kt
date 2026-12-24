package com.memoriaos

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.memoriaos.data.ActionStatus
import com.memoriaos.data.EpisodeEntity
import com.memoriaos.data.Owed
import com.memoriaos.data.PersonEntity
import com.memoriaos.nlp.RuleBasedExtractor
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.query.NightReviewBuilder
import com.memoriaos.query.QueryResult
import com.memoriaos.work.ContextTriggers
import com.memoriaos.work.ProcessEpisodeWorker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Prueba de punta a punta en un Android real (emulador): simula lo que deja una charla ya transcripta
 * y recorre extracción, base de datos, consultas, recordatorios por situación, seguimientos y cierre del día.
 * Deja los datos cargados para que las capturas muestren la app con contenido.
 */
@RunWith(AndroidJUnit4::class)
class SeedFlowTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun log(msg: String) = println("MEMORIAN_TEST $msg")

    @Test
    fun flujoCompleto() = runBlocking {
        val g = ctx.graph
        val start = System.currentTimeMillis() - 15 * 60_000L

        // 1) Una charla con Juan, como la deja la transcripción (Yo / Otro).
        val juanId = g.queryEngine.resolvePerson("juan").firstOrNull()?.id ?: g.db.persons().insert(PersonEntity(displayName = "Juan"))
        val epId = g.db.episodes().insert(EpisodeEntity(sourceType = "AMBIENT", startedAt = start, endedAt = start + 300_000,
            ownerPresent = true, processingStatus = "RECORDED"))
        val lines = listOf(
            SegmentLine(start, start + 4_000, "Yo", "Hola Juan, ¿cómo andás? ¿Cómo te fue con la mudanza?", null),
            SegmentLine(start + 5_000, start + 12_000, "Otro", "Bien, me mudé a Palermo. Mi hija se llama Sofía. El jueves tengo la entrevista en el banco.", null),
            SegmentLine(start + 13_000, start + 17_000, "Yo", "Buenísimo. Te paso el presupuesto mañana a las 10.", null),
            SegmentLine(start + 18_000, start + 23_000, "Otro", "Dale. Yo te mando los planos del departamento el lunes.", null),
            SegmentLine(start + 24_000, start + 28_000, "Yo", "Quedamos en que la mudanza de la oficina va en marzo. Dejé las llaves en el cajón de la entrada.", null),
        )
        val ex = RuleBasedExtractor().extract(SegmentLine.transcript(lines), g.db.persons().all(), start)
        g.episodes.commitKeep(epId, lines, ex)
        val items = g.db.actionItems().forEpisode(epId)
        log("items=" + items.map { "${it.owed}:${it.confidence}:${it.description}" })
        assertTrue("pendiente propio con fecha", items.any { it.owed == Owed.BY_ME.name && it.description.contains("presupuesto") && it.dueAt != null })
        assertTrue("pendiente de Juan", items.any { it.owed == Owed.TO_ME.name && it.description.contains("planos") })
        assertTrue("seguimiento de la entrevista", g.db.followUps().observePendingOnce().any { it.question.contains("entrevista") })

        // 2) Consultas.
        val dije = g.queryEngine.answer("¿Qué dije?")
        log("que_dije=" + dije.spokenText.replace('\n', ' '))
        assertTrue("¿Qué dije? menciona a Juan", dije.spokenText.contains("Juan"))
        val llaves = g.queryEngine.answer("¿Dónde dejé las llaves?")
        log("llaves=" + llaves.spokenText)
        assertTrue("¿Dónde dejé las llaves?", llaves.spokenText.contains("cajon") || llaves.spokenText.contains("cajón"))
        val dijoJuan = g.queryEngine.answer("¿Qué me dijo Juan sobre los planos?")
        log("dijo_juan=" + dijoJuan.spokenText.replace('\n', ' '))
        assertTrue("¿Qué me dijo Juan…?", dijoJuan.spokenText.contains("planos"))
        val brief = g.queryEngine.answer("Hoy me junto con Juan, haceme un resumen")
        log("briefing=" + brief.spokenText)
        assertTrue("briefing", brief is QueryResult.BriefingResult)

        // 3) "Recordame cuando vea a Juan…" (nota de voz) -> recordatorio por situación.
        val n1 = g.episodes.createQuickNote("Recordame cuando vea a Juan que le devuelva el libro")
        TestListenableWorkerBuilder<ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to n1)).build().doWork()
        val ctxRem = g.db.contextReminders().activeForPerson(juanId)
        log("situaciones=" + ctxRem.map { it.task })
        assertEquals("recordatorio por situación creado", 1, ctxRem.size)

        // 4) "Recordame en 20 minutos…" -> alarma confirmada a ~20 min.
        val n2 = g.episodes.createQuickNote("Recordame en 20 minutos sacar la ropa")
        TestListenableWorkerBuilder<ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to n2)).build().doWork()
        val ropa = g.db.actionItems().forEpisode(n2).firstOrNull()
        log("ropa=" + ropa)
        assertTrue("nota con hora confirmada", ropa != null && ropa.status == ActionStatus.CONFIRMED.name &&
            ropa.dueAt != null && kotlin.math.abs(ropa.dueAt - (System.currentTimeMillis() + 20 * 60_000L)) < 3 * 60_000L)

        // 5) Al decir "Hola Juan" salta el recordatorio por situación.
        ContextTriggers.onOwnerUtterance(ctx, "Hola Juan, ¿todo bien?")
        val after = g.db.contextReminders().byId(ctxRem[0].id)
        log("situacion_estado=" + after?.status)
        assertEquals("salta al nombrar a Juan", "FIRED", after?.status)

        // 6) Cierre del día.
        val review = NightReviewBuilder.build(ctx)
        log("cierre=" + review.summary() + " | " + review.spoken())
        assertTrue("cierre con lo que vence", review.dueSoon.any { it.description.contains("presupuesto") })
        log("OK todo el flujo")
    }
}
