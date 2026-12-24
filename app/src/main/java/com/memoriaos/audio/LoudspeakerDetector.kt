package com.memoriaos.audio

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Capa 3: señal secundaria "esto sale de un parlante". Dos indicadores:
 *  - Rango dinámico comprimido: el audio broadcast está comprimido/normalizado (≈12–20 dB entre p20 y p95
 *    de frames con voz); la voz en vivo cercana suele dar 25–35 dB.
 *  - Falta de graves (60–150 Hz): los parlantes chicos de TV/celular los recortan.
 * Es una señal DÉBIL a propósito: sólo descarta cuando además el segmento NO es del dueño.
 */
class LoudspeakerDetector {
    private val fft = Fft(FRAME_SAMPLES)
    private val power = FloatArray(FRAME_SAMPLES / 2 + 1)
    private val buf = FloatArray(FRAME_SAMPLES)

    fun score(samples: FloatArray): Float {
        val n = samples.size / FRAME_SAMPLES
        if (n < 10) return 0f
        val db = FloatArray(n) { t ->
            var s = 0.0
            for (i in 0 until FRAME_SAMPLES) { val v = samples[t * FRAME_SAMPLES + i]; s += v * v }
            (20 * log10(sqrt(s / FRAME_SAMPLES) + 1e-9)).toFloat()
        }
        val median = db.sorted()[n / 2]
        val voiced = db.filter { it > median - 10f }.sorted()
        if (voiced.size < 5) return 0f
        val dr = voiced[(voiced.size * 0.95).toInt().coerceAtMost(voiced.size - 1)] - voiced[(voiced.size * 0.2).toInt()]
        val drScore = clamp01((22f - dr) / 10f)

        var low = 0.0
        var mid = 0.0
        for (t in 0 until n) {
            if (db[t] <= median) continue
            System.arraycopy(samples, t * FRAME_SAMPLES, buf, 0, FRAME_SAMPLES)
            fft.power(buf, FRAME_SAMPLES, power)
            for (k in 2..4) low += power[k]       // ~62–125 Hz
            for (k in 5..128) mid += power[k]     // ~156 Hz–4 kHz
        }
        val lfRatio = low / (mid + 1e-12)
        val lfScore = clamp01(((0.03 - lfRatio) / 0.03).toFloat())
        return 0.7f * drScore + 0.3f * lfScore
    }
}
