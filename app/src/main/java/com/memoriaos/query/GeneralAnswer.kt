package com.memoriaos.query

import android.content.Context
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import com.memoriaos.stt.SttFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Preguntas generales que no son de tu memoria ni de las que Wikipedia contesta directo ("¿cuál es la capital
 * de Australia?", "¿cuántos litros tiene un galón?"). Si cargaste tu cuenta de Cloudflare, se le pregunta a un
 * modelo de lenguaje de Cloudflare Workers AI. Viaja SÓLO el texto de la pregunta: nada de tu memoria.
 */
object GeneralAnswer {
    private const val MODEL = "@cf/meta/llama-3.3-70b-instruct-fp8-fast"
    private val question = Regex("""^\s*(?:(?:de|en|a|con|para|por|desde|hasta|sobre)\s+)?(?:que|quien|quienes|cual|cuales|cuanto|cuanta|cuantos|cuantas|cuando|donde|como|por que|para que|es verdad|sabes|decime|contame|explicame)\b""")
    /** Cosas de tu vida: eso no se le pregunta a internet. */
    private val personal = Regex("""\b(dije|dijo|dijeron|hablamos|hable|hablo|me conto|mi |mis |yo |tengo que|quedamos|recorda|anote|guarde|deje|estacione|tome)\b""")

    fun looksGeneral(text: String): Boolean {
        val t = TextNorm.normalize(text).replace(Regex("[^a-z0-9ñ ]"), " ").replace(Regex("\\s+"), " ").trim()
        return t.split(' ').size >= 3 && question.containsMatchIn(t) && !personal.containsMatchIn("$t ")
    }

    fun cloudflareReady(ctx: Context): Boolean {
        val g = ctx.graph
        return g.settings.cloudflareAccountId.isNotBlank() && g.secrets.has(SttFactory.TOKEN_KEY)
    }
    fun available(ctx: Context): Boolean = ctx.graph.settings.webAnswers && (cloudflareReady(ctx) || Gemini.ready(ctx))

    // ── Cupo gratis: si Gemini y Cloudflare se quedan sin cupo, Cuni lo dice en vez de contestar a medias. ──
    @Volatile private var cfQuotaDay = ""   // día UTC en que Cloudflare dijo "cupo agotado"
    private fun utcDay() = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()
    fun cloudflareOutOfQuota() = cfQuotaDay == utcDay()
    /** true si la IA no respondió por falta de cupo (no por falta de internet). */
    fun quotaHit(ctx: Context): Boolean =
        (!Gemini.ready(ctx) || Gemini.outOfQuota()) && (!cloudflareReady(ctx) || cloudflareOutOfQuota()) && (Gemini.ready(ctx) || cloudflareReady(ctx))
    fun quotaMessage(ctx: Context): String {
        val back = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusDays(1).toLocalDate().atStartOfDay(java.time.ZoneOffset.UTC)
            .withZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalTime()
        return "Por hoy se terminó el cupo gratis de la inteligencia artificial, así que no puedo responderte bien eso. " +
            "Vuelve a funcionar a las ${back.hour} hs. Mientras tanto te sigo anotando recordatorios y contestando lo de tu memoria."
    }

    @Volatile var lastEngine = "la IA"; private set

    /** Pregunta a la IA: primero Gemini (si cargaste la clave), si no responde, Cloudflare. */
    private suspend fun generate(ctx: Context, system: String, turns: List<Pair<String, String>>, maxTokens: Int): String? {
        if (Gemini.ready(ctx)) Gemini.generate(ctx, system, turns, maxTokens)?.let { lastEngine = "Gemini"; return it }
        if (cloudflareReady(ctx) && !cloudflareOutOfQuota()) return cloudflare(ctx, system, turns, maxTokens)?.also { lastEngine = "Cloudflare" }
        return null
    }

    /** Charla con historial (compañía). Viaja sólo lo dicho en la charla. null si no se pudo. */
    suspend fun chat(ctx: Context, system: String, turns: List<Pair<String, String>>, maxTokens: Int = 180): String? =
        if (!SttFactory.online(ctx)) null else generate(ctx, system, turns, maxTokens)

    private suspend fun cloudflare(ctx: Context, system: String, turns: List<Pair<String, String>>, maxTokens: Int): String? = withContext(Dispatchers.IO) {
        val g = ctx.graph
        val token = g.secrets.get(SttFactory.TOKEN_KEY) ?: return@withContext null
        if (!SttFactory.online(ctx)) return@withContext null
        runCatching {
            val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", system))
            turns.forEach { (r, t) -> msgs.put(JSONObject().put("role", r).put("content", t)) }
            val body = JSONObject().put("messages", msgs).put("max_tokens", maxTokens)
            val c = (URL("https://api.cloudflare.com/client/v4/accounts/${g.settings.cloudflareAccountId}/ai/run/$MODEL").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 6_000; readTimeout = 14_000; doOutput = true
                setRequestProperty("Authorization", "Bearer $token"); setRequestProperty("Content-Type", "application/json")
            }
            try {
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                if (c.responseCode == 429) { cfQuotaDay = utcDay(); return@runCatching null }
                if (c.responseCode !in 200..299) return@runCatching null
                JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONObject("result")?.optString("response")?.trim()?.takeIf { it.isNotBlank() }
            } finally { c.disconnect() }
        }.getOrNull()
    }

    /** null si no se pudo (sin internet, cupo agotado, clave inválida). */
    suspend fun ask(ctx: Context, q: String): String? {
        if (!SttFactory.online(ctx)) return null
        return generate(ctx,
            "Sos Cuni, un asistente de voz argentino. Respondé en castellano rioplatense, en una o dos oraciones cortas, " +
            "sin listas ni formato, porque la respuesta se lee en voz alta. Si no estás seguro o el dato cambia seguido " +
            "(precios, resultados de hoy, noticias), decilo claramente en vez de inventar.", listOf("user" to q), 160)
    }
}

/**
 * Gemini (Google AI Studio, plan gratis) con TU clave, guardada cifrada en el teléfono. Va primero; si un modelo falla
 * prueba el siguiente y después Cloudflare. Viaja lo mismo que a Cloudflare: tu frase y lo relevante, nunca audios.
 */
object Gemini {
    const val KEY = "gemini_api_key"
    private val core = GeminiCore()
    val lastError: String? get() = core.lastError

    fun ready(ctx: Context) = ctx.graph.secrets.has(KEY)
    fun outOfQuota(): Boolean = core.outOfQuota()

    /** Guarda la clave (o la borra con null) y olvida los avisos de la anterior. */
    fun setKey(ctx: Context, key: String?) { ctx.graph.secrets.put(KEY, key?.let(GeminiCore::cleanKey)); core.reset() }

    suspend fun generate(ctx: Context, system: String, turns: List<Pair<String, String>>, maxTokens: Int): String? = withContext(Dispatchers.IO) {
        val key = ctx.graph.secrets.get(KEY) ?: return@withContext null
        core.ask { model, light -> call(key, model, GeminiCore.requestBody(model, system, turns, maxTokens, light)) }
    }

    @Volatile private var lastUse = 0L

    /**
     * Abre la conexión con Google mientras todavía estás hablando (no manda nada tuyo, ni la clave): cuando llega la
     * pregunta ya está lista. Como mucho una vez cada 4 minutos.
     */
    fun warm(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastUse < 4 * 60_000L || !ctx.graph.settings.aiBrain || !ready(ctx) || !SttFactory.online(ctx)) return
        lastUse = now
        kotlin.concurrent.thread(name = "gemini-warm", isDaemon = true) {
            runCatching {
                val c = URL("https://generativelanguage.googleapis.com/").openConnection() as HttpURLConnection
                c.connectTimeout = 5_000; c.readTimeout = 5_000
                // Leer hasta el final (sin disconnect) deja la conexión abierta para la próxima.
                (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes() }
            }
        }
    }

    private fun call(key: String, model: String, body: String): GeminiCore.Res = runCatching {
        lastUse = System.currentTimeMillis()
        val c = (URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 5_000; readTimeout = 9_000; doOutput = true
            setRequestProperty("x-goog-api-key", key); setRequestProperty("Content-Type", "application/json")
        }
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            if (code !in 200..299) return@runCatching GeminiCore.Res(code, null, c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty())
            val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val parts = json.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            val text = buildString { for (i in 0 until (parts?.length() ?: 0)) parts!!.getJSONObject(i).takeIf { !it.optBoolean("thought") }?.let { append(it.optString("text")) } }.trim()
            GeminiCore.Res(code, text.takeIf { it.isNotBlank() })
        } catch (e: Exception) { c.disconnect(); throw e }
    }.getOrElse { GeminiCore.Res(-1, null, it.message.orEmpty()) }
}
