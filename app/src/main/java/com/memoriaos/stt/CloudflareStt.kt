package com.memoriaos.stt

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Transcripción con Whisper Large v3 Turbo en Cloudflare Workers AI, usando la cuenta gratuita del propio usuario.
 * Sólo viaja el audio de los segmentos que ya pasaron los filtros (tus charlas), por HTTPS, y Cloudflare no lo
 * conserva ni lo usa para entrenar. Si falla (sin internet, cupo diario agotado, clave inválida) lanza
 * CloudSttException y el orquestador usa el modelo del teléfono.
 */
class CloudflareStt(private val accountId: String, private val token: String, private val prompt: String? = null, private val readTimeoutMs: Int = 60_000) : SpeechToText {
    override val name = "cloudflare/whisper-large-v3-turbo"

    class CloudSttException(message: String, val retryLocal: Boolean = true, val authError: Boolean = false) : Exception(message)

    override suspend fun transcribe(pcm16k: FloatArray): String = withContext(Dispatchers.IO) {
        if (pcm16k.size < 8_000) return@withContext ""
        val body = requestBody(pcm16k, prompt)
        val conn = (URL(endpoint(accountId)).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            when {
                code == 401 || code == 403 -> throw CloudSttException("Cloudflare rechazó la clave (revisá el token y el Account ID)", authError = true)
                code == 429 -> throw CloudSttException("Se terminó el cupo gratuito de hoy en Cloudflare")
                code !in 200..299 -> throw CloudSttException("Cloudflare respondió $code")
            }
            val t = parseText(text) ?: throw CloudSttException("Respuesta inesperada de Cloudflare")
            if (WhisperCppStt.isHallucination(t)) "" else t
        } catch (e: CloudSttException) {
            throw e
        } catch (e: Exception) {
            throw CloudSttException("Sin conexión con Cloudflare (${e.javaClass.simpleName})")
        } finally {
            conn.disconnect()
        }
    }

    override fun close() {}

    companion object {
        const val MODEL = "@cf/openai/whisper-large-v3-turbo"
        /** Neuronas por minuto de audio según la tabla de precios de Workers AI (10.000 gratis por día). */
        const val NEURONS_PER_MINUTE = 46.63
        const val FREE_NEURONS_PER_DAY = 10_000

        fun endpoint(accountId: String) = "https://api.cloudflare.com/client/v4/accounts/${accountId.trim()}/ai/run/$MODEL"

        fun requestBody(pcm16k: FloatArray, prompt: String? = null): String =
            JSONObject().put("audio", Base64.encodeToString(wav(pcm16k), Base64.NO_WRAP)).put("language", "es")
                .also { if (!prompt.isNullOrBlank()) it.put("initial_prompt", prompt) }.toString()

        /** {"result":{"text":"..."},"success":true} -> "..." */
        fun parseText(json: String): String? = runCatching {
            val o = JSONObject(json)
            if (o.has("success") && !o.optBoolean("success")) return null
            o.optJSONObject("result")?.optString("text")?.trim() ?: o.optString("text").trim().ifBlank { null }
        }.getOrNull()

        fun wav(pcm: FloatArray, sampleRate: Int = 16_000): ByteArray {
            val data = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm) data.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
            val out = ByteArrayOutputStream(44 + pcm.size * 2)
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size * 2); h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1); h.putInt(sampleRate); h.putInt(sampleRate * 2)
            h.putShort(2); h.putShort(16); h.put("data".toByteArray()); h.putInt(pcm.size * 2)
            out.write(h.array()); out.write(data.array())
            return out.toByteArray()
        }
    }
}

/**
 * Orquestador: Cloudflare primero (si está configurado y hay internet) y, ante cualquier falla, el modelo del teléfono.
 * El modelo local se carga sólo si hace falta (ahorra RAM y tiempo cuando la nube funciona).
 */
class HybridStt(
    private val cloud: CloudflareStt?,
    private val localFactory: () -> SpeechToText?,
    private val onCloudError: (CloudflareStt.CloudSttException) -> Unit = {},
) : SpeechToText {
    private var local: SpeechToText? = null
    private var cloudDisabled = false
    var lastEngine: String = "local"; private set

    override val name: String get() = if (cloud != null && !cloudDisabled) "Cloudflare" else "el teléfono"

    override suspend fun transcribe(pcm16k: FloatArray): String {
        if (cloud != null && !cloudDisabled) {
            try {
                return cloud.transcribe(pcm16k).also { lastEngine = "cloudflare" }
            } catch (e: CloudflareStt.CloudSttException) {
                onCloudError(e)
                cloudDisabled = true   // no insistir segmento por segmento: el resto va al teléfono
            }
        }
        val l = local ?: localFactory()?.also { local = it } ?: throw IllegalStateException("No hay motor de transcripción disponible")
        lastEngine = "local"
        return l.transcribe(pcm16k)
    }

    /**
     * Transcribe varias frases: con Cloudflare una por una (no hay costo fijo por llamada); en el teléfono,
     * en un solo bloque (whisper.cpp tiene un costo fijo de ~30 s de ventana por llamada).
     */
    suspend fun transcribeMany(items: List<FloatArray>): List<String> {
        if (cloud != null && !cloudDisabled) {
            val out = ArrayList<String>(items.size)
            try {
                for (it in items) out += cloud.transcribe(it)
                lastEngine = "cloudflare"
                return out
            } catch (e: CloudflareStt.CloudSttException) {
                onCloudError(e); cloudDisabled = true
            }
        }
        val l = local ?: localFactory()?.also { local = it } ?: throw IllegalStateException("No hay motor de transcripción disponible")
        lastEngine = "local"
        return if (l is WhisperCppStt) l.transcribeBatch(items) else items.map { l.transcribe(it) }
    }

    override fun close() { local?.close() }
}
