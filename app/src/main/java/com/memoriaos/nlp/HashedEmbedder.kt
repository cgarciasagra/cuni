package com.memoriaos.nlp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * "Embedding" léxico gratuito y sin modelo: bolsa de palabras con stemming liviano + feature hashing
 * a 256 dims (1 KB por chunk). No entiende sinónimos, pero combinado con FTS4 + recencia alcanza para
 * "¿qué hablé con Juan del presupuesto?". Upgrade $0 posterior: un encoder multilingüe ONNX chico.
 */
class HashedEmbedder(val dim: Int = 256) {
    fun embed(text: String): FloatArray {
        val v = FloatArray(dim)
        val counts = HashMap<String, Int>()
        for (t in TextNorm.contentTokens(text)) counts.merge(stem(t), 1, Int::plus)
        for ((tok, c) in counts) {
            val h = tok.hashCode()
            val idx = Math.floorMod(h, dim)
            val sign = if (((h * -0x61c88647) ushr 31) == 0) 1f else -1f
            v[idx] += sign * (1f + ln(c.toFloat()))
        }
        var n = 0.0
        for (x in v) n += x * x
        val norm = sqrt(n).toFloat().coerceAtLeast(1e-9f)
        for (i in v.indices) v[i] /= norm
        return v
    }

    fun toBytes(v: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        v.forEach { bb.putFloat(it) }
        return bb.array()
    }

    fun fromBytes(b: ByteArray): FloatArray {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.size / 4) { bb.getFloat() }
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in 0 until minOf(a.size, b.size)) s += a[i] * b[i]
        return s
    }

    companion object {
        private val suffixes = listOf("amente", "mente", "aciones", "acion", "ciones", "cion", "idades", "idad",
            "istas", "ista", "ando", "iendo", "ados", "idos", "adas", "idas", "ado", "ido", "ada", "ida", "es", "s")
        fun stem(t: String): String {
            if (t.length <= 4) return t
            for (suf in suffixes) if (t.endsWith(suf) && t.length - suf.length >= 4) return t.dropLast(suf.length)
            return t
        }
    }
}
