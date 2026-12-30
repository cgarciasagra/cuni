package com.memoriaos.query

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.memoriaos.graph
import com.memoriaos.nlp.HashedEmbedder
import com.memoriaos.nlp.Recurrence
import com.memoriaos.nlp.TextNorm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.coroutines.resume

private val AR = Locale("es", "AR")
private fun zone() = ZoneId.systemDefault()
private fun norm(t: String) = TextNorm.normalize(t).replace(Regex("[^a-z0-9ñ ]"), " ").replace(Regex("\\s+"), " ").trim()

// ───────────────────────── Hora y fecha (sin internet) ─────────────────────────
object Clock {
    private val reTime = Regex("""\b(que hora es|que horas son|que ahora es|que ahora son|que hora sera|decime la hora|deci la hora|me decis la hora|que hora tenes|me das la hora|sabes la hora|la hora por favor)\b""")
    private val reDate = Regex("""\b(que dia es|que fecha es|a que fecha estamos|en que dia estamos|que dia de la semana|a cuanto estamos|en que mes estamos|en que ano estamos)\b""")
    private val reUntil = Regex("""\bcuanto(?:s dias)? falta(?:n)? para (?:el |la |mi )?(navidad|ano nuevo|fin de ano|lunes|martes|miercoles|jueves|viernes|sabado|domingo)\b""")
    private val days = mapOf("lunes" to DayOfWeek.MONDAY, "martes" to DayOfWeek.TUESDAY, "miercoles" to DayOfWeek.WEDNESDAY,
        "jueves" to DayOfWeek.THURSDAY, "viernes" to DayOfWeek.FRIDAY, "sabado" to DayOfWeek.SATURDAY, "domingo" to DayOfWeek.SUNDAY)
    private val full = DateTimeFormatter.ofPattern("EEEE d 'de' MMMM 'de' yyyy", AR)

    fun timeText(now: java.time.ZonedDateTime = java.time.ZonedDateTime.now(zone())): String {
        val h = now.hour; val m = now.minute
        val hh = if (h % 12 == 0) 12 else h % 12
        val part = when (h) { in 6..11 -> "de la mañana"; in 12..12 -> "del mediodía"; in 13..19 -> "de la tarde"; in 20..23 -> "de la noche"; else -> "de la madrugada" }
        return "Son las %d:%02d %s.".format(hh, m, part).replace("Son las 1:", "Es la 1:")
    }

    /**
     * Respuesta inmediata, sin internet: sólo si la frase ENTERA pregunta la hora, la fecha o cuánto falta.
     * "¿Qué día es el cumpleaños de mamá?" no entra: eso lo contesta la IA con tu memoria.
     */
    fun fast(text: String): String? {
        val n = norm(text).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        val rest = listOf(reTime, reDate, reUntil).fold(n) { acc, r -> r.replace(acc, " ") }
        if (rest == n) return null
        val filler = setOf("hola", "che", "cuni", "por", "favor", "me", "decis", "decime", "sabes", "hoy", "ahora", "y", "es", "gracias", "hs")
        if (rest.split(' ').any { it.isNotBlank() && it !in filler }) return null
        return answer(text)
    }

    fun answer(text: String, today: LocalDate = LocalDate.now(zone())): String? {
        val n = norm(text)
        reUntil.find(n)?.let { m ->
            val target = when (val w = m.groupValues[1]) {
                "navidad" -> LocalDate.of(today.year, 12, 25).let { if (it.isBefore(today)) it.plusYears(1) else it }
                "ano nuevo", "fin de ano" -> LocalDate.of(today.year + 1, 1, 1)
                else -> { var d = today.plusDays(1); while (d.dayOfWeek != days[w]) d = d.plusDays(1); d }
            }
            val diff = ChronoUnit.DAYS.between(today, target)
            val label = m.groupValues[1].let { if (it == "ano nuevo") "año nuevo" else if (it == "fin de ano") "fin de año" else it }
            return when (diff) { 0L -> "¡Es hoy!"; 1L -> "Falta un día para $label: es mañana."; else -> "Faltan $diff días para $label (${full.format(target)})." }
        }
        // "¿Qué hora es?" (también mal transcripto "¿qué horas?"), pero NO "¿a qué hora sale el tren?".
        val askTime = reTime.containsMatchIn(n) && !Regex("""\ba que hora""").containsMatchIn(n) ||
            Regex("""^(me decis |decime )?(la )?(que )?horas?( es| son| tenes)?$""").matches(n)
        val askDate = reDate.containsMatchIn(n)
        if (!askTime && !askDate) return null
        val date = "Hoy es ${full.format(today)}."
        return when {
            askTime && askDate -> "${timeText()} $date"
            askTime -> timeText()
            else -> date
        }
    }
}

// ───────────────────────── Ubicación (aproximada, sólo en el teléfono) ─────────────────────────
object Locator {
    fun allowed(ctx: Context) = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Sólo para el robot de pruebas (el emulador no entrega posición). En la app real queda en null. */
    @Volatile var testOverride: Location? = null

    @Suppress("MissingPermission")
    suspend fun current(ctx: Context, precise: Boolean, timeoutMs: Long = 12_000): Location? {
        testOverride?.let { return it }
        if (!allowed(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return null
        val providers = buildList {
            // "fused" (Android 12+): combina GPS, Wi-Fi y antenas; rápido y funciona bajo techo.
            if (Build.VERSION.SDK_INT >= 31 && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) add(LocationManager.FUSED_PROVIDER)
            if (precise && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
            if (!precise && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
        }
        val last = (providers + LocationManager.PASSIVE_PROVIDER).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
        val fresh = last?.takeIf { System.currentTimeMillis() - it.time < (if (precise) 60_000 else 30 * 60_000) && (!precise || it.accuracy < 50) }
        if (fresh != null) return fresh
        if (Build.VERSION.SDK_INT >= 30) for (p in providers) {
            val loc = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<Location?> { cont ->
                    runCatching { lm.getCurrentLocation(p, null, ctx.mainExecutor) { l -> if (cont.isActive) cont.resume(l) } }
                        .onFailure { if (cont.isActive) cont.resume(null) }
                }
            }
            if (loc != null) return loc
        }
        return last
    }

    /** La última que el teléfono conoce, aunque sea vieja. */
    @Suppress("MissingPermission")
    fun last(ctx: Context): Location? {
        testOverride?.let { return it }
        if (!allowed(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return null
        return lm.allProviders.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
    }
    /** "Av. Corrientes 1234, Almagro". */
    fun addressOf(ctx: Context, lat: Double, lon: Double): String? = runCatching {
        @Suppress("DEPRECATION")
        android.location.Geocoder(ctx, AR).getFromLocation(lat, lon, 1)?.firstOrNull()?.let { a ->
            a.getAddressLine(0)?.takeIf { it.isNotBlank() } ?: listOfNotNull(listOfNotNull(a.thoroughfare, a.subThoroughfare).joinToString(" ").ifBlank { null }, a.locality).joinToString(", ").ifBlank { null } }
    }.getOrNull()

    fun cityOf(ctx: Context, lat: Double, lon: Double): String? = runCatching {
        @Suppress("DEPRECATION")
        android.location.Geocoder(ctx, AR).getFromLocation(lat, lon, 1)?.firstOrNull()?.let { it.locality ?: it.subAdminArea ?: it.adminArea }
    }.getOrNull()
}

// ───────────────────────── Clima (Open-Meteo: gratis, sin cuenta) ─────────────────────────
object Weather {
    private val reAsk = Regex("""\b(clima|pronostico|llueve|llover|lluvia|va a llover|temperatura|grados hace|hace frio|hace calor|paraguas|que tiempo hace|como esta el tiempo|como va a estar el (tiempo|dia)|como estara el tiempo|el tiempo (hoy|manana|para))\b""")

    /** null = no es pregunta de clima. Si no, 0 = hoy, 1 = mañana, 2 = pasado mañana. */
    fun dayOf(text: String): Int? {
        val n = norm(text)
        if (!reAsk.containsMatchIn(n)) return null
        // "¿Qué me dijo Juan de la lluvia?" es sobre tu memoria, no un pronóstico.
        if (Regex("""\b(dijo|dije|dijiste|hablamos|hable|conto|comento|charlamos)\b""").containsMatchIn(n)) return null
        return when {
            n.contains("pasado manana") -> 2
            Regex("""(?<!esta |la )\bmanana\b""").containsMatchIn(n) -> 1
            else -> 0
        }
    }

    fun describe(code: Int): String = when (code) {
        0 -> "despejado"; 1 -> "mayormente despejado"; 2 -> "parcialmente nublado"; 3 -> "nublado"
        45, 48 -> "con niebla"; 51, 53, 55 -> "con llovizna"; 56, 57 -> "con llovizna helada"
        61 -> "con lluvia débil"; 63 -> "con lluvia"; 65 -> "con lluvia fuerte"; 66, 67 -> "con lluvia helada"
        71, 73, 75, 77 -> "con nieve"; 80, 81 -> "con chaparrones"; 82 -> "con chaparrones fuertes"; 85, 86 -> "con nevadas"
        95 -> "con tormentas"; 96, 99 -> "con tormentas y granizo"; else -> "variable"
    }

    data class Forecast(val city: String?, val nowTemp: Double?, val feels: Double?, val nowCode: Int?,
                        val days: List<Day>)
    data class Day(val code: Int, val max: Double, val min: Double, val rainProb: Int)

    @Volatile var lastProblem: String? = null

    suspend fun fetch(ctx: Context): Forecast? = withContext(Dispatchers.IO) {
        lastProblem = null
        val loc = Locator.current(ctx, precise = false) ?: run { lastProblem = "ubicación"; return@withContext null }
        // Coordenadas redondeadas (~1 km): suficiente para el pronóstico, sin compartir tu ubicación exacta.
        val lat = "%.2f".format(Locale.US, loc.latitude); val lon = "%.2f".format(Locale.US, loc.longitude)
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,weather_code&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=3"
        val j = runCatching {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 8_000; c.readTimeout = 10_000
            try { if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().readText()) else { lastProblem = "servicio (HTTP ${c.responseCode})"; null } } finally { c.disconnect() }
        }.onFailure { lastProblem = "conexión (${it.javaClass.simpleName})" }.getOrNull() ?: return@withContext null
        val cur = j.optJSONObject("current"); val d = j.optJSONObject("daily") ?: return@withContext null
        val days = (0 until (d.optJSONArray("time")?.length() ?: 0)).map { i ->
            Day(d.getJSONArray("weather_code").optInt(i), d.getJSONArray("temperature_2m_max").optDouble(i),
                d.getJSONArray("temperature_2m_min").optDouble(i), d.optJSONArray("precipitation_probability_max")?.optInt(i) ?: 0)
        }
        Forecast(Locator.cityOf(ctx, loc.latitude, loc.longitude), cur?.optDouble("temperature_2m"), cur?.optDouble("apparent_temperature"),
            cur?.optInt("weather_code"), days)
    }

    fun text(f: Forecast, day: Int, short: Boolean = false): String {
        val d = f.days.getOrNull(day) ?: return "No tengo el pronóstico para ese día."
        val where = f.city?.let { " en $it" } ?: ""
        val r = Math::round
        val tip = buildList {
            if (d.rainProb >= 50) add("Llevá paraguas.")
            if (d.min <= 10) add("Va a hacer frío: abrigate.") else if (d.max >= 32) add("Va a hacer mucho calor: tomá agua.")
        }.joinToString(" ")
        val body = "${describe(d.code)}, máxima ${r(d.max)}°, mínima ${r(d.min)}°" + if (d.rainProb > 0) ", ${d.rainProb}% de probabilidad de lluvia." else "."
        return when (day) {
            0 -> (if (!short && f.nowTemp != null && !f.nowTemp.isNaN()) "Ahora hay ${r(f.nowTemp)}°$where" +
                (f.feels?.takeIf { !it.isNaN() && kotlin.math.abs(it - f.nowTemp) >= 2 }?.let { " (sensación de ${r(it)}°)" } ?: "") + ". " else "") +
                "Hoy: $body $tip"
            1 -> "Mañana$where: $body $tip"
            else -> "Pasado mañana$where: $body $tip"
        }.trim()
    }

    suspend fun answer(ctx: Context, day: Int): String {
        if (!ctx.graph.settings.webAnswers) return "Las consultas a internet están apagadas en Ajustes."
        if (!Locator.allowed(ctx)) return "Para el clima necesito tu ubicación aproximada. Activala en Ajustes del teléfono para Cuni."
        val f = fetch(ctx) ?: return when (lastProblem) {
            "ubicación" -> "No pude saber dónde estás para el pronóstico: activá la ubicación del teléfono."
            else -> "No pude consultar el clima ahora (sin respuesta del servicio de pronóstico). Probá en un rato."
        }
        return text(f, day)
    }
}

// ───────────────────────── Dónde estacioné ─────────────────────────
object Parking {
    private val reAsk = Regex("""\b(donde (estacione|deje el (auto|coche|carro)|quedo el (auto|coche)|esta (el|mi) (auto|coche))|donde lo estacione)\b""")
    fun isQuestion(text: String) = reAsk.containsMatchIn(norm(text))

    suspend fun park(ctx: Context): String {
        val loc = Locator.current(ctx, precise = true) ?: return "No pude saber dónde estás: activá la ubicación del teléfono y probá de nuevo."
        ctx.graph.settings.parking = com.memoriaos.core.AppSettings.Parking(loc.latitude, loc.longitude, loc.accuracy, System.currentTimeMillis(), null)
        val street = runCatching {
            @Suppress("DEPRECATION")
            android.location.Geocoder(ctx, AR).getFromLocation(loc.latitude, loc.longitude, 1)?.firstOrNull()?.let { a ->
                listOfNotNull(a.thoroughfare, a.subThoroughfare).joinToString(" ").ifBlank { null } }
        }.getOrNull()
        return "Listo, guardé dónde estacionaste" + (street?.let { " (cerca de $it)" } ?: "") + "."
    }

    fun answer(ctx: Context): QueryResult {
        val p = ctx.graph.settings.parking ?: return QueryResult.Text("No tengo guardado dónde estacionaste. Cuando dejes el auto, decí «Cuni, estacioné acá».")
        val t = java.time.format.DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(p.at).atZone(zone()))
        val ago = ChronoUnit.MINUTES.between(Instant.ofEpochMilli(p.at), Instant.now()).let { m ->
            if (m < 60) "hace $m minutos" else if (m < 24 * 60) "hace ${m / 60} h ${m % 60} min" else "hace ${m / (24 * 60)} días" }
        return QueryResult.Place(p.lat, p.lon, "Estacionaste a las $t ($ago). Te dejo el lugar en el mapa.")
    }
}

// ───────────────────────── "¿Ya tomé la pastilla hoy?" ─────────────────────────
object DidIt {
    private val re = Regex("""^(?:ya\s+)?(?:me\s+)?([a-z]+(?:e|i))\s+(.+?)(?:\s+(?:hoy|esta manana|esta tarde|esta noche))?$""")

    suspend fun answer(ctx: Context, text: String): String? {
        val n = norm(text)
        if (!(n.startsWith("ya ") || n.contains(" hoy") || n.contains(" esta manana"))) return null
        val m = re.find(n) ?: return null
        val obj = TextNorm.contentTokens(m.groupValues[2]).map(HashedEmbedder::stem).toSet().ifEmpty { return null }
        val verb = HashedEmbedder.stem(m.groupValues[1])
        val g = ctx.graph
        val items = (g.db.actionItems().routines() + g.db.actionItems().recentAll(200)).distinctBy { it.id }
        val best = items.map { it to TextNorm.contentTokens(it.description).map(HashedEmbedder::stem).toSet() }
            .map { (it, toks) -> it to ((toks intersect obj).size * 2 + if (toks.any { t -> t.take(3) == verb.take(3) }) 1 else 0) }
            .filter { it.second >= 2 }.maxByOrNull { it.second }?.first ?: return null
        val today = LocalDate.now(zone())
        val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        val doneToday = g.settings.doneLog(best.id).map { Instant.ofEpochMilli(it).atZone(zone()) }.filter { it.toLocalDate() == today }
        val what = best.description.replaceFirstChar { it.lowercase() }
        return when {
            doneToday.isNotEmpty() -> "Sí: marcaste «$what» como hecho hoy a las ${fmt.format(doneToday.last())}."
            best.recurrence != null -> {
                val r = Recurrence.decode(best.recurrence)
                val rangToday = r != null && today.dayOfWeek in r.days && java.time.LocalTime.now(zone()).isAfter(r.time)
                if (rangToday) "No lo marcaste hoy. La alarma de «$what» sonó a las ${fmt.format(r!!.time)}." +
                    " Si ya lo hiciste y no lo marcaste, no tengo cómo saberlo."
                else "Todavía no: «$what» te toca ${r?.describe() ?: "más tarde"}."
            }
            best.status == com.memoriaos.data.ActionStatus.DONE.name -> "Lo marcaste como hecho, pero no hoy."
            else -> "No tengo registro de que hayas hecho «$what» hoy."
        }
    }
}

// ───────────────────────── "¿Qué hice ayer?" ─────────────────────────
object DayDiary {
    private val re = Regex("""\bque (hice|paso|tuve) (hoy|ayer|anteayer|antes de ayer|el (lunes|martes|miercoles|jueves|viernes|sabado|domingo))\b""")
    private val wd = mapOf("lunes" to 1, "martes" to 2, "miercoles" to 3, "jueves" to 4, "viernes" to 5, "sabado" to 6, "domingo" to 7)

    fun dayOf(text: String, today: LocalDate = LocalDate.now(zone())): LocalDate? {
        val m = re.find(norm(text)) ?: return null
        return when (m.groupValues[2]) {
            "hoy" -> today; "ayer" -> today.minusDays(1); "anteayer", "antes de ayer" -> today.minusDays(2)
            else -> { var d = today.minusDays(1); while (d.dayOfWeek.value != wd[m.groupValues[3]]) d = d.minusDays(1); d }
        }
    }

    suspend fun describe(ctx: Context, day: LocalDate): String {
        val g = ctx.graph
        val from = day.atStartOfDay(zone()).toInstant().toEpochMilli(); val to = from + 86_400_000L
        val eps = g.db.episodes().between(from, to)
        val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        val talks = eps.filter { it.sourceType !in setOf(com.memoriaos.data.SourceType.QUICK_NOTE.name, com.memoriaos.data.SourceType.MESSAGES.name,
            com.memoriaos.data.SourceType.MEDIA.name, com.memoriaos.data.SourceType.CUNI.name) &&
            it.keepDecision == com.memoriaos.data.KeepDecision.KEEP.name }
        val wrote = eps.filter { it.sourceType == com.memoriaos.data.SourceType.MESSAGES.name }.map { it.locationBucket.split(" · ", limit = 2) }
            .map { (app, chat) -> "$chat (${if (app == "Mail") "mail" else app})" }.distinct()
        val byPerson = LinkedHashMap<String, MutableList<String>>()
        for (e in talks) {
            val names = g.db.participants().personIdsForEpisode(e.id).mapNotNull { g.db.persons().byId(it) }
                .filter { it.relationship != "self" }.map { it.displayName }.ifEmpty { listOf("alguien") }
            names.forEach { byPerson.getOrPut(it) { mutableListOf() } += fmt.format(Instant.ofEpochMilli(e.startedAt).atZone(zone())) }
        }
        val notes = eps.filter { it.sourceType == com.memoriaos.data.SourceType.QUICK_NOTE.name }
            .mapNotNull { e -> g.db.actionItems().forEpisode(e.id).firstOrNull()?.description }
        val done = g.db.actionItems().recentAll(300).mapNotNull { it ->
            g.settings.doneLog(it.id).map { t -> Instant.ofEpochMilli(t).atZone(zone()) }.lastOrNull { t -> t.toLocalDate() == day }?.let { t -> "${it.description.replaceFirstChar { c -> c.lowercase() }} (${fmt.format(t)})" }
        }
        val label = when (day) { LocalDate.now(zone()) -> "Hoy"; LocalDate.now(zone()).minusDays(1) -> "Ayer"
            else -> DateTimeFormatter.ofPattern("EEEE d", AR).format(day).replaceFirstChar { it.uppercase() } }
        if (byPerson.isEmpty() && notes.isEmpty() && done.isEmpty() && wrote.isEmpty()) return "$label no tengo nada registrado."
        return buildString {
            append(label).append(": ")
            if (byPerson.isNotEmpty()) append("hablaste con ").append(byPerson.entries.joinToString(", ") { (n, t) ->
                when (t.size) { 1 -> "$n (${t[0]})"; 2 -> "$n (${t[0]} y ${t[1]})"; else -> "$n (${t.size} veces, entre las ${t.first()} y las ${t.last()})" }
            }).append(". ")
            else append("no grabé charlas. ")
            if (wrote.isNotEmpty()) append("Mensajes con: ").append(wrote.take(8).joinToString(", ")).append(". ")
            if (notes.isNotEmpty()) append("Anotaste: ").append(notes.take(5).joinToString("; ") { it.replaceFirstChar { c -> c.lowercase() } }).append(". ")
            if (done.isNotEmpty()) append("Marcaste como hecho: ").append(done.take(5).joinToString("; ")).append(".")
        }.trim()
    }
}

// ───────────────────────── Buen día ─────────────────────────
object MorningBrief {
    private val re = Regex("""^(buen dia|buenos dias|buenas|arranquemos el dia|como viene (el|mi) dia|resumen del dia|mi dia|que tengo hoy en total)$""")
    fun isRequest(text: String) = re.matches(norm(text))

    suspend fun build(ctx: Context): String {
        val g = ctx.graph
        val today = LocalDate.now(zone())
        val parts = mutableListOf<String>()
        val hour = java.time.LocalTime.now(zone()).hour
        val hello = when (hour) { in 5..11 -> "Buen día"; in 12..19 -> "Buenas tardes"; else -> "Buenas noches" }
        val nm = g.settings.ownerName.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""
        parts += "$hello$nm. ${Clock.timeText()} Hoy es ${DateTimeFormatter.ofPattern("EEEE d 'de' MMMM", AR).format(today)}."
        if (g.settings.webAnswers && Locator.allowed(ctx)) Weather.fetch(ctx)?.let { parts += Weather.text(it, 0, short = true) }
        // Rutinas de hoy.
        val routines = g.db.actionItems().routines().mapNotNull { r -> Recurrence.decode(r.recurrence)?.takeIf { today.dayOfWeek in it.days }?.let { r to it } }
            .sortedBy { it.second.time }
        if (routines.isNotEmpty()) parts += "Rutinas: " + routines.joinToString("; ") { (r, rec) ->
            "${r.description.replaceFirstChar { it.lowercase() }} a las %d:%02d".format(rec.time.hour, rec.time.minute) } + "."
        // Pendientes de hoy y cumpleaños.
        val t = g.queryEngine.today().spokenText
        // En frases para escuchar (sin viñetas ni renglones).
        if (!t.startsWith("No tenés nada")) parts += t.replace("Para hoy o vencido:", "Para hoy:").replace(Regex(""":\s*\n•\s*"""), ": ")
            .replace(Regex("""\n•\s*"""), "; ").replace("\n", ". ").trim().let { if (it.endsWith(".")) it else "$it." }
        // A quién vas a ver hoy (calendario) y qué conviene preguntarle.
        if (CalendarReader.canRead(ctx)) {
            val persons = g.db.persons().all().filter { it.relationship != "self" }
            val end = today.plusDays(1).atStartOfDay(zone()).toInstant().toEpochMilli()
            CalendarReader.events(ctx, System.currentTimeMillis(), end).forEach { ev ->
                val p = CalendarReader.matchPerson(ev.text, persons) ?: return@forEach
                val hh = java.time.format.DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(ev.begin).atZone(zone()))
                val ask = g.db.followUps().dueForPerson(p.id, System.currentTimeMillis()).firstOrNull()?.question
                val owe = g.db.actionItems().openForPerson(p.id).firstOrNull()?.description
                parts += "A las $hh ves a ${p.displayName}." + (ask?.let { " Preguntale: $it" } ?: "") + (owe?.let { " Pendiente con ${p.displayName}: ${it.replaceFirstChar { c -> c.lowercase() }}." } ?: "")
            }
        }
        val ctxRem = g.db.contextReminders().armed(0).filter { it.status == "OPEN" }
        if (ctxRem.isNotEmpty()) parts += "Tenés ${ctxRem.size} para cuando veas a alguien: " +
            ctxRem.take(3).joinToString("; ") { "${it.personName ?: "al llegar"}: ${it.task.replaceFirstChar { c -> c.lowercase() }}" } + "."
        val reviews = MemoryReview.dueCount(ctx)
        if (reviews > 0) parts += "Y tenés $reviews datos para repasar en «Entrená tu memoria»."
        return parts.joinToString(" ").replace("..", ".")
    }
}
