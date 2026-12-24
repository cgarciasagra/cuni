package com.memoriaos.audio

import kotlin.math.sqrt

/**
 * Diarización liviana POR CHARLA: agrupa las voces ajenas en "Otro 1", "Otro 2"…
 * Usa los mismos embeddings que la Capa 2 (sin modelo extra). Los embeddings de terceros sólo viven
 * mientras se procesa el episodio (archivos .emb junto al WAV) y se borran con el audio: no se guarda
 * una huella permanente de nadie que no sea el dueño.
 */
object SpeakerClustering {
    /**
     * @param embs embedding L2 por segmento ajeno, o null si el segmento era muy corto (<0.5 s).
     * @return etiqueta 1..N por índice, numerada por orden de aparición. Los null heredan la del vecino.
     */
    fun cluster(embs: List<FloatArray?>, threshold: Float = 0.5f, maxSpeakers: Int = 6): IntArray {
        val sums = mutableListOf<FloatArray>()
        val raw = IntArray(embs.size) { -1 }
        // Pasada 1: asignación online a centroides (suma de vectores).
        for ((i, e) in embs.withIndex()) {
            if (e == null) continue
            var best = -1
            var bestSim = -1f
            for ((k, c) in sums.withIndex()) { val s = cos(c, e); if (s > bestSim) { bestSim = s; best = k } }
            if (best >= 0 && (bestSim >= threshold || sums.size >= maxSpeakers)) {
                val c = sums[best]; for (d in c.indices) c[d] += e[d]; raw[i] = best
            } else { sums += e.copyOf(); raw[i] = sums.size - 1 }
        }
        // Pasada 2: reasignar cada segmento al centroide final más cercano (corrige el orden de llegada).
        for ((i, e) in embs.withIndex()) {
            if (e == null) continue
            raw[i] = sums.indices.maxByOrNull { cos(sums[it], e) } ?: raw[i]
        }
        // Huecos (null): heredan la etiqueta del segmento ajeno anterior, o del siguiente.
        for (i in raw.indices) if (raw[i] < 0) raw[i] = (i - 1 downTo 0).firstOrNull { raw[it] >= 0 }?.let { raw[it] } ?: -1
        for (i in raw.indices.reversed()) if (raw[i] < 0) raw[i] = (i + 1 until raw.size).firstOrNull { raw[it] >= 0 }?.let { raw[it] } ?: 0
        // Renumerar por orden de aparición: 1, 2, 3…
        val order = LinkedHashMap<Int, Int>()
        return IntArray(raw.size) { i -> order.getOrPut(raw[i]) { order.size + 1 } }
    }

    private fun cos(sum: FloatArray, e: FloatArray): Float {
        var dot = 0f; var n = 0f
        for (d in sum.indices) { dot += sum[d] * e[d]; n += sum[d] * sum[d] }
        return dot / sqrt(n).coerceAtLeast(1e-9f)
    }
}
