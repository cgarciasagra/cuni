package com.memoriaos.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Fbank estilo Kaldi (80 mel, 25/10 ms, ventana Povey, CMN): la entrada que esperan WeSpeaker / CAM++. */
class FbankExtractor(private val sampleRate: Int = SAMPLE_RATE, private val numMels: Int = 80) {
    private val frameLen = 400
    private val shift = 160
    private val nFft = 512
    private val fft = Fft(nFft)
    private val power = FloatArray(nFft / 2 + 1)
    private val buf = FloatArray(nFft)
    private val window = FloatArray(frameLen) { i -> (0.5 - 0.5 * cos(2 * PI * i / (frameLen - 1))).pow(0.85).toFloat() }
    private val melWeights: Array<FloatArray> = buildMel()

    private fun mel(f: Double) = 1127.0 * ln(1.0 + f / 700.0)

    private fun buildMel(): Array<FloatArray> {
        val lowMel = mel(20.0)
        val highMel = mel(sampleRate / 2.0)
        val delta = (highMel - lowMel) / (numMels + 1)
        return Array(numMels) { m ->
            val left = lowMel + m * delta
            val center = left + delta
            val right = center + delta
            FloatArray(nFft / 2 + 1) { k ->
                val mm = mel(k.toDouble() * sampleRate / nFft)
                when {
                    mm <= left || mm >= right -> 0f
                    mm <= center -> ((mm - left) / (center - left)).toFloat()
                    else -> ((right - mm) / (right - center)).toFloat()
                }
            }
        }
    }

    fun compute(x: FloatArray, offset: Int = 0, length: Int = x.size - offset): Array<FloatArray> {
        if (length < frameLen) return emptyArray()
        val n = 1 + (length - frameLen) / shift
        val out = Array(n) { FloatArray(numMels) }
        for (t in 0 until n) {
            val start = offset + t * shift
            var mean = 0.0
            for (i in 0 until frameLen) { buf[i] = x[start + i] * 32768f; mean += buf[i] }
            val mf = (mean / frameLen).toFloat()
            for (i in 0 until frameLen) buf[i] -= mf
            for (i in frameLen - 1 downTo 1) buf[i] -= 0.97f * buf[i - 1]
            buf[0] -= 0.97f * buf[0]
            for (i in 0 until frameLen) buf[i] *= window[i]
            fft.power(buf, frameLen, power)
            for (m in 0 until numMels) {
                val wts = melWeights[m]
                var e = 0f
                for (k in wts.indices) e += wts[k] * power[k]
                out[t][m] = ln(max(e, 1.1920929e-7f))
            }
        }
        for (m in 0 until numMels) {
            var s = 0f
            for (t in 0 until n) s += out[t][m]
            val mu = s / n
            for (t in 0 until n) out[t][m] -= mu
        }
        return out
    }
}

/**
 * Embedding de hablante (ONNX). Recomendado: CAM++ de 3D-Speaker (~28 MB) o WeSpeaker ResNet34 exportado
 * por sherpa-onnx. Entrada [1, T, 80] fbank, salida [1, D]. Se normaliza L2.
 */
class SpeakerEmbedder(private val env: OrtEnvironment, modelFile: File, threads: Int = 2) : AutoCloseable {
    private val session: OrtSession = env.createSession(
        modelFile.absolutePath, OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads) }
    )
    private val inputName = session.inputNames.first()
    private val fbank = FbankExtractor()

    fun embed(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset): FloatArray? {
        val feats = fbank.compute(samples, offset, length)
        if (feats.size < 50) return null // < 0.5 s: no confiable
        val t = feats.size
        val flat = FloatArray(t * 80)
        for (i in 0 until t) System.arraycopy(feats[i], 0, flat, i * 80, 80)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), longArrayOf(1, t.toLong(), 80)).use { x ->
            session.run(mapOf(inputName to x)).use { r ->
                val emb = when (val v = r[0].value) {
                    is Array<*> -> v[0] as FloatArray
                    is FloatArray -> v
                    else -> return null
                }
                return l2(emb.copyOf())
            }
        }
    }

    /** Máxima similitud contra el ancla en hasta 3 ventanas de 3 s (un segmento puede mezclar hablantes). */
    fun maxSimilarity(anchor: FloatArray, samples: FloatArray): Float? {
        val win = 3 * SAMPLE_RATE
        if (samples.size <= win) return embed(samples)?.let { dot(anchor, it) }
        val starts = listOf(0, (samples.size - win) / 2, samples.size - win).distinct()
        return starts.mapNotNull { s -> embed(samples, s, win)?.let { dot(anchor, it) } }.maxOrNull()
    }

    /** Parecido con el ancla (la mejor ventana y la segunda) y huella media del segmento, en una sola pasada. */
    class VoiceScore(val best: Float, val second: Float, val embedding: FloatArray?)

    fun score(anchor: FloatArray, samples: FloatArray): VoiceScore {
        val win = 3 * SAMPLE_RATE
        val embs = if (samples.size <= win) listOfNotNull(embed(samples))
            else listOf(0, (samples.size - win) / 2, samples.size - win).distinct().mapNotNull { embed(samples, it, win) }
        if (embs.isEmpty()) return VoiceScore(0f, 0f, null)
        val sims = embs.map { dot(anchor, it) }.sortedDescending()
        val mean = FloatArray(embs[0].size)
        for (e in embs) for (i in e.indices) mean[i] += e[i]
        return VoiceScore(sims[0], sims.getOrElse(1) { sims[0] }, l2(mean))
    }

    override fun close() = session.close()

    companion object {
        fun l2(v: FloatArray): FloatArray {
            var s = 0.0
            for (x in v) s += x * x
            val n = sqrt(s).toFloat().coerceAtLeast(1e-9f)
            for (i in v.indices) v[i] /= n
            return v
        }
        fun dot(a: FloatArray, b: FloatArray): Float {
            var s = 0f
            for (i in 0 until minOf(a.size, b.size)) s += a[i] * b[i]
            return s
        }
    }
}

/** OWNER_VOICE_ANCHOR: embedding medio del dueño + umbral calibrado en el enrolamiento. */
class OwnerVoiceAnchor(val embedding: FloatArray, val threshold: Float) {
    fun similarity(e: FloatArray) = SpeakerEmbedder.dot(embedding, e)

    /** «Soy yo»: suma a tu huella un audio que confirmaste que es tuyo. */
    fun learn(confirmed: FloatArray): OwnerVoiceAnchor =
        OwnerVoiceAnchor(SpeakerEmbedder.l2(FloatArray(embedding.size) { embedding[it] * 0.7f + confirmed[it] * 0.3f }), threshold)

    fun save(file: File) {
        file.parentFile?.mkdirs()
        DataOutputStream(FileOutputStream(file)).use { out ->
            out.writeInt(MAGIC); out.writeFloat(threshold); out.writeInt(embedding.size)
            embedding.forEach { out.writeFloat(it) }
        }
    }

    companion object {
        private const val MAGIC = 0x4D4F5641 // "MOVA"
        const val MIN_THRESHOLD = 0.40f
        const val MAX_THRESHOLD = 0.53f

        fun load(file: File): OwnerVoiceAnchor? = runCatching {
            DataInputStream(FileInputStream(file)).use { inp ->
                require(inp.readInt() == MAGIC)
                val thr = inp.readFloat()
                val n = inp.readInt()
                OwnerVoiceAnchor(FloatArray(n) { inp.readFloat() }, thr.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD))
            }
        }.getOrNull()

        /**
         * Enrolamiento: ≥30 s de voz limpia (sólo frames VAD). Ventanas de 3 s con salto 1.5 s.
         * El umbral se fija por debajo de la autosimilitud (que está inflada) y se acota a [0.40, 0.53]: medido, tu voz de lejos o con
         * eco da 0,54–0,75 y las voces ajenas hasta 0,49 (la tele, 0,38). Con 0,65 tus frases salían como «Otro».
         * Se recalibra con la checklist en dispositivo (TV + voces de la familia).
         */
        fun enroll(embedder: SpeakerEmbedder, speech: FloatArray): OwnerVoiceAnchor {
            require(speech.size >= 30 * SAMPLE_RATE) { "Se necesitan al menos 30 s de voz" }
            val win = 3 * SAMPLE_RATE
            val hop = SAMPLE_RATE * 3 / 2
            val embs = mutableListOf<FloatArray>()
            var s = 0
            while (s + win <= speech.size) { embedder.embed(speech, s, win)?.let(embs::add); s += hop }
            require(embs.size >= 10) { "Muy pocas ventanas válidas: repetí en un lugar silencioso" }
            val mean = FloatArray(embs[0].size)
            for (e in embs) for (i in e.indices) mean[i] += e[i]
            val anchor = SpeakerEmbedder.l2(mean)
            val sims = embs.map { SpeakerEmbedder.dot(anchor, it).toDouble() }
            val mu = sims.average()
            val sd = sqrt(sims.sumOf { (it - mu) * (it - mu) } / sims.size)
            val thr = (mu - 0.25 - sd).toFloat().coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
            return OwnerVoiceAnchor(anchor, thr)
        }
    }
}
