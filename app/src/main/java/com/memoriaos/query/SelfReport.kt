package com.memoriaos.query

import android.content.Context
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * "Tomé la pastilla" → queda anotado con la hora. Después: "Cuni, no me acuerdo si tomé la pastilla" →
 * "Sí, la tomaste hoy a las 9:12". Pensado para la gente mayor: no hace falta tener una rutina cargada.
 *
 * Seguridad: si la frase es ambigua ("ya tomé la pastilla" sin signos: ¿lo cuenta o lo pregunta?), NUNCA se anota;
 * se contesta con lo que hay registrado. Anotar algo que no pasó sería peor que no anotarlo.
 */
object SelfReport {
    data class Done(val at: Long, val verb: String, val obj: Set<String>, val text: String)

    // Verbo en primera persona del pasado ("tomé", "cerré", "apagué", "comí", "salí"), con o sin "me/la/lo/le".
    private val act = Regex("""(?:^|\s)(?:ya\s+)?(?:me\s+|te\s+|le\s+|lo\s+|la\s+|les\s+)?(\p{L}+[eéií])\s+(.{3,}?)\s*[.!?]*$""")
    private val pastTense = Regex("""(?:[eé]|[ií])$""")
    private val question = Regex("""\b(?:no\s+(?:me\s+)?(?:recuerdo|acuerdo)\s+si|no\s+se\s+si|me\s+olvide\s+si|me\s+olvide\s+de\s+si|a\s+que\s+hora|cuando)\b""")
    private val statement = Regex("""\b(?:anota(?:me)?\s+que|acabo\s+de|recien|ahora\s+mismo|listo)\b""")
    private val otherDay = Regex("""\b(?:ayer|anteayer|antes de ayer|la semana pasada|el (?:lunes|martes|miercoles|jueves|viernes|sabado|domingo) pasado|hace \w+ dias?)\b""")
    private val notActions = setOf("se", "que", "dije", "pense", "crei", "olvide", "recuerde", "acorde", "pregunte", "sabe", "hable", "conte", "comente",
        "escuche", "deje", "guarde", "estacione", "mande", "escribi", "llame", "oi", "entendi", "quise")
    /** "¿Qué…?", "¿Dónde dejé…?", "¿Con quién hablé…?": son preguntas a tu memoria, no "¿lo hice?". */
    private val memoryQuestion = Regex("""^(?:que|quien|quienes|donde|adonde|con quien|a quien|cuanto|cuantos|cuantas|como|cual|cuales|por que|para que)\b""")
    private val synonyms = listOf(
        setOf("pastill", "remedi", "medicament", "medicacion", "pildor", "capsul", "comprimid", "dosis"),
        setOf("pierr", "perr", "gat", "mascot"),
        setOf("gas", "horn", "hornall", "cocin"),
        setOf("puert", "llav", "cerradur"),
        setOf("plant", "maceta", "jardin"),
    )

    private fun z(): ZoneId = ZoneId.systemDefault()
    private fun norm(t: String) = TextNorm.normalize(t).replace(Regex("[^a-z0-9ñ ]"), " ").replace(Regex("\\s+"), " ").trim()
    private fun stem(w: String) = w.lowercase().let { if (it.length > 4) it.removeSuffix("s") else it }.let { if (it.length > 5) it.dropLast(1) else it }

    private fun objTokens(o: String): Set<String> {
        val toks = TextNorm.contentTokens(o).map(::stem).filter { it.length >= 3 }.toSet()
        // Sinónimos: "remedio" y "pastilla" son lo mismo para la pregunta.
        return toks + synonyms.filter { g -> toks.any { t -> g.any { t.startsWith(it) } } }.map { "#" + it.first() }
    }

    enum class Kind { STATEMENT, QUESTION, AMBIGUOUS }

    data class Parsed(val kind: Kind, val verb: String, val obj: Set<String>, val objText: String, val verbRaw: String = "") {
        /** "tomé la pastilla" → "tomaste la pastilla" (para contestarte de vos). */
        val youDid: String get() = (conj(verbRaw) + " " + objText).trim()
    }

    private val irregular = mapOf("hice" to "hiciste", "puse" to "pusiste", "tuve" to "tuviste", "estuve" to "estuviste", "traje" to "trajiste",
        "dije" to "dijiste", "vine" to "viniste", "fui" to "fuiste", "di" to "diste", "vi" to "viste", "pude" to "pudiste", "quise" to "quisiste")
    fun conj(v: String): String = irregular[v] ?: when {
        Regex("(?:ar|er|ir)(?:le|la|lo|les|me|se|te)?$").containsMatchIn(v) -> v   // "acabo de darle de comer": queda así
        v.endsWith("gue") -> v.dropLast(3) + "gaste"
        v.endsWith("que") -> v.dropLast(3) + "caste"
        v.endsWith("ce") -> v.dropLast(2) + "zaste"
        v.endsWith("e") -> v.dropLast(1) + "aste"
        v.endsWith("i") -> v.dropLast(1) + "iste"
        else -> v
    }

    fun parse(raw: String): Parsed? {
        val n = norm(raw).replace(Regex("^(?:che\\s+)?(?:cuni|kuni|cuny|memoriax)\\b\\s*"), "")
        if (otherDay.containsMatchIn(n) || memoryQuestion.containsMatchIn(n)) return null
        val core = n.replace(question, " ").replace(statement, " ").replace(Regex("^(?:si|que)\\s+"), "").replace(Regex("\\s+"), " ").trim()
        val m = act.find(core) ?: return null
        val verb = m.groupValues[1]
        if (verb in notActions || !pastTense.containsMatchIn(verb) || (verb.length < 3 && verb !in irregular)) return null
        // Infinitivos y presentes comunes que terminan igual no son "lo que hice".
        if (verb.endsWith("ie") || verb in setOf("hoy", "que", "porque", "este", "ese", "aire", "nadie", "siempre", "noche", "tarde", "leche", "mi", "ti", "si", "aqui", "ahi", "alli")) return null
        val objText = m.groupValues[2].replace(Regex("\\b(?:hoy|esta manana|esta tarde|esta noche|recien)\\b"), "").trim()
        val obj = objTokens(objText)
        if (obj.isEmpty()) return null
        val isQ = raw.contains('?') || raw.contains('¿') || question.containsMatchIn(n)
        val isS = statement.containsMatchIn(n)
        val kind = when {
            isQ -> Kind.QUESTION
            isS -> Kind.STATEMENT
            n.startsWith("ya ") && !raw.trimEnd().endsWith(".") -> Kind.AMBIGUOUS
            else -> Kind.STATEMENT
        }
        return Parsed(kind, stem(verb), obj, objText, verb)
    }

    // ───────── Registro (sólo en el teléfono; 21 días) ─────────

    fun all(ctx: Context): List<Done> = runCatching {
        val a = JSONArray(ctx.graph.settings.selfReportsJson)
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Done(o.getLong("at"), o.getString("v"), o.getJSONArray("o").let { j -> (0 until j.length()).map(j::getString).toSet() }, o.getString("t"))
        }
    }.getOrDefault(emptyList())

    @Volatile private var lastSpokenRecordAt = 0L

    /** "No, te lo preguntaba": deshace lo último anotado con confirmación hablada (30 s). */
    fun undoLast(ctx: Context): Boolean {
        val at = lastSpokenRecordAt
        if (at == 0L || System.currentTimeMillis() - at > 30_000) return false
        lastSpokenRecordAt = 0L
        val list = all(ctx).filterNot { it.at == at }
        val a = JSONArray()
        list.forEach { d -> a.put(JSONObject().put("at", d.at).put("v", d.verb).put("o", JSONArray(d.obj.toList())).put("t", d.text)) }
        ctx.graph.settings.selfReportsJson = a.toString()
        return true
    }

    fun record(ctx: Context, p: Parsed, text: String, at: Long = System.currentTimeMillis()) {
        val cut = at - 21L * 86_400_000
        val list = (all(ctx) + Done(at, p.verb, p.obj, text.trim())).filter { it.at >= cut }.takeLast(300)
        val a = JSONArray()
        list.forEach { d -> a.put(JSONObject().put("at", d.at).put("v", d.verb).put("o", JSONArray(d.obj.toList())).put("t", d.text)) }
        ctx.graph.settings.selfReportsJson = a.toString()
    }

    private fun matches(d: Done, p: Parsed): Boolean {
        val shared = (d.obj intersect p.obj).size
        val sameVerb = d.verb.take(3) == p.verb.take(3)
        return shared >= 1 && (sameVerb || shared >= 2)
    }

    /** Dicho de pasada, sin «Cuni»: se anota en silencio sólo si es claramente algo que hiciste. */
    suspend fun noteSilently(ctx: Context, text: String): Boolean {
        val p = parse(text) ?: return false
        if (p.kind != Kind.STATEMENT) return false
        record(ctx, p, text)
        linkRoutine(ctx, p)
        return true
    }

    /** Respuesta para la app/voz, o null si la frase no es de este tipo. */
    suspend fun answer(ctx: Context, text: String): String? {
        val p = parse(text) ?: return null
        val name = ctx.graph.settings.ownerName.takeIf { it.isNotBlank() }
        val fmt = DateTimeFormatter.ofPattern("H:mm")
        val now = System.currentTimeMillis()
        val what = p.youDid
        if (p.kind == Kind.STATEMENT) {
            record(ctx, p, text, now)
            lastSpokenRecordAt = now
            linkRoutine(ctx, p)
            // Sin signos de pregunta (el reconocedor no siempre los pone): se puede deshacer con "no".
            val undo = if (!text.contains('.') && !text.contains('?')) " Si me lo estabas preguntando, decime «no»." else ""
            return "Anotado${name?.let { ", $it" } ?: ""}: $what a las ${fmt.format(Instant.ofEpochMilli(now).atZone(z()))}.$undo"
        }
        val today = LocalDate.now(z())
        val hits = all(ctx).filter { matches(it, p) }.sortedBy { it.at }
        val todayHits = hits.filter { Instant.ofEpochMilli(it.at).atZone(z()).toLocalDate() == today }
        val hey = name?.let { "$it, " } ?: ""
        if (todayHits.isNotEmpty()) {
            val times = todayHits.map { fmt.format(Instant.ofEpochMilli(it.at).atZone(z())) }
            return if (times.size == 1) "${hey.replaceFirstChar { it.uppercase() }}sí: $what hoy a las ${times[0]}.".replaceFirstChar { it.uppercase() }
            else "${hey}sí: $what hoy ${times.size} veces, a las ${times.joinToString(", ")}.".replaceFirstChar { it.uppercase() }
        }
        // Si es una rutina marcada con la alarma, también cuenta.
        // Si es una rutina con alarma (o no hay nada dicho), la respuesta de la rutina es la más completa.
        val core = text.trim().replace(Regex("^[¿¡\\s]*(?:cuni,?\\s*)?(?:ya\\s+)?", RegexOption.IGNORE_CASE), "").trimEnd('?', '.', ' ')
        DidIt.answer(ctx, "ya $core hoy")?.let { d -> if (d.startsWith("Sí") || hits.isEmpty()) return d }
        val last = hits.lastOrNull()?.let { Instant.ofEpochMilli(it.at).atZone(z()) }
        val prev = last?.let { l ->
            val d = java.time.temporal.ChronoUnit.DAYS.between(l.toLocalDate(), today)
            " La última vez que me lo dijiste fue " + (if (d == 1L) "ayer" else "hace $d días") + " a las ${fmt.format(l)}."
        } ?: ""
        val said = (p.verbRaw + " " + p.objText).trim()
        return ("${hey}hoy no me dijiste que $said.$prev" +
            (if (p.kind == Kind.AMBIGUOUS) " Si lo hiciste recién, decime «Cuni, anotá que $said»." else "")).replaceFirstChar { it.uppercase() }
    }

    /** Si coincide con una rutina ("tomar la pastilla" todos los días), queda marcada como hecha hoy. */
    private suspend fun linkRoutine(ctx: Context, p: Parsed) {
        val g = ctx.graph
        val r = g.db.actionItems().routines().firstOrNull { it2 ->
            val toks = objTokens(it2.description)
            (toks intersect p.obj).isNotEmpty()
        } ?: return
        g.settings.logDone(r.id)
    }
}
