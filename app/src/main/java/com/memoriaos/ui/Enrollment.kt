package com.memoriaos.ui

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.service.quicksettings.TileService
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import com.memoriaos.audio.FRAME_SAMPLES
import com.memoriaos.audio.OwnerVoiceAnchor
import com.memoriaos.audio.SAMPLE_RATE
import com.memoriaos.audio.SileroVad
import com.memoriaos.audio.SpeakerEmbedder
import com.memoriaos.graph
import com.memoriaos.service.MemoryForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Enrolamiento del OWNER_VOICE_ANCHOR: hasta 75 s de grabación, se conservan sólo frames con voz (VAD)
 * hasta juntar 45 s; mínimo aceptable 30 s. Se suspende la captura ambiental mientras tanto.
 * El audio del enrolamiento NO se guarda: sólo queda el vector (256 floats) en almacenamiento interno.
 */
object EnrollmentRecorder {
    const val READING_TEXT = "Leé en voz alta, con tu tono normal: \"Hoy es un buen día para ordenar ideas. " +
        "Mañana tengo que llamar a mi hermana y pasar por el banco. El fin de semana quiero cocinar algo rico " +
        "y salir a caminar. Me acuerdo de cuando era chico y jugábamos en la vereda hasta tarde.\" " +
        "Después seguí contando cualquier cosa de tu semana hasta que termine."

    @SuppressLint("MissingPermission")
    suspend fun enroll(ctx: Context, onProgress: (Float) -> Unit): Result<Float> = withContext(Dispatchers.Default) {
        val g = ctx.graph
        g.models.installBundled()   // por si es el primer arranque y todavía se están copiando
        MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_SUSPEND)
        runCatching {
            val vad = SileroVad(g.ortEnv, g.models.sileroVad)
            val target = 45 * SAMPLE_RATE
            val speech = FloatArray(target)
            var have = 0
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, SAMPLE_RATE * 4)
            val shorts = ShortArray(FRAME_SAMPLES)
            val frame = FloatArray(FRAME_SAMPLES)
            val deadline = System.currentTimeMillis() + 75_000
            try {
                rec.startRecording()
                while (have < target && System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
                    var off = 0
                    while (off < FRAME_SAMPLES) { val n = rec.read(shorts, off, FRAME_SAMPLES - off); if (n < 0) error("mic $n"); off += n }
                    for (i in 0 until FRAME_SAMPLES) frame[i] = shorts[i] / 32768f
                    if (vad.probability(frame) >= 0.6f) {
                        val n = minOf(FRAME_SAMPLES, target - have)
                        System.arraycopy(frame, 0, speech, have, n); have += n
                        onProgress(have.toFloat() / target)
                    }
                }
            } finally { runCatching { rec.stop() }; rec.release(); vad.close() }
            require(have >= 30 * SAMPLE_RATE) { "Sólo se captaron ${have / SAMPLE_RATE} s de voz. Repetí en un lugar silencioso." }
            val anchor = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding).use { OwnerVoiceAnchor.enroll(it, speech.copyOf(have)) }
            anchor.save(g.models.ownerAnchor)
            g.episodes.ensureOwner().let { id ->
                g.db.persons().byId(id)?.let { g.db.persons().update(it.copy(voiceEmbeddingRef = g.models.ownerAnchor.absolutePath)) }
            }
            anchor.threshold
        }.also { MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_UNSUSPEND) }
    }
}

/** Tile de Ajustes rápidos: abre la app directo en dictado de nota rápida. */
class QuickNoteTileService : TileService() {
    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        val intent = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_QUICK_NOTE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 7, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
