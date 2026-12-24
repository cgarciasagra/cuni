package com.memoriaos.nlp

/** Disparador de un recordatorio por situación (memoria prospectiva), no por hora. */
sealed interface ContextTrigger {
    data class Person(val name: String) : ContextTrigger
    data object ArriveHome : ContextTrigger
    data object LeaveHome : ContextTrigger
}

data class ContextReminderSpec(val trigger: ContextTrigger, val task: String)

/**
 * "Recordame cuando vea a Juan que le devuelva el libro"      -> Person(Juan), "Devolverle el libro"... (texto tal cual)
 * "Cuando llegue a casa recordame sacar la carne del freezer" -> ArriveHome
 * "La próxima vez que hable con mi vieja, preguntale por…"    -> Person(mi vieja)
 */
object ContextReminderParser {
    private const val NAME = """([a-zñ]+(?: [a-zñ]+)?)"""
    private val rePerson = Regex("""\b(?:cuando|la proxima vez que|apenas|ni bien) (?:vea a|vea al|vea|hable con|me cruce con|este con|me junte con|llame a|me llame|me escriba) $NAME\b""")
    private val reArrive = Regex("""\b(?:cuando|apenas|ni bien|al) (?:llegue|llegar) a (?:casa|mi casa)\b""")
    private val reLeave = Regex("""\b(?:cuando|apenas|ni bien|antes de|al) (?:salga|salir) de (?:casa|mi casa)\b""")
    private val nameStop = setOf("que", "de", "para", "y", "a", "por", "el", "la", "le", "lo", "si", "en", "recordame", "acordame", "haceme")
    private val kinship = setOf("mi")   // "mi vieja", "mi hermano": se conserva el posesivo

    fun parse(text: String): ContextReminderSpec? {
        // Tokens originales (con tildes) alineados con su versión normalizada, para recortar sin perder palabras.
        val orig = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val norm = orig.map { TextNorm.normalize(it) }
        val idx = norm.indices.filter { norm[it].isNotEmpty() }
        val joined = idx.joinToString(" ") { norm[it] }
        val starts = IntArray(idx.size)
        run { var pos = 0; idx.forEachIndexed { k, i -> starts[k] = pos; pos += norm[i].length + 1 } }
        fun tokenAt(charPos: Int) = starts.indexOfLast { it <= charPos }.coerceAtLeast(0)

        val removeK = HashSet<Int>()
        val trigger: ContextTrigger = run {
            val ra = reArrive.find(joined) ?: reLeave.find(joined)
            if (ra != null) {
                for (k in tokenAt(ra.range.first)..tokenAt(ra.range.last)) removeK += k
                return@run if (reArrive.containsMatchIn(ra.value)) ContextTrigger.ArriveHome else ContextTrigger.LeaveHome
            }
            val m = rePerson.find(joined) ?: return null
            val words = m.groupValues[1].split(' ')
            val nameWords = if (words.first() in kinship && words.size > 1) words.take(2) else words.takeWhile { it !in nameStop }
            if (nameWords.isEmpty()) return null
            val nameStart = m.groups[1]!!.range.first
            val nameEnd = nameStart + nameWords.joinToString(" ").length - 1
            for (k in tokenAt(m.range.first)..tokenAt(nameEnd)) removeK += k
            ContextTrigger.Person(nameWords.joinToString(" "))
        }
        // Quitar "Cuni," y la orden ("recordame", "haceme acordar", "anotá que").
        idx.forEachIndexed { k, i ->
            val w = norm[i]
            if (w in setOf("recordame", "recordarme", "acordame", "memorian")) removeK += k
            if (w == "haceme" && norm.getOrNull(idx.getOrNull(k + 1) ?: -1) == "acordar") { removeK += k; removeK += k + 1 }
            if (w == "anota" && norm.getOrNull(idx.getOrNull(k + 1) ?: -1) == "que") { removeK += k; removeK += k + 1 }
        }
        val kept = idx.filterIndexed { k, _ -> k !in removeK }.map { orig[it].trim(',', ';', ':') }.filter { it.isNotBlank() }.toMutableList()
        while (kept.isNotEmpty() && TextNorm.normalize(kept.first()) in setOf("que", "de", "a")) kept.removeAt(0)
        val task = kept.joinToString(" ").trimEnd('.', ',').replaceFirstChar { it.uppercase() }.ifBlank { text.trim() }
        return ContextReminderSpec(trigger, task)
    }
}

/** Un evento en la vida de otra persona que vale la pena seguir: "el jueves tengo la entrevista". */
data class LifeEvent(val personName: String?, val noun: String, val atMs: Long?, val evidence: String) {
    /** Pregunta de seguimiento natural, para después del evento. */
    val question: String get() = "¿Cómo te fue ${prep(noun)}?"

    private fun prep(n: String) = when (n) {
        "viaje", "examen", "parcial", "final", "partido", "casamiento", "cumpleanos", "acto", "show", "recital", "torneo", "concurso" ->
            "en el ${pretty(n)}"
        "vacaciones" -> "en las vacaciones"
        "mudanza", "entrevista", "reunion", "presentacion", "audiencia", "fiesta", "boda", "obra", "competencia", "carrera", "maraton" ->
            "en la ${pretty(n)}"
        else -> "con lo de ${pretty(n)}"
    }

    private fun pretty(n: String) = when (n) {
        "reunion" -> "reunión"; "presentacion" -> "presentación"; "cumpleanos" -> "cumpleaños"; "maraton" -> "maratón"; else -> n
    }
}

/**
 * Detecta eventos futuros que la OTRA persona cuenta de sí misma. Deliberadamente sin términos médicos:
 * la salud de terceros es un dato sensible y no se guarda.
 */
object LifeEventParser {
    private val nouns = listOf(
        "entrevista", "examen", "parcial", "final", "viaje", "vacaciones", "mudanza", "casamiento", "boda", "cumpleanos",
        "reunion", "presentacion", "partido", "audiencia", "fiesta", "acto", "show", "recital", "torneo", "concurso",
        "competencia", "carrera", "maraton", "obra",
    )
    private val re = Regex("""\b(?:tengo|tenemos|voy a tener|me toca|nos toca|es|empiezo|arranco|rindo|juego|jugamos|corro|me caso|nos casamos|me mudo|nos mudamos|me voy de|nos vamos de)\b(?:\s+(?:la|el|las|los|una|un|mi|mis))?\s+(${nouns.joinToString("|")})\b""")
    private val reMove = Regex("""\b(me mudo|nos mudamos)\b""")
    private val reMarry = Regex("""\b(me caso|nos casamos)\b""")
    private val reTrip = Regex("""\b(me voy de viaje|nos vamos de viaje|me voy a|nos vamos a)\b""")

    fun parse(sentence: String, dates: SpanishDateParser, referenceMs: Long): LifeEvent? {
        val n = TextNorm.normalize(sentence)
        val noun = re.find(n)?.groupValues?.get(1)
            ?: when {
                reMove.containsMatchIn(n) -> "mudanza"
                reMarry.containsMatchIn(n) -> "casamiento"
                reTrip.containsMatchIn(n) && dates.parse(sentence, referenceMs) != null -> "viaje"
                else -> return null
            }
        val date = dates.parse(sentence, referenceMs)
        // Sin fecha sólo vale si está claramente en futuro ("voy a tener", "me toca", "me mudo").
        if (date == null && !Regex("""\b(voy a|vamos a|me toca|nos toca|me mudo|nos mudamos|me caso|nos casamos|proximo|proxima)\b""").containsMatchIn(n)) return null
        if (date != null && date.epochMs < referenceMs - 3_600_000L) return null   // ya pasó
        return LifeEvent(null, noun, date?.epochMs, sentence.trim())
    }
}
