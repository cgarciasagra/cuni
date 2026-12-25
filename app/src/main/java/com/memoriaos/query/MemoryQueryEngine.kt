package com.memoriaos.query

import com.memoriaos.data.ActionItemEntity
import com.memoriaos.data.FactKind
import com.memoriaos.data.MemoriaDatabase
import com.memoriaos.data.MemoryChunkEntity
import com.memoriaos.data.Owed
import com.memoriaos.data.PersonEntity
import com.memoriaos.nlp.HashedEmbedder
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.nlp.TranscriptLine
import com.memoriaos.nlp.SummarySections
import com.memoriaos.nlp.TextNorm
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.exp

sealed interface QueryIntent {
    data class PreMeeting(val name: String) : QueryIntent
    data class OpenLoops(val name: String?) : QueryIntent
    data class WhereIs(val obj: String) : QueryIntent
    data class PersonFacts(val name: String) : QueryIntent
    data object Today : QueryIntent
    data class Search(val text: String) : QueryIntent
    /** "¿Qué me dijo Juan sobre el presupuesto?" — busca sólo en las líneas de la otra persona. */
    data class SaidBy(val name: String, val topic: String?) : QueryIntent
    /** "¿Qué dije?", "¿de qué hablé?", "mi última charla", "¿qué dije sobre X?". */
    data class LastConversation(val topic: String?) : QueryIntent
    /** "¿Qué hablamos con Juan ayer?": daysAgo 0 = hoy, 1 = ayer, 2 = anteayer, null = la más reciente. */
    data class TalkedWith(val name: String, val daysAgo: Int?) : QueryIntent
}

data class Briefing(
    val person: PersonEntity,
    val lastSeenAt: Long?,
    val summary: String,
    val iOwe: List<ActionItemEntity>,
    val theyOwe: List<ActionItemEntity>,
    val facts: List<String>,
    val hooks: List<String>,
    val contextTasks: List<String> = emptyList(),
    val followUps: List<String> = emptyList(),
) {
    /** Texto corto (~20–30 s de TTS). Lo más accionable primero. */
    fun spoken(): String = buildString {
        val days = lastSeenAt?.let { TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis() - it) }
        append("Con ${person.displayName}: ")
        append(when (days) { null -> "no tengo charlas guardadas. "; 0L -> "hablaron hoy. "; 1L -> "hablaron ayer. "; else -> "la última charla fue hace $days días. " })
        if (contextTasks.isNotEmpty()) append("Acordate: ").append(contextTasks.joinToString("; ") { it.trimEnd('.') }).append(". ")
        followUps.firstOrNull()?.let { append("Preguntale: ").append(it).append(" ") }
        if (summary.isNotBlank()) append(com.memoriaos.nlp.Phrasing.sentence(com.memoriaos.nlp.Phrasing.clipWords(summary, 220))).append(" ")
        if (iOwe.isNotEmpty()) append("Vos le debías: ").append(iOwe.take(2).joinToString("; ") { it.description.trimEnd('.') }).append(". ")
        if (theyOwe.isNotEmpty()) append("${person.displayName} te debía: ").append(theyOwe.take(2).joinToString("; ") { it.description.trimEnd('.') }).append(". ")
        facts.take(1).forEach { append("Dato: ").append(it.trimEnd('.')).append(". ") }
        hooks.firstOrNull()?.let { append("Para arrancar: ").append(it) }
    }
}

sealed interface QueryResult {
    val spokenText: String
    data class BriefingResult(val briefing: Briefing) : QueryResult { override val spokenText get() = briefing.spoken() }
    data class Ambiguous(val candidates: List<PersonEntity>) : QueryResult {
        override val spokenText get() = "¿A quién te referís: ${candidates.joinToString(", ") { it.displayName }}?"
    }
    data class NotFound(val what: String) : QueryResult { override val spokenText get() = "No tengo nada guardado sobre «${what.trim().trimEnd('?', '.', ' ').trimStart('¿')}». Si me preguntabas otra cosa, decímelo de otra forma." }
    data class Text(override val spokenText: String) : QueryResult
    data class SearchResults(val hits: List<MemoryChunkEntity>, override val spokenText: String) : QueryResult
    /** La charla todavía se está grabando o transcribiendo: la UI la cierra, la procesa ya y vuelve a preguntar. */
    data class Pending(val episodeId: Long, override val spokenText: String) : QueryResult
    /** Un lugar para abrir en el mapa ("¿dónde estacioné?"). */
    data class Place(val lat: Double, val lon: Double, override val spokenText: String) : QueryResult
    /** Encontré la charla: "¿Querés un resumen o lo que dijo cada uno?". */
    data class ConversationChoice(val episodeId: Long, val person: String, override val spokenText: String) : QueryResult
}

class MemoryQueryEngine(private val db: MemoriaDatabase, private val embedder: HashedEmbedder) {
    private val zone = ZoneId.systemDefault()
    private val dayFmt = DateTimeFormatter.ofPattern("EEEE d 'de' MMMM", Locale("es", "AR"))

    private val rePreMeeting = Regex("""\b(?:me junto|me veo|nos vemos|me reuno|voy a ver a|veo a|ceno|almuerzo|desayuno|charlo|hablo|tengo reunion|tengo una reunion|juntada)\s+(?:hoy\s+|manana\s+|despues\s+)?con\s+([a-zñ]+(?:\s+[a-zñ]+)?)""")
    private val reSummaryOf = Regex("""\b(?:resumen|resumi)\b.*?\b(?:con|de)\s+([a-zñ]+(?:\s+[a-zñ]+)?)|\b(?:que hablamos|que hable|recordame)\b.*?\bcon\s+([a-zñ]+(?:\s+[a-zñ]+)?)""")
    private val reWhere = Regex("""\bdonde (?:deje|guarde|puse|estan|esta|quedaron|quedo) (?:las |los |el |la |mis |mi )?([a-zñ]+(?: de [a-zñ]+)?)""")
    private val reOwe = Regex("""\b(?:que le debo a|que me debe|pendientes con|que tengo pendiente con)\s+([a-zñ]+)""")
    private val reFacts = Regex("""\b(?:cuando cumple|que se de|datos de|como se llama (?:la hija|el hijo|la esposa|el marido|la pareja) de)\s+([a-zñ]+)""")
    private val reSaid = Regex("""\b(?:que|lo que) (?:me )?(?:dijo|conto|comento|explico|prometio|pidio) ([a-zñ]+)(?: (?:sobre|de|del|acerca de|respecto de|respecto a) (.+))?""")
    private val reLast = Regex("""\b(?:que|lo que) (?:dije|hable|estuve hablando|estaba diciendo|estuve diciendo|conte|comente)\b(?:.*?\b(?:sobre|de|del|acerca de) (.+))?|\bde que hable\b|\b(?:ultima|ultimas) (?:charla|charlas|conversacion|conversaciones)\b|\bque hablamos\b(?! con)|\bresumen de (?:hoy|la charla)\b|^(?:haceme|hace|hacer|dame|decime|quiero)?\s*(?:un |el )?resumen(?: de lo que (?:hable|hablamos|dije))?$""")
    private val reTalkedWith = Regex("""\b(?:que|de que) (?:hablamos|hable|hablaron|charlamos|charle|estuvimos hablando|estuve hablando|conversamos|converse)\b(?: [a-z]+)?? con ([a-zñ]+(?: [a-zñ]+)?)(?:.*?\b(hoy|ayer|anteayer|antes de ayer)\b)?""")
    private val reToday = Regex("""\b(que tengo hoy|que tengo que hacer|mis pendientes|pendientes de hoy|que me olvide)\b""")
    private val nameStop = setOf("haceme", "hace", "dame", "decime", "que", "y", "un", "una", "el", "la", "resumen", "para", "hoy", "manana", "ayer", "anteayer", "antes", "el")

    fun parseIntent(text: String): QueryIntent {
        val n = TextNorm.normalize(text)
        reWhere.find(n)?.let { return QueryIntent.WhereIs(it.groupValues[1]) }
        reSaid.find(n)?.let { return QueryIntent.SaidBy(cleanName(it.groupValues[1]), it.groupValues[2].ifBlank { null }) }
        reOwe.find(n)?.let { return QueryIntent.OpenLoops(cleanName(it.groupValues[1])) }
        reFacts.find(n)?.let { return QueryIntent.PersonFacts(cleanName(it.groupValues[1])) }
        reTalkedWith.find(n)?.let { m ->
            val day = when {
                Regex("""\b(anteayer|antes de ayer)\b""").containsMatchIn(n) -> 2
                Regex("""\bayer\b""").containsMatchIn(n) -> 1
                Regex("""\bhoy\b""").containsMatchIn(n) -> 0
                else -> null
            }
            return QueryIntent.TalkedWith(cleanName(m.groupValues[1]), day)
        }
        (rePreMeeting.find(n) ?: reSummaryOf.find(n))?.let { m ->
            val name = m.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return@let
            return QueryIntent.PreMeeting(cleanName(name))
        }
        reLast.find(n)?.let { return QueryIntent.LastConversation(it.groupValues.getOrNull(1)?.ifBlank { null }) }
        if (reToday.containsMatchIn(n)) return QueryIntent.Today
        return QueryIntent.Search(text)
    }

    private fun cleanName(raw: String): String {
        val r = raw.removePrefix("mi ").removePrefix("mis ").removePrefix("la ").removePrefix("el ")
        return r.split(' ').takeWhile { it !in nameStop }.joinToString(" ").ifBlank { r.split(' ').first() }
    }

    suspend fun answer(text: String): QueryResult = when (val intent = parseIntent(text)) {
        is QueryIntent.PreMeeting -> withPerson(intent.name) { QueryResult.BriefingResult(briefing(it)) }
        is QueryIntent.OpenLoops -> if (intent.name == null) today() else withPerson(intent.name) { p ->
            val items = db.actionItems().openForPerson(p.id)
            if (items.isEmpty()) QueryResult.Text("No hay pendientes abiertos con ${p.displayName}.")
            else QueryResult.Text(items.joinToString("\n") { "• ${if (it.owed == Owed.BY_ME.name) "Vos" else p.displayName}: ${it.description}${dueText(it.dueAt)}" })
        }
        is QueryIntent.WhereIs -> whereIs(intent.obj)
        is QueryIntent.PersonFacts -> withPerson(intent.name) { p ->
            val facts = db.facts().activeForPerson(p.id)
            if (facts.isEmpty()) QueryResult.NotFound("datos de ${p.displayName}")
            else QueryResult.Text(facts.joinToString("\n") { "• ${p.displayName} " + com.memoriaos.nlp.Phrasing.fact(it.kind, it.key, it.value) })
        }
        QueryIntent.Today -> today()
        is QueryIntent.Search -> search(intent.text)
        is QueryIntent.SaidBy -> withPerson(intent.name) { saidBy(it, intent.topic) }
        is QueryIntent.LastConversation -> lastConversation(intent.topic)
        is QueryIntent.TalkedWith -> withPerson(intent.name) { talkedWith(it, intent.daysAgo) }
    }

    private fun dayName(daysAgo: Int?) = when (daysAgo) { 0 -> "hoy"; 1 -> "ayer"; 2 -> "anteayer"; else -> null }

    /** Busca la charla con esa persona (ese día, si se dijo) y pregunta cómo la querés escuchar. */
    suspend fun talkedWith(p: PersonEntity, daysAgo: Int?): QueryResult {
        val all = db.episodes().keptWithPerson(p.id, 50)
        val list = if (daysAgo == null) all else {
            val day = java.time.LocalDate.now(zone).minusDays(daysAgo.toLong())
            all.filter { Instant.ofEpochMilli(it.startedAt).atZone(zone).toLocalDate() == day }
        }
        val label = dayName(daysAgo)
        if (list.isEmpty()) {
            // ¿Se está procesando justo ahora una charla con esa persona? (la más reciente sin terminar)
            val latest = db.episodes().latestConversation()
            if (latest != null && latest.processingStatus != com.memoriaos.data.ProcessingStatus.DONE.name && daysAgo in setOf(null, 0))
                return QueryResult.Pending(latest.id, "Estoy terminando de transcribir tu última charla… te respondo en un momento.")
            val other = all.firstOrNull()
            return QueryResult.Text("No encontré una charla con ${p.displayName}${label?.let { " $it" }.orEmpty()}." +
                (other?.let { " La última fue ${ago(it.startedAt)}." } ?: ""))
        }
        // Mejor una charla en la que esa persona HABLÓ (no una donde sólo la nombraste).
        val ep = list.firstOrNull { e -> e.transcriptText.orEmpty().let { t -> t.contains("[${p.displayName}]") || t.contains("[Otro") } } ?: list.first()
        val time = java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(java.util.Date(ep.startedAt))
        val head = when {
            list.size > 1 -> "${(label ?: "últimamente").replaceFirstChar { it.uppercase() }} hablaste ${list.size} veces con ${p.displayName}; la última, a las $time."
            label != null -> "${label.replaceFirstChar { it.uppercase() }} hablaste con ${p.displayName} a las $time."
            else -> "Tu última charla con ${p.displayName} fue ${ago(ep.startedAt)}."
        }
        return QueryResult.ConversationChoice(ep.id, p.displayName, "$head ¿Querés un resumen o lo que dijo cada uno?")
    }

    /** "El resumen": de qué se habló y qué quedó pendiente, en pocas frases para escuchar. */
    suspend fun conversationSummary(episodeId: Long): String {
        val ep = db.episodes().byId(episodeId) ?: return "No encontré esa charla."
        val sec = SummarySections.parse(ep.summaryMd)
        return buildString {
            append(sec["Resumen"]?.firstOrNull() ?: "Fue una charla corta.")
            sec["Temas"]?.takeIf { it.isNotEmpty() }?.let { append(" Temas: ").append(it.take(4).joinToString(", ")).append(".") }
            sec["Compromisos"]?.takeIf { it.isNotEmpty() }?.let { append(" Quedó pendiente: ").append(it.take(4).joinToString("; ")).append(".") }
        }.replace("..", ".")
    }

    /** "Lo que dijo cada uno": por persona, sus frases principales, en orden. */
    suspend fun conversationBySpeaker(episodeId: Long, maxPerSpeaker: Int = 5): String {
        val ep = db.episodes().byId(episodeId) ?: return "No encontré esa charla."
        val lines = SegmentLine.fromJson(ep.segmentsJson).ifEmpty {
            TranscriptLine.parse(ep.transcriptText.orEmpty()).map { SegmentLine(ep.startedAt, ep.startedAt, it.speaker, it.text, null) }
        }.filter { it.text.isNotBlank() }
        if (lines.isEmpty()) return "No quedó texto de esa charla."
        val order = lines.map { it.speaker }.distinct()
        return order.joinToString("\n\n") { spk ->
            val said = lines.filter { it.speaker == spk }.map { it.text.trim().trimEnd('.') }.take(maxPerSpeaker)
            val who = if (spk == "Yo") "Vos dijiste" else "${if (spk.startsWith("Otro")) "La otra persona" else spk} dijo"
            "$who: " + said.joinToString(". ") + "."
        }
    }

    private fun ago(ms: Long): String {
        val min = (System.currentTimeMillis() - ms) / 60_000
        return when {
            min < 1 -> "recién"
            min < 60 -> "hace $min min"
            min < 24 * 60 -> "hoy a las " + java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(java.util.Date(ms))
            else -> "el " + dayFmt.format(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate())
        }
    }

    /**
     * "¿Qué dije?": la charla más reciente. Si todavía se está grabando o transcribiendo, devuelve Pending
     * para que la UI la cierre y la procese en el momento. Con tema, busca en lo que se dijo (vos y los demás).
     */
    suspend fun lastConversation(topic: String?): QueryResult {
        val latest = db.episodes().latestConversation() ?: return QueryResult.Text(
            "Todavía no escuché ninguna charla. Revisá en Inicio que Cuni esté escuchando y que tu voz esté registrada.")
        val inProgress = latest.processingStatus != com.memoriaos.data.ProcessingStatus.DONE.name
        if (inProgress && System.currentTimeMillis() - latest.startedAt < 12 * 3_600_000L)
            return QueryResult.Pending(latest.id, "Estoy transcribiendo tu charla de ${ago(latest.startedAt)}… te respondo en un momento.")

        val kept = db.episodes().latestKept(if (topic == null) 1 else 20)
        val prefix = if (latest.keepDecision == com.memoriaos.data.KeepDecision.DISCARD.name && (kept.isEmpty() || kept[0].startedAt < latest.startedAt))
            "Lo último que escuché (${ago(latest.startedAt)}) lo descarté: ${latest.summaryMd?.removePrefix("Descartada: ") ?: "sin contenido útil"}.\n\n" else ""
        if (kept.isEmpty()) return QueryResult.Text(prefix.ifBlank { "Todavía no hay charlas guardadas." }.trim())

        if (topic != null) {
            val stems = TextNorm.contentTokens(topic).map(HashedEmbedder::stem).toSet()
            val hits = kept.flatMap { ep ->
                SegmentLine.fromJson(ep.segmentsJson).ifEmpty {
                    TranscriptLine.parse(ep.transcriptText.orEmpty()).map { SegmentLine(ep.startedAt, ep.startedAt, it.speaker, it.text, null) }
                }.map { l -> Triple(ep, l, TextNorm.contentTokens(l.text).map(HashedEmbedder::stem).count { it in stems }) }
            }.filter { it.third > 0 }.sortedWith(compareByDescending<Triple<*, *, Int>> { it.third }).take(3)
            if (hits.isEmpty()) return QueryResult.NotFound("lo que se dijo sobre $topic")
            return QueryResult.Text(prefix + hits.joinToString("\n") { (ep, l, _) ->
                "• ${ago(ep.startedAt).replaceFirstChar { it.uppercase() }}, ${if (l.isOwner) "vos" else l.speaker.lowercase()}: «${l.text}»"
            })
        }

        val ep = kept[0]
        val sec = SummarySections.parse(ep.summaryMd)
        val lines = SegmentLine.fromJson(ep.segmentsJson).ifEmpty {
            TranscriptLine.parse(ep.transcriptText.orEmpty()).map { SegmentLine(ep.startedAt, ep.startedAt, it.speaker, it.text, null) }
        }
        val mine = lines.filter { it.isOwner }.takeLast(3)
        val who = sec["Personas"].orEmpty().joinToString()
        return QueryResult.Text(buildString {
            append(prefix)
            append("Tu última charla fue ${ago(ep.startedAt)}")
            if (who.isNotBlank()) append(" con $who")
            append(".")
            sec["Resumen"]?.firstOrNull()?.let { append("\n\n").append(it) }
            if (mine.isNotEmpty()) append("\n\nLo que dijiste:\n").append(mine.joinToString("\n") { "«${it.text}»" })
            sec["Compromisos"]?.takeIf { it.isNotEmpty() }?.let { append("\n\nPendientes: ").append(it.joinToString("; ")) }
        })
    }

    data class Quote(val episodeId: Long, val at: Long, val speaker: String, val text: String, val hasAudio: Boolean, val multipleVoices: Boolean)

    /**
     * Citas textuales de lo que dijo la otra persona en charlas donde participó, ordenadas por
     * coincidencia con el tema y recencia. Si en esa charla hubo más de una voz ajena, se avisa:
     * no se puede asegurar cuál de ellas era la persona.
     */
    suspend fun quotesBy(p: PersonEntity, topic: String?, limit: Int = 3): List<Quote> {
        val topicStems = topic?.let { TextNorm.contentTokens(it).map(HashedEmbedder::stem).toSet() }.orEmpty()
        val out = mutableListOf<Pair<Quote, Int>>()
        for (ep in db.episodes().keptWithPerson(p.id, 40)) {
            val lines = SegmentLine.fromJson(ep.segmentsJson).ifEmpty {
                TranscriptLine.parse(ep.transcriptText.orEmpty()).map { SegmentLine(ep.startedAt, ep.startedAt, it.speaker, it.text, null) }
            }
            val others = lines.filter { !it.isOwner }
            val multi = others.map { it.speaker }.toSet().size > 1
            for (l in others) {
                val score = if (topicStems.isEmpty()) 1 else TextNorm.contentTokens(l.text).map(HashedEmbedder::stem).count { it in topicStems }
                if (score > 0) out += Quote(ep.id, l.startMs, l.speaker, l.text, l.file != null, multi) to score
            }
        }
        return out.sortedWith(compareByDescending<Pair<Quote, Int>> { it.second }.thenByDescending { it.first.at }).take(limit).map { it.first }
    }

    private suspend fun saidBy(p: PersonEntity, topic: String?): QueryResult {
        val quotes = quotesBy(p, topic)
        if (quotes.isEmpty()) return QueryResult.NotFound("lo que dijo ${p.displayName}${topic?.let { " sobre $it" } ?: ""}")
        val text = quotes.joinToString("\n") { q ->
            val day = dayFmt.format(Instant.ofEpochMilli(q.at).atZone(zone).toLocalDate())
            "• El $day, ${p.displayName}: «${q.text}»" +
                (if (q.multipleVoices) " (había más de una voz en esa charla)" else "") +
                (if (q.hasAudio) " 🔊" else "")
        }
        return QueryResult.Text(text + if (quotes.any { it.hasAudio }) "\n\n🔊 = podés escucharlo tal cual en Charlas." else "")
    }

    private suspend fun withPerson(name: String, block: suspend (PersonEntity) -> QueryResult): QueryResult {
        val matches = resolvePerson(name)
        return when (matches.size) {
            0 -> QueryResult.NotFound(name)
            1 -> block(matches[0])
            else -> QueryResult.Ambiguous(matches)
        }
    }

    /** Exacto por nombre/alias; si no, Levenshtein ≤1 (≤2 en nombres largos) para errores de STT. */
    suspend fun resolvePerson(name: String): List<PersonEntity> {
        val n = TextNorm.normalize(name)
        val persons = db.persons().all().filter { it.relationship != "self" }
        val exact = persons.filter { p -> (p.aliases() + p.displayName).any { TextNorm.normalize(it) == n } }
        if (exact.isNotEmpty()) return exact
        val first = persons.filter { p -> (p.aliases() + p.displayName).any { TextNorm.normalize(it).split(' ').first() == n } }
        if (first.isNotEmpty()) return first
        val tol = if (n.length >= 7) 2 else 1
        return persons.filter { p -> (p.aliases() + p.displayName).any { TextNorm.levenshtein(TextNorm.normalize(it), n) <= tol } }
    }

    suspend fun briefing(p: PersonEntity): Briefing {
        val last = db.episodes().lastKeptWithPerson(p.id)
        val sections = SummarySections.parse(last?.summaryMd)
        val open = db.actionItems().openForPerson(p.id)
        val facts = db.facts().activeForPerson(p.id)
            .filter { it.kind != FactKind.OBJECT_LOCATION.name }
            .map { com.memoriaos.nlp.Phrasing.fact(it.kind, it.key, it.value) }
        return Briefing(
            person = p,
            lastSeenAt = last?.startedAt,
            summary = sections["Resumen"]?.joinToString(" ").orEmpty(),
            iOwe = open.filter { it.owed == Owed.BY_ME.name },
            theyOwe = open.filter { it.owed == Owed.TO_ME.name },
            facts = facts,
            hooks = sections["Preguntas gancho"].orEmpty(),
            contextTasks = db.contextReminders().activeForPerson(p.id).map { it.task },
            followUps = db.followUps().dueForPerson(p.id, System.currentTimeMillis()).map { it.question },
        )
    }

    private suspend fun whereIs(obj: String): QueryResult {
        val key = TextNorm.normalize(obj)
        val stem = HashedEmbedder.stem(key)
        val hit = db.facts().activeByKind(FactKind.OBJECT_LOCATION.name)
            .firstOrNull { f -> val k = TextNorm.normalize(f.key); k == key || HashedEmbedder.stem(k) == stem || k.contains(stem) }
            ?: return QueryResult.NotFound("dónde dejaste $obj")
        val day = Instant.ofEpochMilli(hit.createdAt).atZone(zone).toLocalDate()
        return QueryResult.Text("${obj.replaceFirstChar { it.uppercase() }}: ${hit.value.trimEnd('.')}. Lo dijiste el ${dayFmt.format(day)}.")
    }

    /** "¿Qué tengo hoy?": vencido + hoy + cumpleaños de la semana. */
    suspend fun today(): QueryResult {
        val endOfDay = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val due = db.actionItems().dueBefore(endOfDay)
        val birthdays = upcomingBirthdays(7)
        if (due.isEmpty() && birthdays.isEmpty()) return QueryResult.Text("No tenés nada urgente para hoy.")
        val sb = StringBuilder()
        if (due.isNotEmpty()) sb.appendLine("Para hoy o vencido:").also { due.take(6).forEach { sb.appendLine("• ${it.description}${dueText(it.dueAt)}") } }
        if (birthdays.isNotEmpty()) sb.appendLine("Cumpleaños cercanos: ${birthdays.joinToString()}")
        return QueryResult.Text(sb.toString().trim())
    }

    suspend fun upcomingBirthdays(days: Int): List<String> {
        val today = LocalDate.now(zone)
        val months = mapOf("enero" to 1, "febrero" to 2, "marzo" to 3, "abril" to 4, "mayo" to 5, "junio" to 6, "julio" to 7,
            "agosto" to 8, "septiembre" to 9, "setiembre" to 9, "octubre" to 10, "noviembre" to 11, "diciembre" to 12)
        val out = mutableListOf<String>()
        for (f in db.facts().activeByKind(FactKind.BIRTHDAY.name)) {
            val v = TextNorm.normalize(f.value)
            val (d, m) = Regex("""(\d{1,2}) de ([a-z]+)""").find(v)?.let { it.groupValues[1].toInt() to (months[it.groupValues[2]] ?: 0) }
                ?: Regex("""(\d{1,2})/(\d{1,2})""").find(v)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
                ?: continue
            val date = runCatching { LocalDate.of(today.year, m, d) }.getOrNull() ?: continue
            val next = if (date.isBefore(today)) date.plusYears(1) else date
            if (!next.isAfter(today.plusDays(days.toLong()))) {
                val name = db.persons().byId(f.personId)?.displayName ?: continue
                out += "$name (${dayFmt.format(next)})"
            }
        }
        return out
    }

    /** Búsqueda híbrida: FTS4 para candidatos + coseno del embedding hasheado + decaimiento por recencia. */
    suspend fun search(text: String, personId: Long? = null, limit: Int = 5): QueryResult {
        val toks = TextNorm.contentTokens(text).map(HashedEmbedder::stem).filter { it.length >= 3 }.distinct().take(8)
        if (toks.isEmpty()) return lastConversation(null)   // preguntas vagas ("¿y?", "¿qué pasó?") => lo último
        val fts = toks.joinToString(" OR ") { "$it*" }
        val candidates = runCatching { db.chunks().search(fts, 80) }.getOrDefault(emptyList())
            .filter { personId == null || it.personId == personId }
        if (candidates.isEmpty()) return QueryResult.NotFound(text)
        val q = embedder.embed(text)
        val now = System.currentTimeMillis()
        val ranked = candidates.map { c ->
            val days = (now - c.createdAt) / 86_400_000.0
            c to (0.6 * embedder.cosine(q, embedder.fromBytes(c.embeddingVec)) + 0.4 * exp(-days / 60.0))
        }.sortedByDescending { it.second }.take(limit).map { it.first }
        val top = ranked.first()
        val day = Instant.ofEpochMilli(top.createdAt).atZone(zone).toLocalDate()
        return QueryResult.SearchResults(ranked, "Lo más cercano es del ${dayFmt.format(day)}: ${top.text.lines().take(2).joinToString(" ").take(200)}")
    }

    /** Los fragmentos de tus charlas más relacionados con la pregunta (para que la IA responda con ellos). */
    suspend fun retrieve(text: String, limit: Int = 8): List<com.memoriaos.data.MemoryChunkEntity> {
        val toks = TextNorm.contentTokens(text).map(HashedEmbedder::stem).filter { it.length >= 3 }.distinct().take(10)
        if (toks.isEmpty()) return emptyList()
        val fts = toks.joinToString(" OR ") { "$it*" }
        val candidates = runCatching { db.chunks().search(fts, 120) }.getOrDefault(emptyList())
        if (candidates.isEmpty()) return emptyList()
        val q = embedder.embed(text)
        val now = System.currentTimeMillis()
        return candidates.map { c ->
            val days = (now - c.createdAt) / 86_400_000.0
            c to (0.65 * embedder.cosine(q, embedder.fromBytes(c.embeddingVec)) + 0.35 * exp(-days / 30.0))
        }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    private fun dueText(due: Long?) = due?.let { " (" + dayFmt.format(Instant.ofEpochMilli(it).atZone(zone).toLocalDate()) + ")" } ?: ""
}
