package com.memoriaos.ui

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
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

    /** El mismo oído que la escucha continua: cuándo terminaste de hablar ([com.memoriaos.audio.TurnDetector]) y qué dijiste ([com.memoriaos.stt.Understanding]). */
    private val understanding by lazy { com.memoriaos.stt.Understanding(this) }

    /** [following]: Cuni ya contestó y te sigue escuchando por si querés agregar algo; si no decís nada, no insiste. */
    private fun start(following: Boolean = false) {
        if (recording != null || isFinishing) return
        status.value = if (following) "Te sigo escuchando…" else "Te escucho…"
        recording = thread(name = "cuni-boton") {
            val turn = recordTurn()
            runOnUiThread { recording = null; level.value = 0f }
            if (turn == null) { runOnUiThread { if (following) status.value = "Cuni" else retry() }; return@thread }
            runOnUiThread { status.value = "Pensando…" }
            val got = kotlinx.coroutines.runBlocking { runCatching { understanding.hear(turn.samples, turn.lengthMs, com.memoriaos.stt.Understanding.Care.TALKING) }.getOrNull() }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (got == null) { if (following) status.value = "Cuni" else retry() }
                else { com.memoriaos.query.HeardAs.set(got.text, got.others, addressed = true); deliver(got.text) }
            }
        }
    }

    /** Lo que digas hasta que te quedes 1,1 s en silencio. null si no hablaste en 8 s o no hubo micrófono. */
    private fun recordTurn(): com.memoriaos.audio.Turn? {
        val rate = com.memoriaos.audio.SAMPLE_RATE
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
        val g = graph
        val vad = runCatching { g.models.installBundled(); com.memoriaos.audio.SileroVad(g.ortEnv, g.models.sileroVad) }.getOrNull()
        val turns = com.memoriaos.audio.TurnDetector(endMs = 1_100)
        val shorts = ShortArray(com.memoriaos.audio.FRAME_SAMPLES); val frame = FloatArray(shorts.size)
        var ms = 0L; var tick = 0
        try {
            while (!isFinishing && (ms < 8_000 || turns.speaking || turns.open) && ms < 25_000) {
                var off = 0
                while (off < shorts.size) { val n = r.read(shorts, off, shorts.size - off); if (n < 0) return null; off += n }
                var sum = 0.0
                for (i in shorts.indices) { frame[i] = shorts[i] / 32768f; sum += frame[i] * frame[i].toDouble() }
                ms += com.memoriaos.audio.FRAME_MS
                val rms = kotlin.math.sqrt(sum / shorts.size).toFloat()
                if (tick++ % 2 == 0) runOnUiThread { level.value = (rms * 8f).coerceIn(0f, 1f) }
                val speech = vad?.probability(frame) ?: if (rms > 0.02f) 1f else 0f
                (turns.onFrame(frame, speech, 0f, ms) as? com.memoriaos.audio.TurnDetector.Event.End)?.let { return it.turn }
            }
        } finally { runCatching { r.stop() }; r.release(); vad?.close() }
        return null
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
        if (com.memoriaos.query.VoiceAssistant.closes(text)) {
            heard.value = "«$text»"; status.value = "Cuni"; answer.value = "¡De nada!"; graph.tts.speak("De nada.")
            window.decorView.postDelayed({ if (!isFinishing) finishQuietly() }, 1_800)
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
            // Te sigue escuchando sola: no hace falta tocar nada para seguir la charla.
            else if (com.memoriaos.work.TalkRecorder.starting) finishQuietly()   // el micrófono es para la grabación
            else if (!isFinishing) { kotlinx.coroutines.delay(350); heard.value = ""; retried = false; start(following = true) }
        }
    }

    private fun finishQuietly() {
        finish()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) { MemoryForegroundService.resumeAfterListening(); if (!isFinishing) finish() }
    }

    override fun onDestroy() {
        understanding.close()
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
