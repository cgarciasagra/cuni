package com.memoriaos.stt

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.coroutines.resume

/**
 * Las órdenes ("Cuni, ¿qué hora es?") se reconocen con el reconocedor de voz de Google que trae el teléfono
 * (el mismo del dictado del teclado): mucho más preciso en castellano que el Whisper chico, rápido y SIN internet.
 *
 * Se le pasa el MISMO audio que ya grabó Cuni (Android 13+, EXTRA_AUDIO_SOURCE): no compite por el micrófono
 * y no se pierde lo que dijiste antes de que arranque. En teléfonos más viejos, o si falta el idioma, se usa Whisper.
 */
object GoogleStt {
    private const val TAG = "GoogleStt"
    enum class State { UNKNOWN, READY, NEEDS_DOWNLOAD, UNAVAILABLE }

    @Volatile var state = State.UNKNOWN
        private set
    @Volatile var language: String? = null
        private set
    @Volatile var lastError: String? = null
        private set
    private val preferred = listOf("es-AR", "es-419", "es-US", "es-MX", "es-ES", "es")
    /** Palabras que el reconocedor tiene que favorecer (Android 13+). */
    private val bias = arrayListOf("Cuni", "Kuni", "recordame", "acordate", "WhatsApp", "pastilla", "remedio", "charlemos")

    fun supported() = Build.VERSION.SDK_INT >= 33

    /** Averigua (una vez) si el reconocedor sin internet está y con qué idioma. */
    suspend fun prepare(ctx: Context): State {
        if (!supported()) { state = State.UNAVAILABLE; return state }
        if (state == State.READY) return state
        return withContext(Dispatchers.Main) {
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) { state = State.UNAVAILABLE; lastError = "sin reconocedor en el teléfono"; return@withContext state }
            val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            val support: RecognitionSupport? = withTimeoutOrNull(5_000) {
                suspendCancellableCoroutine { cont ->
                    r.checkRecognitionSupport(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), ctx.mainExecutor, object : RecognitionSupportCallback {
                        override fun onSupportResult(s: RecognitionSupport) { if (cont.isActive) cont.resume(s) }
                        override fun onError(error: Int) { lastError = "soporte: error $error"; if (cont.isActive) cont.resume(null) }
                    })
                }
            }
            runCatching { r.destroy() }
            if (support == null) {
                // Algunos teléfonos no informan: se prueba igual con castellano.
                language = "es-AR"; state = State.READY; return@withContext state
            }
            val installed = support.installedOnDeviceLanguages
            val pick = preferred.firstOrNull { p -> installed.any { it.equals(p, true) } }
                ?: installed.firstOrNull { it.startsWith("es", true) }
            if (pick != null) { language = pick; state = State.READY; return@withContext state }
            val downloadable = preferred.firstOrNull { p -> (support.supportedOnDeviceLanguages + support.pendingOnDeviceLanguages).any { it.equals(p, true) } }
                ?: (support.supportedOnDeviceLanguages + support.pendingOnDeviceLanguages).firstOrNull { it.startsWith("es", true) }
            if (downloadable != null) { language = downloadable; state = State.NEEDS_DOWNLOAD; lastError = "falta descargar el castellano"; return@withContext state }
            state = State.UNAVAILABLE; lastError = "el reconocedor no tiene castellano"
            state
        }
    }

    /** Pide al sistema bajar el castellano sin internet (lo hace Google en segundo plano). */
    suspend fun downloadLanguage(ctx: Context): Boolean {
        if (!supported()) return false
        val lang = language ?: "es-AR"
        return withContext(Dispatchers.Main) {
            runCatching {
                val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
                r.triggerModelDownload(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang))
                r.destroy()
                state = State.UNKNOWN
                true
            }.getOrDefault(false)
        }
    }

    /** Texto de la frase, o null si no se pudo (y entonces se usa Whisper). */
    suspend fun transcribe(ctx: Context, pcm16k: FloatArray, timeoutMs: Long = 7_000): String? {
        if (prepare(ctx) != State.READY) return null
        val lang = language ?: return null
        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<String?> { cont ->
                    val pipe = ParcelFileDescriptor.createPipe()
                    val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
                    fun finish(text: String?) {
                        runCatching { r.destroy() }
                        runCatching { pipe[0].close() }
                        if (cont.isActive) cont.resume(text?.trim()?.takeIf { it.isNotEmpty() })
                    }
                    // Sesión "segmentada": el reconocedor NO corta en la primera pausa; entrega cada tramo y avisa al final.
                    // (Sin esto, una pausa después de "Cuni, …" dejaba sólo las primeras palabras.)
                    val parts = ArrayList<String>()
                    r.setRecognitionListener(object : RecognitionListener {
                        override fun onSegmentResults(segmentResults: Bundle) {
                            segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { parts += it.trim() }
                        }
                        override fun onEndOfSegmentedSession() = finish(parts.joinToString(" ").ifBlank { null })
                        override fun onResults(results: Bundle) {
                            val t = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                            finish((parts + listOfNotNull(t)).joinToString(" ").ifBlank { null })
                        }
                        override fun onError(error: Int) {
                            lastError = "reconocer: error $error"
                            // Idioma no instalado: queda marcado para pedir la descarga.
                            if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) state = State.NEEDS_DOWNLOAD
                            finish(null)
                        }
                        override fun onReadyForSpeech(params: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onPartialResults(partialResults: Bundle?) {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                        putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, bias)
                        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4_000L)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4_000L)
                    }
                    runCatching { r.startListening(intent) }.onFailure { lastError = it.message; finish(null); return@suspendCancellableCoroutine }
                    thread(name = "google-stt-feed") {
                        ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                            // 0,3 s de silencio al final: así el reconocedor sabe que terminaste de hablar.
                            val total = pcm16k.size + 4_800
                            val bb = ByteBuffer.allocate(total * 2).order(ByteOrder.LITTLE_ENDIAN)
                            for (s in pcm16k) bb.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                            repeat(4_800) { bb.putShort(0) }
                            runCatching { out.write(bb.array()) }.onFailure { Log.w(TAG, "feed: ${it.message}") }
                        }
                    }
                    cont.invokeOnCancellation { runCatching { r.destroy() } }
                }
            }
        }
    }
}
