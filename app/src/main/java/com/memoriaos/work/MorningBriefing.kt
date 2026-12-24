package com.memoriaos.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.memoriaos.graph
import com.memoriaos.query.MorningBrief
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * "Tu día" cada mañana a la hora elegida: hora, clima, rutinas, pendientes, a quién ves y qué preguntarle.
 * Llega como notificación con botón "Escuchar" (no habla sola a las 8 de la mañana sin que lo pidas).
 */
object MorningBriefing {
    private const val REQ = 7_700
    const val NOTIF_ID = 7_701

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(ctx, REQ, Intent(ctx, MorningBriefReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val minute = ctx.graph.settings.morningBriefMinute
        if (minute < 0) { am.cancel(pi); return }
        val zone = ZoneId.systemDefault()
        var at = LocalDate.now(zone).atTime(LocalTime.of(minute / 60, minute % 60)).atZone(zone)
        if (!at.isAfter(java.time.ZonedDateTime.now(zone))) at = at.plusDays(1)
        val ms = at.toInstant().toEpochMilli()
        if (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
    }

    suspend fun post(ctx: Context) {
        val text = runCatching { MorningBrief.build(ctx) }.getOrElse { "No pude armar tu día: ${it.message}" }
        ctx.graph.settings.lastBrief = text
        val listen = PendingIntent.getBroadcast(ctx, REQ + 2, Intent(ctx, MorningBriefReceiver::class.java).setAction(ACTION_SPEAK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        Notifier.post(ctx, Notifier.CH_BRIEF, NOTIF_ID, "Tu día", text, tab = "inicio",
            action = NotificationCompat.Action(0, "Escuchar", listen))
    }

    const val ACTION_SPEAK = "com.memoriaos.BRIEF_SPEAK"
}

class MorningBriefReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            runBlocking {
                if (intent.action == MorningBriefing.ACTION_SPEAK) {
                    ctx.graph.tts.speak(ctx.graph.settings.lastBrief ?: MorningBrief.build(ctx))
                } else {
                    MorningBriefing.post(ctx)
                    MorningBriefing.schedule(ctx)   // mañana de nuevo
                }
            }
            pending.finish()
        }.start()
    }
}
