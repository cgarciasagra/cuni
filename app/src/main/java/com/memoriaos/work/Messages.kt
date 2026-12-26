package com.memoriaos.work

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.memoriaos.data.EpisodeEntity
import com.memoriaos.data.KeepDecision
import com.memoriaos.data.ProcessingStatus
import com.memoriaos.data.SourceType
import com.memoriaos.graph
import com.memoriaos.nlp.IncomingMessage
import com.memoriaos.nlp.RuleBasedExtractor
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.nlp.TextNorm
import com.memoriaos.stt.SttFactory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Registro de mensajes: cada chat (o remitente de mail) de cada día es una "charla" más de tu memoria, con cada
 * mensaje atribuido a quien lo escribió. Así funcionan igual que con las charlas: buscar, "¿qué me dijo Juan?",
 * los pendientes ("te mando los planos el lunes") y el borrado por persona o por día. Todo queda en el teléfono.
 */
object MessageLog {
    private val lock = Mutex()
    private fun zone() = ZoneId.systemDefault()

    private fun key(m: IncomingMessage) =
        "${m.app}|${TextNorm.normalize(m.chat)}|${Instant.ofEpochMilli(m.at).atZone(zone()).toLocalDate()}"

    /** Suma mensajes (sin duplicar: WhatsApp repite la notificación con todo el historial). Devuelve las charlas tocadas. */
    suspend fun add(ctx: Context, msgs: List<IncomingMessage>): Set<Long> {
        val g = ctx.graph
        val touched = HashSet<Long>()
        for ((k, group) in msgs.groupBy(::key)) lock.withLock {
            val first = group.minBy { it.at }
            val id = g.settings.messageEpisode(k)?.takeIf { g.db.episodes().byId(it) != null } ?: run {
                val e = g.db.episodes().insert(EpisodeEntity(sourceType = SourceType.MESSAGES.name, startedAt = first.at, endedAt = first.at,
                    locationBucket = "${first.app} · ${first.chat}", ownerPresent = true, keepDecision = KeepDecision.KEEP.name,
                    processingStatus = ProcessingStatus.DONE.name))
                g.settings.putMessageEpisode(k, e); e
            }
            val ep = g.db.episodes().byId(id) ?: return@withLock
            val lines = SegmentLine.fromJson(ep.segmentsJson).toMutableList()
            var added = 0
            for (m in group.sortedBy { it.at }) {
                val dup = lines.any { l -> l.speaker == m.sender && kotlin.math.abs(l.startMs - m.at) < 120_000 &&
                    (l.text == m.text || (m.kind == IncomingMessage.Kind.VOICE && l.text.startsWith("🎤"))) }
                if (dup) continue
                lines += SegmentLine(m.at, m.at, m.sender, m.text, null); added++
            }
            if (added == 0) return@withLock
            lines.sortBy { it.startMs }
            save(ctx, ep, lines)
            touched += id
        }
        touched.forEach { MessageDigestWorker.schedule(ctx, it) }
        return touched
    }

    /** Pone el texto de un audio en su lugar (la línea "🎤 Audio…" más cercana de ese remitente o con ese archivo). */
    suspend fun fillVoice(ctx: Context, app: String, chat: String, sender: String?, at: Long, file: String?, transcript: String): Boolean {
        val g = ctx.graph
        val k = "$app|${TextNorm.normalize(chat)}|${Instant.ofEpochMilli(at).atZone(zone()).toLocalDate()}"
        lock.withLock {
            val id = g.settings.messageEpisode(k) ?: return false
            val ep = g.db.episodes().byId(id) ?: return false
            val lines = SegmentLine.fromJson(ep.segmentsJson).toMutableList()
            val idx = lines.indices.filter { i -> val l = lines[i]
                l.text.startsWith("🎤 Audio") && (file != null && l.text.contains("[$file]") || file == null && (sender == null || l.speaker == sender)) }
                .minByOrNull { kotlin.math.abs(lines[it].startMs - at) } ?: return false
            val l = lines[idx]
            val dur = Regex("""\((\d+:\d{2})\)""").find(l.text)?.groupValues?.get(1)?.let { " ($it)" } ?: ""
            lines[idx] = l.copy(text = "🎤 Audio$dur: «${transcript.trim().trimEnd('.')}»")
            save(ctx, ep, lines)
        }
        MessageDigestWorker.schedule(ctx, g.settings.messageEpisode(k) ?: return true)
        return true
    }

    private suspend fun save(ctx: Context, ep: EpisodeEntity, lines: List<SegmentLine>) {
        val g = ctx.graph
        val transcript = SegmentLine.transcript(lines)
        g.db.episodes().setSegments(ep.id, SegmentLine.toJson(lines), transcript)
        val (app, chat) = ep.locationBucket.split(" · ", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val others = lines.map { it.speaker }.filter { it != "Yo" }.distinct()
        val ids = others.associateWith { g.episodes.personFor(it) }
        g.db.participants().insertAll(ids.values.map { com.memoriaos.data.EpisodeParticipantEntity(ep.id, it) })
        val icon = if (app == "Mail") "✉️" else "💬"
        val n = lines.size
        val last = lines.last().let { "${if (it.speaker == "Yo") "Vos" else it.speaker}: ${it.text.take(90)}" }
        val unit = if (app == "Mail") (if (n == 1) "mail" else "mails") else (if (n == 1) "mensaje" else "mensajes")
        val old = com.memoriaos.nlp.SummarySections.parse(ep.summaryMd)
        val summary = buildString {
            appendLine("## Resumen"); appendLine("$icon $app · $n $unit · $last")
            appendLine("## Personas"); (others.ifEmpty { listOf(chat) }).forEach { appendLine("- $it") }
            old["Compromisos"]?.takeIf { it.isNotEmpty() }?.let { c -> appendLine("## Compromisos"); c.forEach { appendLine("- $it") } }
        }
        g.db.episodes().updateMessages(ep.id, lines.last().startMs, n.toLong(), summary)
        g.episodes.replaceChunks(ep.id, lines.map { l ->
            val who = if (l.speaker == "Yo") "Vos" else l.speaker
            "$who (${if (app == "Mail") "mail" else "WhatsApp"}): ${l.text}" to (if (l.speaker == "Yo") null else ids[l.speaker])
        }, ep.startedAt)
    }
}

/**
 * Lee los mensajes del día (con un rato de calma, para no hacerlo con cada mensaje) y saca pendientes, datos y
 * novedades de cada persona, igual que en una charla. No duplica lo que ya había sacado.
 */
class MessageDigestWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        val id = inputData.getLong("episode_id", -1)
        val ep = g.db.episodes().byId(id) ?: return Result.success()
        val lines = SegmentLine.fromJson(ep.segmentsJson).filterNot { it.text.startsWith("🎤 Audio") && !it.text.contains("«") }
        if (lines.isEmpty()) return Result.success()
        val ex = RuleBasedExtractor().extract(SegmentLine.transcript(lines), g.db.persons().all(), ep.startedAt)
        g.episodes.applyMessageExtraction(id, ex)
        // Los compromisos quedan visibles en la tarjeta del chat.
        val items = g.db.actionItems().forEpisode(id)
        if (items.isNotEmpty()) {
            val sec = com.memoriaos.nlp.SummarySections.parse(ep.summaryMd)
            val md = buildString {
                sec.forEach { (k, v) -> if (k != "Compromisos") { appendLine("## $k"); v.forEach { appendLine(if (k == "Resumen") it else "- $it") } } }
                appendLine("## Compromisos"); items.forEach { appendLine("- ${it.description}") }
            }
            g.db.episodes().updateMessages(id, ep.endedAt ?: ep.startedAt, ep.speechMs, md)
        }
        return Result.success()
    }

    companion object {
        fun schedule(ctx: Context, episodeId: Long, delayMin: Long = 10) =
            WorkManager.getInstance(ctx).enqueueUniqueWork("msgdigest_$episodeId", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<MessageDigestWorker>().setInitialDelay(delayMin, TimeUnit.MINUTES)
                    .setInputData(workDataOf("episode_id" to episodeId)).build())
    }
}

/** Audio comprimido (Opus de WhatsApp, m4a, mp3…) → PCM mono 16 kHz para transcribir. */
object AudioDecoder {
    fun decode(ctx: Context, uri: Uri, maxSeconds: Int = 15 * 60): FloatArray? = runCatching {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0); codec.start()
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val out = java.io.ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        var inDone = false; var outDone = false
        val limitBytes = maxSeconds.toLong() * 48_000 * 2 * 2
        while (!outDone && out.size() < limitBytes) {
            if (!inDone) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                    else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10_000)
            when {
                o >= 0 -> {
                    val b = codec.getOutputBuffer(o)!!
                    val bytes = ByteArray(info.size); b.position(info.offset); b.get(bytes); out.write(bytes)
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
        }
        codec.stop(); codec.release(); ex.release()
        val pcm = out.toByteArray()
        val frames = pcm.size / 2 / channels
        val mono = FloatArray(frames) { f ->
            var s = 0f
            for (c in 0 until channels) { val k = (f * channels + c) * 2; s += ((pcm[k].toInt() and 0xff) or (pcm[k + 1].toInt() shl 8)).toShort() / 32768f }
            s / channels
        }
        resample(mono, rate, 16_000)
    }.getOrNull()

    /** Remuestreo con promedio por ventana (antialias simple) + interpolación lineal. */
    fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to || x.isEmpty()) return x
        val ratio = from.toDouble() / to
        val win = maxOf(1, ratio.toInt())
        val n = (x.size / ratio).toInt()
        return FloatArray(n) { i ->
            val pos = i * ratio
            val a = pos.toInt().coerceAtMost(x.size - 1)
            var s = 0f; var c = 0
            for (k in a until minOf(x.size, a + win)) { s += x[k]; c++ }
            if (c == 0) x[a] else s / c
        }
    }

    /** Transcribe en bloques de ≤28 s (con el motor elegido: Groq, Cloudflare o el teléfono). */
    suspend fun transcribe(ctx: Context, pcm: FloatArray): String? {
        val g = ctx.graph
        val stt = SttFactory.create(ctx, g.profile, g.models, g.settings, g.secrets) ?: return null
        return try {
            val step = 28 * 16_000
            val pieces = (0 until pcm.size step step).map { pcm.copyOfRange(it, minOf(pcm.size, it + step)) }.filter { it.size > 8_000 }
            stt.transcribeMany(pieces).joinToString(" ") { it.trim() }.trim().ifBlank { null }
        } finally { stt.close() }
    }
}
