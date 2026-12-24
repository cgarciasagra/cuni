package com.memoriaos.work

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.memoriaos.graph
import com.memoriaos.ui.MainActivity

/**
 * Barra de progreso en la notificación mientras se transcribe una charla: "62 % · falta ~40 s".
 * Silenciosa, se actualiza como mucho cada 1,5 s y desaparece sola al terminar.
 */
class ProgressNotice(private val ctx: Context, private val episodeId: Long, private val startedAt: Long) {
    private var lastPost = 0L

    fun update(doneSec: Double, totalSec: Double, engine: String, finishing: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!finishing && now - lastPost < 1_500) return
        lastPost = now
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Progreso de transcripción", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false); setSound(null, null); enableVibration(false)
        })
        val pct = if (totalSec <= 0) 0 else ((doneSec / totalSec) * 100).toInt().coerceIn(0, 100)
        val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(startedAt))
        val text = if (finishing) "Armando resumen y pendientes…"
            else "$pct % · ${etaText(ctx.graph.settings.etaSeconds(totalSec - doneSec, engine))}"
        val open = PendingIntent.getActivity(ctx, 9_000, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(com.memoriaos.R.drawable.ic_notification)
            .setContentTitle("Transcribiendo tu charla de las $time")
            .setContentText(text)
            .setProgress(100, pct, finishing)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setContentIntent(open)
            .build()
        nm.notify(id(episodeId), n)
    }

    companion object {
        const val CHANNEL = "progress"
        fun id(episodeId: Long) = 7_000 + (episodeId % 1_000).toInt()
        fun clear(ctx: Context, episodeId: Long) = ctx.getSystemService(NotificationManager::class.java).cancel(id(episodeId))

        /** "falta ~40 s", "falta ~3 min". */
        fun etaText(sec: Int): String = when {
            sec <= 5 -> "casi listo"
            sec < 60 -> "falta ~${(sec + 4) / 5 * 5} s"
            sec < 3600 -> "falta ~${(sec + 30) / 60} min"
            else -> "falta ~${sec / 3600} h ${(sec % 3600) / 60} min"
        }
    }
}
