package com.memoriaos.nlp

import com.memoriaos.data.Confidence
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

data class DateMention(val text: String, val epochMs: Long, val confidence: Confidence, val hasTime: Boolean)

/**
 * Parser determinista de fechas en español (variante rioplatense). Es la ÚNICA fuente de due_at:
 * aunque haya LLM, la fecha se recalcula desde el texto literal para no agendar alucinaciones.
 * Confianza: ALTA = fecha explícita o día relativo + hora; MEDIA = día relativo sin hora; BAJA = vago.
 */
class SpanishDateParser(private val zone: ZoneId = ZoneId.systemDefault()) {
    private val months = mapOf(
        "enero" to 1, "febrero" to 2, "marzo" to 3, "abril" to 4, "mayo" to 5, "junio" to 6, "julio" to 7,
        "agosto" to 8, "septiembre" to 9, "setiembre" to 9, "octubre" to 10, "noviembre" to 11, "diciembre" to 12,
    )
    private val weekdays = mapOf(
        "lunes" to DayOfWeek.MONDAY, "martes" to DayOfWeek.TUESDAY, "miercoles" to DayOfWeek.WEDNESDAY,
        "jueves" to DayOfWeek.THURSDAY, "viernes" to DayOfWeek.FRIDAY, "sabado" to DayOfWeek.SATURDAY, "domingo" to DayOfWeek.SUNDAY,
    )
    private val numWords = mapOf("un" to 1, "una" to 1, "dos" to 2, "tres" to 3, "cuatro" to 4, "cinco" to 5,
        "seis" to 6, "siete" to 7, "diez" to 10, "quince" to 15, "veinte" to 20, "treinta" to 30, "cuarenta" to 40)

    private val reDayMonth = Regex("""\b(\d{1,2}) de (${months.keys.joinToString("|")})\b""")
    private val reNumeric = Regex("""\b(\d{1,2})/(\d{1,2})(?:/(\d{2,4}))?\b""")
    private val reWeekday = Regex("""\b(?:el |este |el proximo |el otro )?(${weekdays.keys.joinToString("|")})(?: que viene| proximo)?\b""")
    private val reIn = Regex("""\bdentro de (\d+|${numWords.keys.joinToString("|")}) (dias?|semanas?)\b""")
    // "en 20 minutos", "en una hora", "en media hora", "dentro de 2 horas": relativo al instante exacto.
    private val reInClock = Regex("""\b(?:en|dentro de) (\d+|${numWords.keys.joinToString("|")}|media|veinte|treinta|cuarenta) (minutos?|horas?)\b""")
    private val reNextWeek = Regex("""\b(la semana que viene|la proxima semana)\b""")
    private val reTime = Regex("""\ba las? (\d{1,2})(?::(\d{2})| y (media|cuarto))?(?: (?:de la (manana|tarde|noche)|hs|horas))?\b""")
    private val reMorningWord = Regex("""\bmanana\b""")

    fun parse(sentence: String, referenceMs: Long): DateMention? {
        val s = TextNorm.normalize(sentence)
        reInClock.find(s)?.let { m ->
            val unit = m.groupValues[2]
            val minutes = when (val q = m.groupValues[1]) {
                "media" -> if (unit.startsWith("hora")) 30L else return@let
                else -> (q.toLongOrNull() ?: numWords[q]?.toLong() ?: return@let) * if (unit.startsWith("hora")) 60L else 1L
            }
            if (minutes in 1..(7 * 24 * 60)) return DateMention(m.value, referenceMs + minutes * 60_000L, Confidence.ALTA, true)
        }
        val refDt = Instant.ofEpochMilli(referenceMs).atZone(zone).toLocalDateTime()
        val ref = refDt.toLocalDate()
        var date: LocalDate? = null
        var conf = Confidence.BAJA
        var matched = ""

        reDayMonth.find(s)?.let { m ->
            val d = m.groupValues[1].toInt(); val mo = months.getValue(m.groupValues[2])
            runCatching { LocalDate.of(ref.year, mo, d) }.getOrNull()?.let {
                date = if (it.isBefore(ref)) it.plusYears(1) else it; conf = Confidence.ALTA; matched = m.value
            }
        }
        if (date == null) reNumeric.find(s)?.let { m ->
            val d = m.groupValues[1].toInt(); val mo = m.groupValues[2].toInt()
            val y = m.groups[3]?.value?.toInt()?.let { if (it < 100) 2000 + it else it } ?: ref.year
            runCatching { LocalDate.of(y, mo, d) }.getOrNull()?.let {
                date = if (m.groups[3] == null && it.isBefore(ref)) it.plusYears(1) else it; conf = Confidence.ALTA; matched = m.value
            }
        }
        if (date == null && s.contains("pasado manana")) { date = ref.plusDays(2); conf = Confidence.MEDIA; matched = "pasado mañana" }
        if (date == null) {
            // "mañana" como día, no como "a la mañana" / "por la mañana" / "esta mañana".
            for (m in reMorningWord.findAll(s)) {
                val before = s.substring(0, m.range.first)
                if (before.endsWith("la ") || before.endsWith("esta ") || before.endsWith("de ")) continue
                date = ref.plusDays(1); conf = Confidence.MEDIA; matched = "mañana"; break
            }
        }
        if (date == null && Regex("""\bhoy\b""").containsMatchIn(s)) { date = ref; conf = Confidence.MEDIA; matched = "hoy" }
        if (date == null && s.contains("esta noche")) { date = ref; conf = Confidence.MEDIA; matched = "esta noche" }
        if (date == null) reWeekday.find(s)?.let { m ->
            date = ref.with(TemporalAdjusters.next(weekdays.getValue(m.groupValues[1]))); conf = Confidence.MEDIA; matched = m.value
        }
        if (date == null) reIn.find(s)?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: numWords[m.groupValues[1]] ?: 1
            date = ref.plusDays(if (m.groupValues[2].startsWith("semana")) 7L * n else n.toLong()); conf = Confidence.MEDIA; matched = m.value
        }
        if (date == null) reNextWeek.find(s)?.let { m ->
            date = ref.plusWeeks(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)); conf = Confidence.BAJA; matched = m.value
        }

        val timeMatch = reTime.find(s)
        val time = timeMatch?.let(::parseTime)
        if (date == null && time == null) return null
        if (date == null) {
            // Sólo hora ("a las 5"): hoy si todavía no pasó, si no mañana. Confianza baja.
            date = if (time!!.isAfter(refDt.toLocalTime())) ref else ref.plusDays(1)
            conf = Confidence.BAJA
        } else if (time != null && conf == Confidence.MEDIA) conf = Confidence.ALTA
        val day: LocalDate = date!!   // var capturada en lambdas: sin smart cast
        if (s.contains("esta noche") && time == null) {
            return DateMention(matched, LocalDateTime.of(day, LocalTime.of(21, 0)).atZone(zone).toInstant().toEpochMilli(), conf, false)
        }
        val ldt = LocalDateTime.of(day, time ?: LocalTime.of(9, 0))
        return DateMention(listOf(matched, timeMatch?.value ?: "").filter { it.isNotBlank() }.joinToString(" "),
            ldt.atZone(zone).toInstant().toEpochMilli(), conf, time != null)
    }

    private fun parseTime(m: MatchResult): LocalTime? {
        var h = m.groupValues[1].toInt()
        val min = m.groups[2]?.value?.toInt() ?: when (m.groups[3]?.value) { "media" -> 30; "cuarto" -> 15; else -> 0 }
        when (m.groups[4]?.value) {
            "tarde", "noche" -> if (h < 12) h += 12
            "manana" -> {}
            null -> if (h in 1..7) h += 12 // [ASSUMPTION] "a las 5" sin contexto = 17:00
        }
        return if (h in 0..23 && min in 0..59) LocalTime.of(h, min) else null
    }
}
