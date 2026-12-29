package com.memoriaos.work

import android.content.Context
import com.memoriaos.audio.AudioFilterPipeline.Heard
import com.memoriaos.audio.SpeakerEmbedder
import com.memoriaos.audio.VoiceKind
import com.memoriaos.audio.VoiceMemory
import com.memoriaos.audio.Wav
import com.memoriaos.data.ConsentStatus
import com.memoriaos.data.PersonEntity
import com.memoriaos.data.SourceType
import com.memoriaos.graph
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.nlp.TextNorm
import java.io.File
import java.time.LocalDate

/** «¿Quién era?»: corrige dónde va una frase, aprende esa voz y corrige las parecidas que habían quedado mal. */
object VoiceTeacher {
    /** [learned] pudo aprender la voz; [others] frases parecidas corregidas además; [gone] la charla quedó vacía. */
    class Result(val learned: Boolean, val others: Int, val gone: Boolean)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("voice_teacher", Context.MODE_PRIVATE)
    private fun taught(ctx: Context) = prefs(ctx).getStringSet("taught", emptySet()).orEmpty()
    private fun markTaught(ctx: Context, starts: List<Long>) =
        prefs(ctx).edit().putStringSet("taught", (taught(ctx) + starts.map { it.toString() }).sortedDescending().take(500).toSet()).apply()

    private fun labelOf(kind: VoiceKind) = when (kind) { VoiceKind.ME -> Heard.SELF; VoiceKind.TV -> Heard.TV; VoiceKind.OTHER -> Heard.VOICES }

    suspend fun teach(ctx: Context, episodeId: Long, line: SegmentLine, all: Boolean, kind: VoiceKind, name: String = ""): Result {
        val g = ctx.graph
        val ep = g.db.episodes().byId(episodeId) ?: return Result(false, 0, true)
        val lines = SegmentLine.fromJson(ep.segmentsJson)
        val hit = lines.filter { it.speaker == line.speaker && (all || (it.startMs == line.startMs && it.text == line.text)) }
        if (hit.isEmpty()) return Result(false, 0, false)
        val who = name.trim().replaceFirstChar(Char::uppercase)

        // 1. Aprender la voz (antes de mover nada).
        var embs = hit.flatMap { g.traces.find(episodeId, it.startMs, it.endMs) }
        if (embs.isEmpty()) {
            val wavs = hit.filter { it.endMs - it.startMs >= 1_000 }.sortedByDescending { it.endMs - it.startMs }.take(6)
                .mapNotNull { l -> l.file?.let { File(g.episodes.episodeDir(episodeId), it) }?.takeIf { it.exists() } }
            if (wavs.isNotEmpty() && g.models.speakerEmbedding.exists())
                embs = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding).use { e -> wavs.mapNotNull { e.embed(Wav.read(it)) } }
        }
        val voice = VoiceMemory.dominant(embs)
        val person = if (kind == VoiceKind.OTHER && who.isNotBlank()) person(ctx, who) else null
        val may = voice != null && person?.consentStatus != ConsentStatus.EXCLUDED.name
        if (may) {
            g.voices.learn(kind, who, voice!!)
            if (person != null) {
                val f = PersonVoices.learn(ctx, person.id, voice)
                if (person.voiceEmbeddingRef != f.absolutePath) g.db.persons().update(person.copy(voiceEmbeddingRef = f.absolutePath))
            }
        }

        // 2. Corregir esto.
        markTaught(ctx, hit.map { it.startMs })
        val gone: Boolean
        if (ep.sourceType == SourceType.MEDIA.name) gone = move(ctx, episodeId, hit, kind, who)
        else {
            gone = kind == VoiceKind.TV && hit.size == lines.size
            when (kind) {
                VoiceKind.ME -> g.episodes.claimAsMine(episodeId, line.speaker, if (all) null else line.startMs, g.models, g.ortEnv)
                VoiceKind.OTHER -> g.episodes.saveLines(ep, lines.map { if (it in hit) it.copy(speaker = who.ifBlank { "Otra persona" }) else it })
                VoiceKind.TV -> {
                    // No era parte de la charla: pasa a «Tele o video», sin su audio.
                    hit.forEach { l -> val id = MediaMemory.place(ctx, Heard.TV, l.copy(file = null)); g.traces.move(episodeId, id, l.startMs, l.endMs); g.episodes.dropAudio(episodeId, l) }
                    // Si toda la «charla» era la tele, no queda una charla vacía.
                    if (gone) g.episodes.deleteEpisode(episodeId) else g.episodes.saveLines(ep, lines - hit.toSet())
                }
            }
        }
        return Result(may, if (may) fixAlike(ctx, kind, who) else 0, gone)
    }

    private suspend fun move(ctx: Context, from: Long, hit: List<SegmentLine>, kind: VoiceKind, who: String): Boolean {
        val g = ctx.graph
        val ep = g.db.episodes().byId(from) ?: return true
        val target = labelOf(kind)
        val speaker = when (kind) { VoiceKind.ME -> "Yo"; VoiceKind.TV -> MediaMemory.label(Heard.TV); VoiceKind.OTHER -> who.ifBlank { MediaMemory.label(Heard.VOICES) } }
        val lines = SegmentLine.fromJson(ep.segmentsJson)
        if (ep.locationBucket == MediaMemory.label(target)) {
            MediaMemory.rewrite(ctx, from, lines.map { if (it in hit) it.copy(speaker = speaker) else it }); return false
        }
        for (l in hit) { val id = MediaMemory.place(ctx, target, l.copy(speaker = speaker)); g.traces.move(from, id, l.startMs, l.endMs) }
        return MediaMemory.rewrite(ctx, from, lines - hit.toSet())
    }

    /** Lo de fondo de las últimas dos semanas que suena igual y estaba en otro lado (nunca lo que ya corregiste a mano). */
    private suspend fun fixAlike(ctx: Context, kind: VoiceKind, who: String): Int {
        val g = ctx.graph
        val now = System.currentTimeMillis()
        val hand = taught(ctx)
        val target = MediaMemory.label(labelOf(kind))
        var n = 0
        for (ep in g.db.episodes().between(now - 14 * 86_400_000L, now + 60_000L)) {
            if (ep.sourceType != SourceType.MEDIA.name || (ep.locationBucket == target && who.isBlank())) continue
            val alike = SegmentLine.fromJson(ep.segmentsJson).filter { l ->
                if (l.startMs.toString() in hand || l.text.startsWith("(") || (who.isNotBlank() && l.speaker == who)) return@filter false
                val m = g.voices.classify(VoiceMemory.dominant(g.traces.find(ep.id, l.startMs, l.endMs)))
                m != null && m.kind == kind && m.name == who && m.sim >= ALIKE
            }
            if (alike.isNotEmpty()) { move(ctx, ep.id, alike, kind, who); n += alike.size }
        }
        return n
    }

    private suspend fun person(ctx: Context, name: String): PersonEntity? {
        val dao = ctx.graph.db.persons()
        val n = TextNorm.normalize(name)
        dao.all().firstOrNull { p -> p.relationship != "self" && (p.aliases() + p.displayName).any { TextNorm.normalize(it) == n } }?.let { return it }
        return dao.byId(dao.insert(PersonEntity(displayName = name, relationship = "auto")))
    }

    // ───────── Cuni pregunta (pocas veces) ─────────
    class Question(val episodeId: Long, val line: SegmentLine)

    /** Una voz de las últimas 24 h que Cuni no conoce. Hasta 5 preguntas por día; primero las que no parecen de la tele. */
    suspend fun question(ctx: Context): Question? {
        val g = ctx.graph
        val p = prefs(ctx)
        if (p.getString("day", "") == LocalDate.now().toString() && p.getInt("asked", 0) >= PER_DAY) return null
        val now = System.currentTimeMillis()
        val hand = taught(ctx)
        val voices = MediaMemory.label(Heard.VOICES)
        return g.db.episodes().between(now - 86_400_000L, now + 60_000L).filter { it.sourceType == SourceType.MEDIA.name && it.locationBucket in setOf(voices, MediaMemory.label(Heard.TV)) }
            .sortedWith(compareBy({ it.locationBucket != voices }, { -it.startedAt }))
            .firstNotNullOfOrNull { ep ->
                SegmentLine.fromJson(ep.segmentsJson).lastOrNull { l ->
                    l.startMs.toString() !in hand && !l.text.startsWith("(") && l.text.split(' ').size >= 3 &&
                        g.traces.find(ep.id, l.startMs, l.endMs).let { it.isNotEmpty() && g.voices.classify(VoiceMemory.dominant(it)) == null }
                }?.let { Question(ep.id, it) }
            }
    }

    /** Contestada o cerrada: cuenta para el tope del día y no se vuelve a preguntar por esa frase. */
    fun answered(ctx: Context, q: Question) {
        markTaught(ctx, listOf(q.line.startMs))
        val p = prefs(ctx); val today = LocalDate.now().toString()
        p.edit().putInt("asked", if (p.getString("day", "") == today) p.getInt("asked", 0) + 1 else 1).putString("day", today).apply()
    }

    private const val ALIKE = 0.58f
    const val PER_DAY = 5
}
