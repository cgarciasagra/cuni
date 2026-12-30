package com.memoriaos.work

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.memoriaos.data.ActionStatus
import com.memoriaos.data.ConsentStatus
import com.memoriaos.data.PersonEntity
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import com.memoriaos.query.QueryResult
import com.memoriaos.ui.MainActivity
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * CAPA "SEGUNDO CEREBRO": la app empuja la memoria en el momento justo para que no tengas que acordarte
 * de consultarla. Reglas anti-ruido: como máximo 2 resúmenes por día + 1 aviso por reunión detectada,
 * nunca notificaciones vacías, todo con canal silencioso salvo el pre-reunión.
 */
object Notifier {
    const val CH_BRIEF = "brief"
    const val CH_PREP = "meeting_prep"
    const val CH_REMINDER = "reminder"

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_BRIEF, "Resumen diario", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_PREP, "Antes de ver a alguien", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_REMINDER, "Recordatorios", NotificationManager.IMPORTANCE_HIGH))
    }

    fun post(ctx: Context, channel: String, id: Int, title: String, text: String, tab: String = "inicio",
             action: NotificationCompat.Action? = null, contentIntent: PendingIntent? = null, actions: Array<NotificationCompat.Action> = emptyArray()) {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            android.os.Build.VERSION.SDK_INT >= 33) return
        ensureChannels(ctx)
        val open = PendingIntent.getActivity(ctx, id, Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, tab),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(com.memoriaos.R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent ?: open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        action?.let(b::addAction)
        actions.forEach(b::addAction)
        ctx.getSystemService(NotificationManager::class.java).notify(id, b.build())
    }
}

/** Corre cada 15 min (mínimo de WorkManager). Decide en cada tick si toca: pre-reunión, brief AM o PM. */
class ProactiveWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val prefs = ctx.getSharedPreferences("proactive", Context.MODE_PRIVATE)
    private val zone = ZoneId.systemDefault()

    override suspend fun doWork(): Result {
        meetingPrep()
        dailyBriefs()
        return Result.success()
    }

    /** 20–50 min antes de un evento del calendario que menciona a una persona conocida → brief. */
    private suspend fun meetingPrep() {
        if (!hasCalendar()) return
        val g = applicationContext.graph
        val now = System.currentTimeMillis()
        val persons = g.db.persons().all().filter { it.relationship != "self" && it.consentStatus != ConsentStatus.EXCLUDED.name }
        if (persons.isEmpty()) return
        val notified = prefs.getStringSet("prep_done", emptySet())!!.toMutableSet()
        for (ev in calendarEvents(now + 20 * 60_000L, now + 50 * 60_000L)) {
            val key = "${ev.id}@${ev.begin}"
            if (key in notified) continue
            val person = matchPerson(ev.text, persons) ?: continue
            val b = g.queryEngine.briefing(person)
            if (b.lastSeenAt == null && b.iOwe.isEmpty() && b.theyOwe.isEmpty() && b.facts.isEmpty() &&
                b.contextTasks.isEmpty() && b.followUps.isEmpty()) continue
            val mins = ((ev.begin - now) / 60_000L).toInt()
            Notifier.post(applicationContext, Notifier.CH_PREP, (ev.id % 100_000).toInt() + 1_000,
                "En $mins min: ${person.displayName}", b.spoken(), tab = "inicio")
            notified += key
            // Lo de "cuando vea a…" y los seguimientos ya se mostraron en este aviso.
            g.db.contextReminders().activeForPerson(person.id).takeIf { it.isNotEmpty() }?.let { rs ->
                g.db.contextReminders().setStatus(rs.map { it.id }, "FIRED", System.currentTimeMillis())
            }
            g.db.followUps().dueForPerson(person.id, System.currentTimeMillis()).takeIf { it.isNotEmpty() }?.let { fs ->
                g.db.followUps().setStatus(fs.map { it.id }, "ASKED")
            }
        }
        prefs.edit().putStringSet("prep_done", notified.toList().takeLast(200).toSet()).apply()
    }

    private suspend fun dailyBriefs() {
        val g = applicationContext.graph
        val today = LocalDate.now(zone).toString()
        val t = LocalTime.now(zone)

        if (t.isAfter(LocalTime.of(7, 30)) && t.isBefore(LocalTime.of(10, 0)) && prefs.getString("am", "") != today) {
            prefs.edit().putString("am", today).apply()
            val parts = mutableListOf<String>()
            (g.queryEngine.today() as? QueryResult.Text)?.spokenText?.takeIf { !it.startsWith("No tenés") }?.let(parts::add)
            if (hasCalendar()) {
                val persons = g.db.persons().all().filter { it.relationship != "self" }
                val startOfDay = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
                val meets = calendarEvents(System.currentTimeMillis(), startOfDay + 86_400_000L)
                    .mapNotNull { matchPerson(it.text, persons)?.displayName }.distinct()
                if (meets.isNotEmpty()) parts += "Hoy ves a: ${meets.joinToString()}. Te aviso 30 min antes con el resumen."
            }
            if (parts.isNotEmpty()) Notifier.post(applicationContext, Notifier.CH_BRIEF, 2001, "Tu día", parts.joinToString("\n\n"))
        }

        if (t.isAfter(LocalTime.of(20, 30)) && t.isBefore(LocalTime.of(23, 0)) && prefs.getString("pm", "") != today) {
            prefs.edit().putString("pm", today).apply()
            // Menos carga mental: lo de baja confianza que nadie confirmó en 7 días se archiva solo.
            g.db.actionItems().autoArchiveLowConfidence(System.currentTimeMillis() - 7 * 86_400_000L)
            val review = com.memoriaos.query.NightReviewBuilder.build(applicationContext)
            val pending = g.db.actionItems().pendingCount()
            if (!review.isEmpty || pending > 0) {
                val text = listOf(review.summary(), if (pending > 0) "$pending para confirmar" else "").filter { it.isNotBlank() }.joinToString(" · ")
                Notifier.post(applicationContext, Notifier.CH_BRIEF, 2002, "Tu cierre del día: soltalo acá", text + "\nTocá para repasarlo en un minuto.", tab = "cierre")
            }
        }
    }

    private fun hasCalendar() = ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private data class CalEvent(val id: Long, val begin: Long, val text: String)

    private fun calendarEvents(from: Long, to: Long): List<CalEvent> {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from); ContentUris.appendId(it, to)
        }.build()
        val out = mutableListOf<CalEvent>()
        val cr = applicationContext.contentResolver
        cr.query(uri, arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.TITLE, CalendarContract.Instances.DESCRIPTION), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val eventId = c.getLong(0)
                val attendees = StringBuilder()
                cr.query(CalendarContract.Attendees.CONTENT_URI, arrayOf(CalendarContract.Attendees.ATTENDEE_NAME, CalendarContract.Attendees.ATTENDEE_EMAIL),
                    "${CalendarContract.Attendees.EVENT_ID}=?", arrayOf(eventId.toString()), null)?.use { a ->
                    while (a.moveToNext()) attendees.append(' ').append(a.getString(0).orEmpty()).append(' ').append(a.getString(1).orEmpty().substringBefore('@'))
                }
                out += CalEvent(eventId, c.getLong(1), "${c.getString(2).orEmpty()} ${c.getString(3).orEmpty()} $attendees")
            }
        }
        return out
    }

    private fun matchPerson(text: String, persons: List<PersonEntity>): PersonEntity? {
        val n = " " + TextNorm.normalize(text.replace('.', ' ').replace('_', ' ')) + " "
        val hits = persons.filter { p -> (p.aliases() + p.displayName).any { a -> TextNorm.normalize(a).let { it.length >= 3 && n.contains(" $it ") } } }
        return hits.singleOrNull()
    }

    companion object {
        fun schedule(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            "proactive", ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<ProactiveWorker>(15, TimeUnit.MINUTES).build())
    }
}

/**
 * Recordatorios EXACTOS con AlarmManager (USE_EXACT_ALARM: app de recordatorios, APK personal).
 * Suenan aunque el teléfono esté en Doze. Se reprograman al reiniciar el teléfono (BootReceiver).
 */
object ReminderScheduler {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("alarms", Context.MODE_PRIVATE)
    /** Ya sonó la alarma de ese recordatorio para esa hora. */
    fun fired(ctx: Context, id: Long, dueAt: Long) = prefs(ctx).edit().putLong("f$id", dueAt).commit()
    private val live = setOf(ActionStatus.CONFIRMED.name, ActionStatus.SENT_TO_CALENDAR.name)

    /**
     * Vuelve a poner todas las alarmas (al abrir la app, al reiniciar, si cambia la hora y cada 15 min): si el teléfono
     * las borró, no se pierden. Las que tenían que sonar con el teléfono apagado suenan ahora.
     */
    @Synchronized private fun since(ctx: Context, now: Long): Long {
        val p = prefs(ctx)
        if (!p.contains("since")) p.edit().putLong("since", now).commit()
        return p.getLong("since", now)
    }

    suspend fun rescheduleAll(ctx: Context) {
        val now = System.currentTimeMillis()
        val since = since(ctx, now)
        val dao = ctx.graph.db.actionItems()
        val items = (dao.dueBefore(now + 60 * 86_400_000L) + dao.routines()).distinctBy { it.id }.filter { it.dueAt != null && it.status in live }
        var late = 0
        for (it in items) {
            val due = it.dueAt!!
            val rec = com.memoriaos.nlp.Recurrence.decode(it.recurrence)
            if (due > now) { schedule(ctx, it.id, due); continue }
            // Perdida: pasaron más de 2 minutos y nunca sonó (hasta 12 h; una rutina, hasta 3 h: después ya no tiene sentido).
            val missed = due >= since && now - due > 2 * 60_000L && now - due < (if (rec != null) 3 else 12) * 3_600_000L && prefs(ctx).getLong("f${it.id}", 0L) != due
            if (missed) { fired(ctx, it.id, due); scheduleExtra(ctx, it.id, now + 10_000L + 90_000L * late++, "Quedó pendiente") }
            if (rec != null && now - due > 2 * 60_000L) { val next = rec.nextMs(now); dao.setDue(it.id, next); schedule(ctx, it.id, next) }
        }
    }

    fun schedule(ctx: Context, itemId: Long, dueAt: Long) = set(ctx, (itemId % Int.MAX_VALUE).toInt(),
        Intent(ctx, ReminderAlarmReceiver::class.java).putExtra("item", itemId), dueAt)

    /** Suena una vez más (alarma perdida o sin atender) sin tocar la hora del recordatorio. */
    fun scheduleExtra(ctx: Context, itemId: Long, at: Long, why: String) = set(ctx, (itemId % Int.MAX_VALUE).toInt(),
        Intent(ctx, ReminderAlarmReceiver::class.java).setData(android.net.Uri.parse("cuni://extra/$itemId")).putExtra("item", itemId).putExtra("extra", why), at)

    fun cancelExtra(ctx: Context, itemId: Long) {
        PendingIntent.getBroadcast(ctx, (itemId % Int.MAX_VALUE).toInt(), Intent(ctx, ReminderAlarmReceiver::class.java)
            .setData(android.net.Uri.parse("cuni://extra/$itemId")), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
            ?.let { ctx.getSystemService(android.app.AlarmManager::class.java).cancel(it); it.cancel() }
    }

    private fun set(ctx: Context, code: Int, intent: Intent, dueAt: Long) {
        val am = ctx.getSystemService(android.app.AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(ctx, code, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val at = maxOf(dueAt, System.currentTimeMillis() + 5_000)
        val open = PendingIntent.getActivity(ctx, 6_010, Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, "pendientes"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Como el despertador del teléfono: el ahorro de batería no la puede demorar.
        val ok = (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) &&
            runCatching { am.setAlarmClock(android.app.AlarmManager.AlarmClockInfo(at, open), pi) }.isSuccess
        if (!ok) am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi)
    }
}

class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra("item", -1)
        if (id < 0) return
        val extra = intent.getStringExtra("extra")
        val pending = goAsync()
        Thread {
            try { runBlocking { ring(ctx, id, extra) } }
            catch (t: Throwable) { android.util.Log.e("Memorian", "alarma $id", t); notice(ctx, id, "Tenés un recordatorio: abrí Cuni para verlo") }
            finally { pending.finish() }
        }.start()
    }

    private suspend fun ring(ctx: Context, id: Long, extra: String?) {
        val item = ctx.graph.db.actionItems().byId(id) ?: return
        if (item.status !in setOf(ActionStatus.CONFIRMED.name, ActionStatus.SENT_TO_CALENDAR.name)) return
        // Pospuesto o reprogramado después de agendar esta alarma: no suena antes de tiempo.
        if (extra == null && item.dueAt != null && item.dueAt > System.currentTimeMillis() + 60_000) return
        if (extra == null) {
            item.dueAt?.let { ReminderScheduler.fired(ctx, id, it) }
            AlarmRingService.clearRetries(ctx, id)
            // Rutina: ya mismo se agenda la próxima vez (aunque esta no se atienda).
            com.memoriaos.nlp.Recurrence.decode(item.recurrence)?.let { routine ->
                val next = routine.nextMs(System.currentTimeMillis() + 60_000)
                ctx.graph.db.actionItems().setDue(id, next)
                ReminderScheduler.schedule(ctx, id, next)
            }
        }
        val text = if (extra != null) "$extra: ${item.description}" else item.description
        if (!ctx.graph.settings.alarmReminders) { notice(ctx, id, text); return }
        // Si Android no deja abrir la alarma, igual se avisa: notificación y voz.
        if (runCatching { AlarmRingService.start(ctx, id, text) }.isFailure) { notice(ctx, id, text); ctx.graph.tts.speakAndWait("Recordatorio. $text") }
    }

    private fun notice(ctx: Context, id: Long, text: String) {
        val done = PendingIntent.getBroadcast(ctx, id.toInt(), Intent(ctx, ActionDoneReceiver::class.java).putExtra("item", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        Notifier.post(ctx, Notifier.CH_REMINDER, 5_000 + id.toInt(), "Recordatorio", text, tab = "pendientes", action = NotificationCompat.Action(0, "Hecho", done))
    }
}

/** Tras reiniciar: reprograma alarmas y, si estaba escuchando, ofrece reanudar (Android no deja abrir el micrófono solo). */
/**
 * Vigía: cada 15 min mira si Cuni debería estar escuchando y no lo está (Android la cerró para ahorrar batería).
 * Android no deja abrir el micrófono desde segundo plano, así que avisa una sola vez con "Tocá para seguir".
 */
class KeepAliveWorker(ctx: Context, params: androidx.work.WorkerParameters) : androidx.work.CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        runCatching { ReminderScheduler.rescheduleAll(ctx) }   // si el teléfono borró las alarmas, se vuelven a poner
        val s = ctx.graph.settings
        if (!s.captureWanted || com.memoriaos.service.MemoryForegroundService.ui.value.running) { warned = false; return Result.success() }
        runCatching { com.memoriaos.service.MemoryForegroundService.start(ctx) }
        kotlinx.coroutines.delay(4_000)
        if (!com.memoriaos.service.MemoryForegroundService.ui.value.running && !warned) {
            warned = true
            // Al tocar se abre la app, y al abrirse Cuni vuelve a escuchar sola (MainActivity.onResume).
            Notifier.post(ctx, Notifier.CH_BRIEF, 2010, "Cuni se detuvo",
                "El teléfono la cerró para ahorrar batería. Tocá para que siga escuchando.", tab = "inicio")
        }
        return Result.success()
    }
    companion object {
        @Volatile private var warned = false
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("cuni_keepalive", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<KeepAliveWorker>(15, TimeUnit.MINUTES).build())
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val clock = intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED
        if (!clock && intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        Thread {
            runCatching { runBlocking { ReminderScheduler.rescheduleAll(ctx) } }
            if (clock) { pending.finish(); return@Thread }
            MorningBriefing.schedule(ctx)
            KeepAliveWorker.schedule(ctx)
            if (ctx.graph.settings.captureWanted) {
                Notifier.post(ctx, Notifier.CH_BRIEF, 2010, "Cuni está en pausa",
                    "El teléfono se reinició. Tocá para volver a escuchar.", tab = "inicio")
            }
            pending.finish()
        }.start()
    }
}

/** Calendario local "Cuni" (no se sincroniza con ninguna cuenta): fácil de ocultar o borrar de una vez. */
object CalendarSync {
    private const val ACCOUNT = "Cuni"

    fun canWrite(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun calendarId(ctx: Context): Long? {
        val cr = ctx.contentResolver
        cr.query(CalendarContract.Calendars.CONTENT_URI, arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.ACCOUNT_NAME}=? AND ${CalendarContract.Calendars.ACCOUNT_TYPE}=?",
            arrayOf(ACCOUNT, CalendarContract.ACCOUNT_TYPE_LOCAL), null)?.use { if (it.moveToFirst()) return it.getLong(0) }
        val uri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()
        val v = android.content.ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, "memorian")
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "Cuni")
            put(CalendarContract.Calendars.CALENDAR_COLOR, 0xFF3346C8.toInt())
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, ACCOUNT)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, java.util.TimeZone.getDefault().id)
        }
        return cr.insert(uri, v)?.let { ContentUris.parseId(it) }
    }

    fun insertEvent(ctx: Context, title: String, description: String, startMs: Long): Long? = runCatching {
        if (!canWrite(ctx)) return null
        val cal = calendarId(ctx) ?: return null
        val v = android.content.ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, cal)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DESCRIPTION, description)
            put(CalendarContract.Events.DTSTART, startMs)
            put(CalendarContract.Events.DTEND, startMs + 30 * 60_000L)
            put(CalendarContract.Events.EVENT_TIMEZONE, java.util.TimeZone.getDefault().id)
        }
        ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v)?.let { ContentUris.parseId(it) }
    }.getOrNull()
}

/** Confirmar un pendiente: alarma exacta y, con calendario automático, evento en el calendario "Cuni". */
object ActionItems {
    /** "Listo": queda registrado cuándo. Una rutina no se cierra (vuelve a sonar la próxima vez). */
    suspend fun markDone(ctx: Context, id: Long) {
        val g = ctx.graph
        g.settings.logDone(id)
        ReminderScheduler.cancelExtra(ctx, id)
        val item = g.db.actionItems().byId(id) ?: return
        if (item.recurrence == null) g.db.actionItems().setStatus(id, com.memoriaos.data.ActionStatus.DONE.name)
    }

    suspend fun confirm(ctx: Context, item: com.memoriaos.data.ActionItemEntity, evidence: String? = null) {
        val g = ctx.graph
        val due = item.dueAt
        val eventId = if (due != null && g.settings.autoCalendar && item.calendarEventId == null)
            CalendarSync.insertEvent(ctx, item.description, "Anotado por Cuni." + (evidence?.let { "\nFrase original: «$it»" } ?: ""), due) else null
        if (eventId != null) g.db.actionItems().setCalendarEvent(item.id, eventId, ActionStatus.SENT_TO_CALENDAR.name)
        else g.db.actionItems().setStatus(item.id, ActionStatus.CONFIRMED.name)
        if (due != null) ReminderScheduler.schedule(ctx, item.id, due)
    }
}

class ActionDoneReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra("item", -1)
        if (id < 0) return
        val pending = goAsync()
        Thread {
            runBlocking { ActionItems.markDone(ctx, id) }
            ctx.getSystemService(NotificationManager::class.java).cancel(5_000 + id.toInt())
            pending.finish()
        }.start()
    }
}

/**
 * "¿Conservás el audio de la charla con Juan (hoy 15:30)?" — una notificación silenciosa por charla,
 * agrupada, con dos botones. Si el usuario no responde se aplica la política (default: 7 días).
 */
object AudioKeepPrompt {
    const val CH_KEEP = "keep_audio"
    private const val GROUP = "memoriaos.keep_audio"
    private val zone: ZoneId get() = ZoneId.systemDefault()

    fun notificationId(episodeId: Long) = 8_000 + (episodeId % 100_000).toInt()

    suspend fun ask(ctx: Context, episodeId: Long) {
        val g = ctx.graph
        val ep = g.db.episodes().byId(episodeId) ?: return
        val names = g.db.participants().personIdsForEpisode(episodeId)
            .mapNotNull { g.db.persons().byId(it) }.filter { it.relationship != "self" }.map { it.displayName }
        val question = question(names, ep.startedAt)
        val fallback = when (g.settings.retention) {
            com.memoriaos.core.RetentionPolicy.KEEP_RAW_7_DAYS -> "Si no respondés, el audio se borra solo en 7 días (el texto queda)."
            com.memoriaos.core.RetentionPolicy.KEEP_RAW_UNTIL_MANUAL_DELETE -> "Si no respondés, queda hasta que lo borres."
            com.memoriaos.core.RetentionPolicy.DELETE_RAW_AFTER_TRANSCRIBE -> return
        }
        val gist = com.memoriaos.nlp.SummarySections.parse(ep.summaryMd)["Resumen"]?.firstOrNull()?.take(160).orEmpty()

        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_KEEP, "¿Conservar audio?", NotificationManager.IMPORTANCE_LOW))
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        fun action(decision: String, code: Int) = PendingIntent.getBroadcast(ctx, notificationId(episodeId) * 2 + code,
            Intent(ctx, AudioDecisionReceiver::class.java).putExtra("episode", episodeId).putExtra("decision", decision),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(ctx, notificationId(episodeId),
            Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, "charlas").putExtra(MainActivity.EXTRA_EPISODE, episodeId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, CH_KEEP)
            .setSmallIcon(com.memoriaos.R.drawable.ic_notification)
            .setContentTitle(question)
            .setContentText(gist.ifBlank { fallback })
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOf(gist, fallback).filter { it.isNotBlank() }.joinToString("\n\n")))
            .setContentIntent(open)
            .setGroup(GROUP)
            .setSilent(true)
            .setAutoCancel(true)
            .addAction(0, "Conservar", action("KEEP", 0))
            .addAction(0, "Borrar audio", action("DELETE", 1))
            .build()
        nm.notify(notificationId(episodeId), n)
    }

    fun question(names: List<String>, startedAt: Long) = com.memoriaos.nlp.PromptText.keepAudioQuestion(names, startedAt, zone)
}

class AudioDecisionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra("episode", -1)
        val decision = intent.getStringExtra("decision") ?: return
        if (id < 0) return
        val pending = goAsync()
        Thread {
            runBlocking {
                if (decision == "KEEP") ctx.graph.episodes.keepAudio(id) else ctx.graph.episodes.deleteAudio(id)
            }
            ctx.getSystemService(NotificationManager::class.java).cancel(AudioKeepPrompt.notificationId(id))
            pending.finish()
        }.start()
    }
}
