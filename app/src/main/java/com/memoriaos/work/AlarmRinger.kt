package com.memoriaos.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import com.memoriaos.data.ActionStatus
import com.memoriaos.graph
import com.memoriaos.ui.LiveWave
import com.memoriaos.ui.theme.Brand
import com.memoriaos.ui.theme.MemorianTheme
import kotlinx.coroutines.runBlocking
import java.util.Locale

/**
 * "Recordame…" con hora = ALARMA de verdad, no una notificación que se puede perder:
 *  - suena con el tono de alarma del teléfono por el canal de alarma (se oye aunque esté en silencio o en
 *    "No molestar", igual que el despertador) y vibra;
 *  - enciende la pantalla (también bloqueada) con el motivo en grande y lo dice en voz alta;
 *  - "Listo" lo da por hecho; "Posponer 10 min" lo reprograma. Si nadie la atiende, a los 5 min se calla y deja
 *    un aviso de "recordatorio sin atender".
 */
class AlarmRingService : Service() {
    private var player: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private val handler = Handler(Looper.getMainLooper())
    private var itemId = -1L
    private var reason = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SILENCE) { stopSelf(); return START_NOT_STICKY }
        val newId = intent?.getLongExtra(EXTRA_ITEM, -1L) ?: -1L
        val newReason = intent?.getStringExtra(EXTRA_TEXT).orEmpty()
        // Dos recordatorios a la misma hora: se dicen los dos, y el primero queda además como aviso para marcarlo.
        if (itemId >= 0 && itemId != newId && player != null) { missedNotice(); reason = "$newReason. Y también: $reason" } else reason = newReason
        itemId = newId
        val n = notification(this, itemId, reason)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIF_ID, n)
        ring()
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ speakReason() }, 2_500)
        handler.postDelayed({ missed() }, MAX_RING_MS)
        return START_NOT_STICKY
    }

    private val alarmAttrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    private fun ring() {
        player?.release()
        louder()
        // Si el tono elegido no se puede abrir, se prueba con los otros: nunca queda muda.
        player = sequenceOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_NOTIFICATION)
            .flatMap { sequenceOf(runCatching { RingtoneManager.getActualDefaultRingtoneUri(this, it) }.getOrNull(), RingtoneManager.getDefaultUri(it)) }
            .filterNotNull().firstNotNullOfOrNull { uri ->
                val p = MediaPlayer()
                runCatching { p.setAudioAttributes(alarmAttrs); p.setDataSource(this, uri); p.isLooping = true; p.prepare(); p.start(); p }
                    .onFailure { p.release() }.getOrNull()
            }
        val vib = getSystemService(Vibrator::class.java)
        runCatching { vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0), alarmAttrs) }
    }

    private var oldVolume = -1
    /** Con el volumen de alarma en cero o muy bajo no se oiría: se sube al 60 % mientras suena y después vuelve como estaba. */
    private fun louder() {
        val am = getSystemService(AudioManager::class.java)
        runCatching {
            val want = (am.getStreamMaxVolume(AudioManager.STREAM_ALARM) * 0.6f).toInt().coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_ALARM)
            if (cur < want) { if (oldVolume < 0) oldVolume = cur; am.setStreamVolume(AudioManager.STREAM_ALARM, want, 0) }
        }
    }

    private var ttsReady = false

    /** Baja el tono, dice el motivo y vuelve a sonar; se repite cada 30 s mientras suena. */
    private fun speakReason() {
        if (reason.isBlank()) return
        if (tts == null) tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) { tts?.language = Locale("es", "AR"); tts?.setAudioAttributes(alarmAttrs); ttsReady = true; say() }
        } else if (ttsReady) say()
        handler.postDelayed({ speakReason() }, 30_000)
    }

    private fun say() {
        player?.setVolume(0.15f, 0.15f)
        tts?.speak("Recordatorio. $reason", TextToSpeech.QUEUE_FLUSH, Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM)
        }, "alarm")
        handler.postDelayed({ player?.setVolume(1f, 1f) }, 4_000)
    }

    private fun missed() {
        // Nadie la atendió: vuelve a sonar a los 10 minutos, hasta 2 veces más.
        val p = getSharedPreferences("alarms", MODE_PRIVATE)
        val n = p.getInt("r$itemId", 0)
        if (n < 2) { p.edit().putInt("r$itemId", n + 1).apply(); ReminderScheduler.scheduleExtra(this, itemId, System.currentTimeMillis() + SNOOZE_MS, "Sigue pendiente") }
        missedNotice()
        stopSelf()
    }

    private fun missedNotice() {
        Notifier.post(this, Notifier.CH_REMINDER, 5_000 + itemId.toInt(), "Recordatorio sin atender", reason, tab = "pendientes",
            action = NotificationCompat.Action(0, "Hecho", PendingIntent.getBroadcast(this, itemId.toInt(),
                Intent(this, ActionDoneReceiver::class.java).putExtra("item", itemId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)))
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.runCatching { stop(); release() }; player = null
        tts?.runCatching { stop(); shutdown() }; tts = null
        runCatching { getSystemService(Vibrator::class.java)?.cancel() }
        if (oldVolume >= 0) runCatching { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, oldVolume, 0) }
        ringingItem = null
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "alarm"
        const val NOTIF_ID = 6_000
        const val EXTRA_ITEM = "item"
        const val EXTRA_TEXT = "text"
        const val ACTION_SILENCE = "com.memoriaos.ALARM_SILENCE"
        const val MAX_RING_MS = 5 * 60_000L
        const val SNOOZE_MS = 10 * 60_000L

        /** Para las pruebas y la pantalla: qué recordatorio está sonando ahora. */
        @Volatile var ringingItem: Long? = null

        fun start(ctx: Context, itemId: Long, text: String) {
            val i = Intent(ctx, AlarmRingService::class.java).putExtra(EXTRA_ITEM, itemId).putExtra(EXTRA_TEXT, text)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            ringingItem = itemId
        }

        fun clearRetries(ctx: Context, id: Long) = ctx.getSharedPreferences("alarms", Context.MODE_PRIVATE).edit().remove("r$id").apply()

        fun silence(ctx: Context) = runCatching { ctx.stopService(Intent(ctx, AlarmRingService::class.java)) }

        fun notification(ctx: Context, itemId: Long, text: String): Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Alarmas de recordatorios", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)   // el sonido lo pone el servicio, por el canal de alarma
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setBypassDnd(true)
            })
            fun pi(action: String, code: Int) = PendingIntent.getBroadcast(ctx, code,
                Intent(ctx, AlarmActionReceiver::class.java).setAction(action).putExtra(EXTRA_ITEM, itemId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val full = PendingIntent.getActivity(ctx, 6_001,
                Intent(ctx, AlarmActivity::class.java).putExtra(EXTRA_ITEM, itemId).putExtra(EXTRA_TEXT, text)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(com.memoriaos.R.drawable.ic_notification)
                .setContentTitle("⏰ Recordatorio")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true)
                .setFullScreenIntent(full, true)
                .setContentIntent(full)
                .addAction(0, "Listo", pi(AlarmActionReceiver.DONE, 6_002))
                .addAction(0, "Posponer 10 min", pi(AlarmActionReceiver.SNOOZE, 6_003))
                .build()
        }

        /** Android 14+: el usuario tiene que permitir "notificaciones de pantalla completa" para que se encienda la pantalla. */
        fun fullScreenAllowed(ctx: Context): Boolean =
            Build.VERSION.SDK_INT < 34 || ctx.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

        fun fullScreenSettingsIntent(ctx: Context): Intent =
            if (Build.VERSION.SDK_INT >= 34) Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, android.net.Uri.parse("package:" + ctx.packageName))
            else Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
    }
}

/** "Listo" / "Posponer 10 min" desde la notificación o la pantalla de alarma. */
class AlarmActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra(AlarmRingService.EXTRA_ITEM, -1L)
        AlarmRingService.silence(ctx)
        if (id < 0) return
        val pending = goAsync()
        Thread {
            runBlocking { act(ctx, id, intent.action == SNOOZE) }
            pending.finish()
        }.start()
    }

    companion object {
        const val DONE = "com.memoriaos.ALARM_DONE"
        const val SNOOZE = "com.memoriaos.ALARM_SNOOZE"

        suspend fun act(ctx: Context, id: Long, snooze: Boolean) {
            val dao = ctx.graph.db.actionItems()
            AlarmRingService.clearRetries(ctx, id)
            ReminderScheduler.cancelExtra(ctx, id)
            if (snooze && dao.byId(id)?.recurrence != null) {
                // Una rutina pospuesta no cambia su horario de todos los días.
                ReminderScheduler.scheduleExtra(ctx, id, System.currentTimeMillis() + AlarmRingService.SNOOZE_MS, "Pospuesto")
            } else if (snooze) {
                val at = System.currentTimeMillis() + AlarmRingService.SNOOZE_MS
                dao.setDue(id, at)
                ReminderScheduler.schedule(ctx, id, at)
            } else ActionItems.markDone(ctx, id)
        }
    }
}

/** Pantalla de alarma: aparece sobre el bloqueo y enciende la pantalla. */
class AlarmActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        val id = intent.getLongExtra(AlarmRingService.EXTRA_ITEM, -1L)
        val text = intent.getStringExtra(AlarmRingService.EXTRA_TEXT).orEmpty()
        val time = java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(java.util.Date())
        fun finishWith(snooze: Boolean) {
            AlarmRingService.silence(this)
            Thread { runBlocking { AlarmActionReceiver.act(applicationContext, id, snooze) } }.start()
            finish()
        }
        setContent {
            MemorianTheme {
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Brand.HeroTop, Brand.HeroBottom))).padding(28.dp)) {
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Text(time, style = MaterialTheme.typography.displayLarge, color = Color.White)
                        Spacer(Modifier.height(8.dp))
                        Text("RECORDATORIO", style = MaterialTheme.typography.labelSmall, color = Brand.Amber)
                        Spacer(Modifier.height(24.dp))
                        LiveWave(active = true, color = Brand.Amber, modifier = Modifier.fillMaxWidth().height(48.dp))
                        Spacer(Modifier.height(24.dp))
                        Text(text, style = MaterialTheme.typography.headlineMedium, color = Color.White, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(48.dp))
                        Button(onClick = { finishWith(false) }, modifier = Modifier.fillMaxWidth().height(60.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Brand.Ink)) {
                            Text("Listo", style = MaterialTheme.typography.titleMedium)
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { finishWith(true) }, modifier = Modifier.fillMaxWidth().height(56.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.14f), contentColor = Color.White)) {
                            Text("Posponer 10 min", style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
            }
        }
    }
}
