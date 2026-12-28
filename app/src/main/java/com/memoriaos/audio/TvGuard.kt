package com.memoriaos.audio

import kotlin.math.sqrt

/**
 * Reconoce la tele, la radio o los videos DE FONDO por cómo se comportan, no por cómo suenan: son voces que hablan
 * un buen rato sin que vos participes. Cuando al fin decís algo, esas voces no entran en la charla. En cambio, alguien
 * que conversa con vos habla justo después de vos y vos le contestás.
 *
 * Las huellas de esas voces viven sólo en memoria y se olvidan a los 5 minutos: no se guardan nunca.
 */
class TvGuard {
    class Voice internal constructor(internal val sum: FloatArray) {
        /** Habla acumulada mientras vos estabas callado (≥30 s sin decir nada). */
        var soloMs = 0L; internal set
        /** Veces que te contestó y vos le contestaste. */
        var turns = 0; internal set
        internal var lastMs = 0L
        internal var lastTurnMs = NEVER
        internal var lastKeptMs = NEVER
        internal var answering = false
        internal var known = false
        /** Dijiste que esta voz es la tele. */
        internal var taughtTv = false
    }

    /** Personas que Cuni ya conoce por la voz: nunca se toman como tele. */
    @Volatile var knownVoices: List<FloatArray> = emptyList()

    private val voices = ArrayList<Voice>()
    private val solo = ArrayDeque<LongArray>()      // [fin, duración]
    private var ownerEndMs = NEVER
    private var last: Voice? = null

    /** Tu voz, reconocida con seguridad. */
    fun owner(startMs: Long, endMs: Long) {
        last?.let { v -> if (v.answering && startMs - v.lastMs in -500..TURN_MS) { v.turns++; v.lastTurnMs = endMs; v.answering = false } }
        ownerEndMs = maxOf(ownerEndMs, endMs)
    }

    /** Música o cortina sin habla clara: también es señal de que hay algo prendido. */
    fun media(endMs: Long, durMs: Long) { if (endMs - durMs - ownerEndMs >= QUIET_MS) solo.addLast(longArrayOf(endMs, durMs)) }

    /** Registra una voz ajena y devuelve de quién es (null = muy corta para saberlo). */
    fun foreign(startMs: Long, endMs: Long, emb: FloatArray?, taught: VoiceKind? = null): Voice? {
        voices.removeAll { startMs - it.lastMs > FORGET_MS }
        val dur = endMs - startMs
        val quiet = startMs - ownerEndMs >= QUIET_MS
        var v = emb?.let { e -> voices.maxByOrNull { cos(it.sum, e) }?.takeIf { cos(it.sum, e) >= SAME_VOICE } }
        if (emb != null && dur >= 1_000) {
            if (v == null) { v = Voice(emb.copyOf()); voices += v; if (voices.size > MAX_VOICES) voices.remove(voices.minByOrNull { it.lastMs }!!) }
            else for (i in emb.indices) v.sum[i] += emb[i]
            if (!v.known) v.known = knownVoices.any { it.size == v.sum.size && cos(v.sum, it) >= KNOWN_VOICE }
        }
        if (taught == VoiceKind.OTHER) v?.let { it.known = true; it.taughtTv = false }
        if (taught == VoiceKind.TV) v?.let { it.taughtTv = true; it.known = false }
        if (quiet && v?.known != true && !(v != null && startMs - v.lastTurnMs < ENGAGED_MS)) {
            solo.addLast(longArrayOf(endMs, dur)); v?.let { it.soloMs += dur }
        }
        v?.let { it.lastMs = endMs; if (startMs - ownerEndMs in -500..TURN_MS) it.answering = true }
        last = v
        return v
    }

    /** ¿Hay algo prendido de fondo? 30 s de habla o música sin vos en los últimos 3 minutos. */
    fun tvOn(now: Long): Boolean {
        while (solo.isNotEmpty() && now - solo.first()[0] > RECENT_MS) solo.removeFirst()
        return solo.sumOf { it[1] } >= TV_ON_MS
    }

    fun isBackground(v: Voice?): Boolean =
        v != null && !v.known && (v.taughtTv || (v.soloMs >= BACKGROUND_MS && !(v.turns >= 3 && v.soloMs < 3 * BACKGROUND_MS)))

    /** Parecido de esta huella con la voz de fondo más cercana (0 si no hay). */
    fun backgroundSimilarity(emb: FloatArray?): Float =
        if (emb == null) 0f else voices.filter { isBackground(it) }.maxOfOrNull { cos(it.sum, emb) } ?: 0f

    /** Voz ajena que llega después de que hablaste: ¿es parte de la charla? */
    fun allowAfterOwner(startMs: Long, endMs: Long, v: Voice?): Boolean {
        if (isBackground(v)) return false
        val tv = tvOn(startMs)
        if (!tv || v?.known == true || (v != null && v.turns > 0)) return true
        if (v != null && v.soloMs >= HEARD_BEFORE_MS) return false      // ya venía sonando antes de que hablaras
        val gap = startMs - ownerEndMs
        if (v == null) return gap <= TURN_MS
        // Con la tele prendida, una voz nueva sólo entra si te está contestando, o si sigue la frase que venía diciendo.
        val ok = gap <= ANSWER_MS || (startMs - v.lastKeptMs <= 3_000 && gap <= QUIET_MS)
        if (ok) v.lastKeptMs = endMs
        return ok
    }

    /** Voz ajena que sonó ANTES de que hablaras (quedó en espera): ¿te estaba hablando a vos? */
    fun allowBeforeOwner(endMs: Long, v: Voice?, ownerStartMs: Long): Boolean =
        !isBackground(v) && (v?.known == true || !tvOn(ownerStartMs) || (v != null && ownerStartMs - endMs <= TURN_MS))

    companion object {
        private const val NEVER = Long.MIN_VALUE / 4
        /** Medido con el modelo de voz: voces distintas ≤0,46; la misma voz, 0,5–0,85. */
        const val SAME_VOICE = 0.48f
        const val KNOWN_VOICE = 0.55f
        const val QUIET_MS = 30_000L
        const val TURN_MS = 4_000L
        const val ANSWER_MS = 6_000L
        const val BACKGROUND_MS = 20_000L
        const val HEARD_BEFORE_MS = 5_000L
        const val TV_ON_MS = 30_000L
        const val RECENT_MS = 180_000L
        const val ENGAGED_MS = 180_000L
        const val FORGET_MS = 300_000L
        const val MAX_VOICES = 16

        private fun cos(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size) return 0f
            var d = 0f; var na = 0f; var nb = 0f
            for (i in a.indices) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
            return d / (sqrt(na) * sqrt(nb)).coerceAtLeast(1e-9f)
        }
    }
}
