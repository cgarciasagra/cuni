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
import androidx.lifecycle.lifecycleScope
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
                    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        val pulse by rememberInfiniteTransition(label = "p").animateFloat(1f, 1.15f,
                            infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "s")
                        Box(Modifier.size(150.dp).scale(pulse + level.value * 0.15f).background(MaterialTheme.colorScheme.primary, CircleShape),
                            contentAlignment = Alignment.Center) {
                            Icon(androidx.compose.ui.res.painterResource(com.memoriaos.R.drawable.ic_mic), null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.onPrimary)
                        }
                        Spacer(Modifier.height(28.dp))
                        Text(status.value, fontSize = 30.sp, textAlign = TextAlign.Center, style = MaterialTheme.typography.headlineMedium)
                        Spacer(Modifier.height(16.dp))
                        Text(heard.value.ifBlank { "Decime lo que necesites.\nPor ejemplo: «¿Tomé la pastilla?»" }, fontSize = 22.sp,
                            textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth())
                        answer.value?.let { a ->
                            Spacer(Modifier.height(24.dp))
                            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp)) {
                                Text(a, fontSize = 24.sp, lineHeight = 32.sp, modifier = Modifier.padding(24.dp), textAlign = TextAlign.Center)
                            }
                        }
                        Spacer(Modifier.height(36.dp))
                        if (answer.value != null) {
                            androidx.compose.material3.Button(onClick = { answer.value = null; heard.value = ""; retried = false; status.value = "Te escucho…"; start() },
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
        runCatching { startService(Intent(this, MemoryForegroundService::class.java).setAction(MemoryForegroundService.ACTION_SUSPEND)) }
        window.decorView.postDelayed({ start() }, 350)
    }

    private fun start() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            status.value = "Este teléfono no tiene reconocedor de voz. Escribí tu pregunta en Inicio."; return
        }
        val r = SpeechRecognizer.createSpeechRecognizer(this).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { status.value = "Te escucho…" }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { level.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { status.value = "Pensando…" }
            override fun onPartialResults(partial: Bundle) {
                partial.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { heard.value = it }
            }
            override fun onResults(results: Bundle) {
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isBlank()) { retry(); return }
                deliver(text)
            }
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) retry()
                else { status.value = "No pude escucharte. Probá de nuevo."; graph.tts.speak("No pude escucharte. Probá de nuevo.") }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-AR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
            if (Build.VERSION.SDK_INT >= 33) putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, arrayListOf("Cuni", "recordame", "pastilla", "WhatsApp"))
        })
    }

    private var retried = false
    private fun retry() {
        if (retried) { status.value = "No te escuché. Tocá de nuevo cuando quieras."; graph.tts.speak("No te escuché bien. Tocá de nuevo cuando quieras."); return }
        retried = true
        status.value = "No te escuché bien, ¿me lo repetís?"
        graph.tts.speak("No te escuché bien, ¿me lo repetís?")
        recognizer?.destroy(); recognizer = null
        window.decorView.postDelayed({ start() }, 2_400)
    }

    /** Se responde acá mismo, en grande y en voz alta. Sólo un mensaje de WhatsApp/mail necesita abrir la app. */
    private fun deliver(text: String) {
        done = true
        heard.value = "«$text»"
        status.value = "Pensando…"
        recognizer?.destroy(); recognizer = null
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
        }
    }

    private fun finishQuietly() {
        recognizer?.destroy(); recognizer = null
        finish()
    }

    override fun onDestroy() {
        recognizer?.destroy(); recognizer = null
        runCatching { startService(Intent(this, MemoryForegroundService::class.java).setAction(MemoryForegroundService.ACTION_UNSUSPEND)) }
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
