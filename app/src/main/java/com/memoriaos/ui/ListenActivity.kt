package com.memoriaos.ui

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.memoriaos.graph
import kotlin.concurrent.thread
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import com.memoriaos.ui.theme.MemorianTheme
import com.memoriaos.service.MemoryForegroundService

/**
 * "Hablar con Cuni": se toca (ajustes rápidos, Inicio o el ícono largo de la app), se habla y lo entiende el
 * reconocedor de Google del teléfono. No hace falta decir «Cuni»: la entrada que nunca falla.
 * Mientras escucha, la escucha continua de Cuni se pausa para no pelear por el micrófono.
 */
class ListenActivity : ComponentActivity() {
    private val heard = mutableStateOf("")
    private val status = mutableStateOf("Te escucho…")
    private val level = mutableStateOf(0f)
    private val answer = mutableStateOf<String?>(null)
    private var recognizer: SpeechRecognizer? = null
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MemorianTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background.copy(alpha = 0.97f)) {
                    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        // Arriba, lo que se desliza (respuestas largas); abajo, los botones SIEMPRE a la vista.
                        val scroll = androidx.compose.foundation.rememberScrollState()
                        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = if (answer.value == null) Arrangement.Center else Arrangement.Top) {
                            val pulse by rememberInfiniteTransition(label = "p").animateFloat(1f, 1.15f,
                                infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "s")
                            val big = answer.value == null
                            Spacer(Modifier.height(if (big) 0.dp else 8.dp))
                            Box(Modifier.size(if (big) 150.dp else 72.dp).scale(if (recording != null) pulse + level.value * 0.15f else 1f)
                                .background(MaterialTheme.colorScheme.primary, CircleShape), contentAlignment = Alignment.Center) {
                                Icon(androidx.compose.ui.res.painterResource(com.memoriaos.R.drawable.ic_mic), null, Modifier.size(if (big) 72.dp else 36.dp), tint = MaterialTheme.colorScheme.onPrimary)
                            }
                            Spacer(Modifier.height(16.dp))
                            Text(status.value, fontSize = if (big) 30.sp else 22.sp, textAlign = TextAlign.Center, style = MaterialTheme.typography.headlineMedium)
                            Spacer(Modifier.height(10.dp))
                            Text(heard.value.ifBlank { "Decime lo que necesites.\nPor ejemplo: «¿Tomé la pastilla?»" }, fontSize = 20.sp,
                                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth())
                            answer.value?.let { a ->
                                Spacer(Modifier.height(16.dp))
                                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp)) {
                                    Text(a, fontSize = 23.sp, lineHeight = 31.sp, modifier = Modifier.padding(22.dp), textAlign = TextAlign.Start)
                                }
                                Spacer(Modifier.height(12.dp))
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        if (answer.value != null) {
                            androidx.compose.material3.Button(onClick = { askAgain() },
                                modifier = Modifier.fillMaxWidth().height(64.dp)) { Text("Preguntar otra cosa", fontSize = 20.sp) }
                            TextButton(onClick = { finishQuietly() }) { Text("Listo", fontSize = 20.sp) }
                        } else TextButton(onClick = { finishQuietly() }) { Text("Cancelar", fontSize = 20.sp) }
                    }
                }
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.value = "Falta el permiso del micrófono"; return
        }
        // Libera el micrófono de la escucha continua y arranca.
        MemoryForegroundService.pauseForListening()
        window.decorView.postDelayed({ start() }, 450)
    }

    @Volatile private var recording: Thread? = null

    private fun askAgain() { graph.tts.stop(); answer.value = null; heard.value = ""; retried = false; status.value = "Te escucho…"; start() }

    /**
     * Graba tu voz con el micrófono de Cuni (sin depender del reconocedor del sistema, que en algunos teléfonos falla
     * apenas arranca) y la reconoce con lo mejor disponible: Cloudflare (Whisper grande) → Google del teléfono → Whisper.
     */
    private fun start() {
        if (recording != null) return
        status.value = "Te escucho…"
        recording = thread(name = "cuni-boton") {
            val pcm = recordUntilSilence()
            runOnUiThread { recording = null; level.value = 0f }
            if (pcm == null) { runOnUiThread { retry() }; return@thread }
            runOnUiThread { status.value = "Pensando…" }
            val text = kotlinx.coroutines.runBlocking { transcribe(pcm) }
            runOnUiThread {
                if (text.isNullOrBlank()) retry() else deliver(text)
            }
        }
    }

    /** Hasta 1,2 s de silencio después de hablar (o 12 s como máximo). null si no habló o no hubo micrófono. */
    private fun recordUntilSilence(): FloatArray? {
        val rate = 16_000
        val minBuf = android.media.AudioRecord.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        var rec: android.media.AudioRecord? = null
        // El micrófono puede tardar un instante en liberarse de la escucha continua: se reintenta.
        repeat(6) {
            if (rec == null) runCatching {
                @Suppress("MissingPermission")
                val r = android.media.AudioRecord(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                    android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate))
                if (r.state == android.media.AudioRecord.STATE_INITIALIZED) { r.startRecording(); rec = r } else { r.release(); Thread.sleep(250) }
            }.onFailure { Thread.sleep(250) }
        }
        val r = rec ?: run { runOnUiThread { status.value = "No pude usar el micrófono" }; return null }
        val frame = ShortArray(320)   // 20 ms
        val out = ArrayList<Short>(rate * 12)
        var noise = 0f; var frames = 0; var spoke = false; var silentMs = 0; var totalMs = 0
        try {
            while (!isFinishing && totalMs < 12_000) {
                val n = r.read(frame, 0, frame.size)
                if (n <= 0) continue
                var sum = 0.0
                for (k in 0 until n) { sum += frame[k] * frame[k].toDouble() }
                val rms = kotlin.math.sqrt(sum / n).toFloat()
                frames++; totalMs += 20
                if (frames <= 10) { noise = (noise * (frames - 1) + rms) / frames; continue }   // 200 ms para medir el ruido
                val speech = rms > maxOf(noise * 2.8f, 350f)
                runOnUiThread { level.value = (rms / 4000f).coerceIn(0f, 1f) }
                if (speech) { spoke = true; silentMs = 0 } else if (spoke) silentMs += 20
                if (spoke) for (k in 0 until n) out += frame[k]
                if (!spoke && totalMs > 7_000) break          // no dijo nada
                if (spoke && silentMs >= 1_200) break         // terminó de hablar
                if (!spoke) noise = noise * 0.95f + rms * 0.05f
            }
        } finally { runCatching { r.stop() }; r.release() }
        if (!spoke || out.size < rate / 3) return null
        return FloatArray(out.size) { out[it] / 32768f }
    }

    private suspend fun transcribe(pcm: FloatArray): String? {
        val g = graph
        val audio = com.memoriaos.service.VoiceCommandDetector.normalizeGain(pcm)
        // Google (en el teléfono) y Cloudflare a la vez: si la nube no llega en 3,5 s, vale lo que entendió Google.
        val google = lifecycleScope.async { runCatching { com.memoriaos.stt.GoogleStt.transcribe(this@ListenActivity, audio) }.getOrNull() }
        com.memoriaos.query.Gemini.warm(this)
        val online = com.memoriaos.stt.SttFactory.online(this)
        if (online && g.settings.cloudflareAccountId.isNotBlank()) {
            g.secrets.get(com.memoriaos.stt.SttFactory.TOKEN_KEY)?.let { token ->
                runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(if (com.memoriaos.stt.GoogleStt.usable()) 3_500 else 9_000) {
                        com.memoriaos.stt.CloudflareStt(g.settings.cloudflareAccountId, token, com.memoriaos.service.VoiceCommandDetector.CLOUD_PROMPT, 9_000).transcribe(audio)
                    }
                }.getOrNull()?.trim()?.takeIf { it.isNotBlank() && !com.memoriaos.nlp.VoiceCommands.looksLikePromptEcho(it) &&
                    com.memoriaos.nlp.VoiceCommands.plausible(it, audio.size / 16L) }?.let { google.cancel(); return it }
            }
        }
        google.await()?.let { return it }
        return runCatching {
            com.memoriaos.stt.SttFactory.create(this, g.profile, g.models, g.settings, g.secrets)?.transcribe(audio)?.trim()
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private var retried = false
    private fun retry() {
        if (retried) { status.value = "No te escuché. Tocá de nuevo cuando quieras."; graph.tts.speak("No te escuché bien. Tocá de nuevo cuando quieras."); return }
        retried = true
        status.value = "No te escuché bien, ¿me lo repetís?"
        graph.tts.speak("No te escuché bien, ¿me lo repetís?")
        window.decorView.postDelayed({ start() }, 2_600)
    }

    /** Se responde acá mismo, en grande y en voz alta. Sólo un mensaje de WhatsApp/mail necesita abrir la app. */
    private fun deliver(text: String) {
        // Dijiste sólo «Cuni»: te sigo escuchando.
        if (com.memoriaos.nlp.VoiceCommands.isOnlyWake(text)) {
            status.value = "Te escucho, decime."
            graph.tts.speak("Te escucho, decime.")
            window.decorView.postDelayed({ start() }, 2_200)
            return
        }
        done = true
        heard.value = "«$text»"
        status.value = "Pensando…"
        val started = System.currentTimeMillis()
        lifecycleScope.launch {
            val r = com.memoriaos.query.AskRouter.handle(this@ListenActivity, text)
            com.memoriaos.service.CommandLog.add(com.memoriaos.service.CommandLog.Entry(0, System.currentTimeMillis(), 0, 1f, true, text,
                "Botón «Hablar con Cuni»", 0, answer = r.text, totalMs = System.currentTimeMillis() - started, endedAtWall = started))
            if (r.needsApp) {
                startActivity(Intent(this@ListenActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(MainActivity.EXTRA_ASK, text))
                finishQuietly(); return@launch
            }
            status.value = "Cuni"
            answer.value = r.text
            if (r.speak && !graph.tts.speakAndWait(r.text)) status.value = "No pude hablar: revisá el volumen del teléfono"
            // Si Cuni te hizo una pregunta, te escucha de nuevo sola (como el asistente de Google): no hace falta tocar nada.
            else if (r.text.trimEnd().endsWith("?") && !isFinishing) { kotlinx.coroutines.delay(400); heard.value = ""; retried = false; status.value = "Te escucho…"; start() }
        }
    }

    private fun finishQuietly() {
        recognizer?.destroy(); recognizer = null
        finish()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) { MemoryForegroundService.resumeAfterListening(); if (!isFinishing) finish() }
    }

    override fun onDestroy() {
        recognizer?.destroy(); recognizer = null
        MemoryForegroundService.resumeAfterListening()
        super.onDestroy()
    }
}

/** Botón en los ajustes rápidos (la barra que se baja desde arriba): "Hablar con Cuni". */
class TalkTileService : TileService() {
    override fun onClick() {
        super.onClick()
        val i = Intent(this, ListenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") startActivityAndCollapse(i)
        }
    }
}
