package com.memoriaos.stt

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import com.memoriaos.core.AppSettings
import com.memoriaos.core.DeviceProfile
import com.memoriaos.core.ModelStore
import com.memoriaos.core.SecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.coroutines.resume

interface SpeechToText : AutoCloseable {
    val name: String
    suspend fun transcribe(pcm16k: FloatArray): String
}

object WhisperNative {
    init { System.loadLibrary("whisper_jni") }
    @JvmStatic external fun nativeInit(modelPath: String): Long
    @JvmStatic external fun nativeTranscribe(handle: Long, samples: FloatArray, language: String, threads: Int): ByteArray
    @JvmStatic external fun nativeTranscribeTimed(handle: Long, samples: FloatArray, language: String, threads: Int, audioCtx: Int, prompt: String?): ByteArray
    @JvmStatic external fun nativeFree(handle: Long)
}

/** whisper.cpp local (MIT). Un contexto por worker; se libera al terminar para devolver ~150–400 MB de RAM. */
class WhisperCppStt private constructor(private var handle: Long, private val threads: Int, model: File) : SpeechToText {
    override val name = "whisper.cpp/${model.name}"
    /** true = charlas (calidad). El detector de órdenes lo pone en false (rapidez). */
    @Volatile var quality: Boolean = true

    override suspend fun transcribe(pcm16k: FloatArray): String = withContext(Dispatchers.Default) {
        if (pcm16k.size < 8_000) return@withContext ""          // <0.5 s: Whisper alucina con clips mínimos
        val text = String(WhisperNative.nativeTranscribe(handle, pcm16k, "es", threads), Charsets.UTF_8).trim()
        if (isHallucination(text)) "" else text
    }

    override fun close() { if (handle != 0L) { WhisperNative.nativeFree(handle); handle = 0L } }

    /**
     * Varias frases en UNA pasada: se concatenan (con 0,4 s de silencio entre medio), Whisper devuelve cada
     * segmento con su tiempo y el texto vuelve a la frase que corresponde según dónde cae. Whisper procesa
     * siempre una ventana de 30 s, así que mandar frases sueltas multiplicaba el tiempo.
     */
    suspend fun transcribeBatch(items: List<FloatArray>, prompt: String? = null): List<String> = withContext(Dispatchers.Default) {
        if (items.isEmpty()) return@withContext emptyList()
        val gap = 6_400
        val total = items.sumOf { it.size } + gap * (items.size - 1)
        val joined = FloatArray(total)
        val starts = IntArray(items.size)
        var pos = 0
        items.forEachIndexed { i, it -> starts[i] = pos; System.arraycopy(it, 0, joined, pos, it.size); pos += it.size + gap }
        val seconds = total / 16_000.0
        // Ventana del encoder a medida en audio corto (50 posiciones por segundo + margen); 0 = completa (30 s).
        // Nunca menos de 512 (~10 s): por debajo Whisper empieza a repetir y deformar palabras (medido).
        // Charlas: modo calidad (-1). Órdenes por Whisper (sólo si no hay reconocedor de Google): rápido.
        val audioCtx = if (quality) -1 else if (seconds < 20) minOf(1500, maxOf(512, (seconds * 50).toInt() + 128)) else 0
        val raw = String(WhisperNative.nativeTranscribeTimed(handle, joined, "es", threads, audioCtx, prompt), Charsets.UTF_8)
        val texts = Array(items.size) { StringBuilder() }
        for (line in raw.lines()) {
            val parts = line.split('\t', limit = 3)
            if (parts.size < 3) continue
            val t0 = parts[0].toLongOrNull() ?: continue
            val t1 = parts[1].toLongOrNull() ?: continue
            val mid = ((t0 + t1) / 2.0 * 160).toInt()                 // centésimas de segundo -> muestras
            val idx = starts.indices.lastOrNull { starts[it] <= mid } ?: 0
            texts[idx].append(parts[2].trim()).append(' ')
        }
        texts.map { it.toString().trim().let { t -> if (isHallucination(t)) "" else t } }
    }

    companion object {
        fun load(model: File, threads: Int): WhisperCppStt? {
            val h = runCatching { WhisperNative.nativeInit(model.absolutePath) }.getOrDefault(0L)
            return if (h == 0L) null else WhisperCppStt(h, threads, model)
        }

        // Alucinaciones típicas de Whisper en silencio/ruido (entrenado con subtítulos de YouTube).
        private val junk = listOf("subtítulos realizados por", "suscríbete", "gracias por ver", "amara.org", "subtitulado por")
        fun isHallucination(t: String): Boolean {
            val l = t.lowercase()
            if (junk.any { l.contains(it) }) return true
            val words = l.split(Regex("\\s+")).filter { it.isNotBlank() }
            return words.size >= 6 && words.toSet().size <= 2     // "gracias gracias gracias…"
        }
    }
}

/**
 * Fallback: reconocedor on-device del sistema alimentado por archivo (Android 13+, EXTRA_AUDIO_SOURCE).
 * Limitaciones reales: no todos los OEM lo soportan, calidad variable, debe correr en main thread.
 */
@RequiresApi(33)
class SystemSpeechRecognizerStt(private val ctx: Context) : SpeechToText {
    override val name = "android-on-device"

    override suspend fun transcribe(pcm16k: FloatArray): String = withContext(Dispatchers.Main) {
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) return@withContext ""
        suspendCancellableCoroutine { cont ->
            val pipe = ParcelFileDescriptor.createPipe()
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            val parts = StringBuilder()
            fun finish() {
                runCatching { recognizer.destroy() }
                runCatching { pipe[0].close() }
                if (cont.isActive) cont.resume(parts.toString().trim())
            }
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onSegmentResults(segmentResults: Bundle) {
                    segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { parts.append(it).append(' ') }
                }
                override fun onEndOfSegmentedSession() = finish()
                override fun onResults(results: Bundle) {
                    results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { parts.append(it) }
                    finish()
                }
                override fun onError(error: Int) = finish()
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
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-AR")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
            recognizer.startListening(intent)
            thread(name = "stt-feeder") {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                    val bb = ByteBuffer.allocate(pcm16k.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (s in pcm16k) bb.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                    runCatching { out.write(bb.array()) }
                }
            }
            cont.invokeOnCancellation { runCatching { recognizer.destroy() } }
        }
    }

    override fun close() {}
}

object SttFactory {
    /** Sólo el teléfono: whisper.cpp local y, si no hay, el reconocedor del sistema. */
    fun createLocal(ctx: Context, profile: DeviceProfile, models: ModelStore): SpeechToText? {
        profile.whisperModel(models)?.let { m -> WhisperCppStt.load(m, profile.sttThreads)?.let { return it } }
        if (Build.VERSION.SDK_INT >= 33) return SystemSpeechRecognizerStt(ctx)
        return null
    }

    fun cloudflareReady(settings: AppSettings, secrets: SecretStore) =
        settings.sttEngine == "CLOUD" && settings.cloudflareAccountId.isNotBlank() && secrets.has(TOKEN_KEY)

    /** Hay clave de Groq y no está en pausa por falta de cupo. */
    fun groqReady(settings: AppSettings, secrets: SecretStore, now: Long = System.currentTimeMillis()) =
        settings.sttEngine == "CLOUD" && secrets.has(GROQ_KEY) && now >= settings.groqBlockedUntil

    /** ¿Hay algún servicio de internet para transcribir charlas? */
    fun cloudConfigured(settings: AppSettings, secrets: SecretStore) =
        groqReady(settings, secrets) || cloudflareReady(settings, secrets)

    fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** Los servicios de internet cargados, en orden: Groq y después Cloudflare. */
    fun cloudSteps(settings: AppSettings, secrets: SecretStore): List<CloudStep> = buildList {
        if (groqReady(settings, secrets)) secrets.get(GROQ_KEY)?.let {
            add(CloudStep("groq", "Groq", GroqStt(it, onQuota = settings::setGroqRequests)))
        }
        if (cloudflareReady(settings, secrets)) secrets.get(TOKEN_KEY)?.let {
            add(CloudStep("cloudflare", "Cloudflare", CloudflareStt(settings.cloudflareAccountId, it)))
        }
    }

    /** La cadena completa, con los avisos y los minutos usados anotados en Ajustes. */
    fun hybrid(settings: AppSettings, steps: List<CloudStep>, localFactory: () -> SpeechToText?) = HybridStt(steps, localFactory,
        onCloudError = { engine, e ->
            if (engine == "groq") settings.noteGroqError(e.message, e.quota, e.retryAfterSec) else settings.lastCloudError = e.message
        },
        onUsage = { engine, sec ->
            if (engine == "groq") { settings.addGroqMinutes(sec / 60.0); settings.lastGroqError = null }
            else settings.addCloudMinutes(sec / 60.0)
        })

    /** Groq y Cloudflare primero (si están configurados y hay internet), con el teléfono de respaldo. */
    fun create(ctx: Context, profile: DeviceProfile, models: ModelStore, settings: AppSettings, secrets: SecretStore): HybridStt? {
        val steps = if (cloudConfigured(settings, secrets) && online(ctx)) cloudSteps(settings, secrets) else emptyList()
        if (steps.isEmpty() && profile.whisperModel(models) == null && Build.VERSION.SDK_INT < 33) return null
        return hybrid(settings, steps) { createLocal(ctx, profile, models) }
    }

    const val TOKEN_KEY = "cloudflare_token"
    const val GROQ_KEY = "groq_api_key"
}
