package com.memoriaos.query

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.memoriaos.data.ActionItemEntity
import com.memoriaos.data.ContextReminderEntity
import com.memoriaos.data.Owed
import com.memoriaos.data.PersonEntity
import com.memoriaos.graph
import com.memoriaos.nlp.MessageDrafts
import com.memoriaos.nlp.TextNorm
import java.time.LocalDate
import java.time.ZoneId

/** Lectura mínima del calendario local para saber a quién vas a ver (sin escribir nada). */
object CalendarReader {
    data class Event(val id: Long, val begin: Long, val text: String)

    fun canRead(ctx: Context) = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun events(ctx: Context, from: Long, to: Long): List<Event> {
        if (!canRead(ctx)) return emptyList()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also { ContentUris.appendId(it, from); ContentUris.appendId(it, to) }.build()
        val out = mutableListOf<Event>()
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.TITLE, CalendarContract.Instances.DESCRIPTION), null, null, null)?.use { c ->
                while (c.moveToNext()) out += Event(c.getLong(0), c.getLong(1), "${c.getString(2).orEmpty()} ${c.getString(3).orEmpty()}")
            }
        }
        return out
    }

    fun matchPerson(text: String, persons: List<PersonEntity>): PersonEntity? {
        val n = " " + TextNorm.normalize(text) + " "
        return persons.filter { p -> (p.aliases() + p.displayName).any { a -> TextNorm.normalize(a).let { it.length >= 3 && n.contains(" $it ") } } }.singleOrNull()
    }
}

/**
 * VACIADO MENTAL: lo que la cabeza sigue repasando a la noche (efecto Zeigarnik), ordenado y con una acción
 * concreta para cada cosa, para poder soltarlo.
 */
data class NightReview(
    val dueSoon: List<ActionItemEntity>,                       // vos debés, vence hoy o mañana
    val theyOwe: List<Triple<ActionItemEntity, String, String>>, // (pendiente, nombre, mensaje sugerido)
    val promisedToday: List<ActionItemEntity>,
    val tomorrow: List<Pair<String, List<String>>>,              // persona que ves mañana -> qué tener presente
    val situations: List<ContextReminderEntity>,
) {
    val isEmpty get() = dueSoon.isEmpty() && theyOwe.isEmpty() && promisedToday.isEmpty() && tomorrow.isEmpty() && situations.isEmpty()

    fun summary(): String = buildList {
        if (promisedToday.isNotEmpty()) add("Hoy prometiste ${promisedToday.size} cosa${if (promisedToday.size > 1) "s" else ""}")
        if (dueSoon.isNotEmpty()) add("${dueSoon.size} vence${if (dueSoon.size > 1) "n" else ""} mañana o antes")
        if (theyOwe.isNotEmpty()) add("${theyOwe.size} persona${if (theyOwe.size > 1) "s te deben" else " te debe"} algo")
        if (tomorrow.isNotEmpty()) add("mañana ves a ${tomorrow.joinToString { it.first }}")
    }.joinToString(" · ").replaceFirstChar { it.uppercase() }

    fun spoken(): String = buildString {
        append("Cierre del día. ")
        if (promisedToday.isNotEmpty()) append("Hoy prometiste ${promisedToday.size} cosas. ")
        dueSoon.take(3).let { if (it.isNotEmpty()) append("Para mañana: ").append(it.joinToString("; ") { a -> a.description }).append(". ") }
        theyOwe.take(2).forEach { (a, n, _) -> append("$n todavía te debe: ${a.description}. ") }
        tomorrow.forEach { (n, items) -> append("Mañana ves a $n. ").append(items.take(2).joinToString(". ")).append(". ") }
        if (situations.isNotEmpty()) append("Tenés ${situations.size} recordatorios esperando el momento justo. ")
        append("Ya está todo anotado: podés soltarlo.")
    }
}

object NightReviewBuilder {
    suspend fun build(ctx: Context): NightReview {
        val g = ctx.graph
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val startToday = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
        val endTomorrow = LocalDate.now(zone).plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
        val persons = g.db.persons().all()
        val names = persons.associate { it.id to it.displayName }
        val open = g.db.actionItems().openList()

        val dueSoon = open.filter { it.owed == Owed.BY_ME.name && it.dueAt != null && it.dueAt < endTomorrow }.sortedBy { it.dueAt }
        val theyOwe = open.filter { it.owed == Owed.TO_ME.name && (it.createdAt < now - 2 * 86_400_000L || (it.dueAt != null && it.dueAt < now)) }
            .mapNotNull { a -> val n = a.personId?.let { names[it] } ?: return@mapNotNull null; Triple(a, n, MessageDrafts.remindThem(n, a.description)) }
        val promisedToday = g.db.actionItems().createdSince(startToday).filter { it.owed == Owed.BY_ME.name }

        val tomorrowStart = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val tomorrow = CalendarReader.events(ctx, tomorrowStart, endTomorrow)
            .mapNotNull { CalendarReader.matchPerson(it.text, persons.filter { p -> p.relationship != "self" }) }
            .distinctBy { it.id }
            .map { p ->
                val items = g.db.contextReminders().activeForPerson(p.id).map { it.task } +
                    g.db.followUps().dueForPerson(p.id, endTomorrow).map { "Preguntale: ${it.question}" } +
                    open.filter { it.personId == p.id && it.owed == Owed.BY_ME.name }.map { "Le debés: ${it.description}" }
                p.displayName to items.ifEmpty { listOf("Nada pendiente con ${p.displayName}") }
            }
        val situations = g.db.contextReminders().armed(Long.MAX_VALUE).filter { it.status == "OPEN" }
        return NightReview(dueSoon, theyOwe, promisedToday, tomorrow, situations)
    }
}
