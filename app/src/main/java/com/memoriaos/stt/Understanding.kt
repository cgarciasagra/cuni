package com.memoriaos.stt

import android.content.Context
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import com.memoriaos.nlp.VoiceCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Qué dijiste. Lo usan igual la escucha continua y el botón «Hablar con Cuni».
 *
 * Escuchan DOS a la vez: Google en el teléfono (rápido) y Whisper grande en la nube (más preciso). Contesta el primero y al otro
 * se lo espera un instante; si no coinciden, las dos versiones van a la IA, que entiende mejor qué quisiste decir.
 * Sin internet y sin Google queda el Whisper del teléfono.
 */
class Understanding(private val ctx: Context) : AutoCloseable {
    /** [text]: lo más probable; [others]: otras versiones de lo mismo. */
    class Heard(val text: String, val engine: String, val others: List<String> = emptyList())

    /** Quién habla y para qué: decide cuánto esfuerzo (y cupo) vale la frase. */
    enum class Care {
        /** Le está hablando a Cuni (contesta, sigue la charla o tocó el botón). */ TALKING,
        /** Puede ser un pedido. */ LIKELY,
        /** Una frase cualquiera: sólo interesa si dice «Cuni». */ PASSING }

    /** Sólo pruebas: el emulador no tiene ni Google ni las claves de la nube. */
    @Volatile var fakeGoogle: (suspend (FloatArray) -> String?)? = null
    @Volatile var fakeCloud: (suspend (FloatArray) -> String?)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Tope de frases que viajan sin saber todavía si son para Cuni: no se manda toda la charla ni se gasta el cupo. */
    private class Budget(val perMinute: Int, val perDay: Int) {
        private val used = ArrayDeque<Long>()
        @Synchronized fun take(): Boolean {
            val now = System.currentTimeMillis()
            while (used.isNotEmpty() && now - used.first() > 86_400_000L) used.removeFirst()
            if (used.size >= perDay || used.count { now - it < 60_000 } >= perMinute) return false
            used.addLast(now); return true
        }
    }
    private val guesses = Budget(10, 300)
    private val strays = Budget(4, 100)
    private val groqOrders = Budget(5, 30)      // Groq da 100 pedidos por día y las charlas los necesitan

    fun cloudReady(): Boolean {
        if (fakeCloud != null) return true
        val g = ctx.graph
        return SttFactory.online(ctx) && ((g.settings.cloudflareAccountId.isNotBlank() && g.secrets.has(SttFactory.TOKEN_KEY)) || SttFactory.groqReady(g.settings, g.secrets))
    }
    private fun mayGuess(speechMs: Long, care: Care) = speechMs <= 8_000 && (fakeCloud != null || ctx.graph.settings.sttEngine == "CLOUD") && cloudReady() && (if (care == Care.PASSING) strays else guesses).take()
    private fun googleOn() = fakeGoogle != null || GoogleStt.usable() || GoogleStt.state == GoogleStt.State.UNKNOWN

    /** ¿Hay con qué entender rápido? Si sólo queda el Whisper del teléfono, no conviene ir adelantando: sería hacer el trabajo dos veces. */
    fun fast() = googleOn() || cloudReady()

    /** null = no se entendió nada. */
    suspend fun hear(samples: FloatArray, speechMs: Long, care: Care): Heard? {
        val pcm = padShort(normalizeGain(samples))
        val local = if (googleOn()) scope.async { google(pcm) } else null
        // En una charla con Cuni las dos escuchan desde el principio. Si no se sabe, la nube entra si Google no contesta enseguida.
        val wantsNet = care == Care.TALKING && cloudReady() || care == Care.LIKELY && mayGuess(speechMs, care)
        val go = CompletableDeferred<Unit>()
        if (care == Care.TALKING || local == null) go.complete(Unit)
        var net: Deferred<String?>? = if (wantsNet) scope.async { withTimeoutOrNull(HEDGE_MS) { go.await() }; cloud(pcm, speechMs) } else null
        try {
            var byGoogle = emptyList<String>()
            var byCloud: String? = null
            if (local != null && net != null) {
                val googleFirst = select { local.onAwait { byGoogle = it; true }; net!!.onAwait { byCloud = it; false } }
                if (!googleFirst && (byCloud == null || care != Care.TALKING && VoiceCommands.wakeForm(byCloud!!) == null))
                    byGoogle = (if (byCloud == null) local.await() else withTimeoutOrNull(PATIENCE_MS) { local.await() }).orEmpty()
            } else if (local != null) byGoogle = local.await()

            val forCuni = care == Care.TALKING || byGoogle.any { VoiceCommands.wakeForm(it) != null || VoiceCommands.maybeWake(it) }
            if (byCloud == null) {
                val g = byGoogle.firstOrNull()
                val short = g != null && !complete(g, speechMs)
                when {
                    // Google ya entendió algo que no necesita más precisión («Cuni», la hora).
                    g != null && simple(g, speechMs) -> {}
                    // Es para Cuni: vale la pena esperar un instante la versión más precisa.
                    forCuni && cloudReady() -> {
                        go.complete(Unit)
                        if (net == null) net = scope.async { cloud(pcm, speechMs) }
                        byCloud = withTimeoutOrNull(if (g == null) CLOUD_MS else if (short || VoiceCommands.wakeForm(g) == null && care != Care.TALKING) 2 * PATIENCE_MS else PATIENCE_MS) { net!!.await() }
                    }
                    g == null && net != null -> byCloud = net!!.await()
                    // Google no contestó: aunque la voz no se reconozca, si dijo «Cuni» tiene que recibir respuesta.
                    g == null && mayGuess(speechMs, care) -> byCloud = cloud(pcm, speechMs)
                }
            }
            choose(byGoogle, byCloud, care == Care.TALKING)?.let { return it }
        } finally { local?.cancel(); net?.cancel() }
        // Con internet no se usa el Whisper del teléfono (tarda ~20 s y entiende peor), salvo que la nube esté fallando.
        if (speechMs > 8_000 && care != Care.TALKING || cloudReady() && !(care != Care.PASSING && cloudDown)) return null
        return onDevice(samples, pcm)?.let { Heard(it, "Whisper") }
    }

    /** ¿Alcanzan las palabras para lo que duró la frase? Google a veces devuelve sólo el principio. */
    private fun complete(t: String, speechMs: Long) = t.split(Regex("\\s+")).size >= (speechMs / 1_000.0 - 1.0) * 0.8
    private fun simple(t: String, speechMs: Long) = VoiceCommands.isOnlyWake(t) && speechMs < 1_500 || com.memoriaos.query.Clock.fast(VoiceCommands.afterWake(t) ?: t) != null

    private fun choose(google: List<String>, cloud: String?, talking: Boolean): Heard? {
        val all = listOfNotNull(cloud) + google
        if (all.isEmpty()) return null
        fun rest(t: String) = VoiceCommands.afterWake(t).orEmpty().length
        val best = if (talking) all.first() else {
            val named = all.filter { VoiceCommands.wakeForm(it) != null }
            named.firstOrNull { rest(it) > 0 } ?: named.firstOrNull() ?: all.first()
        }
        val seen = hashSetOf(TextNorm.normalize(best))
        return Heard(best, if (best === cloud) "nube" else "Google", all.filter { seen.add(TextNorm.normalize(it)) }.take(3))
    }

    private suspend fun google(pcm: FloatArray): List<String> = runCatching {
        fakeGoogle.let { f -> if (f != null) listOfNotNull(f(pcm)) else GoogleStt.versions(ctx, pcm) }
    }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList()).map { it.trim() }.filter { it.isNotBlank() }

    /** El último intento con la nube falló (sin conexión real, clave, cupo). */
    @Volatile private var cloudDown = false

    /** Cloudflare primero (no cuenta pedidos); si demora o falla, también Groq. */
    private suspend fun cloud(pcm: FloatArray, speechMs: Long): String? {
        val g = ctx.graph
        fun ok(t: String?) = t?.trim()?.takeIf { it.isNotBlank() && !it.contains("mamá, Juan, pastilla", true) && !invented.containsMatchIn(TextNorm.normalize(it)) &&
            (VoiceCommands.isOnlyWake(it) || !VoiceCommands.looksLikePromptEcho(it)) && VoiceCommands.plausible(it, speechMs) }
        // En su propia tarea: una conexión trabada no se puede cortar, pero sí dejar de esperarla.
        fun start(block: suspend () -> String?) = scope.async(Dispatchers.IO) {
            runCatching { block().also { cloudDown = false } }.onFailure { if (it !is CancellationException) cloudDown = true }.getOrNull().let(::ok) }
        fakeCloud?.let { f -> return withTimeoutOrNull(CLOUD_MS) { start { f(pcm) }.await() } }
        val token = if (g.settings.cloudflareAccountId.isNotBlank()) g.secrets.get(SttFactory.TOKEN_KEY) else null
        val first = token?.let { t -> start { CloudflareStt(g.settings.cloudflareAccountId, t, CLOUD_PROMPT, CLOUD_MS.toInt()).transcribe(pcm) } }
        first?.let { c -> withTimeoutOrNull(CLOUD_FIRST_MS) { c.await() }?.let { return it } }
        val key = if (SttFactory.groqReady(g.settings, g.secrets) && groqOrders.take()) g.secrets.get(SttFactory.GROQ_KEY) else null
        val second = key?.let { k -> start { GroqStt(k, onQuota = g.settings::setGroqRequests).transcribe(pcm) } }
        return withTimeoutOrNull(CLOUD_MS - CLOUD_FIRST_MS + 500) { second?.await() ?: first?.await() }
    }

    // ── Whisper en el teléfono: el último recurso. Se carga recién cuando hace falta. ──
    private val lock = kotlinx.coroutines.sync.Mutex()
    private var whisper: WhisperCppStt? = null
    private var usingBase = false
    private fun ensureLoaded(): WhisperCppStt? {
        whisper?.let { return it }
        val g = ctx.graph
        val base = g.models.whisperBase.takeIf { it.exists() }
        val model = base ?: g.models.whisperTiny.takeIf { it.exists() } ?: return null
        usingBase = base != null
        val cores = Runtime.getRuntime().availableProcessors()
        return WhisperCppStt.load(model, threads = if (cores >= 8) 4 else if (cores >= 4) 3 else 2)?.also { it.quality = false; whisper = it }
    }
    private suspend fun onDevice(raw: FloatArray, pcm: FloatArray): String? {
        lock.lock()
        try {
            val s = ensureLoaded() ?: return null
            // Con la pista de vocabulario el modelo base reconoce "recordame"; el chico (tiny) la repetiría como si la hubieras dicho.
            val prompt = if (usingBase) PROMPT else null
            suspend fun run(x: FloatArray) = runCatching { s.transcribeBatch(listOf(x), prompt).firstOrNull().orEmpty().trim() }.getOrDefault("")
            var t = run(pcm)
            if ((t.isBlank() || VoiceCommands.looksLikePromptEcho(t)) && pcm.size != raw.size) t = run(normalizeGain(raw))
            return t.takeIf { it.isNotBlank() && (VoiceCommands.isOnlyWake(it) || !VoiceCommands.looksLikePromptEcho(it)) }
        } finally { lock.unlock() }
    }

    /** Deja todo listo al arrancar: el primer pedido no paga la carga. */
    suspend fun prewarm() {
        runCatching { GoogleStt.prepare(ctx) }
        lock.lock(); try { runCatching { ensureLoaded() } } finally { lock.unlock() }
    }

    override fun close() {
        scope.cancel()
        if (lock.tryLock()) { whisper?.close(); whisper = null; lock.unlock() }
    }

    companion object {
        const val HEDGE_MS = 500L
        const val PATIENCE_MS = 700L
        const val CLOUD_MS = 4_000L
        const val CLOUD_FIRST_MS = 1_800L
        // Sólo vocabulario, sin frases completas: con audios cortos el modelo las repetía como si las hubieras dicho.
        const val CLOUD_PROMPT = "Cuni, recordame, acordate, WhatsApp, mamá, Juan, pastilla, resumen."
        const val PROMPT = "Notas por voz en castellano rioplatense para Cuni: hola, recordame, WhatsApp, vos."
        /** Lo que Whisper "escucha" cuando no hay nada. */
        private val invented = Regex("""subtitul|amara ?org|gracias por ver|suscrib|^\W*(musica|aplausos)\W*$""")

        /** Frases de menos de 1,5 s: silencio alrededor (el reconocedor no entiende audios tan cortos). */
        fun padShort(x: FloatArray): FloatArray {
            if (x.size >= 24_000) return x
            val lead = if (x.size < 12_800) 8_000 else 1_600
            val out = FloatArray(lead + x.size + 16_000)
            System.arraycopy(x, 0, out, lead, x.size)
            return out
        }

        /** Sube el volumen de una frase dicha bajo o lejos (pico a ~0,9; como mucho ×20, para no inflar el ruido). */
        fun normalizeGain(x: FloatArray): FloatArray {
            var peak = 0f
            for (v in x) { val a = kotlin.math.abs(v); if (a > peak) peak = a }
            if (peak <= 0f || peak >= 0.5f) return x
            val k = (0.9f / peak).coerceAtMost(20f)
            return FloatArray(x.size) { x[it] * k }
        }
    }
}
