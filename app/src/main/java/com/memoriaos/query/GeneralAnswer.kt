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

    /** Pregunta a la IA: primero Gemini (si cargaste la clave), si no responde, Cloudflare. */
    private suspend fun generate(ctx: Context, system: String, turns: List<Pair<String, String>>, maxTokens: Int): String? {
        if (Gemini.ready(ctx)) Gemini.generate(ctx, system, turns, maxTokens)?.let { return it }
        if (cloudflareReady(ctx) && !cloudflareOutOfQuota()) return cloudflare(ctx, system, turns, maxTokens)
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
 * Gemini (Google AI Studio, plan gratis) con TU clave, guardada cifrada en el teléfono. Va primero; si se queda sin cupo
 * pasa al modelo liviano y después a Cloudflare. Viaja lo mismo que a Cloudflare: tu frase y lo relevante, nunca audios.
 */
object Gemini {
    const val KEY = "gemini_api_key"
    private val MODELS = listOf("gemini-flash-latest", "gemini-2.5-flash", "gemini-flash-lite-latest")
    private val outUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile var lastError: String? = null

    fun ready(ctx: Context) = ctx.graph.secrets.has(KEY)
    fun outOfQuota(): Boolean = MODELS.all { (outUntil[it] ?: 0L) > System.currentTimeMillis() }

    suspend fun generate(ctx: Context, system: String, turns: List<Pair<String, String>>, maxTokens: Int): String? = withContext(Dispatchers.IO) {
        val key = ctx.graph.secrets.get(KEY) ?: return@withContext null
        for (model in MODELS) {
            if ((outUntil[model] ?: 0L) > System.currentTimeMillis()) continue
            val r = call(key, model, system, turns, maxTokens, thinkingOff = true)
            when {
                r.text != null -> { lastError = null; return@withContext r.text }
                r.code == 400 -> call(key, model, system, turns, maxTokens, thinkingOff = false).text?.let { lastError = null; return@withContext it }
                r.code == 429 -> {
                    // Límite por minuto (se libera solo) o del día (se renueva a la medianoche del Pacífico).
                    val perDay = r.body.contains("PerDay", true) || r.body.contains("per day", true)
                    outUntil[model] = System.currentTimeMillis() + if (perDay) 6 * 3_600_000L else 60_000L
                    lastError = "Cupo de Gemini agotado (${if (perDay) "por hoy" else "por un minuto"})"
                }
                r.code == 401 || r.code == 403 -> { lastError = "La clave de Gemini no es válida"; return@withContext null }
                r.code == 404 -> outUntil[model] = System.currentTimeMillis() + 7 * 86_400_000L   // modelo que ya no existe
                else -> { lastError = "Gemini no respondió (${r.code})"; return@withContext null }
            }
        }
        null
    }

    private class Res(val code: Int, val text: String?, val body: String)

    private fun call(key: String, model: String, system: String, turns: List<Pair<String, String>>, maxTokens: Int, thinkingOff: Boolean): Res = runCatching {
        val contents = JSONArray()
        turns.forEach { (r, t) -> contents.put(JSONObject().put("role", if (r == "assistant") "model" else "user").put("parts", JSONArray().put(JSONObject().put("text", t)))) }
        val gen = JSONObject().put("maxOutputTokens", maxTokens + if (thinkingOff) 64 else 1024).put("temperature", 0.6)
        if (thinkingOff) gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents).put("generationConfig", gen)
        val c = (URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 6_000; readTimeout = 15_000; doOutput = true
            setRequestProperty("x-goog-api-key", key); setRequestProperty("Content-Type", "application/json")
        }
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code !in 200..299) return@runCatching Res(code, null, c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty())
            val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val parts = json.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            val text = buildString { for (i in 0 until (parts?.length() ?: 0)) parts!!.getJSONObject(i).takeIf { !it.optBoolean("thought") }?.let { append(it.optString("text")) } }.trim()
            Res(code, text.takeIf { it.isNotBlank() }, "")
        } finally { c.disconnect() }
    }.getOrElse { Res(-1, null, it.message.orEmpty()) }
}
