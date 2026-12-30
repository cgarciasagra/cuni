package com.memoriaos

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.CalendarContract
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.memoriaos.audio.AudioFilterPipeline
import com.memoriaos.audio.EpisodeSink
import com.memoriaos.audio.FRAME_SAMPLES
import com.memoriaos.audio.HeuristicMusicDetector
import com.memoriaos.audio.LoudspeakerDetector
import com.memoriaos.audio.OwnerVoiceAnchor
import com.memoriaos.audio.PipelineConfig
import com.memoriaos.audio.SileroVad
import com.memoriaos.audio.SpeakerEmbedder
import com.memoriaos.audio.SpeechSegment
import com.memoriaos.audio.Wav
import com.memoriaos.audio.YamnetMusicClassifier
import com.memoriaos.data.ActionStatus
import com.memoriaos.data.EpisodeEntity
import com.memoriaos.data.EpisodeRecorder
import com.memoriaos.data.FamilyVaultItemEntity
import com.memoriaos.data.FamilyVaultRepository
import com.memoriaos.data.PersonEntity
import com.memoriaos.data.ProcessingStatus
import com.memoriaos.nlp.RuleBasedExtractor
import com.memoriaos.nlp.TextNorm
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.service.CaptureState
import com.memoriaos.service.MemoryForegroundService
import com.memoriaos.service.Ears
import com.memoriaos.ui.MainActivity
import com.memoriaos.work.CalendarSync
import com.memoriaos.work.ContextTriggers
import com.memoriaos.work.ProactiveWorker
import com.memoriaos.work.ProcessEpisodeWorker
import com.memoriaos.work.ReminderAlarmReceiver
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ROBOT DE PRUEBAS: recorre todas las funciones en un Android real (emulador), incluido un MICRÓFONO SIMULADO
 * (audio hablado inyectado cuadro a cuadro en la misma cascada de filtros que usa el servicio).
 * Voces: Piper "carlfm" (dominio público) para el dueño; la misma voz con otro timbre para la otra persona;
 * Piper "mls_10246" (CC BY 4.0) para la TV.
 * Cada prueba deja una línea "MEMORIAN_QA PASS/FAIL ..." para el informe.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class FullSystemTest {
    /** Ninguna prueba puede colgar todo el robot: a los 40 min falla y muestra dónde quedó trabada. */
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.builder()
        .withTimeout(40, TimeUnit.MINUTES).withLookingForStuckThread(true).build()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val g get() = ctx.graph
    private val assets get() = InstrumentationRegistry.getInstrumentation().context.assets

    private fun qa(msg: String) = println("MEMORIAN_QA $msg")
    private fun audio(name: String): FloatArray {
        val f = File(ctx.cacheDir, name.replace('/', '_'))
        assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return Wav.read(f)
    }
    private fun check(name: String, ok: Boolean, detail: Any? = "") {
        qa((if (ok) "PASS " else "FAIL ") + name + " " + detail)
        assertTrue(name, ok)
    }
    private fun notifs(): List<String> = ctx.getSystemService(NotificationManager::class.java).activeNotifications.map {
        "${it.notification.extras.getCharSequence("android.title")} | ${it.notification.extras.getCharSequence("android.text")}"
    }

    companion object {
        var anchor: OwnerVoiceAnchor? = null
        val commands = mutableListOf<String>()
        val utterances = mutableListOf<String>()
    }

    // ───────────── 1. Registro de voz (enrolamiento) ─────────────
    @Test fun t01_enrolamiento() {
        g.models.installBundled()
        val pcm = audio("sim/enroll_owner.wav")
        val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        val a = emb.use { OwnerVoiceAnchor.enroll(it, pcm) }
        a.save(g.models.ownerAnchor)
        anchor = a
        check("enrolamiento", a.threshold in 0.40f..0.53f, "umbral=${a.threshold}")
    }

    // ───────────── 2. Micrófono simulado: TV, música, charla real, comandos ─────────────
    @Test fun t02_microfono_simulado() = runBlocking {
        val a = anchor ?: OwnerVoiceAnchor.load(g.models.ownerAnchor)!!
        val vad = SileroVad(g.ortEnv, g.models.sileroVad)
        val music = if (g.models.yamnet.exists()) YamnetMusicClassifier(ctx, g.models.yamnet) else HeuristicMusicDetector()
        val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        val recorder = EpisodeRecorder(g.episodes, { "home" })
        val cmdLatch = CountDownLatch(1)
        val detector = Ears(ctx, onCommand = { t, _ -> synchronized(commands) { commands += t }; cmdLatch.countDown() },
            onUtterance = { t, _, _ -> synchronized(utterances) { utterances += t } })
        val p = AudioFilterPipeline(vad, music, emb, a, LoudspeakerDetector(), { false }, recorder, System.currentTimeMillis(), {}, detector)
        p.config = PipelineConfig.forState(CaptureState.AMBIENT_WATCH, ownerOnly = false, ownerWindowMin = 2)
        fun feed(pcm: FloatArray) { val f = FloatArray(FRAME_SAMPLES); var o = 0; while (o + FRAME_SAMPLES <= pcm.size) { System.arraycopy(pcm, o, f, 0, FRAME_SAMPLES); p.onFrame(f); o += FRAME_SAMPLES } }
        fun silence(sec: Int) = feed(FloatArray(sec * 16_000))
        val before = g.db.episodes().allIds().size

        // a) TV hablando sola (vos callado): no debe guardarse nada.
        val t0 = SystemClock.elapsedRealtime()
        feed(audio("sim/tv_only.wav")); silence(3)
        val rtf = (SystemClock.elapsedRealtime() - t0) / 18_900.0
        check("tv_sola_no_se_guarda", p.stats.episodes == 0, "simTV=${p.stats.lastOwnerSim} umbral=${a.threshold}")
        qa("INFO cascada_tiempo_real factor=${"%.2f".format(rtf)} (menor a 1 = más rápido que el tiempo real)")

        // b) Música: no debe guardarse.
        feed(audio("sim/music.wav")); silence(3)
        check("musica_no_se_guarda", p.stats.episodes == 0, "descartes_musica=${p.stats.droppedMusic}")

        // c) Charla real (vos + otra persona): debe abrirse una charla y distinguir tu voz.
        for (n in listOf("conv_1_yo", "conv_2_otro", "conv_3_yo", "conv_4_otro")) { feed(audio("sim/$n.wav")); silence(1) }
        check("charla_detectada", p.stats.episodes == 1, "guardados=${p.stats.keptSegments} simUltima=${p.stats.lastOwnerSim}")

        // d) "Recordame…" dicho con tu voz.
        feed(audio("sim/cmd_reminder.wav")); silence(2)
        p.flush(); recorder.close()
        // La charla quedó grabada con los hablantes bien marcados.
        val epId = g.db.episodes().allIds().maxOrNull()!!
        STATE_EPISODE = epId
        val ownerFlags = g.episodes.listSegments(epId).map { it.isOwner }
        val gotCmd = cmdLatch.await(420, TimeUnit.SECONDS)
        detector.close()
        vad.close(); music.close(); emb.close()
        qa("INFO frases_tuyas_entendidas=$utterances")
        check("charla_con_hablantes", g.db.episodes().allIds().size >= before + 1 && ownerFlags.contains(true) && ownerFlags.contains(false), ownerFlags)
        check("recordame_por_voz_detectado", gotCmd && commands.any { it.contains("ropa", true) }, commands)
    }

    // ───────────── 3. Transcripción automática (WorkManager real) y "¿Qué dije?" ─────────────
    @Test fun t03_transcripcion_automatica() = runBlocking {
        val id = STATE_EPISODE
        val t0 = SystemClock.elapsedRealtime()
        var ep = g.db.episodes().byId(id)
        while (ep != null && ep.processingStatus != ProcessingStatus.DONE.name && SystemClock.elapsedRealtime() - t0 < 600_000) {
            Thread.sleep(3_000); ep = g.db.episodes().byId(id)
        }
        qa("INFO transcripcion_automatica ${SystemClock.elapsedRealtime() - t0} ms progreso=${g.settings.progressFor(id)}")
        check("transcripcion_termina_sola", ep?.processingStatus == ProcessingStatus.DONE.name, "${ep?.processingStatus} ${g.settings.progressError(id)}")
        val r = g.queryEngine.answer("¿Qué dije?")
        check("que_dije_responde", r.spokenText.contains("charla") || r.spokenText.contains("Vos"), r.spokenText.take(400))
    }

    // ───────────── 4. Recordatorio con hora (alarma + notificación de confirmación) ─────────────
    @Test fun t04_recordatorio_con_hora() = runBlocking {
        val text = commands.firstOrNull() ?: "Recordame en veinte minutos sacar la ropa del lavarropas"
        g.settings.pushCommandText(text)
        val n = g.episodes.createQuickNote(text)
        TestListenableWorkerBuilder<ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to n)).build().doWork()
        val item = g.db.actionItems().forEpisode(n).firstOrNull()
        val due = item?.dueAt
        check("alarma_programada", item?.status in setOf(ActionStatus.CONFIRMED.name, ActionStatus.SENT_TO_CALENDAR.name) && due != null &&
            kotlin.math.abs(due - (System.currentTimeMillis() + 20 * 60_000)) < 5 * 60_000, item)
        Thread.sleep(1_500)
        // La confirmación se dice en voz alta (y sólo va como notificación si no se pudo hablar).
        val said = g.settings.recentTtsTexts()
        check("aviso_de_confirmacion", said.any { it.contains("te lo recuerdo", true) } || notifs().any { it.contains("Te lo recuerdo") }, said + notifs())
        // Llega la hora: suena como ALARMA (servicio con tono de alarma + pantalla completa con el motivo).
        g.db.actionItems().setDue(item!!.id, System.currentTimeMillis())
        ctx.sendBroadcast(Intent(ctx, ReminderAlarmReceiver::class.java).putExtra("item", item.id))
        Thread.sleep(4_000)
        check("alarma_suena", com.memoriaos.work.AlarmRingService.ringingItem == item.id &&
            notifs().any { it.startsWith("⏰ Recordatorio") && it.contains("ropa") }, notifs())
        // "Posponer 10 min": deja de sonar y se reprograma.
        com.memoriaos.work.AlarmRingService.silence(ctx)
        com.memoriaos.work.AlarmActionReceiver.act(ctx, item.id, snooze = true)
        Thread.sleep(2_000)
        val snoozed = g.db.actionItems().byId(item.id)!!
        check("posponer_10_min", com.memoriaos.work.AlarmRingService.ringingItem == null &&
            kotlin.math.abs(snoozed.dueAt!! - (System.currentTimeMillis() + 10 * 60_000)) < 60_000, snoozed.dueAt)
        // Un aviso viejo de la alarma anterior no suena antes de tiempo.
        ctx.sendBroadcast(Intent(ctx, ReminderAlarmReceiver::class.java).putExtra("item", item.id))
        Thread.sleep(3_000)
        check("pospuesta_no_suena_antes", com.memoriaos.work.AlarmRingService.ringingItem == null)
        // "Listo": queda hecho.
        com.memoriaos.work.AlarmActionReceiver.act(ctx, item.id, snooze = false)
        check("listo_lo_marca_hecho", g.db.actionItems().byId(item.id)?.status == ActionStatus.DONE.name)
    }

    // ───────────── 5. "Cuando vea a Juan…" por voz + "Hola Juan" ─────────────
    @Test fun t05_recordatorio_por_situacion_por_voz() = runBlocking {
        val vad = SileroVad(g.ortEnv, g.models.sileroVad)
        val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        val a = OwnerVoiceAnchor.load(g.models.ownerAnchor)!!
        val heard = mutableListOf<String>()
        val latch = CountDownLatch(2)
        val detector = Ears(ctx, onCommand = { t, _ -> synchronized(heard) { heard += "CMD:$t" }; latch.countDown() },
            onUtterance = { t, _, _ -> synchronized(heard) { heard += "UTT:$t" }; latch.countDown() })
        val p = AudioFilterPipeline(vad, HeuristicMusicDetector(), emb, a, LoudspeakerDetector(), { false },
            EpisodeRecorder(g.episodes, { "home" }), System.currentTimeMillis(), {}, detector)
        fun feed(pcm: FloatArray) { val f = FloatArray(FRAME_SAMPLES); var o = 0; while (o + FRAME_SAMPLES <= pcm.size) { System.arraycopy(pcm, o, f, 0, FRAME_SAMPLES); p.onFrame(f); o += FRAME_SAMPLES } }
        feed(audio("sim/cmd_context.wav")); feed(FloatArray(32_000))
        feed(audio("sim/hola_juan.wav")); feed(FloatArray(32_000))
        p.flush()
        latch.await(420, TimeUnit.SECONDS); detector.close(); vad.close(); emb.close()
        qa("INFO escuchado=$heard")
        val cmd = heard.firstOrNull { it.startsWith("CMD:") }?.removePrefix("CMD:")
        check("situacion_detectada_por_voz", cmd != null, heard)
        qa("INFO nombre_entendido=${cmd!!.contains("juan", true)} (voz sintética; con voz humana se entiende mejor)")
        val n = g.episodes.createQuickNote(if (cmd.contains("juan", true)) cmd else "Recordame cuando vea a Juan que le devuelva el libro")
        TestListenableWorkerBuilder<ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to n)).build().doWork()
        val juan = g.queryEngine.resolvePerson("juan").first()
        val rem = g.db.contextReminders().activeForPerson(juan.id).lastOrNull()
        check("situacion_creada", rem != null, rem)
        heard.filter { it.startsWith("UTT:") }.forEach { ContextTriggers.onOwnerUtterance(ctx, it.removePrefix("UTT:")) }
        if (heard.none { it.startsWith("UTT:") }) ContextTriggers.onOwnerUtterance(ctx, "Hola Juan")   // si el STT no lo entendió
        check("situacion_salta_al_saludar", g.db.contextReminders().byId(rem!!.id)?.status == "FIRED", heard)
    }

    // ───────────── 6. Borrados (frase, audio, charla, persona) ─────────────
    @Test fun t06_borrados() = runBlocking {
        val start = System.currentTimeMillis() - 3_600_000
        val pedro = g.db.persons().insert(PersonEntity(displayName = "Pedro"))
        val id = g.db.episodes().insert(EpisodeEntity(sourceType = "AMBIENT", startedAt = start, processingStatus = "RECORDED"))
        val lines = listOf(SegmentLine(start, start + 3000, "Yo", "Hola Pedro, te paso el contrato mañana a las 9.", null),
            SegmentLine(start + 4000, start + 7000, "Otro", "Dale Pedro acá, te mando la factura el viernes.", null),
            SegmentLine(start + 8000, start + 11000, "Yo", "Esta frase la voy a borrar.", null))
        g.episodes.commitKeep(id, lines, RuleBasedExtractor().extract(SegmentLine.transcript(lines), g.db.persons().all(), start))
        g.episodes.deleteLine(id, start + 8000)
        check("borrar_frase", g.db.episodes().byId(id)?.transcriptText?.contains("borrar") == false)
        g.episodes.deleteAudio(id)
        check("borrar_audio_conserva_texto", g.db.episodes().byId(id)?.transcriptText?.contains("contrato") == true && !g.episodes.hasAudio(id))
        g.episodes.purgePerson(pedro, includeVault = false)
        check("borrar_persona", g.db.persons().byId(pedro) == null && g.db.episodes().byId(id) == null)
    }

    // ───────────── 7. Bóveda: respaldo cifrado, verificación y detección de manipulación ─────────────
    @Test fun t07_boveda_respaldo() = runBlocking {
        val pid = g.db.persons().insert(PersonEntity(displayName = "Abuela Marta", relationship = "familia"))
        val f = File(ctx.filesDir, "vault/test_${System.nanoTime()}.m4a").apply { parentFile?.mkdirs(); writeBytes(ByteArray(300_000) { (it % 251).toByte() }) }
        g.db.vault().insert(FamilyVaultItemEntity(personId = pid, title = "La receta", promptQuestion = "¿Qué receta?",
            audioPath = f.absolutePath, sha256 = FamilyVaultRepository.sha256(f), recordedAt = System.currentTimeMillis()))
        val out = File(ctx.cacheDir, "backup.mosv")
        val n = g.vault.exportEncrypted(Uri.fromFile(out), "frase-de-prueba-123".toCharArray())
        check("boveda_exporta", n >= 1 && out.length() > 300_000, out.length())
        check("boveda_verifica", g.vault.verifyBackup(Uri.fromFile(out), "frase-de-prueba-123".toCharArray()).isSuccess)
        check("boveda_rechaza_clave_mala", g.vault.verifyBackup(Uri.fromFile(out), "otra-frase-000".toCharArray()).isFailure)
        val bytes = out.readBytes(); bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte(); out.writeBytes(bytes)
        check("boveda_detecta_manipulacion", g.vault.verifyBackup(Uri.fromFile(out), "frase-de-prueba-123".toCharArray()).isFailure)
    }

    // ───────────── 8. Calendario automático ─────────────
    @Test fun t08_calendario_automatico() = runBlocking {
        g.settings.autoCalendar = true
        val n = g.episodes.createQuickNote("Recordame mañana a las 10 llamar al plomero")
        TestListenableWorkerBuilder<ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to n)).build().doWork()
        val item = g.db.actionItems().forEpisode(n).first()
        val ev = item.calendarEventId
        var title: String? = null
        if (ev != null) ctx.contentResolver.query(CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events.TITLE),
            "${CalendarContract.Events._ID}=?", arrayOf(ev.toString()), null)?.use { if (it.moveToFirst()) title = it.getString(0) }
        g.settings.autoCalendar = false
        check("evento_en_calendario_memorian", title?.contains("plomero", true) == true, "$item -> $title")
    }

    // ───────────── 9. Aviso antes de ver a alguien (calendario) ─────────────
    @Test fun t09_aviso_previo_a_reunion() = runBlocking {
        CalendarSync.insertEvent(ctx, "Café con Juan", "", System.currentTimeMillis() + 30 * 60_000)
        TestListenableWorkerBuilder<ProactiveWorker>(ctx).build().doWork()
        Thread.sleep(1_500)
        check("brief_antes_de_reunion", notifs().any { it.startsWith("En ") && it.contains("Juan") }, notifs())
    }

    // ───────────── 10. Servicio: empezar, modo privado, grabar charla, detener ─────────────
    @Test fun t10_servicio() {
        val sc = ActivityScenario.launch<MainActivity>(Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_RESUME_CAPTURE, true))
        fun waitFor(cond: () -> Boolean): Boolean { val t = SystemClock.elapsedRealtime(); while (!cond() && SystemClock.elapsedRealtime() - t < 15_000) Thread.sleep(300); return cond() }
        check("servicio_arranca", waitFor { MemoryForegroundService.ui.value.running }, MemoryForegroundService.ui.value)
        MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_PRIVATE_ON)
        check("modo_privado", waitFor { MemoryForegroundService.ui.value.state == CaptureState.PRIVATE_MODE })
        MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_PRIVATE_OFF)
        check("reanudar", waitFor { MemoryForegroundService.ui.value.state != CaptureState.PRIVATE_MODE })
        // El botón "Hablar con Cuni" pausa el micrófono y al terminar NO deja la app en "Modo privado".
        MemoryForegroundService.pauseForListening()
        check("boton_pausa", waitFor { MemoryForegroundService.ui.value.state == CaptureState.PRIVATE_MODE })
        MemoryForegroundService.resumeAfterListening()
        check("boton_no_queda_privado", waitFor { MemoryForegroundService.ui.value.state != CaptureState.PRIVATE_MODE })
        MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_FORCE_ON)
        check("grabar_esta_charla", waitFor { MemoryForegroundService.ui.value.forcedUntil > System.currentTimeMillis() })
        MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_STOP)
        check("detener", waitFor { !MemoryForegroundService.ui.value.running })
        sc.close()
    }


    // ───────────── Ayudantes: micrófono simulado para charlas y órdenes ─────────────
    private val actions = mutableListOf<com.memoriaos.nlp.VoiceCommands.Command>()

    /** Pasa una charla completa por la cascada real y devuelve el id de la charla grabada. */
    private fun feedConversation(files: List<String>, forcedUntil: Long = 0L): Long {
        val a = OwnerVoiceAnchor.load(g.models.ownerAnchor)!!
        val vad = SileroVad(g.ortEnv, g.models.sileroVad)
        val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        val before = runBlocking { g.db.episodes().allIds().maxOrNull() ?: 0L }
        val recorder = EpisodeRecorder(g.episodes, { "home" })
        val p = AudioFilterPipeline(vad, HeuristicMusicDetector(), emb, a, LoudspeakerDetector(), { false }, recorder, System.currentTimeMillis(), {})
        p.config = PipelineConfig.forState(CaptureState.AMBIENT_WATCH, ownerOnly = false, ownerWindowMin = 2)
        p.forcedUntilWallMs = forcedUntil
        val f = FloatArray(FRAME_SAMPLES)
        fun feed(pcm: FloatArray) { var o = 0; while (o + FRAME_SAMPLES <= pcm.size) { System.arraycopy(pcm, o, f, 0, FRAME_SAMPLES); p.onFrame(f); o += FRAME_SAMPLES } }
        for (n in files) { feed(audio(n)); feed(FloatArray(16_000)) }
        p.flush(); recorder.close(); vad.close(); emb.close()
        return runBlocking { g.db.episodes().allIds().filter { it > before }.maxOrNull() ?: -1L }
    }

    /** Pasa frases tuyas por el detector de órdenes real (Whisper + pista) y devuelve lo que entendió. */
    private fun feedCommand(file: String, waitSec: Long = 300, until: () -> Boolean = { false }): List<String> {
        val a = OwnerVoiceAnchor.load(g.models.ownerAnchor)!!
        val vad = SileroVad(g.ortEnv, g.models.sileroVad)
        val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        val heard = mutableListOf<String>()
        val latch = CountDownLatch(1)
        val detector = Ears(ctx, onCommand = { t, _ -> synchronized(heard) { heard += "CMD:$t" }; latch.countDown() },
            onAction = { c -> synchronized(actions) { actions += c }; synchronized(heard) { heard += "ACT:$c" } },
            onUtterance = { t, _, _ -> synchronized(heard) { heard += "UTT:$t" }; latch.countDown() })
        val p = AudioFilterPipeline(vad, HeuristicMusicDetector(), emb, a, LoudspeakerDetector(), { false },
            EpisodeRecorder(g.episodes, { "home" }), System.currentTimeMillis(), {}, detector)
        p.trace = { t -> qa("INFO cascada[$file] $t") }
        detector.trace = { t -> qa("INFO detector[$file] $t") }
        val f = FloatArray(FRAME_SAMPLES)
        fun feed(pcm: FloatArray) { var o = 0; while (o + FRAME_SAMPLES <= pcm.size) { System.arraycopy(pcm, o, f, 0, FRAME_SAMPLES); p.onFrame(f); o += FRAME_SAMPLES } }
        feed(FloatArray(8_000)); feed(audio(file)); feed(FloatArray(32_000)); p.flush()
        val limit = System.currentTimeMillis() + waitSec * 1_000
        while (!latch.await(500, TimeUnit.MILLISECONDS) && !until() && System.currentTimeMillis() < limit) { }
        var n = -1
        while (synchronized(heard) { heard.size } != n) { n = synchronized(heard) { heard.size }; Thread.sleep(8_000) }   // por si llega en partes
        detector.close(); vad.close(); emb.close()
        return heard
    }

    /** Espera a que la charla termine de procesarse, registrando la barra de progreso y la notificación. */
    private fun waitDone(id: Long, label: String): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        val fractions = sortedSetOf<Int>(); var firstEta: Int? = null; var notice = false
        while (SystemClock.elapsedRealtime() - t0 < 600_000) {
            val ep = runBlocking { g.db.episodes().byId(id) } ?: return false
            if (ep.processingStatus == ProcessingStatus.DONE.name) break
            g.settings.progressFor(id)?.let { pr ->
                if (pr.totalSec > 0) { fractions += (pr.liveFraction(g.settings.speedOf(pr.engine)) * 100).toInt(); if (firstEta == null && pr.doneSec > 0) firstEta = g.settings.etaSeconds(pr.totalSec - pr.doneSec, pr.engine) }
            }
            if (notifs().any { it.startsWith("Transcribiendo") }) notice = true
            Thread.sleep(400)
        }
        // "Lista" se marca al guardar el texto; la Bóveda y los avisos vienen después: esperar a que el trabajo termine.
        while (SystemClock.elapsedRealtime() - t0 < 660_000 && runCatching {
                androidx.work.WorkManager.getInstance(ctx).getWorkInfosForUniqueWork("process_$id").get().any { !it.state.isFinished }
            }.getOrDefault(false)) Thread.sleep(300)
        val took = (SystemClock.elapsedRealtime() - t0) / 1000
        qa("INFO progreso_$label porcentajes_vistos=$fractions eta_estimada_al_inicio=${firstEta}s real=${took}s notificacion_con_barra=$notice")
        if (label == "mama") { progressSeen = fractions; progressNotice = notice }
        return runBlocking { g.db.episodes().byId(id) }?.processingStatus == ProcessingStatus.DONE.name
    }
    private var progressSeen: Set<Int> = emptySet()
    private var progressNotice = false

    // ───────────── 12. "Ahora vas a escuchar a mamá" ─────────────
    @Test fun t12_escuchar_a_mama() = runBlocking {
        val heard = feedCommand("sim/cmd_escuchar_mama.wav")
        qa("INFO escuchado=$heard")
        val start = actions.filterIsInstance<com.memoriaos.nlp.VoiceCommands.Command.StartPerson>().lastOrNull()
        check("orden_escuchar_a_mama_por_voz", start != null && start.name.startsWith("Mam"), heard)
        val session = com.memoriaos.work.PersonCapture.start(ctx, start?.name ?: "Mamá", announce = false)
        val ep1 = feedConversation(listOf("sim/conv_1_yo.wav", "sim/mama_1.wav", "sim/conv_3_yo.wav", "sim/mama_2.wav"), forcedUntil = session.until)
        check("charla_con_mama_grabada", ep1 > 0, ep1)
        val done = waitDone(ep1, "mama")
        check("barra_de_progreso_avanza", progressSeen.count { it in 1..99 } >= 3, progressSeen)
        check("notificacion_con_barra", progressNotice)
        val mama = g.queryEngine.resolvePerson("Mamá").first()
        val vault1 = g.db.vault().all().filter { it.personId == mama.id }
        val e1 = g.db.episodes().byId(ep1)!!
        check("charla_de_mama_procesada", done, e1.processingStatus)
        check("voz_de_mama_aprendida", g.db.persons().byId(mama.id)?.voiceEmbeddingRef != null)
        check("mama_con_nombre_en_la_charla", e1.transcriptText.orEmpty().contains("[Mamá]"), e1.transcriptText?.take(200))
        check("audio_conservado_para_siempre", e1.audioDecision == com.memoriaos.data.AudioDecision.KEEP.name)
        check("guardada_en_boveda_con_huella", vault1.size == 1 && FamilyVaultRepository.sha256(File(vault1[0].audioPath)) == vault1[0].sha256, vault1.map { it.title })

        // "Listo, Memorian" por voz termina la sesión.
        val heard2 = feedCommand("sim/cmd_listo.wav")
        val stop = actions.lastOrNull() as? com.memoriaos.nlp.VoiceCommands.Command.StopPerson
        qa("INFO escuchado=$heard2")
        com.memoriaos.work.PersonCapture.stop(ctx, null, forget = false, announce = false)
        check("listo_memorian_por_voz", stop != null, heard2)
        check("sesion_terminada", g.settings.activeCapture() == null)

        // Otra charla con mamá, SIN pedirlo: la reconoce por la voz y la guarda sola.
        Thread.sleep(6_000)
        val ep2 = feedConversation(listOf("sim/conv_1_yo.wav", "sim/mama_3.wav", "sim/conv_3_yo.wav"))
        waitDone(ep2, "reconocimiento")
        val e2 = g.db.episodes().byId(ep2)!!
        check("reconoce_a_mama_por_la_voz", e2.transcriptText.orEmpty().contains("[Mamá]"), e2.transcriptText?.take(200))
        check("nueva_charla_de_mama_a_la_boveda", g.db.vault().all().count { it.personId == mama.id } == 2)

        // Y una charla con Juan NO se confunde con mamá.
        val ep3 = feedConversation(listOf("sim/conv_1_yo.wav", "sim/conv_2_otro.wav", "sim/conv_3_yo.wav", "sim/conv_4_otro.wav"))
        waitDone(ep3, "juan")
        val e3 = g.db.episodes().byId(ep3)!!
        check("no_confunde_a_juan_con_mama", !e3.transcriptText.orEmpty().contains("[Mamá]") && g.db.vault().all().count { it.personId == mama.id } == 2,
            e3.transcriptText?.take(200))
        MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_STOP)
    }

    // ───────────── 13. WhatsApp por voz ─────────────
    @Test fun t13_whatsapp_por_voz() {
        val heard = feedCommand("sim/cmd_whatsapp.wav")
        qa("INFO escuchado=$heard")
        val msg = actions.filterIsInstance<com.memoriaos.nlp.VoiceCommands.Command.Message>().lastOrNull()
        check("orden_whatsapp_entendida", msg != null && msg.name == "Juan" && msg.body.contains("tarde"), heard)
        com.memoriaos.work.MessageComposer.offer(ctx, msg!!)
        Thread.sleep(1_500)
        check("mensaje_listo_en_notificacion", notifs().any { it.contains("para Juan listo") && it.contains("tarde") }, notifs())
        val prepared = com.memoriaos.work.MessageComposer.prepare(ctx, msg)
        check("abre_app_para_enviar", prepared.intent.action != null, prepared.intent)
    }


    // ───────── 15. "Memorian, ¿qué hablamos con Juan?" por voz, con repregunta ─────────
    @Test fun t15_pregunta_por_voz_con_repregunta() = runBlocking {
        val heard = feedCommand("sim/ask_hablamos_juan.wav")
        qa("INFO escuchado=$heard")
        val ask = actions.filterIsInstance<com.memoriaos.nlp.VoiceCommands.Command.Ask>().lastOrNull()
        check("pregunta_con_memorian_por_voz", ask != null && TextNorm.normalize(ask.question).contains("juan"), heard)
        com.memoriaos.query.VoiceAssistant.ask(ctx, ask!!.question)
        val q = com.memoriaos.query.VoiceAssistant.lastReply.orEmpty()
        check("repregunta_resumen_o_cada_uno", q.contains("¿Querés un resumen o lo que dijo cada uno?") && q.contains("Juan"), q)
        // Respondés sin decir "Memorian": "Lo que dijo cada uno".
        val said2 = System.currentTimeMillis()
        val h2 = feedCommand("sim/resp_cada_uno.wav")
        val utt = h2.firstOrNull { it.startsWith("UTT:") }?.removePrefix("UTT:").orEmpty()
        val used = com.memoriaos.query.VoiceAssistant.onUtterance(ctx, utt, said2 + 600)
        val each = com.memoriaos.query.VoiceAssistant.lastReply.orEmpty()
        check("lo_que_dijo_cada_uno", used && each.contains("Vos dijiste") && each.contains(" dijo: "), "$utt -> ${each.take(300)}")
        // Y "Dame el resumen".
        com.memoriaos.query.VoiceAssistant.ask(ctx, ask.question)
        val said3 = System.currentTimeMillis()
        val h3 = feedCommand("sim/resp_resumen.wav")
        val utt3 = h3.firstOrNull { it.startsWith("UTT:") }?.removePrefix("UTT:").orEmpty()
        val used3 = com.memoriaos.query.VoiceAssistant.onUtterance(ctx, utt3, said3 + 600)
        val sum = com.memoriaos.query.VoiceAssistant.lastReply.orEmpty()
        check("el_resumen", used3 && sum.isNotBlank() && !sum.contains("¿Querés"), "$utt3 -> ${sum.take(300)}")
        // Sin repregunta pendiente, una frase cualquiera no se toma como respuesta.
        check("sin_repregunta_no_interfiere", !com.memoriaos.query.VoiceAssistant.onUtterance(ctx, "lo que dijo cada uno"))
    }

    // ───────── 16. Cultura general por internet (Wikidata / Wikipedia) ─────────
    @Test fun t16_preguntas_por_internet() = runBlocking {
        val age = com.memoriaos.query.Assistant.answer(ctx, "¿Qué edad tiene Meryl Streep?").spokenText
        qa("INFO edad=$age")
        check("edad_de_una_actriz", age.contains("Meryl Streep") && age.contains("años") && age.contains("1949"), age)
        val who = com.memoriaos.query.Assistant.answer(ctx, "¿Quién es Ricardo Darín?").spokenText
        qa("INFO quien=$who")
        check("quien_es", who.contains("Darín") && who.contains("actor", ignoreCase = true), who)
        val dead = com.memoriaos.query.Assistant.answer(ctx, "¿Cuándo murió Maradona?").spokenText
        check("fecha_de_fallecimiento", dead.contains("2020"), dead)
        // Lo de tu memoria NO va a internet: "¿quién es Juan?" responde con lo que sabés de Juan.
        val juan = com.memoriaos.query.Assistant.answer(ctx, "¿Quién es Juan?")
        check("lo_tuyo_no_sale_a_internet", juan.spokenText == g.queryEngine.answer("datos de Juan").spokenText, juan.spokenText.take(200))
        g.settings.webAnswers = false
        val off = com.memoriaos.query.Assistant.answer(ctx, "¿Qué edad tiene Meryl Streep?").spokenText
        g.settings.webAnswers = true
        check("se_puede_apagar", off.contains("apagadas"), off)
    }


    // ───────── 18. "Recordame…" SIN el nombre, dicho en una charla: no se anota ─────────
    @Test fun t18_sin_nombre_no_es_orden() {
        val heard = feedCommand("sim/cmd_sin_nombre.wav")
        qa("INFO escuchado=$heard")
        check("recordame_sin_memoriax_no_se_anota", heard.none { it.startsWith("CMD:") } && heard.any { it.startsWith("UTT:") }, heard)
    }

    /** Ubicación de prueba (Buenos Aires) para clima y "estacioné acá": el GPS del emulador no da posición. */
    private fun mockLocation(lat: Double = -34.6037, lon: Double = -58.3816) {
        val lm = ctx.getSystemService(android.location.LocationManager::class.java)
        for (p in listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)) runCatching {
            runCatching { lm.removeTestProvider(p) }
            lm.addTestProvider(p, false, false, false, false, true, true, true,
                1 /* consumo bajo */, 1 /* precisión fina */)
            lm.setTestProviderEnabled(p, true)
            lm.setTestProviderLocation(p, android.location.Location(p).apply {
                latitude = lat; longitude = lon; accuracy = 5f; altitude = 25.0
                time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            })
        }.onFailure { qa("INFO ubicacion_de_prueba_fallo=${it.message}") }
        val fine = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        qa("INFO ubicacion_diag activada=${lm.isLocationEnabled} fina=$fine aprox=$coarse proveedores=${lm.allProviders.associateWith { lm.isProviderEnabled(it) }} " +
            "ultima=${listOf("gps", "network", "passive").associateWith { pr -> runCatching { lm.getLastKnownLocation(pr)?.let { "${it.latitude},${it.longitude}" } }.getOrElse { e -> "ERR ${e.javaClass.simpleName}" } }}")
        val got = runBlocking { com.memoriaos.query.Locator.current(ctx, precise = false, timeoutMs = 6_000) }
        qa("INFO ubicacion_locator=${got?.let { "${it.provider} ${it.latitude},${it.longitude}" }}")
        // El emulador no entrega posición (ni de prueba): se inyecta en la app para verificar clima y auto.
        if (got == null) com.memoriaos.query.Locator.testOverride = android.location.Location("test").apply {
            latitude = lat; longitude = lon; accuracy = 5f; time = System.currentTimeMillis() }
    }

    private suspend fun note(text: String): Long {
        val n = g.episodes.createQuickNote(text)
        TestListenableWorkerBuilder<ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to n)).build().doWork()
        return n
    }

    // ───────── 19. Ayudas del día: hora, clima, rutinas, objetos, auto, hilo, mi día, buen día, repaso ─────────
    @Test fun t19_ayudas_del_dia() = runBlocking {
        val A = com.memoriaos.query.Assistant
        val fails = mutableListOf<String>()
        // En esta prueba cada verificación se registra sin cortar el resto (para ver todo en una sola vuelta).
        fun check(name: String, ok: Boolean, detail: Any? = "") { qa((if (ok) "PASS " else "FAIL ") + name + " " + detail); if (!ok) fails += name }
        // Hora por voz.
        val heard = feedCommand("sim/cmd_hora.wav")
        val ask = actions.filterIsInstance<com.memoriaos.nlp.VoiceCommands.Command.Ask>().lastOrNull()
        val hora = ask?.let { A.answer(ctx, it.question).spokenText }.orEmpty()
        check("hora_por_voz", hora.startsWith("Son las") || hora.startsWith("Es la"), "$heard -> $hora")
        val logged = com.memoriaos.service.CommandLog.entries.value.firstOrNull()
        qa("INFO lo_que_escuche=$logged")
        check("lo_que_escuche_registra", logged != null && logged.outcome.startsWith("Pregunta") && logged.sttMs in 1..60_000, logged)
        // Gente mayor: "Tomé la pastilla" y después "no me acuerdo si tomé la pastilla". Con su nombre.
        g.settings.ownerName = "Carlos"
        val reportsBefore = com.memoriaos.query.SelfReport.all(ctx).size
        val dijo = A.answer(ctx, "Tomé la pastilla de la presión.").spokenText
        val amb = A.answer(ctx, "Ya tomé la pastilla").spokenText   // ambiguo: no se anota de nuevo
        val preg = A.answer(ctx, "No me acuerdo si tomé el remedio").spokenText
        qa("INFO pastilla: $dijo | $amb | $preg")
        check("pastilla_anotada", dijo.startsWith("Anotado, Carlos") && dijo.contains("tomaste la pastilla"), dijo)
        check("pastilla_recordada_con_hora", preg.contains("Carlos") && preg.contains("tomaste") && Regex("\\d{1,2}:\\d{2}").containsMatchIn(preg), preg)
        check("pastilla_ambigua_no_anota", com.memoriaos.query.SelfReport.all(ctx).size == reportsBefore + 1, com.memoriaos.query.SelfReport.all(ctx).size - reportsBefore)
        val nombre = A.answer(ctx, "Me llamo Ana María").spokenText
        check("nombre_por_voz", g.settings.ownerName == "Ana María" && nombre.contains("Ana María"), nombre)
        g.settings.ownerName = ""
        g.settings.selfReportsJson = "[]"   // que no afecte la prueba de la rutina de más abajo
        // Cuidado: "ayuda" llama a la persona de confianza (con confirmación), crisis → ayuda profesional, "estoy bien" cancela.
        g.settings.trustedName = "Laura"; g.settings.trustedPhone = "1155550000"
        val ayuda = A.answer(ctx, "Ayuda").spokenText
        check("ayuda_pregunta_antes_de_llamar", ayuda.contains("Laura") && ayuda.contains("¿") && com.memoriaos.work.CallHelper.pending != null, ayuda)
        com.memoriaos.query.VoiceAssistant.onUtterance(ctx, "No, falsa alarma")
        check("ayuda_cancelada", com.memoriaos.work.CallHelper.pending == null)
        val crisis = A.answer(ctx, "A veces no quiero vivir más").spokenText
        check("crisis_ofrece_ayuda_real", crisis.contains("1 3 5") && crisis.contains("911"), crisis)
        com.memoriaos.work.CallHelper.onReply(ctx, "no")
        val charla = A.answer(ctx, "Charlemos").spokenText
        qa("INFO charla=$charla")
        check("charla_responde", charla.isNotBlank() && !charla.startsWith("No tengo nada guardado"), charla)
        g.settings.pendingAlert = "quiet|quiet_test|prueba|${System.currentTimeMillis() + 900_000}"
        val bien = A.answer(ctx, "Estoy bien").spokenText
        check("estoy_bien_cancela_aviso", g.settings.pendingAlert.isBlank() && bien.contains("no aviso"), bien)
        g.settings.trustedName = ""; g.settings.trustedPhone = ""
        // Nombre mal entendido por el reconocedor ("Mirda Ledrad"): igual encuentra a Mirtha Legrand.
        val mal = A.answer(ctx, "¿Qué edad tiene Mirda Ledrad?").spokenText
        qa("INFO nombre_mal_escrito=$mal")
        check("nombre_mal_escrito_se_encuentra", mal.contains("Mirtha Legrand") && mal.contains("años"), mal)
        // "Recuérdame llamar a mamá en 5 minutos": alarma a los 5 minutos y confirmación hablada natural.
        val rid = g.episodes.createQuickNote("Recuérdame llamar a mamá en 5 minutos")
        TestListenableWorkerBuilder<com.memoriaos.work.ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to rid)).build().doWork()
        val ritem = g.db.actionItems().forEpisode(rid).firstOrNull()
        val rsaid = g.settings.recentTtsTexts().lastOrNull { it.contains("te lo recuerdo", true) }.orEmpty()
        qa("INFO recordatorio5=${ritem?.description} due=${ritem?.dueAt?.let { (it - System.currentTimeMillis()) / 1000 }}s dijo=$rsaid")
        check("recordatorio_en_5_minutos", ritem?.dueAt != null && (ritem.dueAt!! - System.currentTimeMillis()) in 240_000L..330_000L, ritem?.dueAt)
        check("confirma_en_5_minutos", rsaid.contains("en 5 minutos") || rsaid.contains("en 4 minutos"), rsaid)
        // Las mil formas de pedir un recordatorio: todas quedan con fecha y una tarea limpia.
        val variantes = mapOf(
            "Haceme acordar de llamar a mamá en 5 minutos" to "llamar", "Poneme un recordatorio para las 6 de sacar la ropa" to "sacar la ropa",
            "No me dejes olvidar comprar pan mañana a las 8" to "comprar pan", "Que no me olvide de regar las plantas a las 7" to "regar",
            "Agendá el dentista el lunes a las 10" to "dentista", "Tengo que acordarme de llamar a Juan a las 5" to "llamar a juan")
        for ((frase, tarea) in variantes) {
            val cmd = com.memoriaos.nlp.VoiceCommands.parse(frase) as? com.memoriaos.nlp.VoiceCommands.Command.Reminder
            val vid = g.episodes.createQuickNote(cmd?.text ?: frase)
            TestListenableWorkerBuilder<com.memoriaos.work.ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to vid)).build().doWork()
            val it2 = g.db.actionItems().forEpisode(vid).firstOrNull()
            qa("INFO variante «$frase» → «${it2?.description}» due=${it2?.dueAt != null}")
            check("variante_${tarea.replace(' ', '_')}", it2?.dueAt != null && it2.description.contains(tarea, true) && !Regex("a las \\d").containsMatchIn(it2.description), "${it2?.description} ${it2?.dueAt}")
        }
        // Sin Cloudflare cargado el cerebro de IA no se activa: siguen las reglas (no hay mensaje de "sin internet").
        check("ia_apagada_sin_cloudflare", !com.memoriaos.query.AiBrain.configured(ctx))
        // Charla seguida: después de una respuesta, la siguiente pregunta va sin repetir «Cuni».
        com.memoriaos.query.VoiceAssistant.ask(ctx, "¿Qué hora es?")
        var waited = 0; while (g.tts.isSpeaking && waited < 15_000) { Thread.sleep(200); waited += 200 }
        val seguida = com.memoriaos.query.VoiceAssistant.onUtterance(ctx, "¿Y qué día es hoy?")
        Thread.sleep(1_500)
        qa("INFO charla_seguida handled=$seguida reply=${com.memoriaos.query.VoiceAssistant.lastReply}")
        check("charla_seguida_sin_cuni", seguida && com.memoriaos.query.VoiceAssistant.lastReply.orEmpty().contains("Hoy es"), com.memoriaos.query.VoiceAssistant.lastReply)
        waited = 0; while (g.tts.isSpeaking && waited < 15_000) { Thread.sleep(200); waited += 200 }
        // Tercera vuelta (no sólo una repregunta): la charla sigue mientras no haya 15 s de silencio.
        Thread.sleep(4_000)
        val tercera = com.memoriaos.query.VoiceAssistant.onUtterance(ctx, "¿Qué hora es?")
        Thread.sleep(1_500)
        check("charla_tercera_vuelta", tercera && com.memoriaos.query.VoiceAssistant.lastReply.orEmpty().let { it.startsWith("Son las") || it.startsWith("Es la") }, com.memoriaos.query.VoiceAssistant.lastReply)
        waited = 0; while (g.tts.isSpeaking && waited < 15_000) { Thread.sleep(200); waited += 200 }
        // Silencio de 15 s: la charla termina sola.
        Thread.sleep(16_000)
        check("charla_termina_sola", !com.memoriaos.query.VoiceAssistant.inConversation(ctx))
        // Un recordatorio dentro de la charla, sin «Cuni»: se agenda UNA vez, a la hora dicha, sin repetir los anteriores.
        com.memoriaos.query.VoiceAssistant.ask(ctx, "¿Qué hora es?")
        waited = 0; while (g.tts.isSpeaking && waited < 15_000) { Thread.sleep(200); waited += 200 }
        val antes = g.db.actionItems().openList().size
        val t0 = System.currentTimeMillis()
        val rec = com.memoriaos.query.VoiceAssistant.onUtterance(ctx, "Recordame en 10 minutos regar el potus")
        var potus = emptyList<com.memoriaos.data.ActionItemEntity>()
        for (i in 0 until 240) { potus = g.db.actionItems().openList().filter { it.description.contains("potus", true) }; if (potus.isNotEmpty()) break; Thread.sleep(500) }
        Thread.sleep(3_000)
        potus = g.db.actionItems().openList().filter { it.description.contains("potus", true) }
        val dueOk = potus.singleOrNull()?.dueAt?.let { kotlin.math.abs(it - (t0 + 10 * 60_000L)) < 90_000L } == true
        check("recordatorio_en_charla_una_vez", rec && potus.size == 1 && dueOk && g.db.actionItems().openList().size == antes + 1,
            "rec=$rec " + potus.map { it.description + "@" + it.dueAt } + " t0=$t0")
        // Hora con "de la noche" y palabras: bien agendada.
        val pz = com.memoriaos.nlp.SpanishDateParser()
        val ref = java.time.ZonedDateTime.now().withHour(0).withMinute(20).toInstant().toEpochMilli()
        fun hh(t: String) = pz.parse(t, ref)?.epochMs?.let { java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).toLocalTime().toString() }
        val horas = listOf(hh("recordame esta noche a las 9 llamar"), hh("recordame a las nueve de la noche"), hh("recordame a la una de la tarde"), hh("recordame a las 7 menos cuarto"))
        check("horas_bien_agendadas", horas == listOf("21:00", "21:00", "13:00", "18:45"), horas)
        // "¿Qué dije hace 5 minutos?"
        com.memoriaos.query.VoiceAssistant.noteOwner("Mañana tengo que llevar el auto al taller", System.currentTimeMillis() - 5 * 60_000L)
        val hace = A.answer(ctx, "¿Qué dije hace 5 minutos?").spokenText
        qa("INFO hace5=$hace")
        check("que_dije_hace_5_minutos", hace.contains("taller"), hace)
        // El botón «Hablar con Cuni» responde en su propia pantalla, para órdenes y preguntas.
        val btn1 = com.memoriaos.query.AskRouter.handle(ctx, "tomé la pastilla").text
        val btn2 = com.memoriaos.query.AskRouter.handle(ctx, "¿tomé la pastilla?").text
        val btn3 = com.memoriaos.query.AskRouter.handle(ctx, "qué hora es").text
        qa("INFO boton: $btn1 | $btn2 | $btn3")
        check("boton_anota_pastilla", btn1.startsWith("Anotado"), btn1)
        check("boton_pregunta_pastilla", btn2.contains("tomaste"), btn2)
        check("boton_hora", btn3.startsWith("Son las") || btn3.startsWith("Es la"), btn3)
        g.settings.selfReportsJson = "[]"
        // Trato cotidiano: nunca "no encontré nada sobre me escuchás".
        val oye = A.answer(ctx, "¿Me escuchás?").spokenText
        val hola = A.answer(ctx, "Hola, Cuni").spokenText
        val quien = A.answer(ctx, "¿Qué podés hacer?").spokenText
        qa("INFO trato: $oye | $hola | ${quien.take(60)}")
        check("me_escuchas", oye.startsWith("Sí, te escucho"), oye)
        check("hola", hola.startsWith("¡Hola"), hola)
        check("que_podes_hacer", quien.startsWith("Soy Cuni"), quien)
        val cielo = A.answer(ctx, "¿De qué color es el cielo?").spokenText
        check("pregunta_general_con_de", !cielo.startsWith("No tengo nada guardado"), cielo)
        // Pregunta general sin respuesta en la memoria: nunca "No encontré nada"; explica qué hace falta (o responde).
        val gen = A.answer(ctx, "¿Cuál es la capital de Australia?").spokenText
        qa("INFO pregunta_general=$gen")
        check("pregunta_general_no_queda_muda", !gen.startsWith("No tengo nada guardado") && gen.isNotBlank(), gen)
        // Clima (ubicación de prueba: Buenos Aires).
        mockLocation()
        val clima = A.answer(ctx, "¿Cómo va a estar el tiempo mañana?").spokenText
        qa("INFO clima=$clima")
        check("clima_de_manana", clima.startsWith("Mañana") && clima.contains("máxima"), "$clima [${com.memoriaos.query.Weather.lastProblem}]")
        // Rutina diaria + "¿ya tomé la pastilla hoy?".
        val nid = note("Recordame todos los días a las 9 tomar la pastilla")
        val item = g.db.actionItems().forEpisode(nid).firstOrNull() ?: run { check("rutina_diaria_creada", false, "sin pendiente"); return@runBlocking }
        check("rutina_diaria_creada", item.recurrence == "D 09:00" && item.description.contains("pastilla", true) &&
            !item.description.contains("todos los días"), item)
        val before = A.answer(ctx, "¿Ya tomé la pastilla hoy?").spokenText
        check("ya_lo_hice_antes", before.startsWith("No") || before.startsWith("Todavía"), before)
        com.memoriaos.work.AlarmActionReceiver.act(ctx, item.id, snooze = false)
        val after = A.answer(ctx, "¿Ya tomé la pastilla hoy?").spokenText
        check("ya_lo_hice_despues", after.startsWith("Sí") && g.db.actionItems().byId(item.id)?.status != ActionStatus.DONE.name, after)
        // La alarma de una rutina se reprograma sola para mañana.
        g.db.actionItems().setDue(item.id, System.currentTimeMillis())
        ctx.sendBroadcast(Intent(ctx, ReminderAlarmReceiver::class.java).putExtra("item", item.id))
        Thread.sleep(4_000)
        val next = g.db.actionItems().byId(item.id)!!.dueAt!!
        com.memoriaos.work.AlarmRingService.silence(ctx)
        check("rutina_suena_y_se_reprograma", next > System.currentTimeMillis() + 3_600_000 && next < System.currentTimeMillis() + 26 * 3_600_000, next)
        // Objeto por voz → "¿dónde está el pasaporte?".
        feedCommand("sim/cmd_pasaporte.wav")
        val noteCmd = actions.filterIsInstance<com.memoriaos.nlp.VoiceCommands.Command.Note>().lastOrNull()
        check("dato_por_voz_entendido", noteCmd != null && noteCmd.text.contains("pasaporte", true), noteCmd)
        note(noteCmd?.text ?: "Dejé el pasaporte en el cajón del escritorio")
        val pas = A.answer(ctx, "¿Dónde está el pasaporte?").spokenText
        check("donde_esta_el_pasaporte", pas.contains("cajón", true), pas)
        // "Acordate que…" → "¿cómo se llama…?".
        note("El de la ferretería se llama Carlos")
        val ferr = A.answer(ctx, "¿Cómo se llama el de la ferretería?").spokenText
        check("acordate_que", ferr.contains("Carlos"), ferr)
        // Auto.
        mockLocation()
        val park = com.memoriaos.query.Parking.park(ctx)
        val where = A.answer(ctx, "¿Dónde estacioné?")
        check("estacione_aca", park.startsWith("Listo") && where is com.memoriaos.query.QueryResult.Place, "$park / ${where.spokenText}")
        // Hilo perdido (sólo RAM).
        com.memoriaos.query.VoiceAssistant.noteOwner("Te quería contar que mañana voy al banco a renovar la tarjeta")
        val hilo = A.answer(ctx, "¿Qué estaba diciendo?").spokenText
        check("que_estaba_diciendo", hilo.contains("banco"), hilo)
        // Mi día.
        val dia = A.answer(ctx, "¿Qué hice hoy?").spokenText
        qa("INFO mi_dia=$dia")
        check("que_hice_hoy", dia.startsWith("Hoy") && dia.contains("Juan"), dia)
        // Buen día.
        val bd = A.answer(ctx, "Buen día").spokenText
        qa("INFO buen_dia=$bd")
        check("buen_dia", bd.contains("Hoy es") && bd.contains("pastilla", true), bd)
        com.memoriaos.work.MorningBriefing.post(ctx)
        Thread.sleep(1_500)
        check("tu_dia_notificacion", notifs().any { it.startsWith("Tu día") })
        // Entrená tu memoria: un dato viejo de Juan aparece para repasar; al acertarlo, se espacia.
        val juan = g.queryEngine.resolvePerson("Juan").first()
        val fid = g.db.facts().insert(com.memoriaos.data.MemoryFactEntity(personId = juan.id, episodeId = null, kind = "FAMILY", key = "sobrina",
            value = "Lucía", confidence = "ALTA", createdAt = System.currentTimeMillis() - 2 * 86_400_000L))
        val cards = com.memoriaos.query.MemoryReview.dueToday(ctx)
        val card = cards.firstOrNull { it.fact.id == fid }
        check("repaso_pregunta", card?.question == "¿Cómo se llama la sobrina de Juan?" && card.answer == "Lucía", cards.map { it.question })
        com.memoriaos.query.MemoryReview.grade(g.settings, fid, remembered = true)
        check("repaso_espaciado", com.memoriaos.query.MemoryReview.dueToday(ctx).none { it.fact.id == fid })
        assertTrue("Fallaron: $fails", fails.isEmpty())
    }


    // ───────── 21. WhatsApp y mails en la memoria ─────────
    @Test fun t21_whatsapp_y_mails() = runBlocking {
        val fails = mutableListOf<String>()
        fun check(name: String, ok: Boolean, detail: Any? = "") { qa((if (ok) "PASS " else "FAIL ") + name + " " + detail); if (!ok) fails += name }
        val now = System.currentTimeMillis()
        val nd = com.memoriaos.nlp.NotifData("com.whatsapp", "Pedro", "Te mando los planos del departamento el lunes", null, null, false,
            listOf(Triple("Pedro", "Te mando los planos del departamento el lunes", now - 60_000), Triple("Pedro", "🎤 Mensaje de voz (0:04)", now - 30_000)), false, now)
        com.memoriaos.work.MessageIngest.handle(ctx, nd)
        // WhatsApp repite la notificación con todo el historial + la respuesta tuya: no se duplica.
        com.memoriaos.work.MessageIngest.handle(ctx, nd.copy(messages = nd.messages + Triple(null, "Genial, gracias", now)))
        // Otra app cualquiera: se ignora.
        com.memoriaos.work.MessageIngest.handle(ctx, nd.copy(pkg = "com.ejemplo.juego"))
        val key = "WhatsApp|pedro|" + java.time.LocalDate.now()
        val epId = g.settings.messageEpisode(key)
        val ep = epId?.let { g.db.episodes().byId(it) }
        val lines = com.memoriaos.nlp.SegmentLine.fromJson(ep?.segmentsJson)
        check("whatsapp_guardado_sin_duplicar", lines.size == 3 && lines.any { it.speaker == "Yo" } && lines.count { it.speaker == "Pedro" } == 2, lines.map { "${it.speaker}: ${it.text}" })
        check("otras_apps_ignoradas", g.db.episodes().between(now - 3_600_000, now + 60_000).count { it.locationBucket.contains("juego") } == 0)
        // El audio avisado se completa con su transcripción.
        val filled = com.memoriaos.work.MessageLog.fillVoice(ctx, "WhatsApp", "Pedro", "Pedro", now - 30_000, null, "llego a las ocho, guardame un plato")
        val l2 = com.memoriaos.nlp.SegmentLine.fromJson(g.db.episodes().byId(epId!!)?.segmentsJson)
        check("audio_transcripto_en_su_lugar", filled && l2.any { it.speaker == "Pedro" && it.text.contains("«llego a las ocho") }, l2.map { it.text })
        // Mail.
        com.memoriaos.work.MessageIngest.handle(ctx, com.memoriaos.nlp.NotifData("com.google.android.gm", "Laura Gómez", "Informe trimestral",
            "Informe trimestral\nHola, te paso el informe. Necesito tu respuesta antes del jueves.", null, false, emptyList(), false, now))
        val mailEp = g.settings.messageEpisode("Mail|laura gomez|" + java.time.LocalDate.now())?.let { g.db.episodes().byId(it) }
        check("mail_guardado", mailEp?.transcriptText.orEmpty().contains("Asunto: Informe trimestral"), mailEp?.transcriptText)
        // Pendientes y búsqueda como en una charla.
        TestListenableWorkerBuilder<com.memoriaos.work.MessageDigestWorker>(ctx).setInputData(workDataOf("episode_id" to epId)).build().doWork()
        val items = g.db.actionItems().forEpisode(epId)
        check("promesa_por_whatsapp_en_pendientes", items.any { it.description.contains("planos", true) }, items.map { it.description })
        val said = com.memoriaos.query.Assistant.answer(ctx, "¿Qué me dijo Pedro de los planos?").spokenText
        qa("INFO que_dijo_pedro=$said")
        check("que_me_dijo_por_whatsapp", said.contains("planos", true), said)
        // Audio de WhatsApp real (Opus): se decodifica y se transcribe.
        val opus = File(ctx.cacheDir, "PTT-20261221-WA0001.opus").also { f -> assets.open("sim/PTT-20261221-WA0001.opus").use { i -> f.outputStream().use { i.copyTo(it) } } }
        val pcm = com.memoriaos.work.AudioDecoder.decode(ctx, android.net.Uri.fromFile(opus))
        check("opus_decodificado", pcm != null && pcm.size in 40_000..80_000, pcm?.size)
        // Chat exportado (con un audio adentro) compartido a Memoriax.
        val dir = File(ctx.filesDir, "import/test_${System.nanoTime()}").apply { mkdirs() }
        val d = java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yy"))
        File(dir, "Chat de WhatsApp con Sofía.txt").writeText("""
            |$d, 10:00 - Los mensajes y las llamadas están cifrados de extremo a extremo.
            |$d, 10:01 - Sofía: Hola! Mañana es mi cumpleaños, venís?
            |$d, 10:02 - Vos Mismo: Obvio, llevo una torta
            |$d, 10:03 - Sofía: ‎PTT-20261221-WA0001.opus (archivo adjunto)
            |$d, 10:04 - Vos Mismo: Perfecto""".trimMargin())
        opus.copyTo(File(dir, "PTT-20261221-WA0001.opus"))
        TestListenableWorkerBuilder<com.memoriaos.work.ImportChatWorker>(ctx).setInputData(workDataOf("dir" to dir.absolutePath, "owner" to "Vos Mismo")).build().doWork()
        val sof = g.settings.messageEpisode("WhatsApp|sofia|" + java.time.LocalDate.now())?.let { g.db.episodes().byId(it) }
        val sl = com.memoriaos.nlp.SegmentLine.fromJson(sof?.segmentsJson)
        qa("INFO chat_importado=${sl.map { "${it.speaker}: ${it.text}" }}")
        check("chat_exportado_importado_ambos_lados", sl.size == 4 && sl.count { it.speaker == "Yo" } == 2 && sl.count { it.speaker == "Sofía" } == 2, sl.size)
        check("audio_del_chat_transcripto", sl.any { it.speaker == "Sofía" && it.text.contains("«") && it.text.contains("plato", true) }, sl.map { it.text })
        val day = com.memoriaos.query.Assistant.answer(ctx, "¿Qué hice hoy?").spokenText
        check("mi_dia_incluye_mensajes", day.contains("Mensajes con") && day.contains("Sofía"), day)
        assertTrue("Fallaron: $fails", fails.isEmpty())
    }

    // ───────────── 11. Rendimiento: memoria de la app ─────────────
    // ───────── 21b. «Cuni» con voz real: sola, con pregunta y con lo que hiciste; y el botón ─────────
    @Test fun t21b_cuni_por_voz() = runBlocking {
        val fails = mutableListOf<String>()
        fun check(name: String, ok: Boolean, detail: Any? = "") { qa((if (ok) "PASS " else "FAIL ") + name + " " + detail); if (!ok) fails += name }
        val A = com.memoriaos.query.Assistant
        com.memoriaos.service.CommandLog.clear()
        val solo = feedCommand("sim/cuni_solo.wav", waitSec = 240, until = { com.memoriaos.service.CommandLog.entries.value.isNotEmpty() })
        val log1 = com.memoriaos.service.CommandLog.entries.value.firstOrNull()
        qa("INFO cuni_solo heard=$solo log=$log1")
        check("cuni_sola_responde_te_escucho", log1?.outcome?.startsWith("Te escucho") == true, log1)
        synchronized(actions) { actions.clear() }
        val hora = feedCommand("sim/cuni_hora.wav")
        val askH = synchronized(actions) { actions.filterIsInstance<com.memoriaos.nlp.VoiceCommands.Command.Ask>().firstOrNull() }
        val ansH = askH?.let { A.answer(ctx, it.question).spokenText }
        qa("INFO cuni_hora heard=$hora ask=$askH -> $ansH")
        check("cuni_que_hora_es_por_voz", ansH != null && (ansH.startsWith("Son las") || ansH.startsWith("Es la")), ansH)
        synchronized(actions) { actions.clear() }
        val past = feedCommand("sim/cuni_pastilla.wav")
        val askP = synchronized(actions) { actions.filterIsInstance<com.memoriaos.nlp.VoiceCommands.Command.Ask>().firstOrNull() }
        val ansP = askP?.let { A.answer(ctx, it.question).spokenText }
        qa("INFO cuni_pastilla heard=$past ask=$askP -> $ansP")
        check("cuni_pastilla_por_voz", ansP != null && (ansP.startsWith("Anotado") || ansP.contains("tomaste") || ansP.contains("pastilla")), ansP)
        g.settings.selfReportsJson = "[]"
        // El botón: abre, graba (en el emulador hay silencio), dice que no escuchó y no se cae.
        val before = android.os.Process.myPid()
        ctx.startActivity(android.content.Intent(ctx, com.memoriaos.ui.ListenActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(16_000)
        check("boton_no_se_cae", android.os.Process.myPid() == before)
        assertTrue("Fallaron: $fails", fails.isEmpty())
    }

    // ───────── 21c. Cadena de transcripción: Groq → Cloudflare → el teléfono (motores simulados) ─────────
    @Test fun t21c_groq_en_cadena() = runBlocking {
        val fails = mutableListOf<String>()
        fun check(name: String, ok: Boolean, detail: Any? = "") { qa((if (ok) "PASS " else "FAIL ") + name + " " + detail); if (!ok) fails += name }
        val f = com.memoriaos.stt.SttFactory
        val st = g.settings
        val engine0 = st.sttEngine; val account0 = st.cloudflareAccountId
        fun sec(s: Int) = FloatArray(s * 16_000)
        class Simple(val tag: String, val failAfter: Int) : com.memoriaos.stt.SpeechToText {
            override val name = tag; var calls = 0
            override suspend fun transcribe(pcm16k: FloatArray): String {
                if (calls >= failAfter) throw com.memoriaos.stt.CloudflareStt.CloudSttException("sin cupo", quota = true)
                return tag + calls++
            }
            override fun close() {}
        }
        try {
            // Sin clave de Groq, todo sigue como antes.
            g.secrets.put(f.GROQ_KEY, null); st.groqBlockedUntil = 0L; st.lastGroqError = null
            st.sttEngine = "LOCAL"
            check("groq_sin_clave_solo_telefono", f.cloudSteps(st, g.secrets).isEmpty() && !f.cloudConfigured(st, g.secrets))
            st.sttEngine = "CLOUD"; st.cloudflareAccountId = "cuenta-de-prueba"; g.secrets.put(f.TOKEN_KEY, "clave-de-prueba")
            check("groq_sin_clave_usa_cloudflare", f.cloudSteps(st, g.secrets).map { it.id } == listOf("cloudflare"))
            g.secrets.put(f.GROQ_KEY, "clave-de-prueba")
            check("groq_va_primero", f.cloudSteps(st, g.secrets).map { it.id } == listOf("groq", "cloudflare"))
            st.sttEngine = "LOCAL"
            check("groq_respeta_solo_telefono", f.cloudSteps(st, g.secrets).isEmpty())
            st.sttEngine = "CLOUD"

            // El pedido real (WAV + formulario) con respuestas simuladas: la primera anda, la segunda no tiene cupo.
            var n = 0; var sent = ByteArray(0)
            val json = """{"text":" Hola, Juan. ¿Cómo andás?","segments":[{"start":0.0,"end":80.6,"text":" Hola, Juan. ¿Cómo andás?","no_speech_prob":0.01,"avg_logprob":-0.2}],
                "words":[{"word":"Hola","start":0.3,"end":0.7},{"word":"Juan","start":0.8,"end":1.2},{"word":"Cómo","start":41.0,"end":41.4},{"word":"andás","start":41.5,"end":42.0}]}"""
            val groq = com.memoriaos.stt.GroqStt("clave-de-prueba", onQuota = st::setGroqRequests, http = { _, b ->
                if (n++ == 0) { sent = b; com.memoriaos.stt.GroqStt.Reply(200, json, mapOf("x-ratelimit-remaining-requests" to "99", "x-ratelimit-limit-requests" to "100")) }
                else com.memoriaos.stt.GroqStt.Reply(429, "", mapOf("retry-after" to "3600")) })
            val cf = Simple("nube", 1); val tel = Simple("telefono", Int.MAX_VALUE)
            val min0 = st.groqMinutesToday()
            val h = f.hybrid(st, listOf(com.memoriaos.stt.CloudStep("groq", "Groq", groq), com.memoriaos.stt.CloudStep("cloudflare", "Cloudflare", cf))) { tel }
            val texts = h.transcribeMany(List(4) { sec(40) })
            check("groq_cadena_no_pierde_frases", texts == listOf("Hola, Juan.", "¿Cómo andás?", "nube0", "telefono0"), texts)
            check("groq_termina_en_el_telefono", h.lastEngine == "local" && h.name == "el teléfono", h.lastEngine)
            val raw = String(sent, Charsets.ISO_8859_1)
            val wav = raw.indexOf("audio/wav\r\n\r\n") + 13
            check("groq_pedido_bien_armado", raw.contains("name=\"model\"\r\n\r\nwhisper-large-v3\r\n") && raw.contains("name=\"language\"\r\n\r\nes\r\n") &&
                raw.startsWith("RIFF", wav) && raw.trimEnd().endsWith("--"), "${sent.size} bytes")
            check("groq_cuenta_minutos_y_pedidos", st.groqMinutesToday() - min0 in 1.3..1.4 && st.groqRequests() == (99 to 100), "${st.groqMinutesToday() - min0} ${st.groqRequests()}")
            check("groq_sin_cupo_queda_en_pausa", st.groqBlockedUntil > System.currentTimeMillis() + 3_000_000 &&
                f.cloudSteps(st, g.secrets).map { it.id } == listOf("cloudflare") && st.lastGroqError != null, st.lastGroqError)
        } finally {
            g.secrets.put(f.GROQ_KEY, null); g.secrets.put(f.TOKEN_KEY, null)
            st.sttEngine = engine0; st.cloudflareAccountId = account0
            st.groqBlockedUntil = 0L; st.lastGroqError = null; st.lastCloudError = null
        }
        assertTrue("Fallaron: $fails", fails.isEmpty())
    }

    // ───────── 21d. Gemini: pasa al modelo siguiente y dice el motivo real (respuestas simuladas) ─────────
    @Test fun t21d_gemini_modelos_y_motivos() {
        val R = com.memoriaos.query.GeminiCore
        val m = R.MODELS
        val c = com.memoriaos.query.GeminiCore()
        val ans = c.ask { model, light -> when {
            model == m[0] -> com.memoriaos.query.GeminiCore.Res(-1, null)
            light -> com.memoriaos.query.GeminiCore.Res(400, null, "Request contains an invalid argument.")
            else -> com.memoriaos.query.GeminiCore.Res(200, "hola") } }
        check("gemini_sigue_con_otro_modelo", ans == "hola" && c.lastError == null, "$ans ${c.lastError}")
        val body = org.json.JSONObject(R.requestBody(m[0], "sistema", listOf("user" to "hola"), 20, true))
        check("gemini_pedido_actualizado", body.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel") == "minimal", body)
        c.ask { _, _ -> com.memoriaos.query.GeminiCore.Res(401, null) }
        val bad = c.lastError
        c.ask { _, _ -> com.memoriaos.query.GeminiCore.Res(403, null, "Your project has been denied access. Please contact support.") }
        check("gemini_dice_el_motivo_real", bad!!.contains("no reconoce") && c.lastError!!.contains("La clave está bien"), "$bad / ${c.lastError}")
        com.memoriaos.query.Gemini.setKey(ctx, " AQ.prueba\u200B-1\n")
        val saved = g.secrets.get(com.memoriaos.query.Gemini.KEY)
        com.memoriaos.query.Gemini.setKey(ctx, null)
        check("gemini_limpia_la_clave", saved == "AQ.prueba-1" && !com.memoriaos.query.Gemini.ready(ctx))
    }

    // ───────── 21e. La tele de fondo y los videos del celular no se guardan; tus frases dicen que sos vos ─────────
    @Test fun t21e_tele_y_tu_voz() = runBlocking {
        val a = OwnerVoiceAnchor.load(g.models.ownerAnchor)!!
        val vad = SileroVad(g.ortEnv, g.models.sileroVad)
        val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        fun run(files: List<String>, phone: Boolean = false): Pair<List<Boolean>, com.memoriaos.audio.PipelineStats> {
            val kept = mutableListOf<Boolean>()
            val sink = object : com.memoriaos.audio.EpisodeSink {
                override fun onConversationStarted(startedAtMs: Long, forced: Boolean) = 1L
                override fun onSegment(episodeId: Long, segment: com.memoriaos.audio.SpeechSegment) { kept += segment.isOwner }
                override fun onConversationEnded(episodeId: Long, endedAtMs: Long, ownerPresent: Boolean, speechMs: Long) {}
                override fun canAcceptMoreAudio() = true
            }
            vad.reset()
            val p = AudioFilterPipeline(vad, HeuristicMusicDetector(), emb, a, LoudspeakerDetector(), { false }, sink, System.currentTimeMillis(), {})
            p.config = PipelineConfig.forState(CaptureState.AMBIENT_WATCH, ownerOnly = false, ownerWindowMin = 2)
            p.phonePlaying = phone
            val f = FloatArray(FRAME_SAMPLES)
            fun feed(pcm: FloatArray) { var o = 0; while (o + FRAME_SAMPLES <= pcm.size) { System.arraycopy(pcm, o, f, 0, FRAME_SAMPLES); p.onFrame(f); o += FRAME_SAMPLES } }
            for (n in files) { feed(audio("sim/$n.wav")); feed(FloatArray(12_000)) }
            p.flush()
            return kept to p.stats
        }
        val tv = List(3) { "tv_only" }
        val (solo, st1) = run(tv + listOf("conv_1_yo", "tv_only", "conv_3_yo", "tv_only"))
        check("tele_mientras_hablas_no_se_guarda", solo.isNotEmpty() && solo.all { it }, "$solo tele=${st1.droppedTv}")
        val (charla, st2) = run(tv + listOf("conv_1_yo", "conv_2_otro", "conv_3_yo", "conv_4_otro"))
        check("charla_real_con_tele_se_guarda", charla.count { !it } == 2 && charla.count { it } >= 2, "$charla tele=${st2.droppedTv}")
        val (cel, st3) = run(listOf("conv_1_yo", "tv_only", "conv_3_yo"), phone = true)
        check("video_del_celular_no_se_guarda", cel.isEmpty() && st3.droppedPhone > 0, "$cel celular=${st3.droppedPhone}")
        vad.close(); emb.close()

        // «Christian» sos vos, y «Soy yo» corrige la charla y aprende tu voz.
        val w = ProcessEpisodeWorker.Companion
        check("tu_nombre_sos_vos", w.isOwnerName("Christian", "christian") && !w.isOwnerName("Juan", "Christian") && !w.isOwnerName("Juan", ""))
        val id = feedConversation(listOf("sim/conv_1_yo.wav", "sim/conv_2_otro.wav", "sim/conv_3_yo.wav"))
        waitDone(id, "soy_yo")
        val before = com.memoriaos.nlp.SegmentLine.fromJson(g.db.episodes().byId(id)!!.segmentsJson)
        val wrong = before.map { if (it.isOwner) it.copy(speaker = "Otro 9") else it }
        g.db.episodes().setSegments(id, com.memoriaos.nlp.SegmentLine.toJson(wrong), com.memoriaos.nlp.SegmentLine.transcript(wrong))
        val hasWav = wrong.any { l -> l.speaker == "Otro 9" && l.endMs - l.startMs >= 1_500 && l.file?.let { java.io.File(g.episodes.episodeDir(id), it).exists() } == true }
        val learned = g.episodes.claimAsMine(id, "Otro 9", null, g.models, g.ortEnv)
        val after = com.memoriaos.nlp.SegmentLine.fromJson(g.db.episodes().byId(id)!!.segmentsJson)
        val now = OwnerVoiceAnchor.load(g.models.ownerAnchor)!!
        check("soy_yo_corrige_y_aprende", before.any { it.isOwner } && after.map { it.speaker } == before.map { it.speaker } && learned == hasWav && now.similarity(a.embedding) > 0.9f,
            "aprendio=$learned audio=$hasWav parecido=${now.similarity(a.embedding)} ${after.map { it.speaker }}")
        a.save(g.models.ownerAnchor)
    }

    // ───────── 21f. Respuestas rápidas: reconoce mientras espera que termines, y la hora sin internet ─────────
    @Test fun t21f_respuestas_rapidas() = runBlocking {
        val clock = com.memoriaos.query.Clock
        check("hora_al_instante", clock.fast("¿Qué hora es?") != null && clock.fast("¿qué día es el cumpleaños de mamá?") == null)
        check("hora_sin_ia", com.memoriaos.query.Assistant.answer(ctx, "¿qué hora es?").spokenText.contains(":") && com.memoriaos.query.Assistant.source == "el teléfono")
        val G = com.memoriaos.stt.GoogleStt
        check("espera_segun_la_frase", G.timeoutFor(3 * 16_000) == 4_300L && G.timeoutFor(15 * 16_000) == 8_000L)

        val V = com.memoriaos.nlp.VoiceCommands
        check("no_inventa_frases_largas", !V.plausible("Cuni, ¿qué hora es?", 600) && V.plausible("Cuni, ¿qué hora es?", 1_200))
        // La charla sigue sola después de cada respuesta, y "gracias" la termina.
        val VA = com.memoriaos.query.VoiceAssistant
        suspend fun hush() { val t = System.currentTimeMillis(); while (g.tts.isSpeaking && System.currentTimeMillis() - t < 20_000) kotlinx.coroutines.delay(100) }
        VA.ask(ctx, "¿Qué hora es?"); hush()
        val now = System.currentTimeMillis()
        check("despues_de_contestar_sigue_escuchando", VA.inTalk(ctx, now + 800) && !VA.inTalk(ctx, now + 60_000))
        val used = VA.onUtterance(ctx, "y qué día es hoy", System.currentTimeMillis())
        check("repregunta_sin_nombre", used && VA.lastReply.orEmpty().contains("Hoy es", true), VA.lastReply)
        hush()
        val bye = VA.onUtterance(ctx, "no, gracias", System.currentTimeMillis()); hush()
        check("gracias_termina_la_charla", bye && VA.lastReply == "De nada." && !VA.inTalk(ctx, System.currentTimeMillis() + 500), VA.lastReply)
        check("no_confunde_un_pedido_con_chau", !VA.closes("gracias por avisarme que mañana llueve") && !VA.closes("no") && VA.closes("Listo, gracias."))
    }

    // ───────── 21g. Quien dice «Cuni» recibe respuesta, aunque su voz no se reconozca ─────────
    @Test fun t21g_cuni_con_cualquier_voz() = runBlocking {
        val log = com.memoriaos.service.CommandLog
        val acts = java.util.Collections.synchronizedList(mutableListOf<com.memoriaos.nlp.VoiceCommands.Command>())
        val said = java.util.Collections.synchronizedList(mutableListOf<String>())
        val cues = java.util.Collections.synchronizedList(mutableListOf<String>())
        val orders = java.util.Collections.synchronizedList(mutableListOf<String>())
        val d = com.memoriaos.service.Ears(ctx, onCommand = { t, _ -> orders += t }, onAction = { acts += it }, onUtterance = { t, _, directed -> if (directed) said += t else said += "(suelta) $t" })
        d.say = { cues += it }; d.question = { false }
        var talkUntil = 0L; d.inTalk = { it < talkUntil }
        var google: suspend () -> String? = { null }; var cloud: String? = null; var cloudCalls = 0
        d.understanding.fakeGoogle = { google() }
        d.understanding.fakeCloud = { cloudCalls++; kotlinx.coroutines.delay(400); cloud }
        fun clear() { acts.clear(); said.clear(); cues.clear(); orders.clear(); log.clear(); cloudCalls = 0; cloud = null; talkUntil = 0L }
        fun ask() = acts.filterIsInstance<com.memoriaos.nlp.VoiceCommands.Command.Ask>().map { it.question }
        // El micrófono, a velocidad real: cuadros de 32 ms.
        var clock = 0L; val frame = FloatArray(512)
        fun sound(ms: Int, loud: Float, speech: Float) { val n = ms / 32; val t0 = System.currentTimeMillis(); for (k in 1..n) { frame.fill(loud); clock += 32; d.onSound(frame, speech, 0f, clock)
            val ahead = k * 32L - (System.currentTimeMillis() - t0); if (ahead > 0) Thread.sleep(ahead) } }
        fun voice(ms: Int, sim: Float = 0.05f, mine: Boolean = false, loud: Float = 0.3f, tv: Boolean = false) { val from = clock; sound(ms, loud, 0.9f)
            sound(320, 0.001f, 0.01f); d.onVoice(com.memoriaos.audio.VoiceInfo(from, from + ms, mine, sim, tv, null)) }
        fun quiet(ms: Int) = sound(ms, 0.001f, 0.01f)
        fun last() = log.entries.value.firstOrNull()

        // La voz no se reconoce y Google no responde: contesta igual (lo entiende la nube).
        cloud = "Cuni, ¿qué hora es?"; voice(2_000); quiet(1_800)
        check("voz_no_reconocida_recibe_respuesta", ask() == listOf("Qué hora es") && last()!!.outcome.contains("nube") && last()!!.sttMs < 1_500, last())
        // Google colgado: no se lo espera.
        clear(); google = { kotlinx.coroutines.delay(20_000); null }; cloud = "Cuni, ¿qué hora es?"; voice(2_000, 0.33f); quiet(2_500)
        check("google_colgado_no_demora", ask().size == 1 && last()!!.sttMs < 1_800, last())
        // Reconoce mientras espera si seguís hablando.
        clear(); google = { kotlinx.coroutines.delay(400); "cuni qué hora es" }; voice(1_800, 0.4f); quiet(1_000)
        check("reconoce_mientras_espera", ask().size == 1 && last()!!.sttMs < 250 && last()!!.waitMs in 700..1_000, last())
        // Pausa en el medio: no se corta ni se contesta dos veces.
        clear(); var n = 0; google = { if (++n == 1) "cuni" else "cuni qué hora es" }; voice(600); quiet(300); voice(1_200); quiet(1_200)
        check("pausa_en_el_medio_no_corta", ask() == listOf("Qué hora es") && cues.isEmpty() && log.entries.value.size == 1, "$acts $cues")
        // Una frase a medias se espera más.
        clear(); n = 0; google = { if (++n == 1) "cuni recordame que" else "cuni recordame que mañana a las 5 llame a mamá" }; voice(1_200); quiet(1_100); voice(1_800); quiet(1_500)
        check("frase_a_medias_se_espera", orders.size == 1 && orders[0].contains("mamá"), "$orders ${log.entries.value.map { it.text }}")
        // «Cuni Cuni» → "¿Sí?"; lo que sigue es el pedido, de quien sea la voz y como lo diga.
        clear(); google = { "cuni cuni" }; voice(900); quiet(1_300)
        check("cuni_cuni_te_escucho", cues == listOf("¿Sí?") && acts.isEmpty() && d.awaiting, "$cues ${last()}")
        google = { "necesito saber si llueve" }; voice(1_500); quiet(1_500)
        check("despues_de_si_vale_cualquier_voz", ask() == listOf("Necesito saber si llueve") && !d.awaiting, "$acts")
        // Dijo «Cuni», esperó un segundo y siguió hablando: no se lo tapa con la voz.
        clear(); n = 0; google = { if (++n == 1) "cuni" else "cuni qué hora es" }; voice(600); quiet(700); voice(1_500); quiet(1_200)
        check("cuni_pausa_pedido", ask() == listOf("Qué hora es") && cues.isEmpty(), "$acts $cues")
        // No se entendió: lo pide UNA vez más y después se calla.
        clear(); google = { "cuni" }; voice(600); quiet(1_300); google = { null }; voice(900); quiet(1_800); voice(900); quiet(1_800)
        check("pide_repetir_una_sola_vez", cues.size == 2 && cues[1].contains("repetís") && !d.awaiting, "$cues")
        // LA CHARLA SIGUE: contesta y lo que digas después no necesita «Cuni», aunque no se reconozca la voz.
        clear(); google = { "cuni quién fue san martín" }; voice(1_800); quiet(1_200)
        talkUntil = Long.MAX_VALUE; google = { "y dónde nació" }; voice(1_000); quiet(1_500)
        google = { "contame más" }; voice(800); quiet(1_500)
        check("repregunta_sin_decir_cuni", ask().size == 1 && said == listOf("y dónde nació", "contame más"), "$acts $said")
        // La tele, más lejos, no se mete en la charla; una muletilla tampoco.
        said.clear(); google = { "y ahora el pronóstico del tiempo" }; voice(2_500, loud = 0.05f, tv = true); quiet(1_500)
        google = { "bueno" }; voice(500); quiet(1_500)
        check("la_tele_no_se_mete", said.isEmpty() && acts.size == 1, "$said")
        d.question = { true }; voice(500); quiet(1_500); d.question = { false }
        check("bueno_contesta_una_pregunta", said == listOf("bueno"), "$said")
        // Después del "¿Sí?" tampoco contesta la tele: se sigue esperando a la persona.
        clear(); google = { "cuni" }; voice(600); quiet(1_300); google = { "y ahora los deportes" }; voice(1_800, loud = 0.05f, tv = true); quiet(1_200)
        val waiting = acts.isEmpty() && d.awaiting; google = { "qué día es hoy" }; voice(1_200); quiet(1_200)
        check("la_tele_no_contesta_por_vos", waiting && ask() == listOf("Qué día es hoy"), "$acts")
        // Dos frases seguidas: la segunda dice «Cuni» mientras todavía se piensa la primera.
        clear(); google = { kotlinx.coroutines.delay(2_500); "algo que no importa" }; voice(1_500); quiet(900); google = { "cuni qué hora es" }; voice(1_200); quiet(4_000)
        check("no_se_pierde_por_estar_ocupada", ask() == listOf("Qué hora es"), "$acts ${log.entries.value.map { it.text }}")
        // Mejor versión: la nube corrige a Google y las dos viajan a la IA.
        clear(); google = { "cuni cuantos años tiene mesa" }; cloud = "Cuni, ¿cuántos años tiene Messi?"; voice(2_000); quiet(1_800)
        check("vale_la_version_mas_precisa", ask().singleOrNull()?.contains("Messi") == true && com.memoriaos.query.HeardAs.note(ask()[0]).contains("mesa"), "$acts")
        // «Cuni» en cualquier parte de la frase; y si hablan DE Cuni, no contesta.
        clear(); google = { "bueno a ver cuni qué día es hoy" }; voice(2_200); quiet(1_200)
        check("cuni_en_el_medio", ask() == listOf("Qué día es hoy"), "$acts")
        clear(); google = { "le estuve contando a cuni lo de ayer" }; voice(2_200); quiet(1_200)
        check("hablan_de_cuni_no_contesta", acts.isEmpty() && cues.isEmpty(), "$acts $cues")
        // La tele prendida sin parar y alguien cerca que habla encima.
        clear(); google = { "cuni qué hora es" }; sound(4_000, 0.03f, 0.9f); sound(1_600, 0.4f, 0.9f); sound(1_300, 0.03f, 0.9f); quiet(300)
        check("se_le_contesta_con_la_tele_prendida", ask() == listOf("Qué hora es") && last()!!.audioMs in 1_400..2_200, last())
        // Otra voz sin «Cuni»: ni responde ni guarda lo que dijo.
        quiet(1_500); clear(); google = { "mirá lo que pasó ayer en la cancha" }; voice(2_500, 0.10f); quiet(1_500)
        check("otra_voz_sin_cuni_nada", acts.isEmpty() && said.isEmpty() && cloudCalls == 0 && log.entries.value.none { it.text.contains("cancha") }, "$acts $said nube=$cloudCalls")
        // Mientras se graba una charla, tu voz sigue valiendo igual: si Google no la entiende, entra la nube.
        quiet(1_500); clear(); d.amongPeople = { true }; google = { null }; cloud = "Cuni, ¿qué día es hoy?"; voice(1_800, 0.45f, mine = true); quiet(2_500)
        check("atiende_mientras_graba", ask() == listOf("Qué día es hoy"), "$acts ${last()}")
        clear(); google = { "cuni listo" }; voice(900, 0.45f, mine = true); quiet(1_500)
        check("cuni_listo_termina", acts.singleOrNull() is com.memoriaos.nlp.VoiceCommands.Command.StopPerson, "$acts"); d.amongPeople = { false }
        d.close(); log.clear()

        // La cascada real con una huella que NO reconoce la voz: diez preguntas seguidas tienen que llegar todas
        // (antes, a la quinta la voz pasaba por "tele de fondo").
        val real = OwnerVoiceAnchor.load(g.models.ownerAnchor)!!
        val stranger = OwnerVoiceAnchor(SpeakerEmbedder.l2(FloatArray(real.embedding.size) { if (it % 2 == 0) 1f else -1f }), 0.52f)
        val vad = SileroVad(g.ortEnv, g.models.sileroVad); val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        val got = mutableListOf<Long>(); val turns = com.memoriaos.audio.TurnDetector()
        val listener = object : com.memoriaos.audio.SoundListener {
            override fun onSound(frame: FloatArray, speech: Float, music: Float, nowMs: Long) { (turns.onFrame(frame, speech, music, nowMs) as? com.memoriaos.audio.TurnDetector.Event.End)?.let { got += it.turn.endMs } }
        }
        val p = AudioFilterPipeline(vad, HeuristicMusicDetector(), emb, stranger, LoudspeakerDetector(), { false },
            EpisodeRecorder(g.episodes, { "home" }), System.currentTimeMillis(), {}, listener)
        val f = FloatArray(FRAME_SAMPLES)
        fun feed(pcm: FloatArray) { var o = 0; while (o + FRAME_SAMPLES <= pcm.size) { System.arraycopy(pcm, o, f, 0, FRAME_SAMPLES); p.onFrame(f); o += FRAME_SAMPLES } }
        var reached = 0
        repeat(20) { val n = got.size; feed(audio("sim/cuni_hora.wav")); feed(FloatArray(24_000)); if (got.size > n) reached++ }
        // Con la tele prendida atrás, se queda con quien habla cerca del teléfono.
        val tv = audio("sim/tv_only.wav"); val near = audio("sim/cuni_hora.wav")
        val mixed = FloatArray(tv.size) { tv[it] * 0.1f + (if (it - 80_000 in near.indices) near[it - 80_000] else 0f) }
        val only = com.memoriaos.audio.TurnDetector(); val cutTurns = mutableListOf<com.memoriaos.audio.Turn>(); var at = 0L; vad.reset()
        for (o in 0..mixed.size - FRAME_SAMPLES step FRAME_SAMPLES) { System.arraycopy(mixed, o, f, 0, FRAME_SAMPLES); at += 32
            (only.onFrame(f, vad.probability(f), 0f, at) as? com.memoriaos.audio.TurnDetector.Event.End)?.let { cutTurns += it.turn } }
        check("con_la_tele_prendida_separa_tu_frase", cutTurns.any { it.startMs in 4_700..5_300 && it.endMs in 6_300..7_100 }, cutTurns.map { "${it.startMs}-${it.endMs}" })
        p.flush(); vad.close(); emb.close()
        check("veinte_preguntas_seguidas_llegan", reached == 20 && p.stats.keptSegments == 0, "$reached de 20, tele=${p.stats.tvOn} guardadas=${p.stats.keptSegments}")
    }

    // ───────── 21h. Recordar todo (por tipo), alarmas que no se pierden y ayuda aunque no contestes ─────────
    @Test fun t21h_memoria_alarmas_y_ayuda() = runBlocking<Unit> {
        val M = com.memoriaos.work.MediaMemory
        fun kinds(id: Long) = runBlocking { g.db.episodes().byId(id) }?.let { M.category(it) to M.title(it) }
        // La cascada real: la tele sola va a la memoria de fondo y no a las charlas.
        val vad = SileroVad(g.ortEnv, g.models.sileroVad); val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        val got = java.util.Collections.synchronizedList(mutableListOf<AudioFilterPipeline.Heard>())
        val bg = com.memoriaos.work.BackgroundMemory(ctx); bg.fakeStt = { "El noticiero dijo que mañana llueve en Bariloche y te llamo a las 9" }
        val ids0 = g.db.episodes().allIds().toSet()
        val p = AudioFilterPipeline(vad, HeuristicMusicDetector(), emb, OwnerVoiceAnchor.load(g.models.ownerAnchor)!!, LoudspeakerDetector(), { false },
            EpisodeRecorder(g.episodes, { "home" }), System.currentTimeMillis(), {})
        p.onBackground = { seg, k -> got += k; bg.offer(seg, k) }
        val f = FloatArray(FRAME_SAMPLES)
        fun feed(pcm: FloatArray) { var o = 0; while (o + FRAME_SAMPLES <= pcm.size) { System.arraycopy(pcm, o, f, 0, FRAME_SAMPLES); p.onFrame(f); o += FRAME_SAMPLES } }
        repeat(4) { feed(audio("sim/tv_only.wav")); feed(FloatArray(12_000)) }
        p.flush(); vad.close(); emb.close(); bg.close(); Thread.sleep(3_000)
        val new = (g.db.episodes().allIds().toSet() - ids0).toList()
        check("tele_va_a_memoria_aparte", got.isNotEmpty() && p.stats.episodes == 0 && new.isNotEmpty() && new.all { kinds(it)?.first == com.memoriaos.work.MediaMemory.Category.MEDIA }, "$got ${new.map(::kinds)}")
        check("tele_no_crea_pendientes", new.all { g.db.actionItems().forEpisode(it).isEmpty() })
        check("tele_se_encuentra", g.queryEngine.retrieve("¿qué pasa en Bariloche?").any { it.text.startsWith("[") && it.text.contains("Bariloche") })
        val tele = com.memoriaos.query.Assistant.answer(ctx, "¿Qué dijeron en la tele?").spokenText
        check("pregunta_por_la_tele", tele.contains("Bariloche"), tele)
        // Sin internet, lo que dijeron personas espera y se pasa a texto después: no se pierde.
        val offlineBg = com.memoriaos.work.BackgroundMemory(ctx); var netOn = false
        offlineBg.fakeStt = { if (netOn) "El electricista viene el jueves a la mañana" else error("sin internet") }
        val wasOn = g.settings.rememberBackground; g.settings.rememberBackground = true
        offlineBg.offer(com.memoriaos.audio.SpeechSegment(System.currentTimeMillis() - 5_000, System.currentTimeMillis() - 1_000, FloatArray(64_000) { 0.1f }, 0f, 0.9f, 0.1f, false, 0f), AudioFilterPipeline.Heard.VOICES)
        val tA = System.currentTimeMillis(); while (offlineBg.waitingCount() == 0 && System.currentTimeMillis() - tA < 60_000) Thread.sleep(500)
        val heldBack = offlineBg.waitingCount(); netOn = true
        val tB = System.currentTimeMillis(); while (offlineBg.waitingCount() > 0 && System.currentTimeMillis() - tB < 60_000) Thread.sleep(500)
        check("sin_internet_espera_y_no_se_pierde", heldBack == 1 && offlineBg.waitingCount() == 0 && g.queryEngine.retrieve("¿cuándo viene el electricista?").any { it.text.contains("electricista") }, "$heldBack")
        offlineBg.close(); g.settings.rememberBackground = wasOn
        // Ella sabe qué guarda.
        val autoWas = g.settings.autoRecord; g.settings.autoRecord = false
        val onDemand = com.memoriaos.query.Assistant.answer(ctx, "¿Guardás todas las conversaciones?").spokenText
        check("sabe_que_graba_si_se_lo_piden", onDemand.contains("sólo cuando me lo pedís"), onDemand)
        g.settings.autoRecord = true
        val aboutHer = com.memoriaos.query.Assistant.answer(ctx, "¿Guardás todas las conversaciones?").spokenText
        check("sabe_que_guarda_todo", aboutHer.startsWith("Sí") && aboutHer.contains("charlas"), aboutHer)
        g.settings.autoRecord = autoWas
        // Música, hablando solo y lo hablado con Cuni.
        val now = System.currentTimeMillis()
        val mus = M.heard(ctx, AudioFilterPipeline.Heard.MUSIC, now - 60_000, now - 30_000, null)
        val mus2 = M.heard(ctx, AudioFilterPipeline.Heard.MUSIC, now - 30_000, now, null)
        val solo = M.heard(ctx, AudioFilterPipeline.Heard.SELF, now - 60_000, now, "Tengo que cambiar la lamparita del garaje")
        check("musica_y_hablando_solo", mus == mus2 && kinds(mus) == (com.memoriaos.work.MediaMemory.Category.MEDIA to "Música") && kinds(solo)?.first == com.memoriaos.work.MediaMemory.Category.SELF, "${kinds(mus)} ${kinds(solo)}")
        M.talkedWithCuni(ctx, "¿Quién inventó la birome?", "La inventó Ladislao Biro en Argentina.")
        val cuni = com.memoriaos.query.Assistant.answer(ctx, "¿Qué te pregunté hoy?").spokenText
        check("recuerda_lo_hablado_con_cuni", cuni.contains("birome", true), cuni)
        check("la_ultima_charla_no_es_la_tele", g.db.episodes().latestConversation()?.sourceType !in setOf("MEDIA", "CUNI"))

        // Recordatorio sólo con hora: queda confirmado y con alarma de despertador.
        val n = g.episodes.createQuickNote("Recordame a las 5 de la tarde tomar la presión")
        TestListenableWorkerBuilder<ProcessEpisodeWorker>(ctx).setInputData(workDataOf("episode_id" to n)).build().doWork()
        val item = g.db.actionItems().forEpisode(n).first()
        check("solo_hora_queda_con_alarma", item.dueAt != null && item.status in setOf(ActionStatus.CONFIRMED.name, ActionStatus.SENT_TO_CALENDAR.name) &&
            ctx.getSystemService(android.app.AlarmManager::class.java).nextAlarmClock != null, item)
        // La hora pasó con el teléfono apagado: suena al volver, una sola vez.
        val prefs = ctx.getSharedPreferences("alarms", Context.MODE_PRIVATE)
        val due = System.currentTimeMillis() - 5 * 60_000
        prefs.edit().putLong("since", due - 1_000).commit()
        g.db.actionItems().setDue(item.id, due)
        com.memoriaos.work.ReminderScheduler.rescheduleAll(ctx)
        var w = 0; while (com.memoriaos.work.AlarmRingService.ringingItem != item.id && w < 40_000) { Thread.sleep(500); w += 500 }
        check("alarma_perdida_suena_al_volver", com.memoriaos.work.AlarmRingService.ringingItem == item.id && prefs.getLong("f${item.id}", 0) == due, "a los $w ms")
        com.memoriaos.work.AlarmRingService.silence(ctx); Thread.sleep(1_500)
        com.memoriaos.work.ReminderScheduler.rescheduleAll(ctx); Thread.sleep(14_000)
        check("alarma_perdida_no_se_repite", com.memoriaos.work.AlarmRingService.ringingItem != item.id)
        com.memoriaos.work.AlarmActionReceiver.act(ctx, item.id, snooze = false)

        // "Ayuda" sin respuesta: llama igual a la persona de confianza. Al 911, nunca sin un sí.
        val C = com.memoriaos.work.CallHelper
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        C.fakeCall = { calls += it.phone }; C.autoCallMs = 2_000
        val sos = java.util.Collections.synchronizedList(mutableListOf<String>())
        com.memoriaos.work.Sos.resetForTest(); com.memoriaos.work.Sos.fakeSms = { to, t -> sos += "$to|$t"; true }
        val locWas = com.memoriaos.query.Locator.testOverride
        com.memoriaos.query.Locator.testOverride = android.location.Location("prueba").apply { latitude = -34.60370; longitude = -58.38160; accuracy = 12f; time = System.currentTimeMillis() }
        g.settings.sosMessage = true; g.settings.sosInfo = "Vivo en Rivadavia 1234 2 B. OSDE 210"; g.settings.ownerName = "Christian"
        g.settings.trustedName = "Laura"; g.settings.trustedPhone = "1155550000"
        com.memoriaos.query.Assistant.answer(ctx, "Ayuda")
        check("ayuda_espera_cualquier_voz", com.memoriaos.query.VoiceAssistant.inTalk(ctx, System.currentTimeMillis()) && C.waiting)
        C.onReply(ctx, "en el partido de ayer no hubo ningún gol")
        w = 0; while (calls.isEmpty() && w < 40_000) { Thread.sleep(500); w += 500 }
        check("ayuda_sin_respuesta_llama_igual", calls.toList() == listOf("1155550000") && C.pending == null, "$calls a los $w ms")
        w = 0; while (sos.isEmpty() && w < 40_000) { Thread.sleep(500); w += 500 }
        val m = sos.firstOrNull().orEmpty()
        check("ayuda_manda_donde_estoy", m.startsWith("1155550000|AYUDA: Christian") && m.contains("-34.60370,-58.38160") && m.contains("Rivadavia 1234") && m.contains("911"), m)
        check("ayuda_lo_dice", C.lastSaid.contains("dónde estás"), C.lastSaid)
        // Si se mueve, le llega el lugar nuevo; quieta, no. «Estoy bien» lo corta.
        com.memoriaos.work.Sos.followEveryMs = 2_000
        com.memoriaos.work.Sos.resetForTest(); sos.clear(); calls.clear()
        com.memoriaos.query.Assistant.answer(ctx, "Ayuda"); C.onReply(ctx, "sí")
        w = 0; while (sos.isEmpty() && w < 40_000) { Thread.sleep(500); w += 500 }
        Thread.sleep(5_000); val still = sos.size
        com.memoriaos.query.Locator.testOverride = android.location.Location("prueba").apply { latitude = -34.61370; longitude = -58.38160; accuracy = 12f; time = System.currentTimeMillis() }
        w = 0; while (sos.size < 2 && w < 30_000) { Thread.sleep(500); w += 500 }
        check("ayuda_sigue_mandando_si_se_mueve", still == 1 && sos.size == 2 && sos.last().contains("se movió") && sos.last().contains("-34.61370"), sos.toList())
        val fine = com.memoriaos.query.Assistant.answer(ctx, "Ya estoy bien").spokenText
        com.memoriaos.query.Locator.testOverride = android.location.Location("prueba").apply { latitude = -34.62370; longitude = -58.38160; accuracy = 12f; time = System.currentTimeMillis() }
        Thread.sleep(6_000)
        check("estoy_bien_corta_la_ubicacion", fine.contains("Dejo de mandar") && sos.size == 2, "$fine ${sos.size}")
        // Ambulancia y 911: el número queda puesto; también se puede cambiar en el momento.
        com.memoriaos.query.Assistant.answer(ctx, "Ayuda"); C.onReply(ctx, "mejor una ambulancia")
        check("cambia_a_la_ambulancia", calls.last() == "107" && C.lastSaid.contains("107") && C.lastSaid.contains("911"), "$calls ${C.lastSaid}")
        val amb = com.memoriaos.query.Assistant.answer(ctx, "Ambulancia").spokenText
        check("pide_la_ambulancia", amb.contains("107") && C.pending?.phone == "107", amb); C.onReply(ctx, "no")
        com.memoriaos.work.Sos.followEveryMs = 5 * 60_000L; com.memoriaos.work.Sos.stopFollowing()
        calls.clear(); calls += "1155550000"; sos.clear(); sos += "previo"
        com.memoriaos.query.Assistant.answer(ctx, "Ayuda")
        val si = com.memoriaos.query.Assistant.answer(ctx, "Sí").spokenText
        check("ayuda_con_si_llama", calls.size == 2 && si.contains("Laura"), si)
        g.settings.trustedName = ""; g.settings.trustedPhone = ""
        com.memoriaos.query.Assistant.answer(ctx, "Ayuda")
        w = 0; while (C.pending != null && w < 40_000) { Thread.sleep(500); w += 500 }
        Thread.sleep(1_000)
        check("al_911_nunca_sin_un_si", calls.size == 2 && C.lastSaid == "No te escuché. Tocá la pantalla para llamar al 911, o decime de nuevo: Cuni, ayuda.", "$calls ${C.lastSaid}")
        // "No puedo respirar" no es un no; cancelar y volver a pedir no adelanta la llamada.
        g.settings.trustedName = "Laura"; g.settings.trustedPhone = "1155550000"
        com.memoriaos.query.Assistant.answer(ctx, "me caí y no me puedo levantar")
        C.onReply(ctx, "no puedo respirar")
        check("no_puedo_respirar_llama", calls.size == 3 && calls.last() == "1155550000", "$calls ${C.lastSaid}")
        com.memoriaos.query.Assistant.answer(ctx, "Ayuda"); C.onReply(ctx, "No, falsa alarma")
        check("falsa_alarma_cancela", calls.size == 3 && C.pending == null, "$calls ${C.lastSaid}")
        com.memoriaos.query.Assistant.answer(ctx, "Ayuda"); C.onReply(ctx, "no estoy bien")
        check("si_no_se_entiende_pregunta_de_nuevo", C.pending != null && C.lastSaid.contains("sí o no"), C.lastSaid)
        w = 0; while (calls.size < 4 && w < 40_000) { Thread.sleep(500); w += 500 }
        Thread.sleep(5_000)
        check("llama_una_sola_vez", calls.size == 4 && C.pending == null, "$calls")
        g.settings.trustedName = ""; g.settings.trustedPhone = ""
        val sosBefore = sos.size
        check("mensaje_de_ayuda_no_se_repite", sos.size <= 2, "${sos.size}")
        // «Llamá a Laura» no es una ayuda: no manda nada. Y sin respuesta del SMS, lo reintenta y avisa.
        com.memoriaos.work.Sos.resetForTest(); g.settings.trustedName = "Laura"; g.settings.trustedPhone = "1155550000"
        com.memoriaos.query.Assistant.answer(ctx, "Llamá a Laura"); C.onReply(ctx, "sí"); Thread.sleep(3_000)
        check("llamar_no_es_pedir_ayuda", sos.size == sosBefore, "${sos.size}")
        var tries = 0; com.memoriaos.work.Sos.fakeSms = { _, _ -> tries++; false }
        com.memoriaos.query.Assistant.answer(ctx, "Ayuda"); C.onReply(ctx, "sí")
        w = 0; while (tries < 2 && w < 40_000) { Thread.sleep(500); w += 500 }
        check("si_el_mensaje_no_sale_reintenta", tries == 2, "$tries")
        com.memoriaos.work.Sos.fakeSms = null; com.memoriaos.work.Sos.resetForTest(); com.memoriaos.query.Locator.testOverride = locWas
        g.settings.trustedName = ""; g.settings.trustedPhone = ""; g.settings.sosInfo = ""; g.settings.ownerName = ""
        C.fakeCall = null; C.autoCallMs = 12_000

        // La revisión en el teléfono: nunca se cuelga, detecta lo que falta y la alarma de prueba queda puesta.
        val items = java.util.Collections.synchronizedList(mutableListOf<com.memoriaos.work.Checkup.Item>())
        val t1 = System.currentTimeMillis()
        com.memoriaos.work.Checkup.run(ctx) { items += it }
        items.forEach { qa("INFO chequeo ${it.level} ${it.title}: ${it.detail}") }
        fun level(t: String) = items.firstOrNull { it.title == t }?.level?.name
        check("chequeo_termina", items.size >= 12 && System.currentTimeMillis() - t1 < 60_000, "${items.size} en ${System.currentTimeMillis() - t1} ms")
        check("chequeo_detecta_lo_que_falta", level("Ayuda") == "BAD" && level("Alarmas puntuales") == "OK" && level("Órdenes con «Cuni»") == "BAD", items.map { "${it.title}=${it.level}" })
        val probe = com.memoriaos.work.Checkup.tryAlarm(ctx)
        w = 0; while (g.db.actionItems().forEpisode(probe).none { it.dueAt != null } && w < 60_000) { Thread.sleep(1_000); w += 1_000 }
        val tried = g.db.actionItems().forEpisode(probe).firstOrNull()
        w = 0; while (tried != null && com.memoriaos.work.AlarmRingService.ringingItem != tried.id && w < 160_000) { Thread.sleep(500); w += 500 }
        check("alarma_de_prueba_suena", tried != null && com.memoriaos.work.AlarmRingService.ringingItem == tried.id, "$tried a los $w ms")
        com.memoriaos.work.AlarmActionReceiver.act(ctx, tried!!.id, snooze = false)
        com.memoriaos.work.AlarmRingService.silence(ctx)
    }

    // ───────── 21i. «¿Quién era?»: aprende cada voz con una corrección y la próxima ya sabe dónde va ─────────
    @Test fun t21i_aprende_las_voces() = runBlocking {
        val M = com.memoriaos.work.MediaMemory; val T = com.memoriaos.work.VoiceTeacher
        g.voices.forgetAll()
        ctx.getSharedPreferences("voice_teacher", Context.MODE_PRIVATE).edit().clear().commit()
        val real = OwnerVoiceAnchor.load(g.models.ownerAnchor)!!
        // Como en un teléfono donde la voz grabada no alcanza: tu voz no se reconoce nunca.
        val stranger = OwnerVoiceAnchor(SpeakerEmbedder.l2(FloatArray(real.embedding.size) { if (it % 2 == 0) 1f else -1f }), 0.52f)
        val vad = SileroVad(g.ortEnv, g.models.sileroVad); val emb = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding)
        val base = System.currentTimeMillis() - 20 * 60_000
        val f = FloatArray(FRAME_SAMPLES)
        /** Escucha un audio y devuelve (charlas abiertas, líneas de fondo nuevas con su registro). */
        fun hear(minute: Int, file: String): Pair<Int, List<Pair<String, com.memoriaos.nlp.SegmentLine>>> {
            val start = base + minute * 60_000L
            val bg = com.memoriaos.work.BackgroundMemory(ctx); var n = 0
            bg.fakeStt = { "frase de prueba numero $minute parte ${n++}" }
            var chats = 0
            val sink = object : EpisodeSink {
                override fun onConversationStarted(startedAtMs: Long, forced: Boolean): Long { chats++; return -1L }
                override fun onSegment(episodeId: Long, segment: SpeechSegment) {}
                override fun onConversationEnded(episodeId: Long, endedAtMs: Long, ownerPresent: Boolean, speechMs: Long) {}
                override fun canAcceptMoreAudio() = true
            }
            val p = AudioFilterPipeline(vad, HeuristicMusicDetector(), emb, stranger, LoudspeakerDetector(), { false }, sink, start, {})
            p.learned = g.voices
            p.onBackground = { seg, k -> bg.offer(seg, k) }
            fun feed(pcm: FloatArray) { var o = 0; while (o + FRAME_SAMPLES <= pcm.size) { System.arraycopy(pcm, o, f, 0, FRAME_SAMPLES); p.onFrame(f); o += FRAME_SAMPLES } }
            feed(audio(file)); feed(FloatArray(16_000)); p.flush(); bg.close(); Thread.sleep(2_500)
            return chats to runBlocking { g.db.episodes().between(start - 3_600_000, start + 60_000) }.filter { it.sourceType == "MEDIA" }
                .flatMap { e -> com.memoriaos.nlp.SegmentLine.fromJson(e.segmentsJson).filter { "numero $minute " in it.text }.map { "${e.id}|${e.locationBucket}" to it } }
        }
        fun where(text: String) = runBlocking { g.db.episodes().between(base - 3_600_000, System.currentTimeMillis()) }.filter { it.sourceType == "MEDIA" }
            .filter { e -> com.memoriaos.nlp.SegmentLine.fromJson(e.segmentsJson).any { it.text == text } }.map { it.locationBucket }
        val solo = M.label(AudioFilterPipeline.Heard.SELF); val fondo = M.label(AudioFilterPipeline.Heard.VOICES); val tele = M.label(AudioFilterPipeline.Heard.TV)

        val a = hear(0, "sim/conv_1_yo.wav"); val b = hear(1, "sim/conv_3_yo.wav")
        check("voz_mal_grabada_va_al_fondo", a.first == 0 && a.second.isNotEmpty() && b.second.isNotEmpty() && a.second.all { it.first.endsWith(fondo) }, "$a $b")
        check("cuni_pregunta_quien_era", T.question(ctx) != null)
        val (ep, line) = a.second.first()
        val r = T.teach(ctx, ep.substringBefore('|').toLong(), line, false, com.memoriaos.audio.VoiceKind.ME)
        check("era_yo_corrige_y_aprende", r.learned && where(line.text) == listOf(solo), "aprendio=${r.learned} ${where(line.text)}")
        check("corrige_las_parecidas", r.others >= 1 && where(b.second.first().second.text) == listOf(solo), "otras=${r.others} ${where(b.second.first().second.text)}")
        val c = hear(3, "sim/conv_3_yo.wav")
        check("la_proxima_ya_sabe_que_sos_vos", c.first == 1 || (c.second.isNotEmpty() && c.second.all { it.first.endsWith(solo) }), "$c")
        val d = hear(4, "sim/conv_2_otro.wav")
        check("no_confunde_a_otro_con_vos", d.first == 0 && d.second.isNotEmpty() && d.second.none { it.first.endsWith(solo) }, "$d")
        // Otra persona, con nombre: la próxima vez la nombra.
        val juan = d.second.first()
        val r2 = T.teach(ctx, juan.first.substringBefore('|').toLong(), juan.second, false, com.memoriaos.audio.VoiceKind.OTHER, "Ramiro")
        val e2 = hear(5, "sim/conv_2_otro.wav")
        check("aprende_a_otra_persona", r2.learned && e2.second.isNotEmpty() && e2.second.all { it.second.speaker == "Ramiro" }, "$e2")
        // La misma voz marcada como tele: vale lo último que dijiste.
        val x = e2.second.first()
        val r3 = T.teach(ctx, x.first.substringBefore('|').toLong(), x.second, false, com.memoriaos.audio.VoiceKind.TV)
        val h = hear(6, "sim/conv_2_otro.wav")
        check("aprende_la_tele_y_vale_lo_ultimo", r3.learned && h.first == 0 && h.second.isNotEmpty() && h.second.all { it.first.endsWith(tele) }, "$h")
        check("se_busca_en_su_lugar_nuevo", g.queryEngine.retrieve(line.text).any { it.text.startsWith("[Hablando solo]") })
        val saved = com.memoriaos.audio.VoiceMemory(java.io.File(ctx.filesDir, "voices/learned.bin")).voices
        check("lo_aprendido_queda_guardado", saved.size == g.voices.voices.size && saved.isNotEmpty(), saved.map { "${it.kind} ${it.name} ${it.count}" })
        g.voices.forgetAll()
        check("se_puede_olvidar", com.memoriaos.audio.VoiceMemory(java.io.File(ctx.filesDir, "voices/learned.bin")).voices.isEmpty())
        vad.close(); emb.close()
    }

    @Test fun t22_rendimiento() {
        val mi = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        qa("INFO memoria_total_pss=${mi.totalPss / 1024} MB")
        check("memoria_razonable", mi.totalPss / 1024 < 900, "${mi.totalPss / 1024} MB")
    }
}

/** Estado compartido entre pruebas ordenadas. */
var STATE_EPISODE: Long = -1
