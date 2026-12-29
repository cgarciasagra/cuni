package com.memoriaos.query

import com.memoriaos.nlp.TextNorm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.Period
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Preguntas generales ("¿qué edad tiene Meryl Streep?", "¿quién es Ricardo Darín?", "¿qué es la fotosíntesis?")
 * con fuentes abiertas y gratuitas, sin cuenta: Wikidata (fechas exactas → edad calculada hoy) y Wikipedia en
 * español (resumen). A internet sale SÓLO el texto de la pregunta; nunca charlas ni datos de tu memoria.
 */
object WebKnowledge {
    sealed class Ask {
        data class Age(val who: String) : Ask()
        data class Born(val who: String) : Ask()
        data class Died(val who: String) : Ask()
        data class WhoWhat(val what: String) : Ask()
    }

    private const val NAME = """([a-zñü0-9][a-zñü0-9 .'-]{1,60}?)"""
    private val reAge = Regex("""\b(?:que edad tiene|cuantos anos tiene|cuantos anios tiene|la edad de|edad de)\s+(?:el |la |los |las )?(?:actor |actriz |cantante |jugador |jugadora |presidente |presidenta |futbolista |escritor |escritora )?$NAME\s*$""")
    private val reBorn = Regex("""\b(?:cuando nacio|en que ano nacio|donde nacio|fecha de nacimiento de)\s+(?:el |la )?(?:actor |actriz |cantante )?$NAME\s*$""")
    private val reDied = Regex("""\b(?:cuando murio|cuando fallecio|de que murio)\s+(?:el |la )?$NAME\s*$""")
    private val reWho = Regex("""^(?:sabes |me decis |decime )?(?:quien es|quien fue|quienes son|que es|que son|que significa|donde queda|donde esta)\s+(?:el |la |los |las |un |una )?$NAME\s*$""")

    /** ¿Es una pregunta de cultura general que sé buscar? (sobre texto normalizado, sin "Cuni," ni signos). */
    fun parse(text: String): Ask? {
        val orig = text.replace(Regex("[¿?¡!.,]"), " ").replace(Regex("\\s+"), " ").trim()
        val n = TextNorm.normalize(orig)
        // El nombre se busca como lo dijiste ("Ricardo Darín"), no normalizado, si las posiciones coinciden.
        fun name(m: MatchResult): String {
            val r = m.groups[1]!!.range
            return (if (n.length == orig.length) orig.substring(r.first, r.last + 1) else m.groupValues[1]).trim()
        }
        reAge.find(n)?.let { return Ask.Age(name(it)) }
        reBorn.find(n)?.let { return Ask.Born(name(it)) }
        reDied.find(n)?.let { return Ask.Died(name(it)) }
        reWho.find(n)?.let { return Ask.WhoWhat(name(it)) }
        return null
    }

    private val esDate = DateTimeFormatter.ofPattern("d 'de' MMMM 'de' yyyy", Locale("es", "AR"))

    /** Edad exacta a una fecha (pura, para pruebas). */
    fun ageText(name: String, desc: String?, birth: LocalDate, death: LocalDate?, today: LocalDate = LocalDate.now()): String {
        val who = if (desc.isNullOrBlank()) name else "$name ($desc)"
        return if (death != null) "$who murió el ${esDate.format(death)}, a los ${Period.between(birth, death).years} años. Había nacido el ${esDate.format(birth)}."
        else "$who tiene ${Period.between(birth, today).years} años: nació el ${esDate.format(birth)}."
    }

    suspend fun answer(ask: Ask): String = withContext(Dispatchers.IO) {
        failed.set(false)
        when (ask) {
            is Ask.Age, is Ask.Born, is Ask.Died -> {
                val who = when (ask) { is Ask.Age -> ask.who; is Ask.Born -> ask.who; is Ask.Died -> ask.who; else -> "" }
                val p = findPerson(who) ?: return@withContext if (failed.get()) CUT else "Entendí «$who» y no lo encontré en Wikipedia. ¿Me lo repetís con nombre y apellido?"
                val birth = p.birth ?: return@withContext "Encontré a ${p.label}, pero no figura su fecha de nacimiento."
                // Si el nombre vino mal escrito, se dice a quién se encontró, para que puedas corregir.
                (if (p.guessed && TextNorm.normalize(p.label) != TextNorm.normalize(who)) "Entendí «$who»; supongo que es ${p.label}. " else "") + when (ask) {
                    is Ask.Born -> "${p.label} nació el ${esDate.format(birth)}" + (p.birthPlace?.let { " en $it" } ?: "") + "."
                    is Ask.Died -> if (p.death == null) "${p.label} vive: tiene ${Period.between(birth, LocalDate.now()).years} años."
                        else ageText(p.label, p.desc, birth, p.death)
                    else -> ageText(p.label, p.desc, birth, p.death)
                }
            }
            is Ask.WhoWhat -> summary(ask.what) ?: if (failed.get()) CUT else "No encontré «${ask.what}» en Wikipedia."
        }
    }

    private const val CUT = "No pude consultar Wikipedia ahora. Probá de nuevo en un momento."

    // ───────── Wikidata ─────────
    data class Person(val id: String, val label: String, val desc: String?, val birth: LocalDate?, val death: LocalDate?, val birthPlace: String?, val guessed: Boolean = false)

    /** El nombre exacto primero; si el reconocedor lo escribió mal ("Mirda Ledrad"), una búsqueda tolerante en Wikipedia. */
    private fun findPerson(name: String): Person? = findExact(name) ?: findFuzzy(name)

    private fun findExact(name: String): Person? {
        val q = URLEncoder.encode(name, "UTF-8")
        val search = getJson("https://www.wikidata.org/w/api.php?action=wbsearchentities&search=$q&language=es&uselang=es&type=item&limit=6&format=json")
            ?: return null
        val hits = search.optJSONArray("search") ?: return null
        val ids = (0 until hits.length()).map { hits.getJSONObject(it).getString("id") to hits.getJSONObject(it).optString("label", name) }
        return firstHuman(ids, name, fuzzy = false)
    }

    /** "Mirda~ Ledrad~": cada palabra con hasta 2 letras distintas. Wikipedia ordena por relevancia (Mirtha Legrand primero). */
    private fun findFuzzy(name: String): Person? {
        val words = name.split(Regex("\\s+")).filter { it.length >= 3 }.take(4)
        if (words.isEmpty()) return null
        val q = URLEncoder.encode(words.joinToString(" ") { "$it~" }, "UTF-8")
        val res = getJson("https://es.wikipedia.org/w/api.php?action=query&generator=search&gsrsearch=$q&gsrlimit=5&gsrnamespace=0&prop=pageprops&ppprop=wikibase_item&format=json")
            ?.optJSONObject("query")?.optJSONObject("pages") ?: return null
        val pages = res.keys().asSequence().mapNotNull { res.optJSONObject(it) }.sortedBy { it.optInt("index", 99) }
        val ids = pages.mapNotNull { pg -> pg.optJSONObject("pageprops")?.optString("wikibase_item")?.takeIf { it.isNotBlank() }?.let { it to pg.optString("title") } }.toList()
        return firstHuman(ids, name, fuzzy = true)
    }

    private fun firstHuman(ids: List<Pair<String, String>>, name: String, fuzzy: Boolean): Person? {
        for ((id, fallbackLabel) in ids) {
            val h = JSONObject().put("label", fallbackLabel)
            val ent = getJson("https://www.wikidata.org/w/api.php?action=wbgetentities&ids=$id&props=claims%7Clabels%7Cdescriptions&languages=es%7Cen&format=json")
                ?.optJSONObject("entities")?.optJSONObject(id) ?: continue
            val claims = ent.optJSONObject("claims") ?: continue
            val human = claims.optJSONArray("P31")?.let { a -> (0 until a.length()).any { k -> itemId(a.getJSONObject(k)) == "Q5" } } == true
            if (!human) continue
            val label = ent.optJSONObject("labels")?.let { it.optJSONObject("es") ?: it.optJSONObject("en") }?.optString("value") ?: h.optString("label", name)
            val desc = ent.optJSONObject("descriptions")?.let { it.optJSONObject("es") ?: it.optJSONObject("en") }?.optString("value")
            val placeId = claims.optJSONArray("P19")?.optJSONObject(0)?.let(::itemId)
            return Person(id, label, desc, date(claims, "P569"), date(claims, "P570"), placeId?.let(::labelOf), fuzzy)
        }
        return null
    }

    private fun itemId(claim: JSONObject): String? =
        claim.optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")?.optString("id")

    /** Fecha con precisión de día (11); "+1949-06-22T00:00:00Z". */
    private fun date(claims: JSONObject, prop: String): LocalDate? = runCatching {
        val v = claims.getJSONArray(prop).getJSONObject(0).getJSONObject("mainsnak").getJSONObject("datavalue").getJSONObject("value")
        if (v.optInt("precision", 11) < 11) return null
        LocalDate.parse(v.getString("time").removePrefix("+").substring(0, 10))
    }.getOrNull()

    private fun labelOf(id: String): String? =
        getJson("https://www.wikidata.org/w/api.php?action=wbgetentities&ids=$id&props=labels&languages=es&format=json")
            ?.optJSONObject("entities")?.optJSONObject(id)?.optJSONObject("labels")?.optJSONObject("es")?.optString("value")

    // ───────── Wikipedia ─────────
    private fun summary(what: String): String? {
        val q = URLEncoder.encode(what, "UTF-8")
        fun top(query: String) = getJson("https://es.wikipedia.org/w/api.php?action=query&list=search&srsearch=$query&srlimit=1&format=json")
            ?.optJSONObject("query")?.optJSONArray("search")?.optJSONObject(0)?.optString("title")
        // Si no aparece tal cual (nombre mal entendido), se busca tolerando errores de escritura.
        val fuzzyQ = URLEncoder.encode(what.split(Regex("\\s+")).filter { it.length >= 3 }.joinToString(" ") { "$it~" }, "UTF-8")
        val title = top(q) ?: fuzzyQ.takeIf { it.isNotBlank() }?.let(::top) ?: return null
        val s = getJson("https://es.wikipedia.org/api/rest_v1/page/summary/" + URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20"))
            ?: return null
        val extract = s.optString("extract").trim().ifBlank { return null }
        // Dos oraciones alcanzan para escucharlo.
        val sentences = Regex("""(?<=[.!?])\s+(?=[A-ZÁÉÍÓÚÑ¿])""").split(extract)
        return sentences.take(2).joinToString(" ")
    }

    /** Hubo un corte al consultar (no es lo mismo que "no existe"). */
    private val failed = ThreadLocal.withInitial { false }
    private fun getJson(url: String): JSONObject? {
        fetch(url).let { (json, retry) -> if (json != null || !retry) return json }
        Thread.sleep(700)
        return fetch(url).let { (json, retry) -> if (json == null && retry) failed.set(true); json }
    }

    /** (respuesta, conviene reintentar). */
    private fun fetch(url: String): Pair<JSONObject?, Boolean> = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000; c.readTimeout = 10_000
        c.setRequestProperty("User-Agent", "Cuni/0.1 (asistente personal Android; uso individual)")
        c.setRequestProperty("Accept", "application/json")
        try {
            val code = c.responseCode
            if (code == 200) JSONObject(c.inputStream.bufferedReader().readText()) to false else null to (code == 429 || code >= 500)
        } finally { c.disconnect() }
    }.getOrDefault(null to true)
}
