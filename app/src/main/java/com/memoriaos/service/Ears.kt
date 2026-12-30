package com.memoriaos.service

import android.content.Context
import com.memoriaos.audio.AudioFilterPipeline
import com.memoriaos.audio.SoundListener
import com.memoriaos.audio.SpeakerEmbedder
import com.memoriaos.audio.Turn
import com.memoriaos.audio.TurnDetector
import com.memoriaos.audio.VoiceInfo
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import com.memoriaos.nlp.VoiceCommands
import com.memoriaos.stt.GoogleStt
import com.memoriaos.stt.Understanding
import com.memoriaos.stt.Understanding.Care
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Los oídos de Cuni. Una sola conversación, con pocas reglas:
 *
 *  DORMIDA  → escucha frases; sólo le importa si alguien dice «Cuni» (no importa de quién sea la voz).
 *  ATENTA   → dijeron «Cuni» a secas: contesta "¿Sí?" y lo próximo que digan es el pedido.
 *  CHARLA   → acaba de contestar: lo que digan enseguida sigue la charla, sin repetir «Cuni». Se cierra con el silencio o con "gracias".
 *
 * [TurnDetector] dice cuándo terminaste de hablar, [Understanding] qué dijiste, y acá se decide si era para Cuni.
 */
class Ears(
    private val ctx: Context,
    private val onCommand: (text: String, atMs: Long) -> Unit,
    private val onAction: (VoiceCommands.Command) -> Unit = {},
    /** Lo demás que dijiste. [directed]: en una charla con Cuni. */
    private val onUtterance: (text: String, atMs: Long, directed: Boolean) -> Unit = { _, _, _ -> },
) : SoundListener, AutoCloseable {
    val understanding = Understanding(ctx)
    /** ¿Está abierta la charla para una frase que empezó en ese momento? */
    @Volatile var inTalk: (startWall: Long) -> Boolean = { false }
    /** Cuni preguntó algo que no puede perderse ("¿Llamo a Laura?"): vale cualquier voz, aunque suene lejos. */
    @Volatile var urgent: () -> Boolean = { false }
    /** Se está grabando una charla entre personas: tu voz sigue valiendo igual; las de los demás, sólo si dicen «Cuni». */
    @Volatile var amongPeople: () -> Boolean = { false }
    /** Cómo avisa que te escuchó (en las pruebas no hay parlante). */
    @Volatile var say: (String) -> Unit = { ctx.graph.tts.speak(it, cooldownMs = 150) }
    @Volatile var trace: ((String) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val brain = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(3),
        { r -> Thread(r, "cuni-oidos") }, { r, pool ->
            // Demasiadas en espera: se deja la más vieja, y también se corta su reconocimiento (si no, seguía ocupando a los demás).
            if (!pool.isShutdown) { (pool.queue.poll() as? Work)?.job?.cancel(); pool.execute(r) }
        })
    private inner class Work(val s: Said, val care: Care, val job: Deferred<Understanding.Heard?>) : Runnable { override fun run() = decide(s, care, job) }

    fun prewarm() { scope.launch { understanding.prewarm() } }

    // ───────── Hilo de captura ─────────
    private class Draft(val endMs: Long, val care: Care, val job: Deferred<Understanding.Heard?>) { @Volatile var text: String? = null }
    private val turns = TurnDetector()
    private val voices = ArrayDeque<VoiceInfo>()
    private var draft: Draft? = null
    /** ¿Hay alguien hablando ahora mismo? */
    @Volatile private var talkingNow = false

    init { turns.hold = {
        val t = draft?.text
        // «Cuni…» y una pausa: casi siempre viene el pedido. Mejor un instante más que taparlo con el "¿Sí?".
        if (t == null) 0 else if (VoiceCommands.isOnlyWake(t)) 1_300 else if (VoiceCommands.unfinished(t)) TurnDetector.HOLD_MS else 0
    } }

    override fun onVoice(voice: VoiceInfo) { voices.addLast(voice); while (voices.size > 20) voices.removeFirst() }

    override fun onMuted() { turns.reset(); draft?.job?.cancel(); draft = null; talkingNow = false }

    override fun onSound(frame: FloatArray, speech: Float, music: Float, nowMs: Long) {
        val e = turns.onFrame(frame, speech, music, nowMs)
        talkingNow = turns.speaking
        if (e == null) return
        val said = Said(e.turn, voices.filter { it.endMs > e.turn.startMs - 100 && it.startMs < e.turn.endMs + 100 },
            System.currentTimeMillis() - (nowMs - e.turn.startMs), System.currentTimeMillis(), nowMs - e.turn.endMs)
        when (e) {
            is TurnDetector.Event.Pause -> {
                draft?.job?.cancel(); draft = null
                val care = careFor(said)
                // Se va reconociendo mientras se espera si seguís hablando. Lo que no parece un pedido espera al final.
                if ((care != Care.PASSING || e.turn.lengthMs <= 6_000) && understanding.fast()) draft = start(said, care)
            }
            is TurnDetector.Event.End -> {
                val d = draft?.takeIf { it.endMs == e.turn.endMs }; if (d == null) draft?.job?.cancel()
                draft = null
                val care = careFor(said)
                // Canción larga: no hay nada que entender.
                if (e.turn.music >= 0.5f && e.turn.lengthMs > 6_000 && care != Care.TALKING) { d?.job?.cancel(); return }
                if (care == Care.PASSING && (said.background || e.turn.lengthMs > 6_000 || !understanding.fast()) && (brain.activeCount > 0 || brain.queue.isNotEmpty())) { d?.job?.cancel(); trace?.invoke("ocupada: dejo pasar"); return }
                val job = d ?: start(said, care)
                brain.execute(Work(said, care, job.job))
            }
        }
    }

    private fun start(s: Said, care: Care): Draft {
        if (care == Care.TALKING) com.memoriaos.query.Gemini.warm(ctx)
        val job = scope.async { runCatching { understanding.hear(s.turn.samples, s.turn.lengthMs, care) }.getOrNull() }
        return Draft(s.turn.endMs, care, job).also { d -> scope.launch { d.text = runCatching { job.await() }.getOrNull()?.text } }
    }

    /** Una frase, con de quién parece y cuándo se dijo. */
    private class Said(val turn: Turn, voices: List<VoiceInfo>, val startWall: Long, val heardWall: Long, val waitedMs: Long) {
        val trusted = voices.any { it.trusted }
        val allMine = voices.isNotEmpty() && voices.all { it.trusted || it.endMs - it.startMs <= 1_300 }
        val sim = voices.maxOfOrNull { it.sim } ?: 0f
        val background = voices.isNotEmpty() && voices.all { it.background && !it.trusted }
        val unknown = voices.isEmpty()
        val embedding = voices.maxByOrNull { it.endMs - it.startMs }?.takeIf { it.endMs - it.startMs >= 900 }?.embedding
    }

    private fun careFor(s: Said) = when {
        (attentive(s.startWall) || urgent() || inTalk(s.startWall)) && fromWhoWasTalking(s) -> Care.TALKING
        s.turn.lengthMs <= 8_000 && !s.background && (s.trusted || s.sim >= 0.28f || s.unknown && !amongPeople()) -> Care.LIKELY
        else -> Care.PASSING
    }

    // ───────── La conversación ─────────
    @Volatile private var attentiveUntil = 0L
    @Volatile private var askedAgain = false
    private fun attentive(startWall: Long) = attentiveUntil != 0L && startWall <= attentiveUntil
    /** Se espera el pedido (después de "¿Sí?"). */
    val awaiting: Boolean get() = attentive(System.currentTimeMillis())

    // Quién le habló a Cuni la última vez: a qué volumen y con qué voz. Así la tele no se mete en la charla.
    private var talkerLevel = 0f
    private var talkerVoice: FloatArray? = null
    @Volatile private var strangers = 0
    private fun remember(s: Said) { talkerLevel = s.turn.level; talkerVoice = s.embedding ?: talkerVoice; strangers = 0 }
    private fun fromWhoWasTalking(s: Said): Boolean {
        if (urgent() || s.trusted) return true
        if (s.turn.level < talkerLevel * 0.28f) return false
        if (!s.background) return true
        val same = talkerVoice?.let { a -> s.embedding?.let { SpeakerEmbedder.dot(a, it) } } ?: 0f
        return same >= 0.35f || s.turn.level >= talkerLevel * 0.6f && strangers < 2
    }

    /** Abre los oídos para el pedido. Si ya estás hablando, no te tapa. */
    private fun attend(text: String) {
        attentiveUntil = System.currentTimeMillis() + ATTENTIVE_MS
        if (!talkingNow) say(text)
    }
    private fun relax() { attentiveUntil = 0L; askedAgain = false }

    private fun decide(s: Said, care: Care, job: Deferred<Understanding.Heard?>) {
        val heard = runBlocking { runCatching { job.await() }.getOrNull() }
        val asked = attentive(s.startWall) && fromWhoWasTalking(s)   // la tele no contesta al "¿Sí?"
        val sttMs = System.currentTimeMillis() - s.heardWall
        fun log(t: String, outcome: String) = CommandLog.add(CommandLog.Entry(0, System.currentTimeMillis(), s.turn.lengthMs, s.sim, s.trusted, t,
            outcome + (heard?.let { " · ${it.engine}" + if (it.engine != "Google") GoogleStt.lastError?.let { e -> " (Google: $e)" }.orEmpty() else "" }.orEmpty()),
            sttMs, endedAtWall = s.heardWall, waitMs = s.waitedMs))

        if (heard == null) {
            trace?.invoke("no entendí nada (${s.turn.lengthMs} ms)")
            if (care != Care.PASSING) log("(no se entendió)", "Nada")
            if (asked) if (askedAgain) relax() else { askedAgain = true; attend("No te escuché bien, ¿me lo repetís?") }
            return
        }
        val text = VoiceCommands.collapseWake(heard.text)
        trace?.invoke("«$text» (${heard.engine}, $sttMs ms, $care)")

        // 1. «Cuni» a secas.
        if (VoiceCommands.isOnlyWake(text) || s.turn.lengthMs < 1_200 && VoiceCommands.soundsLikeWake(text)) {
            log(text, "Te escucho: esperando el pedido"); remember(s); askedAgain = false
            attend("¿Sí?"); return
        }
        // 2. «Cuni, …», en cualquier parte de la frase; o el pedido que se estaba esperando.
        val request = VoiceCommands.afterWake(text) ?: if (asked && !ownEcho(s, text)) text else null
        if (request != null) {
            relax(); remember(s)
            val cmd = VoiceCommands.parse("Cuni, $request", true) ?: VoiceCommands.Command.Ask(request.trim('¿', '?', ' ').replaceFirstChar { it.uppercase() })
            com.memoriaos.query.HeardAs.set((cmd as? VoiceCommands.Command.Ask)?.question ?: request, heard.others, addressed = true)
            log(text, outcomeOf(cmd))
            run(cmd, text, s); return
        }
        if (asked) return   // el final del propio "¿Sí?"
        // 3. Sigue la charla.
        if (urgent() || inTalk(s.startWall)) {
            if (fromWhoWasTalking(s)) {
                if (ownEcho(s, text) || filler.matches(TextNorm.normalize(text).trim()) && !question()) { trace?.invoke("muletilla o eco"); return }
                if (s.background) strangers++ else if (s.trusted) remember(s)
                com.memoriaos.query.HeardAs.set(text, heard.others, addressed = false)
                log(text, "Pregunta: $text (sigue la charla)")
                onUtterance(text, s.startWall, true); return
            }
            log("(sonó más lejos que vos)", "Ignorada: parece la tele u otra persona"); return
        }
        // 4. No era para Cuni.
        if (!s.trusted) { log("(otra voz o voz dudosa)", "Ignorada: no dijo «Cuni»"); return }
        val cmd = if (ctx.graph.settings.requireWakeWord) null else VoiceCommands.parse(text, false)
        log(text, cmd?.let(::outcomeOf) ?: "Sin «Cuni»: no es una orden")
        if (cmd != null) run(cmd, text, s) else if (s.allMine) onUtterance(text, s.startWall, false)
    }

    private fun run(cmd: VoiceCommands.Command, text: String, s: Said) {
        if (cmd is VoiceCommands.Command.Reminder) onCommand(cmd.text, s.startWall)
        else { onAction(cmd); if (s.trusted) com.memoriaos.query.VoiceAssistant.noteOwner(text, s.startWall) }
    }

    /** La cola de lo que dijo la propia Cuni, si alcanzó a entrar por el micrófono: pegada al final de su voz y muy corta. */
    private fun ownEcho(s: Said, text: String): Boolean {
        val tts = ctx.graph.tts
        if (s.startWall - tts.lastFinishedWall !in -500..900) return false
        val t = words(text); val c = words(tts.lastText)
        return t.isNotEmpty() && t.size <= 3 && c.size >= t.size && c.takeLast(t.size) == t && t.none { it == "si" || it == "no" }
    }
    /** ¿Lo último que dijo Cuni fue una pregunta? Entonces "bueno" u "ok" es una respuesta. */
    @Volatile var question: () -> Boolean = { ctx.graph.tts.lastText.trimEnd().endsWith("?") }
    private fun words(t: String) = TextNorm.normalize(t).replace(Regex("[^a-z0-9ñ ]"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun outcomeOf(c: VoiceCommands.Command) = when (c) {
        is VoiceCommands.Command.Ask -> "Pregunta: ${c.question}"
        is VoiceCommands.Command.Reminder -> "Recordatorio anotado"
        is VoiceCommands.Command.Note -> "Nota anotada"
        is VoiceCommands.Command.Message -> "Mensaje para ${c.name}"
        is VoiceCommands.Command.StartPerson -> "Escuchar a ${c.name}"
        is VoiceCommands.Command.StopPerson -> "Terminar de escuchar"
        VoiceCommands.Command.Record -> "Grabar la charla"
        VoiceCommands.Command.Parked -> "Auto estacionado"
    }

    override fun close() {
        brain.shutdown()
        runCatching { brain.awaitTermination(3, TimeUnit.SECONDS) }
        scope.cancel()
        understanding.close()
    }

    companion object {
        const val ATTENTIVE_MS = 12_000L
        private val filler = Regex("""(?:a+h*|e+h*|m+h*|aja|uh+|oh|ay|bueno|este|ok|okey|claro|mira vos|que bueno|que lindo)[\s.,!]*""")
    }
}
