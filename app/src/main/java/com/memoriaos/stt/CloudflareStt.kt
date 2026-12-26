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

    class CloudSttException(message: String, val retryLocal: Boolean = true, val authError: Boolean = false,
                            val quota: Boolean = false, val retryAfterSec: Int? = null) : Exception(message)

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
                code == 429 -> throw CloudSttException("Se terminó el cupo gratuito de hoy en Cloudflare", quota = true)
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

/** Un motor de internet dentro de la cadena. [id]: "groq" o "cloudflare". */
class CloudStep(val id: String, val label: String, val stt: SpeechToText)

/**
 * Orquestador en cadena: Groq → Cloudflare → el teléfono (los que estén cargados). Si uno falla, el siguiente sigue
 * desde la frase donde quedó y no se insiste con el que falló por el resto de la sesión.
 * El modelo local se carga sólo si hace falta (ahorra RAM y tiempo cuando la nube funciona).
 */
class HybridStt(
    private val steps: List<CloudStep>,
    private val localFactory: () -> SpeechToText?,
    private val onCloudError: (engine: String, e: CloudflareStt.CloudSttException) -> Unit = { _, _ -> },
    /** Segundos de audio descontados del cupo de cada servicio. */
    private val onUsage: (engine: String, seconds: Double) -> Unit = { _, _ -> },
) : SpeechToText {
    private var local: SpeechToText? = null
    private var at = 0
    var lastEngine: String = steps.firstOrNull()?.id ?: "local"; private set

    override val name: String get() = steps.getOrNull(at)?.label ?: "el teléfono"

    /** Cuánto audio conviene juntar por bloque con el motor actual. */
    val blockSamples: Int get() = (steps.getOrNull(at)?.stt as? BatchStt)?.maxBlockSamples ?: LOCAL_BLOCK

    override suspend fun transcribe(pcm16k: FloatArray): String {
        while (at < steps.size) cloudFrom(listOf(pcm16k), ArrayList()).firstOrNull()?.let { return it }
        lastEngine = "local"
        return localEngine().transcribe(pcm16k)
    }

    /**
     * Transcribe varias frases: con Groq en bloques grandes (el cupo cuenta pedidos), con Cloudflare una por una
     * (no hay costo fijo por llamada) y en el teléfono en bloques de ~28 s (whisper.cpp procesa ventanas de 30 s).
     */
    suspend fun transcribeMany(items: List<FloatArray>): List<String> {
        val out = ArrayList<String>(items.size)
        while (at < steps.size && out.size < items.size) cloudFrom(items, out)
        if (out.size == items.size) return out
        lastEngine = "local"
        val l = localEngine()
        while (out.size < items.size) {
            val group = nextGroup(items, out.size, LOCAL_BLOCK)
            if (l is WhisperCppStt) out += l.transcribeBatch(group) else group.mapTo(out) { l.transcribe(it) }
        }
        return out
    }

    /** Sigue con el motor actual desde la frase out.size. Si falla, guarda lo que ya hizo y pasa al siguiente. */
    private suspend fun cloudFrom(items: List<FloatArray>, out: ArrayList<String>): List<String> {
        val step = steps[at]
        try {
            while (out.size < items.size) {
                val stt = step.stt
                if (stt is BatchStt) {
                    val group = nextGroup(items, out.size, stt.maxBlockSamples)
                    val texts = stt.transcribeBatch(group)
                    if (texts.size != group.size) throw CloudflareStt.CloudSttException("Respuesta incompleta de ${step.label}")
                    out += texts
                    onUsage(step.id, stt.billedSeconds(group))
                } else {
                    val x = items[out.size]
                    out += stt.transcribe(x)
                    onUsage(step.id, x.size / 16_000.0)
                }
                lastEngine = step.id
            }
        } catch (e: CloudflareStt.CloudSttException) {
            onCloudError(step.id, e)
            at++
        }
        return out
    }

    private fun localEngine() = local ?: localFactory()?.also { local = it }
        ?: throw IllegalStateException("No hay motor de transcripción disponible")

    override fun close() { local?.close() }

    companion object {
        const val LOCAL_BLOCK = 28 * 16_000

        /** Frases consecutivas desde [from] que entran en un bloque (siempre al menos una). */
        fun nextGroup(items: List<FloatArray>, from: Int, maxSamples: Int): List<FloatArray> {
            var end = from + 1
            var samples = items[from].size
            while (end < items.size && samples + items[end].size <= maxSamples) { samples += items[end].size; end++ }
            return items.subList(from, end)
        }
    }
}
