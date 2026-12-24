package com.memoriaos.nlp

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object PromptText {
    /**
     * "¿Conservás el audio de la charla con Juan (hoy 15:30)?" si se sabe con quién;
     * si no, "¿Conservás el audio de la charla del sábado 19 a las 15:30?". Siempre con la hora.
     */
    fun keepAudioQuestion(names: List<String>, startedAt: Long, zone: ZoneId, today: LocalDate = LocalDate.now(zone)): String {
        val dt = Instant.ofEpochMilli(startedAt).atZone(zone)
        val hour = "%02d:%02d".format(dt.hour, dt.minute)
        val d = dt.toLocalDate()
        val day = when (d) {
            today -> "hoy"
            today.minusDays(1) -> "ayer"
            else -> d.format(DateTimeFormatter.ofPattern("EEEE d", Locale("es", "AR")))
        }
        return if (names.isNotEmpty()) {
            val who = if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " y " + names.last()
            "¿Conservás el audio de la charla con $who ($day $hour)?"
        } else {
            val prefix = if (day == "hoy" || day == "ayer") "de $day a las" else "del $day a las"
            "¿Conservás el audio de la charla $prefix $hour?"
        }
    }
}
