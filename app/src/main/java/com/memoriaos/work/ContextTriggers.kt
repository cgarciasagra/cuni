package com.memoriaos.work

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.memoriaos.data.ContextReminderEntity
import com.memoriaos.data.PersonEntity
import com.memoriaos.graph
import com.memoriaos.nlp.ContextReminderSpec
import com.memoriaos.nlp.ContextTrigger
import com.memoriaos.nlp.TextNorm
import kotlinx.coroutines.runBlocking
import org.json.JSONArray

/**
 * Memoria prospectiva: recordatorios que se disparan por SITUACIÓN y preguntas de seguimiento.
 *  - Persona: cuando tu voz la nombra ("Hola Juan", "che Ana") en una frase corta transcripta en vivo,
 *    o en el aviso previo a una reunión del calendario con esa persona.
 *  - Casa: al llegar o salir (Wi-Fi de casa, con la histéresis de 4 min de la máquina de estados).
 * Si no lo marcás como hecho, se vuelve a armar a las 12 h: lo que no se hizo no se pierde.
 */
object ContextTriggers {
    private const val REARM_MS = 12 * 3_600_000L

    suspend fun create(ctx: Context, spec: ContextReminderSpec): String {
        val g = ctx.graph
        return when (val t = spec.trigger) {
            ContextTrigger.ArriveHome -> {
                g.db.contextReminders().insert(ContextReminderEntity(kind = "ARRIVE_HOME", task = spec.task))
                "Te lo recuerdo cuando llegues a casa"
            }
            ContextTrigger.LeaveHome -> {
                g.db.contextReminders().insert(ContextReminderEntity(kind = "LEAVE_HOME", task = spec.task))
                "Te lo recuerdo cuando salgas de casa"
            }
            is ContextTrigger.Person -> {
                val person = g.queryEngine.resolvePerson(t.name).firstOrNull() ?: run {
                    val display = t.name.split(' ').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
                    val p = PersonEntity(displayName = display, relationship = "auto", aliasesJson = JSONArray(listOf(t.name)).toString())
                    p.copy(id = g.db.persons().insert(p))
                }
                g.db.contextReminders().insert(ContextReminderEntity(kind = "PERSON", personId = person.id, personName = person.displayName, task = spec.task))
                "Te lo recuerdo cuando veas a ${person.displayName}"
            }
        }
    }

    /** Cada frase corta de TU voz transcripta en vivo: ¿nombra a alguien con algo pendiente? */
    /** Saludo pegado al nombre por la transcripción: "Holajuan", "Colajuan", "Chaujuan". */
    private val glued = Regex(""" (?:h?ola|cola|chau|che|buenas|buendia)([a-z]{3,}) """)

    suspend fun onOwnerUtterance(ctx: Context, text: String) {
        val g = ctx.graph
        val now = System.currentTimeMillis()
        val n = " " + TextNorm.normalize(text) + " "
        val armed = g.db.contextReminders().armed(now - REARM_MS).filter { it.kind == "PERSON" && it.personId != null }
        val personIds = (armed.mapNotNull { it.personId } + g.db.followUps().due(now).map { it.personId }).distinct()
        for (pid in personIds) {
            val p = g.db.persons().byId(pid) ?: continue
            val names = (p.aliases() + p.displayName).map(TextNorm::normalize).filter { it.length >= 3 }
            val mentioned = names.any { n.contains(" $it ") || glued.findAll(n).any { m -> m.groupValues[1] == it } }
            if (mentioned) firePerson(ctx, p, armed.filter { it.personId == pid })
        }
    }

    /** También desde el aviso de reunión del calendario: mismo contenido, mismo marcado. */
    suspend fun firePerson(ctx: Context, p: PersonEntity, reminders: List<ContextReminderEntity>? = null) {
        val g = ctx.graph
        val now = System.currentTimeMillis()
        val rs = reminders ?: g.db.contextReminders().armed(now - REARM_MS).filter { it.personId == p.id }
        val fus = g.db.followUps().dueForPerson(p.id, now)
        if (rs.isEmpty() && fus.isEmpty()) return
        val body = buildString {
            rs.forEach { append("• ").append(it.task).append('\n') }
            fus.forEach { append("• Preguntale: ").append(it.question).append('\n') }
        }.trim()
        if (rs.isNotEmpty()) g.db.contextReminders().setStatus(rs.map { it.id }, "FIRED", now)
        if (fus.isNotEmpty()) g.db.followUps().setStatus(fus.map { it.id }, "ASKED")
        post(ctx, "Ahora que estás con ${p.displayName}", body, rs.map { it.id })
    }

    suspend fun onHomeChanged(ctx: Context, arrived: Boolean) {
        val g = ctx.graph
        val now = System.currentTimeMillis()
        val kind = if (arrived) "ARRIVE_HOME" else "LEAVE_HOME"
        val rs = g.db.contextReminders().armed(now - REARM_MS).filter { it.kind == kind }
        if (rs.isEmpty()) return
        g.db.contextReminders().setStatus(rs.map { it.id }, "FIRED", now)
        post(ctx, if (arrived) "Llegaste a casa" else "Antes de salir", rs.joinToString("\n") { "• " + it.task }, rs.map { it.id })
    }

    private fun post(ctx: Context, title: String, body: String, reminderIds: List<Long>) {
        val id = 6_000 + (System.currentTimeMillis() % 1000).toInt()
        val done = if (reminderIds.isEmpty()) null else PendingIntent.getBroadcast(ctx, id,
            Intent(ctx, ContextDoneReceiver::class.java).putExtra("ids", reminderIds.toLongArray()).putExtra("notif", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        Notifier.post(ctx, Notifier.CH_REMINDER, id, title, body, tab = "pendientes",
            action = done?.let { NotificationCompat.Action(0, "Listo", it) })
    }
}

class ContextDoneReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val ids = intent.getLongArrayExtra("ids")?.toList() ?: return
        val notif = intent.getIntExtra("notif", 0)
        val pending = goAsync()
        Thread {
            runBlocking { ctx.graph.db.contextReminders().setStatus(ids, "DONE", System.currentTimeMillis()) }
            ctx.getSystemService(android.app.NotificationManager::class.java).cancel(notif)
            pending.finish()
        }.start()
    }
}
