package com.memoriaos.query

import android.content.Context
import com.memoriaos.core.AppSettings
import com.memoriaos.data.FactKind
import com.memoriaos.data.MemoryFactEntity
import com.memoriaos.data.PersonEntity
import com.memoriaos.graph

/**
 * "Entrená tu memoria": repaso espaciado (sistema de Leitner) con TUS datos —el nombre de la hija de Juan, el
 * cumpleaños de tu cuñada, dónde trabaja Pedro—. Lo que respondés bien vuelve cada vez más espaciado
 * (1, 3, 7, 16, 35, 75 días); lo que olvidás vuelve mañana. Nada sale del teléfono.
 */
object MemoryReview {
    data class Card(val fact: MemoryFactEntity, val person: PersonEntity, val question: String, val answer: String)

    private val intervalsDays = longArrayOf(1, 3, 7, 16, 35, 75)
    private val kinds = setOf(FactKind.FAMILY.name, FactKind.BIRTHDAY.name, FactKind.WORK.name, FactKind.PLACE.name, FactKind.PREFERENCE.name)
    const val DAILY_MAX = 10

    /** Pregunta y respuesta para un dato (pura, para pruebas). */
    fun questionFor(kind: String, key: String, value: String, who: String): Pair<String, String>? = when (kind) {
        FactKind.FAMILY.name -> "¿Cómo se llama ${articleFor(key)} $key de $who?" to value
        FactKind.BIRTHDAY.name -> "¿Cuándo cumple años $who?" to com.memoriaos.nlp.Phrasing.fact(kind, key, value).removePrefix("cumple ").let { it.replaceFirstChar { c -> c.uppercase() } }
        FactKind.WORK.name -> "¿De qué trabaja $who (o dónde)?" to value.replaceFirstChar { it.uppercase() }
        FactKind.PLACE.name -> "¿Dónde vive $who?" to value.replaceFirstChar { it.uppercase() }
        FactKind.PREFERENCE.name -> "¿Qué le gusta a $who?" to value.replaceFirstChar { it.uppercase() }
        else -> null
    }

    private fun articleFor(key: String): String {
        val k = key.lowercase()
        return if (k.endsWith("a") || k in setOf("mamá", "mama", "madre", "mujer", "novia", "esposa")) "la" else "el"
    }

    private suspend fun allCards(ctx: Context): List<Card> {
        val g = ctx.graph
        val persons = g.db.persons().all().filter { it.relationship != "self" }.associateBy { it.id }
        return kinds.flatMap { g.db.facts().activeByKind(it) }.mapNotNull { f ->
            val p = persons[f.personId] ?: return@mapNotNull null
            val (q, a) = questionFor(f.kind, f.key, f.value, p.displayName) ?: return@mapNotNull null
            Card(f, p, q, a)
        }
    }

    /** Tarjetas para hoy: las vencidas primero, después nuevas, hasta [DAILY_MAX]. */
    suspend fun dueToday(ctx: Context, now: Long = System.currentTimeMillis()): List<Card> {
        val s = ctx.graph.settings
        val all = allCards(ctx)
        val due = all.filter { s.cardState(it.fact.id)?.let { st -> st.nextAt <= now } == true }.sortedBy { s.cardState(it.fact.id)!!.nextAt }
        // Un dato nuevo se puede repasar recién al día siguiente de aprenderlo (que no sea "lo que acabás de escuchar").
        val fresh = all.filter { s.cardState(it.fact.id) == null && now - it.fact.createdAt > 12 * 3_600_000L }
        return (due + fresh).take(DAILY_MAX)
    }

    suspend fun dueCount(ctx: Context) = runCatching { dueToday(ctx).size }.getOrDefault(0)

    fun grade(s: AppSettings, factId: Long, remembered: Boolean, now: Long = System.currentTimeMillis()) {
        val box = if (remembered) minOf((s.cardState(factId)?.box ?: -1) + 1, intervalsDays.size - 1) else 0
        val days = if (remembered) intervalsDays[box] else 1
        s.putCardState(factId, AppSettings.CardState(box, now + days * 86_400_000L))
    }
}
