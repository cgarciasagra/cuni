package com.memoriaos.work

import android.content.Context
import android.net.ConnectivityManager
import com.memoriaos.audio.AudioFilterPipeline.Heard
import com.memoriaos.audio.SpeechSegment
import com.memoriaos.core.ConsentMode
import com.memoriaos.data.EpisodeEntity
import com.memoriaos.data.KeepDecision
import com.memoriaos.data.ProcessingStatus
import com.memoriaos.data.SourceType
import com.memoriaos.graph
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.nlp.TextNorm
import com.memoriaos.nlp.VoiceCommands
import com.memoriaos.stt.CloudflareStt
import com.memoriaos.stt.GroqStt
import com.memoriaos.stt.SttFactory
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * La memoria de lo que NO es una charla tuya: la tele, los videos, la música, cuando hablás solo y lo que hablás con Cuni.
 * Va aparte (no crea personas ni pendientes: "mañana te llamo" dicho en una novela no es un compromiso tuyo) y sin audio:
 * se guarda sólo el texto.
 */
object MediaMemory {
    enum class Category(val label: String) { TALK("Conversaciones"), SELF("Hablando solo"), MEDIA("Tele, videos y música"), CUNI("Con Cuni") }

    /** Minutos de tele/video por día y por hora que se pasan a texto (el cupo gratis es para tus charlas). */
    const val DAY_MIN = 60
    const val HOUR_MIN = 15
    /** Voces de personas que no se reconocieron: aparte de la tele y sin tope por hora (pueden ser charlas tuyas). */
    const val VOICES_DAY_MIN = 90

    fun label(k: Heard) = when (k) {
        Heard.TV -> "Tele o video"; Heard.PHONE -> "Video en el celular"; Heard.MUSIC -> "Música"
        Heard.VOICES -> "Voces de fondo"; Heard.SELF -> "Hablabas solo"
    }
    /** Lo que se busca de una línea ya guardada: con de quién era. */
    private fun chunkOf(bucket: String, l: SegmentLine): String {
        val k = Heard.entries.firstOrNull { label(it) == bucket } ?: Heard.TV
        return prefix(k) + " " + (if (k == Heard.VOICES && l.speaker != bucket) "${l.speaker}: " else "") + l.text
    }

    /** Reemplaza las líneas de un registro de fondo. Si no queda ninguna, lo borra y devuelve true. */
    suspend fun rewrite(ctx: Context, id: Long, lines: List<SegmentLine>): Boolean = lock.withLock { rewriteLocked(ctx, id, lines) }
    private suspend fun rewriteLocked(ctx: Context, id: Long, lines: List<SegmentLine>): Boolean {
        val g = ctx.graph
        val ep = g.db.episodes().byId(id) ?: return true
        if (lines.isEmpty()) { g.episodes.deleteEpisode(id); return true }
        val end = maxOf(ep.endedAt ?: ep.startedAt, lines.maxOf { it.endMs })
        g.db.episodes().setSegments(id, SegmentLine.toJson(lines), SegmentLine.transcript(lines))
        g.db.episodes().updateMessages(id, end, lines.sumOf { it.endMs - it.startMs }, summary(ep.locationBucket, ep.startedAt, end, lines))
        g.episodes.clearChunks(id)
        lines.filter { !it.text.startsWith("(") }.forEach { g.episodes.addChunk(id, chunkOf(ep.locationBucket, it), it.startMs) }
        return false
    }

    /** Pone una frase en el registro de su tipo y su hora (o crea uno). Devuelve cuál. */
    suspend fun place(ctx: Context, k: Heard, line: SegmentLine): Long = lock.withLock {
        val dao = ctx.graph.db.episodes()
        val near = dao.between(line.startMs - 60 * 60_000L, line.startMs + 1)
            .lastOrNull { it.sourceType == SourceType.MEDIA.name && it.locationBucket == label(k) && line.startMs - (it.endedAt ?: it.startedAt) < 10 * 60_000L }
        val id = near?.id ?: dao.insert(EpisodeEntity(sourceType = SourceType.MEDIA.name, startedAt = line.startMs, endedAt = line.endMs, locationBucket = label(k),
            ownerPresent = k == Heard.SELF, keepDecision = KeepDecision.KEEP.name, processingStatus = ProcessingStatus.DONE.name))
        val l = if (k == Heard.TV) line.copy(speaker = label(k)) else line
        rewriteLocked(ctx, id, (SegmentLine.fromJson(near?.segmentsJson) + l).sortedBy { it.startMs })
        id
    }

    private fun summary(label: String, start: Long, end: Long, lines: List<SegmentLine>): String {
        val mins = maxOf(1L, (end - start) / 60_000L)
        val said = lines.map { it.text }.filter { !it.startsWith("(") }
        return "## Resumen\n" + (if (said.isEmpty()) "$label, unos $mins min." else "$label, unos $mins min. «${said.first().take(140)}»")
    }

    private fun prefix(k: Heard) = when (k) {
        Heard.SELF -> "[Hablando solo] Yo:"; Heard.VOICES -> "[Voces de fondo]"; else -> "[En la tele o un video]"
    }

    fun category(ep: EpisodeEntity): Category = when (ep.sourceType) {
        SourceType.CUNI.name -> Category.CUNI
        SourceType.MEDIA.name -> if (ep.locationBucket == label(Heard.SELF)) Category.SELF else Category.MEDIA
        SourceType.MESSAGES.name -> Category.TALK
        else -> if (ep.transcriptText.orEmpty().lines().filter { it.startsWith("[") }.let { l -> l.isNotEmpty() && l.all { it.startsWith("[Yo]") } }) Category.SELF else Category.TALK
    }

    fun title(ep: EpisodeEntity): String = when (ep.sourceType) {
        SourceType.CUNI.name -> "Con Cuni"
        SourceType.MEDIA.name -> ep.locationBucket
        else -> if (category(ep) == Category.SELF) "Hablabas solo" else "Conversación"
    }

    private val lock = Mutex()
    private val current = HashMap<String, Long>()

    /** Suma unas líneas a lo que se viene escuchando de ese tipo (o empieza un registro nuevo tras 10 min o una hora). */
    private suspend fun append(ctx: Context, source: SourceType, label: String, lines: List<SegmentLine>, chunk: String?) = lock.withLock {
        val g = ctx.graph
        val dao = g.db.episodes()
        val start = lines.first().startMs; val end = lines.last().endMs
        val maxGap = if (source == SourceType.CUNI) 30 * 60_000L else 10 * 60_000L
        val open = current["$source|$label"]?.let { dao.byId(it) }?.takeIf { start - (it.endedAt ?: it.startedAt) < maxGap && end - it.startedAt < 60 * 60_000L && start >= it.startedAt - 60_000L }
        val id = open?.id ?: dao.insert(EpisodeEntity(sourceType = source.name, startedAt = start, endedAt = end, locationBucket = label,
            ownerPresent = source == SourceType.CUNI || label == label(Heard.SELF), keepDecision = KeepDecision.KEEP.name, processingStatus = ProcessingStatus.DONE.name))
        current["$source|$label"] = id
        val before = SegmentLine.fromJson(open?.segmentsJson)
        // Sin texto (música, o sin cupo): una sola línea que se va alargando.
        val last = before.lastOrNull()
        val all = if (last != null && lines.size == 1 && last.text == lines[0].text) before.dropLast(1) + last.copy(endMs = end) else before + lines
        val summary = summary(label, open?.startedAt ?: start, end, all)
        dao.setSegments(id, SegmentLine.toJson(all), SegmentLine.transcript(all))
        dao.updateMessages(id, end, (open?.speechMs ?: 0) + lines.sumOf { it.endMs - it.startMs }, summary)
        if (chunk != null) g.episodes.addChunk(id, chunk, start)
        id
    }

    suspend fun heard(ctx: Context, k: Heard, start: Long, end: Long, text: String?, name: String = ""): Long =
        append(ctx, SourceType.MEDIA, label(k), listOf(SegmentLine(start, end, if (k == Heard.SELF) "Yo" else name.ifBlank { label(k) },
            text ?: if (k == Heard.MUSIC) "(sonaba música)" else "(estuvo prendido; no lo pasé a texto)", null)),
            text?.let { "${prefix(k)} ${if (name.isBlank()) "" else "$name: "}$it" })

    private val useless = Regex("""^(?:no te|no tengo|no encontre|no pude|no puedo|perdon|internet esta|un momento)""")
    suspend fun talkedWithCuni(ctx: Context, asked: String, answered: String) {
        if (asked.isBlank() || answered.isBlank()) return
        val now = System.currentTimeMillis()
        // Una respuesta del tipo "no lo tengo" no sirve como recuerdo (y confundiría la próxima).
        val chunk = if (useless.containsMatchIn(TextNorm.normalize(answered))) null else "[Hablando con Cuni] Yo pregunté: «${asked.trim().take(300)}». Cuni respondió: «${answered.trim().take(500)}»"
        append(ctx, SourceType.CUNI, "Con Cuni", listOf(SegmentLine(now, now, "Yo", asked.trim(), null), SegmentLine(now + 1, now + 1, "Cuni", answered.trim(), null)), chunk)
    }

    // ───────── Preguntas ─────────
    private val reMedia = Regex("""\b(?:tele|television|tv|noticiero|noticias|video|videos|youtube|radio|musica|cancion|canciones|pelicula|serie|novela|partido|programa|de fondo)\b""")
    private val rePast = Regex("""\b(?:escuch\w*|vi|vimos|viste|dij\w*|dec\w*|habl\w*|paso|pasaron|son[oa]\w*|mir[eoa]\w*|puse|pusieron|estaban?|hubo|hab\w+|contaron)\b""")
    private val reHeard = Regex("""\bque (?:escuche|escuchaste|se escucho)\b""")
    private val reCuni = Regex("""\bque (?:te pregunte|te dije|me dijiste|me respondiste|me contestaste|hablamos (?:vos y yo|nosotros))\b|\bhable con(?:tigo| vos)\b""")
    private val reSelf = Regex("""\bhabla\w* solo\b""")
    private val wd = listOf("lunes", "martes", "miercoles", "jueves", "viernes", "sabado", "domingo")

    internal fun wants(text: String): Category? {
        val n = TextNorm.normalize(text)
        return when {
            reCuni.containsMatchIn(n) -> Category.CUNI
            reSelf.containsMatchIn(n) -> Category.SELF
            reHeard.containsMatchIn(n) || (reMedia.containsMatchIn(n) && rePast.containsMatchIn(n)) -> Category.MEDIA
            else -> null
        }
    }

    internal fun dayIn(text: String, today: LocalDate = LocalDate.now()): LocalDate {
        val n = TextNorm.normalize(text)
        if (Regex("""\b(?:anteayer|antes de ayer)\b""").containsMatchIn(n)) return today.minusDays(2)
        if (Regex("""\b(?:ayer|anoche)\b""").containsMatchIn(n)) return today.minusDays(1)
        val i = wd.indexOfFirst { Regex("\\b$it\\b").containsMatchIn(n) }
        if (i >= 0) { var d = today.minusDays(1); while (d.dayOfWeek.value != i + 1) d = d.minusDays(1); return d }
        return today
    }

    private suspend fun episodes(ctx: Context, cat: Category, day: LocalDate): List<EpisodeEntity> {
        val z = ZoneId.systemDefault()
        return ctx.graph.db.episodes().between(day.atStartOfDay(z).toInstant().toEpochMilli(), day.plusDays(1).atStartOfDay(z).toInstant().toEpochMilli())
            .filter { it.keepDecision == KeepDecision.KEEP.name && it.sourceType != SourceType.QUICK_NOTE.name && category(it) == cat }
    }
    private fun hm(ms: Long) = DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    /** Para la IA: lo de ese día y ese tipo, resumido a lo que entra en un pedido. */
    suspend fun context(ctx: Context, text: String): String? {
        val cat = wants(text) ?: return null
        val day = dayIn(text)
        val eps = episodes(ctx, cat, day).takeLast(8)
        val head = "${cat.label.uppercase()} DEL $day"
        if (eps.isEmpty()) return "$head: no hay nada guardado."
        val each = 3_600 / eps.size
        return "$head (lo que escuchó Cuni; no lo dijo la persona, salvo «Yo»):\n" + eps.joinToString("\n") { e ->
            "- de ${hm(e.startedAt)} a ${hm(e.endedAt ?: e.startedAt)}, ${title(e)}: " +
                SegmentLine.fromJson(e.segmentsJson).joinToString(" ") { if (cat == Category.CUNI) "${it.speaker}: ${it.text}" else it.text }.let { t -> if (cat == Category.CUNI) t.takeLast(each) else t.take(each) }
        }
    }

    /** Sin IA: qué y cuándo, con el comienzo de lo que se dijo. */
    suspend fun answer(ctx: Context, text: String): String? {
        val cat = wants(text) ?: return null
        val eps = episodes(ctx, cat, dayIn(text))
        if (eps.isEmpty()) return if (cat == Category.MEDIA) "De ese día no tengo nada guardado de la tele, videos ni música." else null
        if (cat == Category.CUNI) {
            // Lo último primero: es lo que se quiere recordar.
            val lines = eps.flatMap { SegmentLine.fromJson(it.segmentsJson) }
            if (Regex("""\bme (?:dijiste|respondiste|contestaste)\b""").containsMatchIn(TextNorm.normalize(text)))
                return lines.lastOrNull { !it.isOwner }?.let { "Lo último que te dije, a las ${hm(it.startMs)}: «${it.text.take(300)}»" }
            val asked = lines.filter { it.isOwner }.takeLast(4).reversed()
            return asked.takeIf { it.isNotEmpty() }?.joinToString(" ", "Lo último que me preguntaste: ") { "a las ${hm(it.startMs)}, «${it.text.take(100)}»." }
        }
        return eps.takeLast(4).joinToString(" ") { e ->
            val said = SegmentLine.fromJson(e.segmentsJson).map { it.text }.filter { !it.startsWith("(") }.joinToString(" ").take(220)
            "A las ${hm(e.startedAt)}, ${title(e).replaceFirstChar { it.lowercase() }}" + (if (said.isBlank()) "." else ": «$said».")
        }
    }

    // ───────── Cupo ─────────
    @Synchronized internal fun takeVoices(ctx: Context, min: Double, day: String = LocalDate.now().toString()): Boolean {
        val p = ctx.getSharedPreferences("background_memory", Context.MODE_PRIVATE)
        val d = if (p.getString("vDay", "") == day) p.getFloat("vMin", 0f) else 0f
        if (d + min > VOICES_DAY_MIN) return false
        p.edit().putString("vDay", day).putFloat("vMin", (d + min).toFloat()).apply()
        return true
    }
    /** ¿Entran [min] minutos más de tele? Cuenta por hora y por día. */
    @Synchronized internal fun take(ctx: Context, min: Double, now: LocalDateTime = LocalDateTime.now()): Boolean {
        val p = ctx.getSharedPreferences("background_memory", Context.MODE_PRIVATE)
        val day = now.toLocalDate().toString(); val hour = "$day ${now.hour}"
        val d = if (p.getString("day", "") == day) p.getFloat("dayMin", 0f) else 0f
        val h = if (p.getString("hour", "") == hour) p.getFloat("hourMin", 0f) else 0f
        if (d + min > DAY_MIN || h + min > HOUR_MIN) return false
        p.edit().putString("day", day).putFloat("dayMin", (d + min).toFloat()).putString("hour", hour).putFloat("hourMin", (h + min).toFloat()).apply()
        return true
    }
}

/** Junta lo que llega de la cascada en bloques de ~25 s, lo pasa a texto por internet y descarta el audio. */
class BackgroundMemory(private val ctx: Context, private val now: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private val exec = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(60),
        { r -> Thread(r, "cuni-background").apply { priority = Thread.MIN_PRIORITY } }, ThreadPoolExecutor.DiscardOldestPolicy())
    private val ticker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { Thread(it, "cuni-background-tick").apply { isDaemon = true } }
    /** Sólo pruebas: reemplaza a la transcripción por internet. */
    @Volatile var fakeStt: ((FloatArray) -> String?)? = null
    private val buf = ArrayList<SpeechSegment>()
    private var kind = Heard.TV
    private var like = ""
    private var lastAt = 0L
    @Volatile private var restUntil = 0L

    init { ticker.scheduleWithFixedDelay({ runCatching { exec.execute { if (buf.isNotEmpty() && now() - lastAt > 20_000) flush(); retry() } } }, 20, 20, TimeUnit.SECONDS) }

    fun offer(seg: SpeechSegment, k: Heard) {
        val s = ctx.graph.settings
        if (k != Heard.SELF && (!s.rememberBackground || s.consentMode == ConsentMode.OWNER_ONLY)) return
        if (seg.durationMs < 700) return
        runCatching { exec.execute {
            // Voces que pueden ser distintas van en frases separadas: así «¿Quién era?» corrige una sola.
            val m = ctx.graph.voices.classify(seg.embedding, seg.ownerSim)
            val sounds = m?.let { "${it.kind}|${it.name}" } ?: if (seg.ownerSim >= 0.28f) "parecida a la tuya" else ""
            if (buf.isNotEmpty() && (sounds != like || k != kind || seg.startMs - buf.last().endMs > 20_000)) flush()
            kind = k; like = sounds; buf += seg; lastAt = now()
            if (buf.sumOf { it.durationMs } >= BLOCK_MS) flush()
        } }
    }

    private fun flush() {
        val segs = ArrayList(buf); buf.clear()
        if (segs.isEmpty()) return
        val k = kind
        val start = segs.first().startMs; val end = segs.last().endMs
        runCatching {
            val text = if (k == Heard.MUSIC) null else transcribe(segs, k)
            // Una orden a Cuni no es algo de fondo; voces sueltas sin texto no dicen nada.
            if (text != null && (VoiceCommands.isOnlyWake(text) || VoiceCommands.parse(text, true) != null)) return
            val name = if (k == Heard.VOICES && like.startsWith("OTHER|")) like.substringAfter('|') else ""
            if (text == null && (k == Heard.SELF || k == Heard.VOICES)) { if (failed) keepForLater(segs, k, start, end, name); return }
            val id = runBlocking { MediaMemory.heard(ctx, k, start, end, text, name) }
            if (text != null) segs.forEach { s -> s.embedding?.let { ctx.graph.traces.add(id, s.startMs, s.endMs, it) } }
        }.onFailure { android.util.Log.w("Memorian", "fondo: ${it.message}") }
    }

    // ── Sin internet (o la nube falló): lo que dijeron personas espera en el teléfono hasta un día y se pasa a texto después. ──
    private val waiting = java.io.File(ctx.filesDir, "fondo_pendiente")
    private class Later(val f: java.io.File, val k: Heard, val start: Long, val end: Long, val name: String)
    private fun keepForLater(segs: List<SpeechSegment>, k: Heard, start: Long, end: Long, name: String) {
        waiting.mkdirs()
        val all = waiting.listFiles().orEmpty().sortedBy { it.name }
        all.take((all.size - MAX_WAITING + 1).coerceAtLeast(0)).forEach { it.delete() }
        val safe = java.net.URLEncoder.encode(name, "UTF-8").replace("_", "%5F")
        val tmp = java.io.File(waiting, "$start.tmp")
        java.io.DataOutputStream(tmp.outputStream().buffered()).use { o -> joined(segs).forEach { v -> o.writeShort((v * 32767f).toInt().coerceIn(-32768, 32767)) } }
        tmp.renameTo(java.io.File(waiting, "${start}_${end}_${k.name}_$safe"))
    }
    /** Cuántas esperan (para mostrarlo y para las pruebas). */
    fun waitingCount() = waiting.listFiles().orEmpty().count { !it.name.endsWith(".tmp") }
    internal fun retry() {
        waiting.listFiles().orEmpty().filter { !it.name.endsWith(".tmp") }
            .sortedWith(compareBy({ "_SELF_" !in it.name }, { it.name })).take(4).forEach { f ->   // primero lo tuyo
            val p = f.name.split("_", limit = 4)
            val l = runCatching { Later(f, Heard.valueOf(p[2]), p[0].toLong(), p[1].toLong(), java.net.URLDecoder.decode(p[3], "UTF-8")) }.getOrNull()
            if (l == null || now() - l.start > 86_400_000L) { f.delete(); return@forEach }
            val b = java.nio.ByteBuffer.wrap(f.readBytes())
            val text = transcribe(FloatArray(b.remaining() / 2) { b.short / 32768f }, l.k, l.name.isNotBlank())
            if (text == null && failed) return
            if (text != null && !VoiceCommands.isOnlyWake(text) && VoiceCommands.parse(text, true) == null)
                runCatching { runBlocking { MediaMemory.place(ctx, l.k, SegmentLine(l.start, l.end, if (l.k == Heard.SELF) "Yo" else l.name.ifBlank { MediaMemory.label(l.k) }, text, null)) } }
            f.delete()   // recién cuando el texto ya está guardado
        }
    }

    private fun joined(segs: List<SpeechSegment>): FloatArray {
        val gap = FloatArray(3_200)
        val parts = segs.flatMap { listOf(it.samples, gap) }
        return FloatArray(parts.sumOf { it.size }).also { o -> var i = 0; parts.forEach { a -> a.copyInto(o, i); i += a.size } }
    }
    /** El último intento no pudo hacerse (sin conexión o la nube falló): vale la pena probar de nuevo. */
    private var failed = false
    private fun transcribe(segs: List<SpeechSegment>, k: Heard) = transcribe(joined(segs), k, like.startsWith("OTHER|") || like == "parecida a la tuya")
    private fun transcribe(pcm: FloatArray, k: Heard, known: Boolean): String? {
        failed = false
        val min = pcm.size / 16_000.0 / 60.0
        fakeStt?.let { f -> return runCatching { f(pcm) }.onFailure { failed = true }.getOrNull()?.trim()?.takeIf { t -> t.isNotBlank() } }
        val g = ctx.graph
        if (g.settings.sttEngine != "CLOUD") return null
        if (now() < restUntil || !SttFactory.online(ctx)) { failed = true; return null }
        // La tele sólo con Wi-Fi y dentro del cupo; lo tuyo, siempre; una voz conocida o parecida a la tuya, también con datos.
        val people = k == Heard.VOICES && known
        if (k != Heard.SELF && !people && ctx.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered) { failed = k == Heard.VOICES; return null }
        if (k != Heard.SELF && !(if (k == Heard.VOICES) MediaMemory.takeVoices(ctx, min) else MediaMemory.take(ctx, min))) { failed = k == Heard.VOICES; return null }
        return runCatching {
            runBlocking {
                val token = g.settings.cloudflareAccountId.takeIf { it.isNotBlank() }?.let { g.secrets.get(SttFactory.TOKEN_KEY) }
                if (token != null) CloudflareStt(g.settings.cloudflareAccountId, token, null, 30_000).transcribe(pcm).also { g.settings.addCloudMinutes(min) }
                // Groq da 100 pedidos por día y los necesitan tus charlas: sólo para lo que dijiste vos.
                else if (k == Heard.SELF && SttFactory.groqReady(g.settings, g.secrets)) GroqStt(g.secrets.get(SttFactory.GROQ_KEY).orEmpty(), onQuota = g.settings::setGroqRequests).transcribe(pcm)
                else null
            }
        }.onFailure { failed = true; restUntil = now() + if ((it as? CloudflareStt.CloudSttException)?.quota == true) 3_600_000L else 60_000L }
            .getOrNull()?.trim()?.takeIf { it.isNotBlank() }
    }

    override fun close() { ticker.shutdownNow(); runCatching { exec.execute { flush() } }; exec.shutdown() }

    companion object { const val BLOCK_MS = 25_000L; const val MAX_WAITING = 120 }
}
