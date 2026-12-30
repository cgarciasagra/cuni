package com.memoriaos.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.memoriaos.core.AppSettings
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TTS nativo con compuerta anti-eco:
 *  1. isSpeakingTTS se pone en true ANTES de llamar a speak() (cubre la latencia de arranque del motor).
 *  2. Al terminar (onDone/onStop/onError) se abre un cooldown corto (cola de reverberación): enseguida se vuelve a escuchar, para poder seguir la charla.
 *  3. Mientras isCaptureSuppressed() sea true, AudioFilterPipeline descarta frames y el segmento abierto.
 *  4. El texto hablado se guarda (AppSettings.pushTtsText) para un filtro textual posterior en el worker.
 * Además se pide foco de audio con ducking para bajar música de otras apps mientras habla.
 */
class TtsController(context: Context, private val settings: AppSettings) : TextToSpeech.OnInitListener {
    private val appCtx = context.applicationContext
    private val audioManager = appCtx.getSystemService(AudioManager::class.java)
    private val tts = TextToSpeech(appCtx, this)
    @Volatile private var ready = false
    private val speaking = AtomicBoolean(false)
    @Volatile private var cooldownUntil = 0L
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs).build()

    val isSpeakingTTS: Boolean get() = speaking.get()

    fun isCaptureSuppressed(now: Long = SystemClock.elapsedRealtime()): Boolean =
        speaking.get() || now < cooldownUntil

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val lang = tts.setLanguage(Locale("es", "AR"))
        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.setLanguage(Locale("es"))
        }
        tts.setAudioAttributes(attrs)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { speaking.set(true) }
            override fun onDone(utteranceId: String?) { if (cueAfter) cue(); finished() }
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finished()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished()
            override fun onError(utteranceId: String?, errorCode: Int) = finished()
        })
        ready = true
    }

    @Volatile private var nextCooldown = COOLDOWN_MS

    /** [cooldownMs]: cuánto se ignora el micrófono al terminar. Corto para avisos breves ("Te escucho"), así no se pierde lo que decís enseguida. */
    fun speak(text: String, cooldownMs: Long = COOLDOWN_MS, thenListen: Boolean = false): Boolean {
        if (!ready || text.isBlank()) return false
        nextCooldown = cooldownMs
        lastText = text
        cueAfter = thenListen
        speaking.set(true)
        audioManager.requestAudioFocus(focusRequest)
        settings.pushTtsText(text)
        val rc = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
        if (rc != TextToSpeech.SUCCESS) finished()
        return rc == TextToSpeech.SUCCESS
    }

    // "Tin" bajito al terminar de contestar: avisa que podés seguir hablando sin decir «Cuni». Suena mientras el micrófono todavía está en pausa.
    @Volatile private var cueAfter = false
    private fun cue() {
        cueAfter = false
        runCatching {
            val rate = 22_050; val n = rate * 14 / 100
            val pcm = ShortArray(n) { i ->
                val t = i / rate.toDouble(); val fade = minOf(1.0, i / 150.0) * (1.0 - i / n.toDouble()).let { it * it }
                ((kotlin.math.sin(2 * Math.PI * 988 * t) + 0.4 * kotlin.math.sin(2 * Math.PI * 1_976 * t)) * fade * 5_000).toInt().toShort()
            }
            val track = android.media.AudioTrack(attrs, android.media.AudioFormat.Builder().setSampleRate(rate)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build(),
                n * 2, android.media.AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE)
            track.write(pcm, 0, n); track.play()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ runCatching { track.release() } }, 700)
        }
    }

    /** Lo último que dijo. */
    @Volatile var lastText = ""
        private set

    fun stop() { tts.stop(); finished() }

    val isReady: Boolean get() = ready
    val isSpeaking: Boolean get() = speaking.get()

    /** Para la guía por voz: espera a que el motor esté listo, habla y vuelve cuando terminó (o se cortó). */
    suspend fun speakAndWait(text: String, maxWaitReadyMs: Long = 6_000): Boolean {
        var waited = 0L
        while (!ready && waited < maxWaitReadyMs) { kotlinx.coroutines.delay(200); waited += 200 }
        if (!speak(text)) return false
        kotlinx.coroutines.delay(300)
        while (speaking.get()) kotlinx.coroutines.delay(150)
        return true
    }

    /** Cuándo terminó de hablar por última vez (reloj de pared): para seguir la charla sin repetir «Cuni». */
    @Volatile var lastFinishedWall = 0L
        private set

    private fun finished() {
        lastFinishedWall = System.currentTimeMillis()
        cooldownUntil = SystemClock.elapsedRealtime() + nextCooldown
        nextCooldown = COOLDOWN_MS
        speaking.set(false)
        audioManager.abandonAudioFocusRequest(focusRequest)
    }

    companion object { const val COOLDOWN_MS = 600L }
}
