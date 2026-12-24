package com.memoriaos.nlp

import com.memoriaos.data.Confidence
import com.memoriaos.data.FactKind
import com.memoriaos.data.Owed
import com.memoriaos.data.PersonEntity

/**
 * Línea de transcript: [Yo] = dueño (Capa 2); [Otro 1], [Otro 2]… = voces ajenas separadas por charla.
 */
data class TranscriptLine(val isOwner: Boolean, val text: String, val speaker: String = if (isOwner) "Yo" else "Otro") {
    override fun toString() = "[$speaker] $text"
    companion object {
        private val re = Regex("""^\[(Yo|Otro(?: \d+)?)\] (.*)$""")
        fun parse(transcript: String): List<TranscriptLine> = transcript.lines().mapNotNull { l ->
            val m = re.find(l.trim())
            when {
                m != null -> TranscriptLine(m.groupValues[1] == "Yo", m.groupValues[2].trim(), m.groupValues[1])
                l.isNotBlank() -> TranscriptLine(true, l.trim())
                else -> null
            }
        }
    }
}

/** Una línea de la charla con su tiempo y (si se conserva) su audio. Persistida en episodes.segments_json. */
data class SegmentLine(val startMs: Long, val endMs: Long, val speaker: String, val text: String, val file: String?) {
    val isOwner get() = speaker == "Yo"
    fun asTranscriptLine() = TranscriptLine(isOwner, text, speaker)

    companion object {
        fun toJson(lines: List<SegmentLine>): String = org.json.JSONArray().also { a ->
            lines.forEach { l ->
                a.put(org.json.JSONObject().put("s", l.startMs).put("e", l.endMs).put("spk", l.speaker).put("t", l.text).put("f", l.file ?: ""))
            }
        }.toString()

        fun fromJson(json: String?): List<SegmentLine> {
            if (json.isNullOrBlank()) return emptyList()
            val a = org.json.JSONArray(json)
            return (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                SegmentLine(o.getLong("s"), o.getLong("e"), o.getString("spk"), o.getString("t"), o.optString("f").ifBlank { null })
            }
        }

        fun transcript(lines: List<SegmentLine>) = lines.joinToString("\n") { it.asTranscriptLine().toString() }
    }
}

/** Fragmentación para el índice de búsqueda (~450 caracteres, respetando líneas). */
object Chunker {
    fun chunk(lines: List<TranscriptLine>): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (l in lines) {
            if (sb.length + l.text.length > 450 && sb.isNotEmpty()) { out += sb.toString().trim(); sb.clear() }
            sb.append(l.toString()).append('\n')
        }
        if (sb.isNotBlank()) out += sb.toString().trim()
        return out
    }
}

data class ExtractedCommitment(
    val description: String,
    val owed: Owed,
    val personName: String?,
    val dueAt: Long?,
    val confidence: Confidence,
    val evidence: String,
)

/** personName == null => hecho del dueño (p. ej. OBJECT_LOCATION "llaves"). */
data class ExtractedFact(val personName: String?, val kind: FactKind, val key: String, val value: String, val confidence: Confidence)

data class Extraction(
    val personNames: List<String>,
    val topics: List<String>,
    val agreements: List<String>,
    val commitments: List<ExtractedCommitment>,
    val hookQuestions: List<String>,
    val facts: List<ExtractedFact>,
    val summary: String,
    val chunks: List<String>,
    val engine: String,
    val lifeEvents: List<LifeEvent> = emptyList(),
) {
    /** summary_md con secciones fijas: MemoryQueryEngine las parsea sin LLM. */
    fun toMarkdown(): String = buildString {
        appendLine("## Resumen"); appendLine(summary.ifBlank { "(sin resumen)" })
        section("Personas", personNames)
        section("Temas", topics)
        section("Acuerdos", agreements)
        section("Compromisos", commitments.map { c ->
            val who = if (c.owed == Owed.BY_ME) "Vos" else (c.personName ?: "La otra persona")
            "$who: ${c.description}"
        })
        section("Preguntas gancho", hookQuestions)
        appendLine(); append("<!-- motor: $engine -->")
    }

    private fun StringBuilder.section(title: String, items: List<String>) {
        if (items.isEmpty()) return
        appendLine(); appendLine("## $title"); items.forEach { appendLine("- $it") }
    }
}

interface Extractor {
    val name: String
    suspend fun extract(transcript: String, knownPersons: List<PersonEntity>, episodeStartMs: Long): Extraction
}

object SummarySections {
    fun parse(md: String?): Map<String, List<String>> {
        if (md.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, MutableList<String>>()
        var current: String? = null
        for (line in md.lines()) {
            when {
                line.startsWith("## ") -> { current = line.removePrefix("## ").trim(); out[current] = mutableListOf() }
                line.startsWith("<!--") -> {}
                current != null && line.isNotBlank() -> out.getValue(current).add(line.removePrefix("- ").trim())
            }
        }
        return out
    }
}
