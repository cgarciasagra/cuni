package com.memoriaos.nlp

import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Rutinas: "todos los días a las 9", "cada mañana", "de lunes a viernes a las 8", "los martes y jueves a las 18",
 * "todas las noches", "una vez por semana los domingos". Se guarda como texto compacto en el pendiente
 * ("D 09:00", "W 1,2,3,4,5 08:00") y la alarma se reprograma sola después de cada aviso.
 */
data class Recurrence(val days: Set<DayOfWeek>, val time: LocalTime) {
    val daily get() = days.size == 7

    fun encode(): String = (if (daily) "D" else "W " + days.sortedBy { it.value }.joinToString(",") { it.value.toString() }) +
        " %02d:%02d".format(time.hour, time.minute)

    /** Próxima vez estrictamente después de [after]. */
    fun next(after: ZonedDateTime): ZonedDateTime {
        var d = after.toLocalDate()
        repeat(8) {
            val c = d.atTime(time).atZone(after.zone)
            if (c.isAfter(after) && c.dayOfWeek in days) return c
            d = d.plusDays(1)
        }
        return after.plusDays(1)
    }

    fun nextMs(afterMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): Long =
        next(java.time.Instant.ofEpochMilli(afterMs).atZone(zone)).toInstant().toEpochMilli()

    /** "todos los días a las 9:00", "de lunes a viernes a las 8:00", "los martes y jueves a las 18:00". */
    fun describe(): String {
        val t = "a las %d:%02d".format(time.hour, time.minute)
        val names = days.sortedBy { it.value }.map { DAY_NAMES[it]!! }
        return when {
            daily -> "todos los días $t"
            days == WEEKDAYS -> "de lunes a viernes $t"
            days == WEEKEND -> "los fines de semana $t"
            names.size == 1 -> "todos los ${names[0]} $t"
            else -> "los " + names.dropLast(1).joinToString(", ") + " y " + names.last() + " $t"
        }
    }

    companion object {
        val ALL = DayOfWeek.values().toSet()
        val WEEKDAYS = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
        val WEEKEND = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        private val DAY_NAMES = mapOf(DayOfWeek.MONDAY to "lunes", DayOfWeek.TUESDAY to "martes", DayOfWeek.WEDNESDAY to "miércoles",
            DayOfWeek.THURSDAY to "jueves", DayOfWeek.FRIDAY to "viernes", DayOfWeek.SATURDAY to "sábados", DayOfWeek.SUNDAY to "domingos")
        private val dayWord = mapOf("lunes" to DayOfWeek.MONDAY, "martes" to DayOfWeek.TUESDAY, "miercoles" to DayOfWeek.WEDNESDAY,
            "jueves" to DayOfWeek.THURSDAY, "viernes" to DayOfWeek.FRIDAY, "sabado" to DayOfWeek.SATURDAY, "sabados" to DayOfWeek.SATURDAY,
            "domingo" to DayOfWeek.SUNDAY, "domingos" to DayOfWeek.SUNDAY)

        private val reDaily = Regex("""\b(todos los dias|todo los dias|cada dia|diariamente|todas las (mananas|tardes|noches)|cada (manana|tarde|noche))\b""")
        private val reWeekdays = Regex("""\b(de lunes a viernes|los dias de semana|dias habiles|entre semana)\b""")
        private val reWeekend = Regex("""\b(los fines de semana|cada fin de semana|sabados y domingos)\b""")
        private val reDays = Regex("""\b(?:todos los|cada|los)\s+((?:lunes|martes|miercoles|jueves|viernes|sabados?|domingos?)(?:\s*(?:,|y)\s*(?:los\s+)?(?:lunes|martes|miercoles|jueves|viernes|sabados?|domingos?))*)""")
        private val reTime = Regex("""\ba las? (\d{1,2})(?:(?::|\.| y )(\d{2}|media|cuarto))?\s*(?:hs?\b|horas?\b)?\s*(de la manana|de la tarde|de la noche|am|pm)?""")

        fun parse(text: String): Recurrence? {
            val n = TextNorm.normalize(text)
            val days: Set<DayOfWeek> = when {
                reWeekdays.containsMatchIn(n) -> WEEKDAYS
                reWeekend.containsMatchIn(n) -> WEEKEND
                reDaily.containsMatchIn(n) -> ALL
                else -> reDays.find(n)?.groupValues?.get(1)?.split(Regex("""\s*(?:,|y)\s*(?:los\s+)?"""))
                    ?.mapNotNull { dayWord[it.trim()] }?.toSet()?.takeIf { it.isNotEmpty() } ?: return null
            }
            val time = reTime.find(n)?.let { m ->
                var h = m.groupValues[1].toInt()
                val min = when (m.groupValues[2]) { "" -> 0; "media" -> 30; "cuarto" -> 15; else -> m.groupValues[2].toInt() }
                val part = m.groupValues[3]
                if ((part == "de la tarde" || part == "de la noche" || part == "pm") && h < 12) h += 12
                if (part == "" && h in 1..6 && !n.contains("manana")) h += 12   // "a las 5" sin más: de la tarde
                if (h in 0..23 && min in 0..59) LocalTime.of(h, min) else null
            } ?: when {
                n.contains("manana") -> LocalTime.of(8, 0)
                n.contains("tarde") -> LocalTime.of(17, 0)
                n.contains("noche") -> LocalTime.of(21, 0)
                else -> LocalTime.of(9, 0)
            }
            return Recurrence(days, time)
        }

        /** Saca de la tarea las palabras de la rutina: "tomar la pastilla todos los días a las 9" → "tomar la pastilla". */
        fun strip(text: String): String {
            var t = text
            listOf("""(?i)\b(todos|todas) l[oa]s (d[ií]as|mañanas|tardes|noches)\b""", """(?i)\bcada (d[ií]a|mañana|tarde|noche|fin de semana)\b""",
                """(?i)\bde lunes a viernes\b""", """(?i)\b(los )?fines de semana\b""", """(?i)\bdiariamente\b""",
                """(?i)\b(todos los|cada|los) (lunes|martes|mi[eé]rcoles|jueves|viernes|s[aá]bados?|domingos?)((\s*(,|y)\s*(los )?(lunes|martes|mi[eé]rcoles|jueves|viernes|s[aá]bados?|domingos?))*)""",
                """(?i)\ba las? \d{1,2}((:|\.| y )(\d{2}|media|cuarto))?\s*(hs|horas?)?\s*(de la (mañana|tarde|noche)|am|pm)?""")
                .forEach { t = Regex(it).replace(t, " ") }
            return t.replace(Regex("\\s+"), " ").trim().trim(',', '.', ' ').replaceFirstChar { it.uppercase() }
        }

        fun decode(s: String?): Recurrence? = runCatching {
            if (s.isNullOrBlank()) return null
            val parts = s.trim().split(" ")
            val (hh, mm) = parts.last().split(":").map { it.toInt() }
            val days = if (parts[0] == "D") ALL else parts[1].split(",").map { DayOfWeek.of(it.toInt()) }.toSet()
            Recurrence(days, LocalTime.of(hh, mm))
        }.getOrNull()
    }
}
