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

    fun available(ctx: Context): Boolean {
        val g = ctx.graph
        return g.settings.webAnswers && g.settings.cloudflareAccountId.isNotBlank() && g.secrets.has(SttFactory.TOKEN_KEY)
    }

    /** Charla con historial (compañía). Viaja sólo lo dicho en la charla. null si no se pudo. */
    suspend fun chat(ctx: Context, system: String, turns: List<Pair<String, String>>, maxTokens: Int = 180): String? = withContext(Dispatchers.IO) {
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
                if (c.responseCode !in 200..299) return@runCatching null
                JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONObject("result")?.optString("response")?.trim()?.takeIf { it.isNotBlank() }
            } finally { c.disconnect() }
        }.getOrNull()
    }

    /** null si no se pudo (sin internet, cupo agotado, clave inválida). */
    suspend fun ask(ctx: Context, q: String): String? = withContext(Dispatchers.IO) {
        val g = ctx.graph
        val token = g.secrets.get(SttFactory.TOKEN_KEY) ?: return@withContext null
        if (!SttFactory.online(ctx)) return@withContext null
        runCatching {
            val body = JSONObject()
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content",
                        "Sos Cuni, un asistente de voz argentino. Respondé en castellano rioplatense, en una o dos oraciones cortas, " +
                        "sin listas ni formato, porque la respuesta se lee en voz alta. Si no estás seguro o el dato cambia seguido " +
                        "(precios, resultados de hoy, noticias), decilo claramente en vez de inventar."))
                    .put(JSONObject().put("role", "user").put("content", q)))
                .put("max_tokens", 160)
            val c = (URL("https://api.cloudflare.com/client/v4/accounts/${g.settings.cloudflareAccountId}/ai/run/$MODEL").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 6_000; readTimeout = 14_000; doOutput = true
                setRequestProperty("Authorization", "Bearer $token"); setRequestProperty("Content-Type", "application/json")
            }
            try {
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                if (c.responseCode !in 200..299) return@runCatching null
                val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                json.optJSONObject("result")?.optString("response")?.trim()?.takeIf { it.isNotBlank() }
            } finally { c.disconnect() }
        }.getOrNull()
    }
}
