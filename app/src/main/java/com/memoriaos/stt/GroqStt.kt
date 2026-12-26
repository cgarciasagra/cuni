package com.memoriaos.stt

import com.memoriaos.stt.CloudflareStt.CloudSttException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Motor que rinde más con varias frases juntas en un solo pedido. */
interface BatchStt : SpeechToText {
    /** Audio máximo por pedido (en muestras de 16 kHz). */
    val maxBlockSamples: Int
    /** Un texto por frase, en el mismo orden. */
    suspend fun transcribeBatch(items: List<FloatArray>): List<String>
    /** Segundos que el servicio descuenta del cupo por ese pedido. */
    fun billedSeconds(items: List<FloatArray>): Double
}

/**
 * Transcripción con Whisper Large v3 en Groq, con la clave gratuita del propio usuario.
 * Sólo viaja el audio de las charlas que ya pasaron los filtros, por HTTPS.
 *
 * El cupo gratis limita la cantidad de PEDIDOS además de los minutos, así que las frases se juntan en un bloque
 * (con un silencio entre medio) y el texto vuelve a cada frase según el tiempo de cada palabra.
 * Ante cualquier falla lanza CloudSttException y HybridStt sigue con el motor siguiente.
 */
class GroqStt(
    private val apiKey: String,
    private val prompt: String? = null,
    private val model: String = MODEL,
    private val onQuota: (remaining: Int, limit: Int) -> Unit = { _, _ -> },
    private val http: (contentType: String, body: ByteArray) -> Reply = { type, body -> post(ENDPOINT, apiKey, type, body) },
) : BatchStt {
    override val name = "groq/$model"
    override val maxBlockSamples = MAX_BLOCK_SEC * RATE

    class Reply(val code: Int, val body: String, headers: Map<String, String> = emptyMap()) {
        private val h = headers.mapKeys { it.key.lowercase() }
        fun header(name: String): String? = h[name.lowercase()]
    }

    override suspend fun transcribe(pcm16k: FloatArray): String = transcribeBatch(listOf(pcm16k)).first()

    override suspend fun transcribeBatch(items: List<FloatArray>): List<String> = withContext(Dispatchers.IO) {
        if (items.sumOf { it.size } < 8_000) return@withContext items.map { "" }     // <0,5 s: Whisper inventa
        val block = join(items)
        val boundary = "cuni-" + UUID.randomUUID()
        val body = multipart(boundary, fields(model, prompt), CloudflareStt.wav(block.pcm))
        val reply = send("multipart/form-data; boundary=$boundary", body)
        split(reply.body, block.starts, block.ends) ?: throw CloudSttException("Respuesta inesperada de Groq")
    }

    override fun billedSeconds(items: List<FloatArray>): Double =
        if (items.sumOf { it.size } < 8_000) 0.0
        else maxOf(MIN_BILLED_SEC, (items.sumOf { it.size } + GAP * (items.size - 1)) / RATE.toDouble())

    private suspend fun send(contentType: String, body: ByteArray): Reply {
        var tries = 0
        while (true) {
            val r = try { http(contentType, body) } catch (e: IOException) {
                throw CloudSttException("Sin conexión con Groq (${e.javaClass.simpleName})")
            }
            val left = r.header("x-ratelimit-remaining-requests")?.toIntOrNull()
            val limit = r.header("x-ratelimit-limit-requests")?.toIntOrNull()
            if (left != null && limit != null) onQuota(left, limit)
            when {
                r.code in 200..299 -> return r
                r.code == 401 -> throw CloudSttException("Groq rechazó la clave (revisá que esté bien copiada)", authError = true)
                r.code == 403 -> throw CloudSttException("Groq no aceptó el pedido (revisá la clave y los permisos de tu cuenta)", authError = true)
                r.code == 429 -> {
                    val wait = retryAfterSeconds(r.header("retry-after"))
                    // Límite por minuto: conviene esperar unos segundos. Límite por hora o por día: sigue el próximo motor.
                    if (wait == null || wait > MAX_WAIT_SEC || tries >= 2)
                        throw CloudSttException("Se terminó por ahora el cupo gratis de Groq", quota = true, retryAfterSec = wait)
                    delay(wait * 1_000L + 300)
                }
                r.code == 498 || r.code >= 500 -> {
                    if (tries >= 1) throw CloudSttException("Groq está saturado (${r.code})")
                    delay(1_500)
                }
                else -> throw CloudSttException("Groq respondió ${r.code}")
            }
            tries++
        }
    }

    override fun close() {}

    class Block(val pcm: FloatArray, val starts: IntArray, val ends: IntArray)

    companion object {
        const val ENDPOINT = "https://api.groq.com/openai/v1/audio/transcriptions"
        const val MODEL = "whisper-large-v3"
        const val RATE = 16_000
        const val MAX_BLOCK_SEC = 90
        const val MIN_BILLED_SEC = 10.0
        const val MAX_WAIT_SEC = 20
        /** 0,5 s de silencio entre frases. */
        const val GAP = 8_000

        fun fields(model: String, prompt: String?): List<Pair<String, String>> = buildList {
            add("model" to model)
            add("language" to "es")
            add("temperature" to "0")
            add("response_format" to "verbose_json")
            add("timestamp_granularities[]" to "word")
            add("timestamp_granularities[]" to "segment")
            if (!prompt.isNullOrBlank()) add("prompt" to prompt)
        }

        fun multipart(boundary: String, fields: List<Pair<String, String>>, wav: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(wav.size + 1_500)
            fun w(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
            for ((k, v) in fields) w("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
            w("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"charla.wav\"\r\nContent-Type: audio/wav\r\n\r\n")
            out.write(wav)
            w("\r\n--$boundary--\r\n")
            return out.toByteArray()
        }

        fun join(items: List<FloatArray>): Block {
            val pcm = FloatArray(items.sumOf { it.size } + GAP * (items.size - 1).coerceAtLeast(0))
            val starts = IntArray(items.size)
            val ends = IntArray(items.size)
            var pos = 0
            items.forEachIndexed { i, x ->
                starts[i] = pos
                System.arraycopy(x, 0, pcm, pos, x.size)
                ends[i] = pos + x.size
                pos += x.size + GAP
            }
            return Block(pcm, starts, ends)
        }

        /** Segundos de espera del encabezado retry-after (redondeado para arriba). */
        fun retryAfterSeconds(v: String?): Int? =
            v?.trim()?.toDoubleOrNull()?.takeIf { it >= 0 }?.let { kotlin.math.ceil(it).coerceAtMost(86_400.0).toInt() }

        /**
         * Reparte la respuesta verbose_json entre las frases del bloque. El texto (con su puntuación) sale de los
         * segmentos; el tiempo de cada palabra dice a qué frase pertenece, aunque un segmento abarque varias.
         * null = respuesta que no se puede interpretar.
         */
        fun split(json: String, starts: IntArray, ends: IntArray): List<String>? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            if (!o.has("text")) return null
            val full = o.optString("text").trim()
            val out = Array(starts.size) { StringBuilder() }
            val segs = o.optJSONArray("segments")
            if (starts.size == 1 && (segs == null || segs.length() == 0)) out[0].append(full)
            else if (full.isNotEmpty()) {
                if (segs == null || segs.length() == 0) return null
                val words = wordTimes(o.optJSONArray("words"))
                for (i in 0 until segs.length()) {
                    val s = segs.optJSONObject(i) ?: continue
                    // Mismo criterio que Whisper: probable silencio y texto con poca confianza = inventado.
                    if (s.optDouble("no_speech_prob", 0.0) > 0.6 && s.optDouble("avg_logprob", 0.0) < -1.0) continue
                    val tokens = s.optString("text").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    if (tokens.isEmpty()) continue
                    val t0 = s.optDouble("start", 0.0)
                    val t1 = s.optDouble("end", t0).coerceAtLeast(t0)
                    val inside = words.filter { it in t0..t1 }
                    tokens.forEachIndexed { k, tok ->
                        val t = if (inside.isEmpty()) t0 + (t1 - t0) * (k + 0.5) / tokens.size
                            else inside[k * inside.size / tokens.size]
                        out[phraseAt(t, starts, ends)].append(tok).append(' ')
                    }
                }
            }
            return out.map { b -> b.toString().trim().let { if (WhisperCppStt.isHallucination(it)) "" else it } }
        }

        private fun wordTimes(a: JSONArray?): List<Double> {
            if (a == null) return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
                .map { (it.optDouble("start", 0.0) + it.optDouble("end", 0.0)) / 2 }
        }

        /** La frase que contiene ese instante; los silencios se reparten por la mitad. */
        private fun phraseAt(sec: Double, starts: IntArray, ends: IntArray): Int {
            val x = sec * RATE
            for (i in 0 until starts.size - 1) if (x < (ends[i] + starts[i + 1]) / 2.0) return i
            return starts.size - 1
        }

        fun post(url: String, apiKey: String, contentType: String, body: ByteArray): Reply {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 60_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                setRequestProperty("Content-Type", contentType)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Cuni/1.0 (Android)")
            }
            try {
                c.outputStream.use { it.write(body) }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                val headers = c.headerFields.entries.mapNotNull { (k, v) -> if (k == null) null else k to v.firstOrNull().orEmpty() }.toMap()
                return Reply(code, text, headers)
            } finally { c.disconnect() }
        }
    }
}
