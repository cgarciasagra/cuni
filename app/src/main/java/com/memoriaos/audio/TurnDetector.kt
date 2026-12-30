package com.memoriaos.audio

/** Quien quiera oír lo mismo que la cascada, cuadro por cuadro y sin cortes. Todo llega en el hilo de captura, en orden. */
interface SoundListener {
    /** [speech]: probabilidad de que sea voz; [music]: de que sea música; [nowMs]: reloj del audio al final del cuadro. */
    fun onSound(frame: FloatArray, speech: Float, music: Float, nowMs: Long)
    /** De quién parece ser una frase que acaba de terminar. */
    fun onVoice(voice: VoiceInfo) {}
    /** Cuni está hablando: el micrófono no se escucha. */
    fun onMuted() {}
}

class VoiceInfo(val startMs: Long, val endMs: Long, val trusted: Boolean, val sim: Float,
                /** Viene de la tele, del parlante del celular o de una voz de fondo. */
                val background: Boolean, val embedding: FloatArray?)

/** Lo que dijo una persona de corrido, con sus pausas: el audio va ENTERO, tal como sonó. */
class Turn(val startMs: Long, val endMs: Long, val samples: FloatArray, val speechMs: Int, val level: Float, val music: Float) {
    /** Desde la primera hasta la última sílaba. */
    val lengthMs get() = endMs - startMs
}

/**
 * Decide cuándo empezó y cuándo terminó de hablar alguien. Nada más: no sabe de quién es la voz ni qué dijo.
 *  - Guarda los 0,6 s ANTERIORES a la primera sílaba (la "C" de «Cuni» es suave y se perdía).
 *  - A la primera pausa avisa ([Event.Pause]) para ir reconociendo mientras espera; a los [endMs] de silencio, terminó ([Event.End]).
 *  - Con la tele de fondo no hay silencio: lo que suena mucho más bajo que quien habla cuenta como silencio.
 */
class TurnDetector(private val endMs: Int = 800, private val pauseMs: Int = 352, private val maxMs: Int = 15_000) {
    sealed class Event(val turn: Turn) {
        class Pause(turn: Turn) : Event(turn)
        class End(turn: Turn) : Event(turn)
    }

    /** "Recordame… (piensa)": lo dicho hasta ahora quedó a medias. Cuánto silencio esperarle (hasta [HOLD_MS]). */
    var hold: () -> Int = { 0 }

    private val pre = ArrayDeque<FloatArray>()
    private var frames: ArrayList<FloatArray>? = null
    private var openedMs = 0L
    private var first = 0          // primer cuadro con voz
    private var last = 0           // último cuadro con voz
    private var voiced = 0
    private var from = 0           // desde dónde vale (si alguien mucho más fuerte empezó a hablar encima de la tele)
    private var loud = 0f          // lo más fuerte de quien habla
    private var typical = 0f       // lo habitual
    private var smooth = 0f
    private var above = 0
    private var musicSum = 0f
    private var paused = false
    private val levels = ArrayList<Float>()

    val speaking: Boolean get() = frames != null && voiced * FRAME_MS >= MIN_SPEECH_MS && (frames!!.size - 1 - last) * FRAME_MS < 300

    /** Hay una frase empezada que todavía no terminó. */
    val open: Boolean get() = frames != null

    fun reset() { frames = null; pre.clear(); smooth = 0f }

    fun onFrame(frame: FloatArray, speech: Float, music: Float, nowMs: Long): Event? {
        var e = 0.0
        for (v in frame) e += v * v
        val rms = kotlin.math.sqrt(e / frame.size).toFloat()
        smooth = smooth * 0.6f + rms * 0.4f
        val cur = frames
        if (cur == null) {
            pre.addLast(frame.copyOf())
            while (pre.size > PRE_FRAMES) pre.removeFirst()
            if (speech < 0.5f) return null
            frames = ArrayList<FloatArray>(200).also { it.addAll(pre) }
            openedMs = nowMs - pre.size * FRAME_MS
            pre.clear()
            first = frames!!.size - 1; last = first; from = 0; voiced = 1; loud = rms; typical = rms; smooth = rms; above = 0; musicSum = music; paused = false
            levels.clear(); levels += rms
            return null
        }
        cur.add(frame.copyOf()); musicSum += music
        val i = cur.size - 1
        if (speech >= 0.35f && smooth >= loud * FAR) {
            // Alguien mucho más fuerte (cerca del teléfono) empezó a hablar encima de algo que ya sonaba: vale lo de esa persona.
            if (smooth > typical * NEAR && (i - first) * FRAME_MS >= 1_500) {
                if (++above >= 3) { from = (i - 3 - PRE_FRAMES / 2).coerceAtLeast(0); first = i - 3; voiced = 3; loud = smooth; typical = smooth; levels.clear(); above = 0 }
            } else { above = 0; loud = maxOf(loud, smooth); typical += (smooth - typical) * 0.05f }
            last = i; voiced++; levels += rms; paused = false
        }
        val quiet = (i - last) * FRAME_MS
        val total = (i - from) * FRAME_MS
        if (total >= maxMs || quiet >= HOLD_MS || quiet >= endMs && quiet >= hold()) {
            frames = null
            if (total >= maxMs && quiet < pauseMs) smooth = 0f
            else for (k in maxOf(last + 1, cur.size - PRE_FRAMES) until cur.size) pre.addLast(cur[k])
            return if (voiced * FRAME_MS < MIN_SPEECH_MS) null else Event.End(turn(cur))
        }
        if (!paused && quiet >= pauseMs && voiced * FRAME_MS >= MIN_SPEECH_MS) { paused = true; return Event.Pause(turn(cur)) }
        return null
    }

    private fun turn(f: List<FloatArray>): Turn {
        val end = minOf(f.size, last + 1 + TAIL_FRAMES)
        val out = FloatArray((end - from) * FRAME_SAMPLES)
        for (k in from until end) System.arraycopy(f[k], 0, out, (k - from) * FRAME_SAMPLES, FRAME_SAMPLES)
        val s = levels.sorted()
        return Turn(openedMs + first * FRAME_MS, openedMs + (last + 1) * FRAME_MS, out, (voiced * FRAME_MS).toInt(), s[(s.size * 0.8f).toInt().coerceAtMost(s.size - 1)], musicSum / f.size)
    }

    companion object {
        const val HOLD_MS = 2_000
        const val MIN_SPEECH_MS = 160
        private const val PRE_FRAMES = 20      // 0,64 s
        private const val TAIL_FRAMES = 9      // 0,29 s
        private const val FAR = 0.22f          // 13 dB por debajo de quien habla: es el fondo
        private const val NEAR = 4.5f          // 13 dB por encima de lo que venía sonando: es otra persona, más cerca
    }
}
