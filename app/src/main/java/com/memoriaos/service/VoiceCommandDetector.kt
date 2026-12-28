package com.memoriaos.service

import com.memoriaos.stt.SttFactory
import com.memoriaos.stt.GoogleStt
import com.memoriaos.stt.CloudflareStt

import android.content.Context
import com.memoriaos.audio.SpeechSegment
import com.memoriaos.graph
import com.memoriaos.nlp.VoiceCommands
import com.memoriaos.stt.WhisperCppStt
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * "Recordame…" con la voz del dueño, en el momento.
 * Sólo mira segmentos CORTOS (1–10 s) que la Capa 2 ya identificó como tu voz: nunca la de otros ni la TV.
 * Los transcribe con Whisper tiny residente (2 hilos, ~0.5–1.5 s por frase en gama media) en un hilo aparte;
 * si está ocupado, descarta la frase MÁS VIEJA en espera (la última puede ser el "recordame") en vez de acumular trabajo (la captura nunca se frena).
 * El modelo se carga recién la primera vez que hace falta y se libera al cerrar la captura.
 */
class VoiceCommandDetector(
    private val ctx: Context,
    private val onCommand: (text: String, atMs: Long) -> Unit,
    /** Órdenes que no son recordatorios: "vas a escuchar a mamá", "listo Cuni", "mandale un WhatsApp…". */
    private val onAction: (VoiceCommands.Command) -> Unit = {},
    /** Toda frase corta del dueño ya transcripta (para recordatorios por persona: "Hola Juan"). */
    private val onUtterance: (text: String) -> Unit = {},
    /** Igual que [onUtterance], con el momento en que empezaste a decir la frase. */
    private val onUtteranceAt: ((text: String, atMs: Long) -> Unit)? = null,
) : AutoCloseable {
    private val exec = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2),
        { r -> Thread(r, "memorian-commands").apply { priority = Thread.NORM_PRIORITY - 1 } },
        ThreadPoolExecutor.DiscardOldestPolicy())
    private var stt: WhisperCppStt? = null

    private var usingBase = false
    /** Después de "Te escucho": hasta cuándo (reloj de pared) lo próximo que digas va como pedido sin repetir «Cuni». */
    @Volatile private var wakeOpenUntil = 0L
    @Volatile private var wakeRetried = false
    @Volatile private var lastSpeechWall = 0L
    private val wakeTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { Thread(it, "wake-window").apply { isDaemon = true } }

    /** "Te escucho, Carlos, decime." si sabe tu nombre. */
    private fun withName(a: String, b: String): String = ctx.graph.settings.ownerName.takeIf { it.isNotBlank() }?.let { "$a, $it, $b" } ?: "$a, $b"

    private fun inWake(startWall: Long) = wakeOpenUntil != 0L && startWall <= wakeOpenUntil
    private fun closeWake() { wakeOpenUntil = 0L; wakeRetried = false }

    /** Dice el aviso y abre la ventana. Si hablaste pero no llegó ningún pedido entendible, lo pide una vez más. */
    private fun openWake(say: String) {
        val opened = System.currentTimeMillis()
        wakeOpenUntil = opened + 12_000
        ctx.graph.tts.speak(say, cooldownMs = 500)
        wakeTimer.schedule({
            val busy = exec.activeCount > 0 || exec.queue.isNotEmpty()
            if (busy) { /* todavía transcribiendo tu pedido: no se interrumpe */ }
            else if (wakeOpenUntil != 0L && wakeOpenUntil <= opened + 12_000 && !wakeRetried && lastSpeechWall > opened + 500) {
                wakeRetried = true
                wakeOpenUntil = System.currentTimeMillis() + 12_000
                CommandLog.add(CommandLog.Entry(0, System.currentTimeMillis(), 0, 0f, true, "(no llegué a entender el pedido)", "Pedí que lo repitas", 0, endedAtWall = System.currentTimeMillis()))
                ctx.graph.tts.speak("No te escuché bien, ¿me repetís la pregunta?", cooldownMs = 500)
            } else if (wakeOpenUntil != 0L && System.currentTimeMillis() > wakeOpenUntil) closeWake()
        }, 20, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun ensureLoaded(): WhisperCppStt? {
        stt?.let { return it }
        val g = ctx.graph
        val base = g.models.whisperBase.takeIf { it.exists() }
        val model = base ?: g.models.whisperTiny.takeIf { it.exists() } ?: return null
        usingBase = base != null
        // Una orden es corta y esporádica: se usan más núcleos para contestar rápido (la captura no se frena: va en otro hilo).
        val cores = Runtime.getRuntime().availableProcessors()
        return WhisperCppStt.load(model, threads = if (cores >= 8) 4 else if (cores >= 4) 3 else 2)?.also { it.quality = false; stt = it }
    }

    /** Carga el modelo apenas arranca la escucha: el primer "recordame" no paga ~1 s de carga. */
    fun prewarm() = exec.execute { runCatching { runBlocking { GoogleStt.prepare(ctx) } }; runCatching { ensureLoaded() } }

    // Una orden dicha con pausas ("Mandale un WhatsApp a Juan, … diciendo que llego tarde") llega en varias frases:
    // se juntan las que están separadas por menos de 1,5 s antes de transcribir (medido: sueltas se entienden mal).
    private val joiner = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "memorian-commands-join") }
    private val buf = mutableListOf<SpeechSegment>()
    private var flushTask: java.util.concurrent.ScheduledFuture<*>? = null
    private var firstBufferedAt = 0L
    /** Inicio de un pedazo que te vimos empezar y todavía no llegó (se está cerrando y midiendo la voz). */
    private var awaitingFrom: Long? = null
    private var awaitingSeenAtClock = 0L

    /** Diagnóstico (sólo pruebas). */
    @Volatile var trace: ((String) -> Unit)? = null

    /** ¿Seguís hablando? (inicio de la frase en curso). Lo conecta quien arma la cascada. */
    @Volatile var speakingSince: () -> Long? = { null }
    /** Reloj del audio de la cascada (para medir pausas en tiempo de audio, igual en teléfonos rápidos o lentos). */
    @Volatile var audioClock: (() -> Long)? = null

    private var prefix: SpeechSegment? = null

    /** Sólo pruebas: reemplaza al reconocedor de Google (el emulador no lo tiene). */
    @Volatile var fakeGoogle: (suspend (FloatArray) -> String?)? = null
    private suspend fun google(pcm: FloatArray): String? = fakeGoogle?.invoke(pcm) ?: if (fakeGoogle != null) null else GoogleStt.transcribe(ctx, pcm)

    // ── Adelanto: apenas hacés una pausa se empieza a reconocer, mientras se espera si seguís hablando. ──
    private class Ahead(val pieces: Int, val endMs: Long, val text: kotlinx.coroutines.Deferred<String?>)
    private val aheadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    private var ahead: Ahead? = null

    private fun startAhead() {
        ahead?.text?.cancel(); ahead = null
        if ((fakeGoogle == null && !GoogleStt.usable()) || buf.none { it.trusted }) return
        com.memoriaos.query.Gemini.warm(ctx)
        val pcm = padShort(normalizeGain(joined()))
        ahead = Ahead(buf.size, buf.last().endMs, aheadScope.async { runCatching { google(pcm) }.getOrNull() })
    }

    /** Los pedazos en espera, con 0,3 s de silencio entre uno y otro. */
    private fun joined(): FloatArray {
        val gap = FloatArray(4_800)
        val parts = buf.flatMapIndexed { i, s -> if (i == 0) listOf(s.samples) else listOf(gap, s.samples) }
        return FloatArray(parts.sumOf { it.size }).also { out -> var o = 0; parts.forEach { a -> a.copyInto(out, o); o += a.size } }
    }

    /** Posible comienzo dudoso ("Cuni,"): se usa sólo si enseguida llega una frase tuya. */
    fun offerPrefix(seg: SpeechSegment) { joiner.execute { prefix = seg } }

    fun offer(seg: SpeechSegment) {
        joiner.execute {
            prefix?.let { pre ->
                if (buf.isEmpty() && seg.startMs - pre.endMs in 0..MAX_GAP_MS) { buf += pre; firstBufferedAt = System.currentTimeMillis()
                    trace?.invoke("antepongo pedazo dudoso ${pre.startMs}-${pre.endMs}") }
                prefix = null
            }
            val last = buf.lastOrNull()
            val total = buf.sumOf { it.samples.size }
            trace?.invoke("llega ${seg.startMs}-${seg.endMs} (anterior termina ${last?.endMs})")
            if (last != null && (seg.startMs - last.endMs > MAX_GAP_MS || total + seg.samples.size > MAX_SAMPLES)) flushNow()
            if (buf.isEmpty()) firstBufferedAt = System.currentTimeMillis()
            buf += seg
            if (awaitingFrom != null && seg.startMs >= awaitingFrom!! - 300) awaitingFrom = null
            startAhead()
            flushTask?.cancel(false)
            flushTask = joiner.schedule({ maybeFlush() }, WAIT_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** La cascada avisa al empezar una frase (y si se descarta). En el mismo hilo que offer(): sin carreras. */
    fun onSpeechEvent(opened: Boolean, startMs: Long) {
        if (opened) lastSpeechWall = System.currentTimeMillis()
        joiner.execute {
            if (opened) {
                val last = buf.lastOrNull()
                if (last != null && startMs - last.endMs <= MAX_GAP_MS) { awaitingFrom = startMs; awaitingSeenAtClock = startMs }
            } else if (awaitingFrom != null && startMs >= awaitingFrom!! - 300) awaitingFrom = null
        }
    }

    /** Si empezaste otra frase pegada a la anterior, se espera a que termines (máx. 10 s) antes de transcribir. */
    private fun maybeFlush() {
        val last = buf.lastOrNull() ?: return
        val since = runCatching { speakingSince() }.getOrNull()
        val clock = runCatching { audioClock?.invoke() }.getOrNull()
        trace?.invoke("¿transcribo? hablando_desde=$since reloj_audio=$clock ultima_termina=${last.endMs}")
        val stillTalking = since != null && since - last.endMs in -500..MAX_GAP_MS
        if (stillTalking && awaitingFrom == null) { awaitingFrom = since; awaitingSeenAtClock = clock ?: 0L }
        // Ya no hablás, pero el pedazo que empezaste todavía no llegó: esperarlo (máx. 1,5 s de audio).
        val segmentOnItsWay = awaitingFrom != null
        // Sin reloj de audio (o si la cascada se detuvo) se usa el de pared; con reloj, se espera la pausa real.
        val pauseNotOver = clock != null && clock - last.endMs < MAX_GAP_MS
        if ((stillTalking || pauseNotOver || segmentOnItsWay) && System.currentTimeMillis() - firstBufferedAt < 12_000) {
            flushTask = joiner.schedule({ maybeFlush() }, POLL_MS, TimeUnit.MILLISECONDS)
        } else flushNow()
    }

    private fun flushNow() {
        if (buf.isEmpty()) return
        val samples = joined()
        val lastEnd = buf.last().endMs
        val pre = ahead?.takeIf { it.pieces == buf.size && it.endMs == lastEnd }
        if (pre == null) ahead?.text?.cancel()
        ahead = null
        val waited = runCatching { audioClock?.invoke() }.getOrNull()?.let { (it - lastEnd).coerceIn(0, 15_000) } ?: 0L
        val at = buf.first().startMs
        val trusted = buf.any { it.trusted }
        val sim = buf.maxOf { it.ownerSim }
        trace?.invoke("transcribo ${buf.size} pedazo(s), ${samples.size / 16} ms")
        awaitingFrom = null
        buf.clear()
        // Una frase de voz dudosa no le quita el lugar a una tuya: si el detector está ocupado, se descarta.
        if (!trusted && (exec.activeCount > 0 || exec.queue.isNotEmpty())) { trace?.invoke("dudosa y ocupado: descarto"); return }
        val endedAt = System.currentTimeMillis()
        exec.execute { handle(samples, at, trusted, sim, endedAt, pre?.text, waited) }
    }

    private fun handle(samples: FloatArray, at: Long, trusted: Boolean = true, sim: Float = 1f, endedAt: Long = System.currentTimeMillis(),
                       ahead: kotlinx.coroutines.Deferred<String?>? = null, waited: Long = 0L) {
        val g = ctx.graph
        // Modelo base: con la pista de vocabulario reconoce "recordame" sin inventar comandos (medido con
        // frases positivas y negativas). Tiny queda de respaldo y SIN pista, porque con pista alucina el comando.
        // Voz lejana o baja: se lleva a un volumen parejo antes de reconocer. Y una frase muy corta ("Cuni.") se rodea
        // de silencio: medido con el reconocedor, sin eso devuelve NADA; con eso entiende "¡Cuni!".
        val pcm = padShort(normalizeGain(samples))
        val shortPhrase = samples.size < 16_000 * 1.2
        // 1º el reconocedor de Google del teléfono (preciso, rápido y sin internet); si no está, Whisper.
        var engine = "Google"
        var text = runCatching { runBlocking { if (ahead != null) ahead.await() else google(pcm) } }.getOrNull().orEmpty()
        // Control: si Google devolvió muy pocas palabras para lo que duró la frase (cortó en una pausa), se usa Whisper.
        val audioSec = pcm.size / 16_000f
        if (text.isNotBlank() && audioSec > 2.5f && text.trim().split(Regex("\\s+")).size < audioSec * 0.8f) {
            trace?.invoke("Google entendió poco («$text» en ${"%.1f".format(audioSec)} s): pruebo Whisper")
            val s0 = ensureLoaded()
            val w = s0?.let { runCatching { runBlocking { it.transcribeBatch(listOf(pcm), if (usingBase) PROMPT else null).firstOrNull().orEmpty() } }.getOrDefault("") }.orEmpty()
            if (w.trim().split(Regex("\\s+")).size > text.trim().split(Regex("\\s+")).size + 1) { text = w; engine = "Whisper" }
        }
        if (text.isBlank()) {
            engine = "Whisper"
            val s = ensureLoaded() ?: return
            val prompt = if (usingBase) PROMPT else null
            text = runCatching { runBlocking { s.transcribeBatch(listOf(pcm), prompt).firstOrNull().orEmpty() } }.getOrDefault("")
            // Si con el silencio agregado no entendió nada, segundo intento con el audio tal cual.
            if ((text.isBlank() || VoiceCommands.looksLikePromptEcho(text)) && pcm.size != samples.size) {
                trace?.invoke("vacío con relleno: reintento sin relleno")
                text = runCatching { runBlocking { s.transcribeBatch(listOf(normalizeGain(samples)), prompt).firstOrNull().orEmpty() } }.getOrDefault("")
            }
        }
        // Cuándo EMPEZASTE a decir la frase (no cuándo terminó de transcribirse): en un teléfono lento no se pierde.
        val startWall = endedAt - samples.size / 16L - MAX_GAP_MS
        // Segunda pasada precisa: si parece una orden ("Cuni…", algo parecido, o justo después de "Te escucho"),
        // el MISMO audio se reconoce con Whisper Large de Cloudflare (si lo cargaste y hay internet). Sólo viajan las órdenes.
        var precise = false
        // «Cuni» sola ya está entendida: no hay nada que afinar (y la nube le inventaba un pedido).
        val onlyWake = VoiceCommands.isOnlyWake(text) || (shortPhrase && VoiceCommands.soundsLikeWake(text))
        if (!onlyWake && engine == "Whisper" && text.isNotBlank() && (VoiceCommands.mentionsWake(text) || VoiceCommands.maybeWake(text) || inWake(startWall)) &&
            g.settings.cloudflareAccountId.isNotBlank() && g.secrets.has(SttFactory.TOKEN_KEY) && SttFactory.online(ctx)) {
            val better = runCatching {
                runBlocking { kotlinx.coroutines.withTimeoutOrNull(4_500) {
                    g.secrets.get(SttFactory.TOKEN_KEY)?.let { CloudflareStt(g.settings.cloudflareAccountId, it, CLOUD_PROMPT, 4_500).transcribe(pcm) }
                } }
            }.getOrNull()?.trim()
            if (!better.isNullOrBlank() && !VoiceCommands.looksLikePromptEcho(better) && VoiceCommands.plausible(better, samples.size / 16L)) { trace?.invoke("precisa: «$text» → «$better»"); text = better; precise = true }
        }
        val sttMs = System.currentTimeMillis() - endedAt
        val audioMs = samples.size / 16L
        fun log(t: String, outcome: String) = CommandLog.add(CommandLog.Entry(0, System.currentTimeMillis(), audioMs, sim, trusted, t,
            outcome + (if (precise) " · reconocido con Cloudflare" else " · $engine"), sttMs, endedAtWall = endedAt, waitMs = waited))
        if (text.isBlank() || VoiceCommands.looksLikePromptEcho(text)) { trace?.invoke("no entendí nada"); if (trusted) log("(no se entendió)", "Nada"); return }
        val requireWake = g.settings.requireWakeWord || !trusted
        var cmd = VoiceCommands.parse(text, requireWake)
        // "Cuni" sola: "Te escucho" y lo próximo que digas (8 s) va como pedido, sin repetir la palabra.
        // Una sola palabra corta que SUENA como "Cuni" ("con mi", "Kuni") también vale: equivocarse sólo cuesta un "te escucho".
        if (VoiceCommands.isOnlyWake(text) || (shortPhrase && VoiceCommands.soundsLikeWake(text))) {
            log(text, "Te escucho: esperando el pedido")
            openWake(withName("Te escucho", "decime."))
            return
        }
        if (cmd == null && trusted && inWake(startWall)) {
            closeWake()
            cmd = VoiceCommands.parse("Cuni, $text", true)
        }
        trace?.invoke("entendí «$text» → ${cmd?.javaClass?.simpleName ?: "nada"} (${sttMs} ms)")
        if (!trusted) {
            // Voz que no es segura que sea la tuya: sólo una orden con «Cuni». Del resto no se guarda nada.
            if (VoiceCommands.isOnlyWake(text) || (shortPhrase && VoiceCommands.soundsLikeWake(text))) { log(text, "Te escucho · voz dudosa"); openWake(withName("Te escucho", "decime.")); return }
            if (cmd == null && inWake(startWall)) { closeWake(); cmd = VoiceCommands.parse("Cuni, $text", true) }
            if (cmd == null && VoiceCommands.mentionsWake(text)) { log(text, "Dijo «Cuni» pero no entendí · voz dudosa"); openWake(withName("No te entendí", "¿me lo repetís?")); return }
            if (cmd == null) { log("(otra voz o voz dudosa)", "Ignorada: no dijo «Cuni»"); return }
            log(text, outcomeOf(cmd) + " · voz dudosa")
            if (cmd is VoiceCommands.Command.Reminder) onCommand(cmd.text, at) else onAction(cmd)
            return
        }
        if (cmd == null && VoiceCommands.mentionsWake(text)) {
            log(text, "Dijo «Cuni» pero no entendí la orden")
            openWake(withName("No te entendí", "¿me lo repetís?"))
            return
        }
        log(text, cmd?.let(::outcomeOf) ?: "Sin «Cuni»: no es una orden")
        when (cmd) {
            is VoiceCommands.Command.Reminder -> onCommand(cmd.text, at)
            null -> utter(text, at)
            // Ya se ejecutó como orden: sólo queda en "lo último que dijiste" (nunca se procesa dos veces).
            else -> { onAction(cmd); com.memoriaos.query.VoiceAssistant.noteOwner(text, at) }
        }
    }

    private fun outcomeOf(c: VoiceCommands.Command) = when (c) {
        is VoiceCommands.Command.Ask -> "Pregunta: ${c.question}"
        is VoiceCommands.Command.Reminder -> "Recordatorio anotado"
        is VoiceCommands.Command.Note -> "Nota anotada"
        is VoiceCommands.Command.Message -> "Mensaje para ${c.name}"
        is VoiceCommands.Command.StartPerson -> "Escuchar a ${c.name}"
        is VoiceCommands.Command.StopPerson -> "Terminar de escuchar"
        VoiceCommands.Command.Parked -> "Auto estacionado"
    }

    companion object {
        const val MAX_GAP_MS = 800L
        const val WAIT_MS = 200L
        const val POLL_MS = 80L
        const val MAX_SAMPLES = 15 * 16_000
        // Sólo vocabulario, sin frases completas: con audios cortos el modelo las repetía como si las hubieras dicho.
        const val CLOUD_PROMPT = "Cuni, recordame, acordate, WhatsApp, mamá, Juan, pastilla, resumen."

        /** Frases de menos de 1,5 s: 0,5 s de silencio antes y 1 s después (el reconocedor no entiende audios tan cortos). */
        fun padShort(x: FloatArray): FloatArray {
            if (x.size >= 24_000) return x
            // Una palabra sola (< 0,8 s): medio segundo antes ayuda ("¡Cuni!"); en una frase, poco silencio antes
            // (más silencio le hace perder la primera sílaba: "Uni").
            val lead = if (x.size < 12_800) 8_000 else 1_600
            val out = FloatArray(lead + x.size + 16_000)
            System.arraycopy(x, 0, out, lead, x.size)
            return out
        }

        /** Sube el volumen de una frase dicha bajo o lejos (pico a ~0,9; como mucho ×10, para no inflar el ruido). */
        fun normalizeGain(x: FloatArray): FloatArray {
            var peak = 0f
            for (v in x) { val a = kotlin.math.abs(v); if (a > peak) peak = a }
            if (peak <= 0f || peak >= 0.5f) return x
            val k = (0.9f / peak).coerceAtMost(10f)
            return FloatArray(x.size) { x[it] * k }
        }

        const val PROMPT = "Notas por voz en castellano rioplatense para Cuni: hola, recordame, WhatsApp, vos."
    }

    private fun utter(text: String, at: Long) { onUtteranceAt?.invoke(text, at) ?: onUtterance(text) }

    override fun close() {
        runCatching { joiner.submit { flushTask?.cancel(false); flushNow() }.get(2, TimeUnit.SECONDS) }
        joiner.shutdown()
        exec.shutdown()
        aheadScope.cancel()
        wakeTimer.shutdownNow()
        exec.awaitTermination(3, TimeUnit.SECONDS)
        stt?.close()
        stt = null
    }
}
