package com.memoriaos.audio

import android.content.Context
import com.google.mediapipe.tasks.audio.audioclassifier.AudioClassifier
import com.google.mediapipe.tasks.audio.core.RunningMode
import com.google.mediapipe.tasks.components.containers.AudioData
import com.google.mediapipe.tasks.core.BaseOptions
import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Capa 1b: probabilidad 0..1 de que lo que suena sea música/TV/radio y no una charla en vivo. */
interface MusicClassifier : AutoCloseable {
    fun onFrame(frame: FloatArray, vadProb: Float): Float
    fun reset()
}

/**
 * Detector heurístico sin modelo (gama baja). Ventana de 1.5 s con cuatro señales:
 *  1. Persistencia tonal: picos espectrales que se sostienen >70% de la ventana (notas sostenidas).
 *  2. Modulación silábica: la voz tiene energía de envolvente fuerte a 3–6 Hz; la música, no.
 *  3. Continuidad: la música rara vez tiene pausas; la charla sí.
 *  4. Energía alta con VAD bajo.
 * Es débil frente a TV hablada (noticiero): eso lo cubren la Capa 2 (ancla de voz) y la Capa 3.
 */
class HeuristicMusicDetector : MusicClassifier {
    private val fft = Fft(FRAME_SAMPLES)
    private val power = FloatArray(FRAME_SAMPLES / 2 + 1)
    private val tmp = FloatArray(FRAME_SAMPLES)
    private val hann = FloatArray(FRAME_SAMPLES) { (0.5 - 0.5 * cos(2 * PI * it / (FRAME_SAMPLES - 1))).toFloat() }
    private val w = 48
    private val rmsRing = FloatArray(w)
    private val vadRing = FloatArray(w)
    private val peakRing = Array(w) { BooleanArray(power.size) }
    private var idx = 0
    private var filled = 0
    private var sinceEval = 0
    private var last = 0f
    private var noiseFloor = 1e-4f

    override fun onFrame(frame: FloatArray, vadProb: Float): Float {
        var sum = 0.0
        for (s in frame) sum += s * s
        val rms = sqrt(sum / frame.size).toFloat()
        noiseFloor = if (rms < noiseFloor) rms else noiseFloor * 1.0005f + 1e-7f

        for (i in frame.indices) tmp[i] = frame[i] * hann[i]
        fft.power(tmp, FRAME_SAMPLES, power)
        val peaks = peakRing[idx]
        peaks.fill(false)
        var bandMean = 0f
        for (k in 8..128) bandMean += power[k]
        bandMean /= 121f
        for (k in 9..127) {
            if (power[k] > power[k - 1] && power[k] >= power[k + 1] && power[k] > 6f * bandMean) peaks[k] = true
        }
        rmsRing[idx] = rms
        vadRing[idx] = vadProb
        idx = (idx + 1) % w
        if (filled < w) filled++
        if (++sinceEval >= 8 && filled == w) { sinceEval = 0; last = evaluate() }
        return last
    }

    private fun evaluate(): Float {
        val activeFrac = rmsRing.count { it > noiseFloor * 2f }.toFloat() / w
        if (activeFrac < 0.3f) return 0f

        var persistent = 0
        var k = 9
        while (k <= 127) {
            var c = 0
            for (t in 0 until w) { val p = peakRing[t]; if (p[k] || p[k - 1] || p[k + 1]) c++ }
            if (c >= (0.7 * w)) { persistent++; k += 3 } else k++
        }
        val persistenceScore = clamp01(persistent / 3f)

        val env = FloatArray(w) { rmsRing[(idx + it) % w] }
        val mean = env.average().toFloat()
        for (i in env.indices) env[i] -= mean
        val frameRate = SAMPLE_RATE.toDouble() / FRAME_SAMPLES
        fun bandPower(f0: Double, f1: Double): Double {
            var p = 0.0
            var f = f0
            while (f <= f1) {
                var re = 0.0; var im = 0.0
                for (t in 0 until w) {
                    val ph = 2 * PI * f * t / frameRate
                    re += env[t] * cos(ph); im += env[t] * sin(ph)
                }
                p += re * re + im * im
                f += 0.5
            }
            return p
        }
        val ratio = (bandPower(3.0, 6.0) / (bandPower(0.5, 12.0) + 1e-12)).toFloat()
        val modScore = clamp01((0.35f - ratio) / 0.2f)
        val contScore = clamp01((activeFrac - 0.85f) / 0.15f)
        val vadMean = vadRing.average().toFloat()
        val vadScore = if (activeFrac > 0.5f) clamp01((0.6f - vadMean) / 0.4f) else 0f
        return 0.35f * persistenceScore + 0.30f * modScore + 0.20f * contScore + 0.15f * vadScore
    }

    override fun reset() { filled = 0; idx = 0; sinceEval = 0; last = 0f }
    override fun close() {}
}

/** YAMNet (AudioSet, 521 clases, Apache-2.0, ~4 MB) vía MediaPipe. Mucho mejor contra TV/radio. */
class YamnetMusicClassifier(ctx: Context, modelFile: File) : MusicClassifier {
    private val classifier: AudioClassifier
    private val buffer = FloatArray(WINDOW)
    private var filled = 0
    private var last = 0f
    private val format = AudioData.AudioDataFormat.builder().setNumOfChannels(1).setSampleRate(SAMPLE_RATE.toFloat()).build()

    init {
        val mapped = FileInputStream(modelFile).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        val opts = AudioClassifier.AudioClassifierOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(mapped).build())
            .setRunningMode(RunningMode.AUDIO_CLIPS)
            .setMaxResults(10)
            .build()
        classifier = AudioClassifier.createFromOptions(ctx, opts)
    }

    override fun onFrame(frame: FloatArray, vadProb: Float): Float {
        var off = 0
        while (off < frame.size) {
            val n = minOf(frame.size - off, buffer.size - filled)
            System.arraycopy(frame, off, buffer, filled, n)
            filled += n; off += n
            if (filled == buffer.size) {
                last = classify()
                System.arraycopy(buffer, HOP, buffer, 0, buffer.size - HOP)
                filled = buffer.size - HOP
            }
        }
        return last
    }

    private fun classify(): Float {
        val data = AudioData.create(format, buffer.size)
        data.load(buffer)
        val cats = classifier.classify(data).classificationResults().firstOrNull()
            ?.classifications()?.firstOrNull()?.categories() ?: return 0f
        var music = 0f
        var speech = 0f
        for (c in cats) {
            val name = c.categoryName()
            if (name in MEDIA_LABELS) music = maxOf(music, c.score())
            if (name == "Speech" || name == "Conversation") speech = maxOf(speech, c.score())
        }
        // Charla con música de fondo (bar): si domina el habla, se atenúa para no perder la conversación.
        return if (speech > music) music * 0.5f else music
    }

    override fun reset() { filled = 0; last = 0f }
    override fun close() = classifier.close()

    private companion object {
        const val WINDOW = 15_600   // 0.975 s, ventana nativa de YAMNet
        const val HOP = 7_800
        val MEDIA_LABELS = setOf(
            "Music", "Musical instrument", "Singing", "Song", "Television", "Radio",
            "Pop music", "Rock music", "Electronic music", "Hip hop music", "Theme music",
            "Jingle (music)", "Soundtrack music", "Background music", "Video game music"
        )
    }
}
