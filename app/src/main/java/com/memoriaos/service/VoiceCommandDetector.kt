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
 * Mira segmentos CORTOS. Con tu voz reconocida vale cualquier orden; con una voz que no se reconoce, sólo si dice «Cuni»
 * (o si contesta a "Te escucho"). Los entiende Google en el teléfono o la nube, lo que conteste antes; sin internet, Whisper.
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

    /** Cuni preguntó algo ("¿Llamo a Laura?") y espera la respuesta, sin «Cuni» y de cualquier voz. */
    @Volatile var expectsReply: () -> Boolean = { false }
    /** Se dijo "Te escucho" y se espera el pedido. */
    val awaiting: Boolean get() = expectsReply() || inWake(System.currentTimeMillis() - 4_000)   // 4 s más: la frase pudo empezar a tiempo y terminar después

    /** "No te entendí, Carlos, ¿me lo repetís?" si sabe tu nombre. */
    private fun withName(a: String, b: String): String = ctx.graph.settings.ownerName.takeIf { it.isNotBlank() }?.let { "$a, $it, $b" } ?: "$a, $b"

    private fun inWake(startWall: Long) = wakeOpenUntil != 0L && startWall <= wakeOpenUntil
    private fun closeWake() { wakeOpenUntil = 0L; wakeRetried = false }

    /** Dice el aviso y abre la ventana. Si hablaste pero no llegó ningún pedido entendible, lo pide una vez más. */
    private fun openWake(say: String) {
        val opened = System.currentTimeMillis()
        wakeOpenUntil = opened + 12_000
        ctx.graph.tts.speak(say, cooldownMs = 250)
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
    /** Sólo pruebas: reemplaza a la nube. */
    @Volatile var fakeCloud: (suspend (FloatArray) -> String?)? = null
    private suspend fun google(pcm: FloatArray): String? =
        runCatching { fakeGoogle.let { f -> if (f != null) f(pcm) else GoogleStt.transcribe(ctx, pcm) } }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }

    // ── La nube entiende el pedido cuando Google no responde (antes: Whisper en el teléfono, ~20 s en gama media). ──
    /** Tope de frases que pueden viajar sin que se haya dicho "Te escucho": no se manda toda la charla ni se gasta el cupo. */
    private class Budget(val perMinute: Int, val perDay: Int) {
        private val used = ArrayDeque<Long>()
        @Synchronized fun take(): Boolean {
            val now = System.currentTimeMillis()
            while (used.isNotEmpty() && now - used.first() > 86_400_000L) used.removeFirst()
            if (used.size >= perDay || used.count { now - it < 60_000 } >= perMinute) return false
            used.addLast(now); return true
        }
    }
    private val likely = Budget(10, 300)
    private val doubtful = Budget(4, 100)
    private val groqOrders = Budget(5, 30)      // Groq da 100 pedidos por día y las charlas los necesitan
    /** ¿Esta frase puede ir a la nube? Después de "Te escucho", siempre; si no, sólo con «transcribir por internet» elegido. */
    private fun mayUseCloud(speechMs: Long, sure: Boolean): Boolean = cloudReady() && (awaiting ||
        ((fakeCloud != null || ctx.graph.settings.sttEngine == "CLOUD") && speechMs <= 8_000 && (if (sure) likely else doubtful).take()))
    private fun cloudReady(): Boolean {
        if (fakeCloud != null) return true
        val g = ctx.graph
        return SttFactory.online(ctx) && ((g.settings.cloudflareAccountId.isNotBlank() && g.secrets.has(SttFactory.TOKEN_KEY)) || SttFactory.groqReady(g.settings, g.secrets))
    }

    /** El último intento con la nube falló (sin conexión real, clave, cupo): una orden tuya se entiende en el teléfono, aunque tarde. */
    @Volatile private var cloudDown = false

    /** Cloudflare primero (no cuenta pedidos); si falla, Groq. null = nada confiable. */
    private suspend fun cloud(pcm: FloatArray, speechMs: Long): String? {
        val g = ctx.graph
        fun ok(t: String?) = t?.trim()?.takeIf { it.isNotBlank() && !it.contains("mamá, Juan, pastilla", true) &&
            (VoiceCommands.isOnlyWake(it) || !VoiceCommands.looksLikePromptEcho(it)) && VoiceCommands.plausible(it, speechMs) }
        // En su propia tarea: una conexión trabada no se puede cortar, pero sí dejar de esperarla.
        fun start(block: suspend () -> String?) = aheadScope.async(kotlinx.coroutines.Dispatchers.IO) { runCatching { block().also { cloudDown = false } }.onFailure { if (it !is kotlinx.coroutines.CancellationException) cloudDown = true }.getOrNull().let(::ok) }
        fakeCloud?.let { f -> return kotlinx.coroutines.withTimeoutOrNull(CLOUD_MS) { start { f(pcm) }.await() } }
        val token = if (g.settings.cloudflareAccountId.isNotBlank()) g.secrets.get(SttFactory.TOKEN_KEY) else null
        val first = token?.let { t -> start { CloudflareStt(g.settings.cloudflareAccountId, t, CLOUD_PROMPT, CLOUD_MS.toInt()).transcribe(pcm) } }
        first?.let { c -> kotlinx.coroutines.withTimeoutOrNull(CLOUD_FIRST_MS) { c.await() }?.let { return it } }
        val key = if (SttFactory.groqReady(g.settings, g.secrets) && groqOrders.take()) g.secrets.get(SttFactory.GROQ_KEY) else null
        val second = key?.let { k -> start { com.memoriaos.stt.GroqStt(k, onQuota = g.settings::setGroqRequests).transcribe(pcm) } }
        return kotlinx.coroutines.withTimeoutOrNull(CLOUD_MS - CLOUD_FIRST_MS + 500) { second?.await() ?: first?.await() }
    }

    private class Heard(val text: String, val engine: String)

    /**
     * Entiende la frase lo antes posible: Google en el teléfono y, si en 0,9 s no contestó, también la nube; vale la primera
     * que responda bien. [sure] = probablemente es un pedido (tu voz, o después de "Te escucho"). Si no, la nube se usa sólo
     * cuando Google falla, y con tope. null = no se pudo (sin nube: sigue Whisper en el teléfono).
     */
    private suspend fun hear(pcm: FloatArray, speechMs: Long, sure: Boolean): Heard? {
        val googleOn = fakeGoogle != null || GoogleStt.usable() || GoogleStt.state == GoogleStt.State.UNKNOWN
        fun good(t: String?) = t != null && t.split(Regex("\\s+")).size >= (speechMs / 1_000.0 - 1.0) * 0.8
        val local = if (googleOn) aheadScope.async { google(pcm) } else null
        try {
            var late: String? = null
            if (local != null) {
                val cloudOk = sure && cloudReady()
                val quick = if (cloudOk) kotlinx.coroutines.withTimeoutOrNull(HEDGE_MS) { arrayOf(local.await()) } else arrayOf(local.await())
                if (quick != null) { late = quick[0]; if (good(late)) return Heard(late!!, "Google") }
            }
            if (!mayUseCloud(speechMs, sure))
                return (late ?: local?.await())?.let { Heard(it, "Google") }
            val net = aheadScope.async { cloud(pcm, speechMs) }
            try {
                if (local == null || local.isCompleted) return net.await()?.let { Heard(it, "nube") } ?: late?.let { Heard(it, "Google") }
                val first = kotlinx.coroutines.selects.select<Heard?> {
                    local.onAwait { t -> if (good(t)) Heard(t!!, "Google") else null }
                    net.onAwait { t -> t?.let { Heard(it, "nube") } }
                }
                return first ?: net.await()?.let { Heard(it, "nube") } ?: local.await()?.let { Heard(it, "Google") }
            } finally { net.cancel() }
        } finally { local?.cancel() }
    }

    // ── Adelanto: apenas hacés una pausa se empieza a reconocer, mientras se espera si seguís hablando. ──
    private class Ahead(val pieces: Int, val endMs: Long, val text: kotlinx.coroutines.Deferred<Heard?>)
    private val aheadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    private var ahead: Ahead? = null

    private fun startAhead() {
        ahead?.text?.cancel(); ahead = null
        if (!sure(buf)) return
        com.memoriaos.query.Gemini.warm(ctx)
        val x = joined()
        val pcm = padShort(normalizeGain(x))
        ahead = Ahead(buf.size, buf.last().endMs, aheadScope.async { runCatching { hear(pcm, x.size / 16L, true) }.getOrNull() })
    }

    /** Probablemente es un pedido: tu voz, algo que se le parece, o lo que sigue a "Te escucho". */
    private fun sure(b: List<SpeechSegment>) = b.any { it.trusted } || awaiting || b.any { it.ownerSim >= 0.28f }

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
        val sure = sure(buf)
        val allMine = buf.all { it.trusted || it.durationMs <= 1_300 }
        trace?.invoke("transcribo ${buf.size} pedazo(s), ${samples.size / 16} ms")
        awaitingFrom = null
        buf.clear()
        // Una frase de voz dudosa no le quita el lugar a una tuya: si el detector está ocupado, se descarta.
        if (!sure && (exec.activeCount > 0 || exec.queue.isNotEmpty())) { trace?.invoke("dudosa y ocupado: descarto"); return }
        val endedAt = System.currentTimeMillis()
        exec.execute { handle(samples, at, trusted, sim, endedAt, pre?.text, waited, sure, allMine) }
    }

    private fun handle(samples: FloatArray, at: Long, trusted: Boolean = true, sim: Float = 1f, endedAt: Long = System.currentTimeMillis(),
                       ahead: kotlinx.coroutines.Deferred<Heard?>? = null, waited: Long = 0L, sure: Boolean = trusted, allMine: Boolean = trusted) {
        val g = ctx.graph
        // Modelo base: con la pista de vocabulario reconoce "recordame" sin inventar comandos (medido con
        // frases positivas y negativas). Tiny queda de respaldo y SIN pista, porque con pista alucina el comando.
        // Voz lejana o baja: se lleva a un volumen parejo antes de reconocer. Y una frase muy corta ("Cuni.") se rodea
        // de silencio: medido con el reconocedor, sin eso devuelve NADA; con eso entiende "¡Cuni!".
        val pcm = padShort(normalizeGain(samples))
        val shortPhrase = samples.size < 16_000 * 1.2
        // 1º Google en el teléfono y la nube (la que conteste antes); sin internet, Whisper.
        val got = runCatching { runBlocking { if (ahead != null) ahead.await() else hear(pcm, samples.size / 16L, sure) } }.getOrNull()
        var engine = got?.engine ?: "Google"
        var text = got?.text.orEmpty()
        // Con internet no se usa el Whisper del teléfono (tardaba ~20 s y entendía peor), salvo que la nube esté fallando.
        if (text.isBlank() && (!cloudReady() || (sure && cloudDown))) {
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
        text = VoiceCommands.collapseWake(text)
        // Google escribió algo parecido a «Cuni» pero no se entiende el pedido: que lo confirme la nube.
        if (engine == "Google" && text.isNotBlank() && !VoiceCommands.isOnlyWake(text) && !(shortPhrase && VoiceCommands.soundsLikeWake(text)) &&
            (VoiceCommands.mentionsWake(text) || VoiceCommands.maybeWake(text)) && VoiceCommands.parse(text, true) == null && mayUseCloud(samples.size / 16L, true)) {
            runCatching { runBlocking { cloud(pcm, samples.size / 16L) } }.getOrNull()?.let { trace?.invoke("precisa: «$text» → «$it»"); text = VoiceCommands.collapseWake(it); engine = "nube" }
        }
        val sttMs = System.currentTimeMillis() - endedAt
        val audioMs = samples.size / 16L
        fun log(t: String, outcome: String) = CommandLog.add(CommandLog.Entry(0, System.currentTimeMillis(), audioMs, sim, trusted, t,
            outcome + " · $engine" + (if (engine != "Google") GoogleStt.lastError?.let { " (Google: $it)" }.orEmpty() else ""), sttMs, endedAtWall = endedAt, waitMs = waited))
        // El final del propio "Te escucho" que alcanzó a entrar por el micrófono no es un pedido.
        if (inWake(startWall) && Regex("(te )?escucho").matches(com.memoriaos.nlp.TextNorm.normalize(text).replace(Regex("[^a-z ]"), "").trim())) { trace?.invoke("eco propio"); return }
        if (text.isBlank() || (!VoiceCommands.isOnlyWake(text) && VoiceCommands.looksLikePromptEcho(text))) {
            trace?.invoke("no entendí nada")
            if (sure) log("(no se entendió)", "Nada")
            // Esperaba tu pedido y no se entendió: se pide de nuevo ya, sin hacerte esperar 20 s.
            if (inWake(startWall) && !wakeRetried) { openWake(withName("No te entendí", "¿me lo repetís?")); wakeRetried = true }
            return
        }
        val requireWake = g.settings.requireWakeWord || !trusted
        val expects = expectsReply()
        var cmd = VoiceCommands.parse(text, requireWake)
        // "Cuni" sola: "Te escucho" y lo próximo que digas (8 s) va como pedido, sin repetir la palabra.
        // Una sola palabra corta que SUENA como "Cuni" ("con mi", "Kuni") también vale: equivocarse sólo cuesta un "te escucho".
        if (VoiceCommands.isOnlyWake(text) || (shortPhrase && VoiceCommands.soundsLikeWake(text))) {
            log(text, "Te escucho: esperando el pedido")
            openWake("Te escucho.")
            return
        }
        if (inWake(startWall)) {
            // Después de "Te escucho", lo que se diga es el pedido, sea de quien sea la voz.
            if (cmd == null) cmd = VoiceCommands.parse("Cuni, $text", true)
            if (cmd != null) closeWake()
            else if (!wakeRetried) { log(text, "No entendí el pedido"); openWake(withName("No te entendí", "¿me lo repetís?")); wakeRetried = true; return }
            else closeWake()
        }
        trace?.invoke("entendí «$text» → ${cmd?.javaClass?.simpleName ?: "nada"} (${sttMs} ms)")
        if (!trusted) {
            // Voz que no es segura que sea la tuya: sólo una orden con «Cuni». Del resto no se guarda nada.
            if (cmd == null && VoiceCommands.mentionsWake(text)) { log(text, "Dijo «Cuni» pero no entendí · voz dudosa"); openWake(withName("No te entendí", "¿me lo repetís?")); return }
            if (cmd == null && expects) { log(text, "Respuesta a lo que preguntó Cuni"); utter(text, at); return }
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
            null -> if (allMine || expects) utter(text, at)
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
        const val HEDGE_MS = 900L
        const val CLOUD_MS = 4_000L
        const val CLOUD_FIRST_MS = 1_800L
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
