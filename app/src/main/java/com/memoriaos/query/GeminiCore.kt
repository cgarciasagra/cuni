package com.memoriaos.query

import org.json.JSONArray
import org.json.JSONObject

/**
 * Lógica de Gemini sin red ni Android (se prueba sola): qué modelos se usan, cómo se arma cada pedido, cuándo se pasa
 * al modelo siguiente y qué motivo se le muestra al usuario.
 */
class GeminiCore(private val now: () -> Long = System::currentTimeMillis) {
    /** code -1 = no hubo respuesta (sin conexión, tiempo agotado). */
    class Res(val code: Int, val text: String?, val body: String = "")

    private val outUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile var lastError: String? = null; private set

    fun outOfQuota(): Boolean = MODELS.all { (outUntil[it] ?: 0L) > now() }

    /** Al cambiar o quitar la clave: los avisos y las pausas de la anterior no valen para la nueva. */
    fun reset() { outUntil.clear(); lastError = null }

    /**
     * Prueba los modelos en orden. [call] hace el pedido; light = con el razonamiento al mínimo (más rápido).
     * Si un modelo falla sigue el próximo, salvo que Google no reconozca la clave o ya haya pasado demasiado tiempo.
     */
    fun ask(call: (model: String, light: Boolean) -> Res): String? {
        val start = now()
        var error: String? = null
        for (model in MODELS) {
            if ((outUntil[model] ?: 0L) > now()) continue
            if (now() - start > MAX_TOTAL_MS) break
            var r = call(model, true)
            // Los modelos cambian qué opciones aceptan: ante un pedido "inválido" se repite sin la opción de razonamiento.
            if (r.code == 400 && !isBadKey(r)) r = call(model, false)
            r.text?.let { lastError = null; return it }
            if (r.code == 429) {
                // Límite por minuto (se libera solo) o del día (se renueva a la medianoche del Pacífico).
                val perDay = r.body.contains("PerDay", true) || r.body.contains("per day", true)
                outUntil[model] = now() + if (perDay) 6 * 3_600_000L else 60_000L
            }
            if (r.code == 404) outUntil[model] = now() + 24 * 3_600_000L   // modelo que Google dio de baja
            val why = reason(r)
            if (error == null || r.code != 404) error = error?.takeIf { r.code == -1 } ?: why
            if (isBadKey(r)) break
        }
        // Todos en pausa: queda el motivo que los puso en pausa.
        lastError = error ?: lastError ?: "Gemini está en pausa por falta de cupo"
        return null
    }

    companion object {
        val MODELS = listOf("gemini-3.5-flash-lite", "gemini-flash-lite-latest", "gemini-flash-latest")
        const val MAX_TOTAL_MS = 18_000L

        /** Saca espacios, saltos de línea y caracteres invisibles que se cuelan al copiar una clave. */
        fun cleanKey(raw: String): String = raw.filter { it in '!'..'~' }

        fun requestBody(model: String, system: String, turns: List<Pair<String, String>>, maxTokens: Int, light: Boolean): String {
            val contents = JSONArray()
            turns.forEach { (r, t) ->
                contents.put(JSONObject().put("role", if (r == "assistant") "model" else "user").put("parts", JSONArray().put(JSONObject().put("text", t))))
            }
            val gen = JSONObject().put("maxOutputTokens", maxTokens + if (light) 64 else 1024).put("temperature", 0.6)
            // Los "lite" actuales rechazan thinkingBudget 0 y piden thinkingLevel; el Flash común, al revés.
            if (light) gen.put("thinkingConfig", if (model.contains("lite")) JSONObject().put("thinkingLevel", "minimal") else JSONObject().put("thinkingBudget", 0))
            return JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                .put("contents", contents).put("generationConfig", gen).toString()
        }

        private fun isBadKey(r: Res) = r.code == 401 || (r.code == 400 && (r.body.contains("API_KEY_INVALID") || r.body.contains("API key not valid", true)))

        /** El motivo real, en castellano. */
        fun reason(r: Res): String = when {
            isBadKey(r) -> "Google no reconoce esa clave de Gemini. Copiala de nuevo con el botón de copiar"
            r.code == 403 && r.body.contains("leaked", true) -> "Google bloqueó esta clave porque quedó a la vista de otros. Creá una nueva"
            r.code == 403 && r.body.contains("free tier is not available", true) -> "La clave está bien, pero Google no le da el plan gratis a ese proyecto. Usá la clave de un proyecto que lo tenga"
            r.code == 403 && r.body.contains("denied access", true) -> "La clave está bien, pero Google no le permite usar Gemini a ese proyecto. Revisalo en aistudio.google.com"
            r.code == 403 -> "Google no permitió usar Gemini con esta clave (403)" + detail(r)
            r.code == 429 -> "Cupo de Gemini agotado (" + (if (r.body.contains("PerDay", true) || r.body.contains("per day", true)) "por hoy" else "por un minuto") + ")"
            r.code == 404 -> "Google dio de baja el modelo de Gemini que usa Cuni"
            r.code == -1 -> "Gemini no contestó a tiempo. Probá de nuevo en un rato"
            r.code == 503 || r.code == 500 -> "Gemini está saturado. Probá de nuevo en un rato"
            r.code in 200..299 -> "Gemini contestó vacío. Probá de nuevo"
            else -> "Gemini no pudo responder (${r.code})" + detail(r)
        }

        private fun detail(r: Res): String =
            runCatching { JSONObject(r.body).optJSONObject("error")?.optString("message") }.getOrNull()?.trim()?.take(160)?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
    }
}
