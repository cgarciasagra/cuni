package com.memoriaos.nlp

import com.memoriaos.data.Confidence
import com.memoriaos.data.FactKind
import com.memoriaos.data.Owed
import com.memoriaos.data.PersonEntity

/**
 * Extractor determinista (default en gama baja/media y fallback universal del LLM).
 * Trabaja sobre líneas [Yo]/[Otro]: quién habla define el sentido del compromiso (yo debo / me deben).
 * Nunca inventa: cada compromiso, fecha y hecho sale de una frase literal del transcript.
 */
class RuleBasedExtractor(private val dates: SpanishDateParser = SpanishDateParser()) : Extractor {
    override val name = "reglas-v1"

    private val strongFirstPerson = Regex("""\b(te (paso|mando|envio|llamo|aviso|confirmo|escribo|devuelvo|presto|traigo)|me (encargo|comprometo|ocupo)|quedo en|yo (te|le) (paso|mando|aviso|llamo)|recordame|anota que|agenda que)\b""")
    private val weakFirstPerson = Regex("""\b(tengo que|voy a|hay que|vamos a|nos vemos|quedamos)\b""")
    private val reminderToListener = Regex("""\b(no te olvides|acordate|no te olvide)\b""")
    private val agreement = Regex("""\b(quedamos (en|que)|acordamos|entonces queda|trato hecho|cerramos (en|asi)|lo dejamos (en|asi))\b""")
    private val vocative = Regex("""\b(?:[Hh]ola|[Cc]he|[Cc]hau|[Gg]racias|[Mm]ir[aá]|[Ee]scuch[aá]|[Dd]ale),?\s+([A-ZÁÉÍÓÚÑ][a-záéíóúñ]{2,})""")
    private val capitalized = Regex("""(?<=[a-záéíóúñ,]\s)([A-ZÁÉÍÓÚÑ][a-záéíóúñ]{2,})""")

    private val reObject = Regex("""\b(?:deje|guarde|puse|meti|escondi)\s+(?:las|los|el|la|mis|mi)\s+([a-zñ]+(?: de [a-zñ]+)?)\s+((?:en|arriba de|abajo de|adentro de|al lado de|detras de|atras de)\s+.{3,50})""")
    private val reObjectState = Regex("""\b(?:las|los|el|la|mis|mi)\s+([a-zñ]+)\s+(?:quedo|quedaron|esta|estan)\s+((?:en|arriba de|abajo de|adentro de|al lado de)\s+.{3,50})""")
    private val reBirthdaySelf = Regex("""\bcumplo(?: anos)? el (\d{1,2} de [a-z]+|\d{1,2}/\d{1,2})""")
    private val reBirthdayOther = Regex("""\b([a-zñ]{3,}) cumple(?: anos)? el (\d{1,2} de [a-z]+|\d{1,2}/\d{1,2})""")
    private val reFamily = Regex("""\bmi (hija|hijo|esposa|esposo|marido|mujer|novia|novio|mama|papa|hermana|hermano|pareja|perro|perra|gato|gata) se llama ([a-zñ]+)""")
    private val reWork = Regex("""\b(?:trabajo|laburo|estoy trabajando|empece a trabajar) (?:en|para) (.{3,40})""")
    private val rePlace = Regex("""\b(?:me mude a|me voy a vivir a|me voy a mudar a|vivo en) (.{3,30})""")
    private val rePreference = Regex("""\b(me encanta(?:n)?|me gusta(?:n)? mucho|soy fan de|odio|no me gusta(?:n)?|soy vegetarian[oa]|soy vegan[oa]) ?(.{0,40})""")

    override suspend fun extract(transcript: String, knownPersons: List<PersonEntity>, episodeStartMs: Long): Extraction {
        val lines = TranscriptLine.parse(transcript)
        val fullNorm = TextNorm.normalize(transcript)

        // Personas: conocidas por alias + candidatas nuevas (vocativo 1 vez o mayúscula repetida ≥2).
        val known = knownPersons.filter { it.relationship != "self" }.filter { p ->
            (p.aliases() + p.displayName).any { a -> val n = TextNorm.normalize(a); n.length >= 3 && Regex("\\b${Regex.escape(n)}\\b").containsMatchIn(fullNorm) }
        }.map { it.displayName }
        val candCount = HashMap<String, Int>()
        lines.forEach { l -> capitalized.findAll(l.text).forEach { candCount.merge(it.groupValues[1], 1, Int::plus) } }
        val vocatives = lines.flatMap { l -> vocative.findAll(l.text).map { it.groupValues[1] }.toList() }
        val candidates = (vocatives + candCount.filter { it.value >= 2 }.keys)
            .filter { TextNorm.normalize(it) !in NOT_NAMES && TextNorm.normalize(it) !in TextNorm.STOPWORDS }
            .filter { c -> known.none { TextNorm.normalize(it) == TextNorm.normalize(c) } }
            .distinct()
        val persons = (known + candidates).distinct().take(6)
        val mainOther = persons.singleOrNull()

        val commitments = mutableListOf<ExtractedCommitment>()
        val agreements = mutableListOf<String>()
        val facts = mutableListOf<ExtractedFact>()
        val events = mutableListOf<LifeEvent>()

        for (line in lines) for (sentence in TextNorm.sentences(line.text)) {
            val n = TextNorm.normalize(sentence)
            if (agreement.containsMatchIn(n)) agreements += clip(sentence)

            val strong = strongFirstPerson.containsMatchIn(n)
            val weak = weakFirstPerson.containsMatchIn(n)
            val remind = reminderToListener.containsMatchIn(n)
            if (strong || weak || remind) {
                val date = dates.parse(sentence, episodeStartMs)
                // "voy a…", "nos vemos…" sin fecha concreta (día u hora) = charla, no compromiso.
                val weakOnly = weak && !strong && !remind
                if (!(weakOnly && (date == null || date.confidence == Confidence.BAJA))) {
                    val owed = when {
                        remind -> if (line.isOwner) Owed.TO_ME else Owed.BY_ME
                        else -> if (line.isOwner) Owed.BY_ME else Owed.TO_ME
                    }
                    val isNote = Regex("""^(recordame|recuerdame|recordarme|acordame|anota que|agenda que|agendame|haceme acordar)\b""").containsMatchIn(n)
                    val base = if (isNote && date != null) Phrasing.removePhrase(sentence, date.text)
                        // Lo que quede de "cuándo" no es parte de la tarea ("comprar pan mañana" → "comprar pan").
                        .replace(Regex("""(?i)\s*\b(pasado mañana|de la mañana|de la tarde|de la noche|del mediodía|del mediodia|mañana|hoy|esta tarde|esta noche|a la tarde|a la noche|a la mañana|por la tarde|por la noche|por la mañana)\b"""), "")
                        .replace(Regex("""(?i)\s*\b(?:a|para)\s+las?\s+\d{1,2}(?::\d{2})?(?:\s*(?:hs|horas|h))?\b"""), "")
                        .replace(Regex("\\s+"), " ").trim() else sentence
                    commitments += ExtractedCommitment(
                        description = clip(if (owed == Owed.BY_ME) Phrasing.myPromise(base) else Phrasing.theirPromise(base)),
                        owed = owed,
                        personName = mainOther,
                        dueAt = date?.epochMs,
                        confidence = date?.confidence ?: Confidence.BAJA,
                        evidence = sentence,
                    )
                }
            }
            extractFacts(n, sentence, line.isOwner, mainOther, persons, facts)
            // Eventos que cuenta la OTRA persona sobre su vida, para preguntarle después cómo le fue.
            if (!line.isOwner && mainOther != null) LifeEventParser.parse(sentence, dates, episodeStartMs)?.let { events += it.copy(personName = mainOther) }
        }

        val topics = topTopics(lines, persons)
        val hooks = buildList {
            commitments.firstOrNull { it.owed == Owed.TO_ME }?.let { add(Phrasing.askAbout(it.evidence)) }
            topics.take(2).forEach { add("¿Cómo siguió lo de ${topicPhrase(it, lines)}?") }
            if (isEmpty()) add("¿Qué novedades hay desde la última vez?")
        }.take(2)

        return Extraction(
            personNames = persons,
            topics = topics,
            agreements = agreements.distinct().take(5),
            commitments = commitments.distinctBy { TextNorm.normalize(it.description) }.take(8),
            hookQuestions = hooks,
            facts = facts.distinctBy { Triple(it.personName, it.kind, it.key) },
            summary = extractiveSummary(lines, topics, mainOther),
            chunks = Chunker.chunk(lines),
            engine = name,
            lifeEvents = events.distinctBy { it.noun },
        )
    }

    private fun extractFacts(n: String, sentence: String, isOwner: Boolean, mainOther: String?, persons: List<String>, out: MutableList<ExtractedFact>) {
        fun orig(v: String) = Phrasing.originalSpan(sentence, v) ?: v
        // Hechos del hablante: si es el dueño -> personName=null (dueño); si es otro -> sólo si sabemos quién es.
        val speaker: String? = if (isOwner) null else mainOther
        val speakerKnown = isOwner || mainOther != null
        if (isOwner) {
            (reObject.find(n) ?: reObjectState.find(n))?.let {
                out += ExtractedFact(null, FactKind.OBJECT_LOCATION, it.groupValues[1].trim(), orig(it.groupValues[2].trim()), Confidence.ALTA)
            }
        }
        if (speakerKnown) {
            reBirthdaySelf.find(n)?.let { out += ExtractedFact(speaker, FactKind.BIRTHDAY, "cumpleaños", orig(it.groupValues[1]), Confidence.ALTA) }
            reFamily.find(n)?.let { out += ExtractedFact(speaker, FactKind.FAMILY, it.groupValues[1], orig(it.groupValues[2]).replaceFirstChar(Char::uppercase), Confidence.ALTA) }
            reWork.find(n)?.let { out += ExtractedFact(speaker, FactKind.WORK, "trabajo", orig(it.groupValues[1].trim()), Confidence.MEDIA) }
            rePlace.find(n)?.let { out += ExtractedFact(speaker, FactKind.PLACE, "vive", orig(it.groupValues[1].trim()), Confidence.MEDIA) }
            rePreference.find(n)?.let { m ->
                val v = (m.groupValues[1] + " " + m.groupValues[2]).trim()
                if (v.length > 8) out += ExtractedFact(speaker, FactKind.PREFERENCE, TextNorm.contentTokens(m.groupValues[2]).firstOrNull() ?: "gusto", orig(v), Confidence.MEDIA)
            }
        }
        reBirthdayOther.find(n)?.let { m ->
            val who = persons.firstOrNull { TextNorm.normalize(it) == m.groupValues[1] }
            if (who != null) out += ExtractedFact(who, FactKind.BIRTHDAY, "cumpleaños", m.groupValues[2], Confidence.ALTA)
        }
    }

    private fun topTopics(lines: List<TranscriptLine>, persons: List<String>): List<String> {
        val personTokens = persons.map(TextNorm::normalize).toSet()
        val counts = HashMap<String, Int>()
        lines.forEach { l -> TextNorm.contentTokens(l.text).filter { it.length >= 5 && it !in personTokens }.forEach { counts.merge(it, 1, Int::plus) } }
        return counts.filter { it.value >= 2 }.entries.sortedByDescending { it.value }.take(5).map { it.key }
    }

    private fun extractiveSummary(lines: List<TranscriptLine>, topics: List<String>, mainOther: String?): String {
        if (lines.isEmpty()) return ""
        val topicSet = topics.toSet()
        fun who(l: TranscriptLine) = when { l.isOwner -> "Vos"; l.speaker == "Otro" && mainOther != null -> mainOther; else -> l.speaker }
        return lines.withIndex()
            .sortedByDescending { (_, l) -> TextNorm.contentTokens(l.text).count { it in topicSet } * 10 + minOf(l.text.length, 120) / 30 }
            .take(3).sortedBy { it.index }
            .joinToString(" ") { (_, l) -> "${who(l)}: ${Phrasing.sentence(Phrasing.clipWords(l.text, 140))}" }
    }

    private fun clip(s: String, max: Int = 140) = Phrasing.clipWords(s, max)

    /** "mudanza" -> "la mudanza", tomando el artículo y las tildes de como se dijo en la charla. */
    private fun topicPhrase(topic: String, lines: List<TranscriptLine>): String {
        for (l in lines) for (art in listOf("el", "la", "los", "las")) {
            Phrasing.originalSpan(l.text, "$art $topic")?.let { return it.replaceFirstChar { c -> c.lowercase() } }
        }
        for (l in lines) Phrasing.originalSpan(l.text, topic)?.let { return it }
        return topic
    }
    private fun shorten(s: String) = clip(s, 70)

    private companion object {
        val NOT_NAMES = setOf(
            "bueno", "che", "dale", "hola", "claro", "gracias", "igual", "mira", "buenas", "senor", "senora", "dios",
            "argentina", "buenos", "aires", "google", "whatsapp", "instagram", "netflix", "youtube", "lunes", "martes",
            "miercoles", "jueves", "viernes", "sabado", "domingo", "enero", "febrero", "marzo", "abril", "mayo", "junio",
            "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre", "perfecto", "listo", "genial", "obvio",
            "nada", "ahora", "despues", "vamos", "tranqui", "chau", "escucha", "okay", "posta",
        )
    }
}
