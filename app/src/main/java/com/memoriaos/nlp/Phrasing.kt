package com.memoriaos.nlp

/**
 * Redacción natural de lo que se guarda y se muestra. Convierte frases dichas en primera persona en tareas claras:
 *  - Tu promesa  "Te paso el presupuesto mañana a las 10"   -> "Pasarle el presupuesto mañana a las 10"
 *  - Promesa ajena "Yo te mando los planos el lunes"        -> "Mandarte los planos el lunes"
 *  - "Tengo que llamar al plomero" / "No te olvides de traer el vino" -> "Llamar al plomero" / "Traer el vino"
 */
object Phrasing {
    private val verbs = mapOf(
        "paso" to "pasar", "mando" to "mandar", "envio" to "enviar", "llamo" to "llamar", "aviso" to "avisar",
        "confirmo" to "confirmar", "escribo" to "escribir", "devuelvo" to "devolver", "traigo" to "traer",
        "presto" to "prestar", "busco" to "buscar", "consigo" to "conseguir", "averiguo" to "averiguar", "comparto" to "compartir",
    )
    private val leadIns = listOf(
        listOf("tengo", "que"), listOf("tenes", "que"), listOf("voy", "a"), listOf("vas", "a"), listOf("me", "comprometo", "a"),
        listOf("me", "encargo", "de"), listOf("quedo", "en"), listOf("no", "te", "olvides", "de"), listOf("no", "te", "olvides"),
        listOf("acordate", "de"), listOf("acordate"), listOf("hay", "que"),
        listOf("recordame", "de"), listOf("recordame", "que"), listOf("recordame", "para"), listOf("recordame"), listOf("anota", "que"),
        listOf("agenda", "que"), listOf("haceme", "acordar", "de"), listOf("haceme", "acordar"),
    )

    /** Tu compromiso, como tarea. */
    fun myPromise(sentence: String) = rewrite(sentence, pronoun = "le")

    /** Lo que otra persona te prometió, como tarea suya hacia vos. */
    fun theirPromise(sentence: String) = rewrite(sentence, pronoun = "te")

    /** Pregunta amable para retomar algo que te prometieron. */
    fun askAbout(sentence: String): String {
        val words = tokens(sentence)
        val (orig, norm) = words
        var i = 0
        if (norm.getOrNull(i) == "yo") i++
        if (norm.getOrNull(i) == "te") verbs[norm.getOrNull(i + 1)]?.let { inf ->
            return "¿Pudiste ${inf}me ${orig.drop(i + 2).joinToString(" ").trimEnd('.', ' ')}?".replace(" ?", "?")
        }
        return "¿Cómo va lo de ${lower(rewrite(sentence, "te"))}?"
    }

    private fun rewrite(sentence: String, pronoun: String): String {
        val (orig, norm) = tokens(sentence)
        var i = 0
        while (norm.getOrNull(i) in setOf("dale", "bueno", "listo", "ok", "che", "perfecto", "buenisimo", "genial", "joya", "barbaro", "claro", "si", "vale")) i++
        if (norm.getOrNull(i) == "yo") i++
        // "te paso X" -> "pasarle X" / "pasarte X"
        if (norm.getOrNull(i) == "te") verbs[norm.getOrNull(i + 1)]?.let { inf ->
            return cap("$inf$pronoun " + orig.drop(i + 2).joinToString(" "))
        }
        for (lead in leadIns) {
            if (norm.drop(i).take(lead.size) == lead && norm.size > i + lead.size) return cap(orig.drop(i + lead.size).joinToString(" "))
        }
        return cap(orig.drop(i).joinToString(" "))
    }

    /** Quita una frase (dada en forma normalizada, p. ej. "en 20 minutos") del texto original, sin perder tildes. */
    fun removePhrase(original: String, normalizedPhrase: String): String {
        if (normalizedPhrase.isBlank()) return original
        val (orig, norm) = tokens(original)
        val target = normalizedPhrase.split(' ').filter { it.isNotBlank() }
        for (start in 0..norm.size - target.size) {
            if (norm.subList(start, start + target.size) == target) {
                return (orig.take(start) + orig.drop(start + target.size)).joinToString(" ")
            }
        }
        return original
    }

    /** Recupera del texto original (con tildes y mayúsculas) un fragmento hallado sobre su versión normalizada. */
    fun originalSpan(original: String, normalizedFragment: String): String? {
        val (orig, norm) = tokens(original)
        val target = normalizedFragment.trim().split(' ').filter { it.isNotBlank() }
        if (target.isEmpty()) return null
        for (start in 0..norm.size - target.size) {
            if (norm.subList(start, start + target.size) == target) return orig.subList(start, start + target.size).joinToString(" ").trimEnd('.', ',', ';')
        }
        return null
    }

    /** Recorta en el último espacio antes del límite, con "…": nunca a mitad de palabra. */
    fun clipWords(s: String, max: Int): String {
        val t = s.trim()
        if (t.length <= max) return t
        val cut = t.lastIndexOf(' ', max).takeIf { it > max / 2 } ?: max
        return t.substring(0, cut).trimEnd(',', ';', ':', '.') + "…"
    }

    /** Une partes con ". " sin puntos dobles. */
    fun sentence(s: String): String {
        val t = s.trim().trimEnd('.', ' ')
        return if (t.endsWith("?") || t.endsWith("!") || t.endsWith("…")) t else "$t."
    }

    /** Dato de una persona dicho en lenguaje natural. */
    fun fact(kind: String, key: String, value: String): String = when (kind) {
        "PLACE" -> "vive en $value"
        "WORK" -> "trabaja en $value"
        "BIRTHDAY" -> "cumple el $value"
        "FAMILY" -> "su ${key} se llama $value"
        "OBJECT_LOCATION" -> "${key.replaceFirstChar { it.uppercase() }}: $value"
        else -> value
    }

    // Tokens originales (sin puntuación pegada) y su forma normalizada, alineados.
    private fun tokens(s: String): Pair<List<String>, List<String>> {
        val orig = s.trim().trimEnd('.', '!', '?').split(Regex("\\s+")).map { it.trim(',', ';', ':', '¡', '¿', '"', '«', '»') }.filter { it.isNotBlank() }
        val pairs = orig.map { it to TextNorm.normalize(it) }.filter { it.second.isNotBlank() }
        return pairs.map { it.first } to pairs.map { it.second }
    }

    private fun cap(s: String) = s.trim().trimEnd('.', ',', ' ').replaceFirstChar { it.uppercase() }
    private fun lower(s: String) = s.replaceFirstChar { it.lowercase() }
}
