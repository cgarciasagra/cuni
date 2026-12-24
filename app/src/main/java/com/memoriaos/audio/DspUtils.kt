package com.memoriaos.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

const val SAMPLE_RATE = 16_000
const val FRAME_SAMPLES = 512                 // 32 ms: tamaño nativo de Silero VAD v5 a 16 kHz
const val FRAME_MS = FRAME_SAMPLES * 1000 / SAMPLE_RATE

internal fun clamp01(x: Float) = x.coerceIn(0f, 1f)

/** FFT radix-2 iterativa, sin asignaciones por llamada. */
class Fft(private val n: Int) {
    init { require(n > 0 && (n and (n - 1)) == 0) { "n debe ser potencia de 2" } }

    private val cosT = FloatArray(n / 2) { cos(2.0 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { sin(2.0 * PI * it / n).toFloat() }
    private val rev = IntArray(n).also { r ->
        val bits = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits)
    }
    private val re = FloatArray(n)
    private val im = FloatArray(n)

    /** Espectro de potencia (n/2+1 bins). input se rellena con ceros más allá de [len]. */
    fun power(input: FloatArray, len: Int, out: FloatArray) {
        for (i in 0 until n) {
            re[rev[i]] = if (i < len) input[i] else 0f
            im[rev[i]] = 0f
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var i = 0
            while (i < n) {
                for (j in 0 until half) {
                    val k = j * step
                    val a = i + j
                    val b = a + half
                    val tr = re[b] * cosT[k] + im[b] * sinT[k]
                    val ti = im[b] * cosT[k] - re[b] * sinT[k]
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                }
                i += size
            }
            size *= 2
        }
        for (k in 0..n / 2) out[k] = re[k] * re[k] + im[k] * im[k]
    }
}

/** WAV PCM16 mono. Escritura atómica (tmp + rename) para sobrevivir a kills del proceso. */
object Wav {
    fun write(file: File, pcm: FloatArray, sampleRate: Int = SAMPLE_RATE) {
        val dataBytes = pcm.size * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()); bb.putInt(36 + dataBytes); bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray()); bb.putInt(16); bb.putShort(1); bb.putShort(1)
        bb.putInt(sampleRate); bb.putInt(sampleRate * 2); bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray()); bb.putInt(dataBytes)
        for (s in pcm) bb.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(bb.array())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    fun read(file: File): FloatArray {
        val bb = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        while (pos + 8 <= bb.limit()) {
            val id = String(ByteArray(4) { bb.get(pos + it) })
            val size = bb.getInt(pos + 4)
            if (id == "data") {
                val start = pos + 8
                val count = minOf(size, bb.limit() - start) / 2
                return FloatArray(count) { bb.getShort(start + it * 2) / 32768f }
            }
            pos += 8 + size + (size and 1)
        }
        return FloatArray(0)
    }
}
