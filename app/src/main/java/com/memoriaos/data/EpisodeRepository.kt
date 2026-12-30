package com.memoriaos.data

import android.content.Context
import androidx.room.withTransaction
import com.memoriaos.audio.EpisodeSink
import com.memoriaos.audio.SpeechSegment
import com.memoriaos.audio.Wav
import com.memoriaos.core.AppSettings
import com.memoriaos.core.RetentionPolicy
import com.memoriaos.graph
import com.memoriaos.nlp.Chunker
import com.memoriaos.nlp.Extraction
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.nlp.HashedEmbedder
import com.memoriaos.nlp.TextNorm
import com.memoriaos.work.ProcessEpisodeWorker
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class SegmentMeta(
    val wav: File,
    val startMs: Long,
    val endMs: Long,
    val isOwner: Boolean,
    val ownerSim: Float,
    val music: Float,
    val loudspeaker: Float,
) {
    val transcriptFile: File get() = File(wav.path.removeSuffix(".wav") + ".txt")
    val durationMs get() = endMs - startMs
}

/**
 * CICLO DE VIDA DEL AUDIO CRUDO AMBIENTAL (filesDir/ambient_raw/ep_<id>/):
 *  1. Captura: sólo segmentos que pasaron Capas 1–3 se escriben como WAV 16 kHz (+ manifest.jsonl).
 *  2. Transcripción por segmento: el texto queda en un .txt al lado (progreso resumible tras un kill).
 *  3. Commit: transcript + resultado van a Room en UNA transacción.
 *  4. Borrado: DISCARD => se borra siempre. KEEP => según RetentionPolicy (default: borrar ya).
 *     Se borra DESPUÉS del commit: si el proceso muere en el medio, el janitor ve
 *     keep_decision != PENDING con raw_audio_path != null y termina el borrado.
 *  5. Red de seguridad (RawAudioJanitorWorker): audio sin procesar > 7 días se borra igual (EXPIRED);
 *     carpetas huérfanas sin fila en DB se borran.
 *  La Bóveda Familiar vive en otra carpeta (filesDir/vault/) y NUNCA pasa por este ciclo.
 */
class EpisodeRepository(
    private val ctx: Context,
    private val db: MemoriaDatabase,
    val settings: AppSettings,
    private val embedder: HashedEmbedder,
) {
    val rawRoot: File get() = File(ctx.filesDir, "ambient_raw").apply { mkdirs() }

    fun episodeDir(id: Long) = File(rawRoot, "ep_$id")

    fun rawBytesOnDisk(): Long = rawRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun createEpisodeBlocking(startedAt: Long, bucket: String, source: SourceType = SourceType.AMBIENT): Long =
        db.episodes().insertBlocking(EpisodeEntity(sourceType = source.name, startedAt = startedAt, locationBucket = bucket))

    fun appendSegment(episodeId: Long, seg: SpeechSegment): Long {
        val dir = episodeDir(episodeId).apply { mkdirs() }
        val wav = File(dir, "seg_${seg.startMs}.wav")
        Wav.write(wav, seg.samples)
        val meta = JSONObject()
            .put("file", wav.name).put("start", seg.startMs).put("end", seg.endMs)
            .put("owner", seg.isOwner).put("sim", seg.ownerSim.toDouble())
            .put("music", seg.musicScore.toDouble()).put("ls", seg.loudspeakerScore.toDouble())
        File(dir, "manifest.jsonl").appendText(meta.toString() + "\n")
        seg.embedding?.let { e -> runCatching { ctx.graph.traces.add(episodeId, seg.startMs, seg.endMs, e) } }
        return wav.length()
    }

    fun finishEpisodeBlocking(id: Long, endedAt: Long, ownerPresent: Boolean, speechMs: Long) {
        db.episodes().finishBlocking(id, endedAt, ownerPresent, speechMs, episodeDir(id).absolutePath)
        ProcessEpisodeWorker.enqueue(ctx, id, settings.processOnlyWhileCharging)
    }

    fun listSegments(episodeId: Long): List<SegmentMeta> {
        val dir = episodeDir(episodeId)
        val manifest = File(dir, "manifest.jsonl")
        if (!manifest.exists()) return emptyList()
        return manifest.readLines().mapNotNull { l ->
            runCatching {
                val o = JSONObject(l)
                SegmentMeta(File(dir, o.getString("file")), o.getLong("start"), o.getLong("end"), o.getBoolean("owner"),
                    o.getDouble("sim").toFloat(), o.getDouble("music").toFloat(), o.getDouble("ls").toFloat())
            }.getOrNull()
        }.filter { it.wav.exists() || it.transcriptFile.exists() }.sortedBy { it.startMs }
    }

    suspend fun commitDiscard(episodeId: Long, reason: String? = null) {
        // Sólo queda el motivo (para que el usuario sepa qué pasó); ni audio ni texto.
        db.episodes().commitResult(episodeId, transcript = null, summary = reason?.let { "Descartada: $it" }, decision = KeepDecision.DISCARD.name)
        ctx.graph.traces.delete(episodeId)
        deleteRaw(episodeId) // lo descartado nunca se conserva, sin importar la política
    }

    suspend fun commitKeep(episodeId: Long, segments: List<SegmentLine>, ex: Extraction) {
        val transcript = SegmentLine.transcript(segments)
        val ownerId = ensureOwner()
        val episode = db.episodes().byId(episodeId) ?: return
        db.withTransaction {
            val persons = db.persons().all().toMutableList()
            val nameToId = HashMap<String, Long>()
            for (name in ex.personNames) nameToId[name] = resolveOrCreate(name, persons)
            db.participants().insertAll(nameToId.values.map { EpisodeParticipantEntity(episodeId, it) })
            db.episodes().commitResult(episodeId, transcript, ex.toMarkdown(), KeepDecision.KEEP.name)
            if (segments.isNotEmpty()) db.episodes().setSegments(episodeId, SegmentLine.toJson(segments), transcript)

            val single = nameToId.values.singleOrNull()
            db.actionItems().insertAll(ex.commitments.map { c ->
                ActionItemEntity(
                    episodeId = episodeId,
                    personId = c.personName?.let { nameToId[it] ?: resolveOrCreate(it, persons) } ?: single,
                    description = c.description,
                    dueAt = c.dueAt,
                    confidence = c.confidence.name,
                    status = if (episode.sourceType == SourceType.QUICK_NOTE.name && c.confidence != Confidence.BAJA)
                        ActionStatus.CONFIRMED.name else ActionStatus.PENDING_CONFIRMATION.name,
                    owed = c.owed.name,
                )
            })
            db.chunks().insertAll(ex.chunks.map { t ->
                MemoryChunkEntity(episodeId = episodeId, personId = single, text = t, embeddingVec = embedder.toBytes(embedder.embed(t)), createdAt = episode.startedAt)
            })
            for (ev in ex.lifeEvents) {
                val pid = ev.personName?.let { nameToId[it] } ?: continue
                if (db.followUps().countRecent(pid, ev.noun, episode.startedAt - 14 * 86_400_000L) > 0) continue  // ya registrado
                db.followUps().insert(FollowUpEntity(personId = pid, episodeId = episodeId, noun = ev.noun, question = ev.question,
                    eventAt = ev.atMs, evidence = ev.evidence))
            }
            for (f in ex.facts) {
                val pid = f.personName?.let { nameToId[it] ?: resolveOrCreate(it, persons) } ?: ownerId
                db.facts().supersede(pid, f.kind.name, f.key)   // el dato nuevo reemplaza al viejo
                db.facts().insert(MemoryFactEntity(personId = pid, episodeId = episodeId, kind = f.kind.name, key = f.key, value = f.value, confidence = f.confidence.name))
            }
        }
        // Consentimiento por persona: si alguien marcado EXCLUDED participó, no queda nada del episodio.
        val excluded = db.participants().personIdsForEpisode(episodeId).mapNotNull { db.persons().byId(it) }
            .any { it.consentStatus == ConsentStatus.EXCLUDED.name }
        if (excluded) { db.episodes().deleteIds(listOf(episodeId)); deleteRaw(episodeId); return }
        applyRetention(episodeId)
        enforceBudget()
    }

    fun hasAudio(episodeId: Long): Boolean = episodeDir(episodeId).listFiles()?.any { it.name.endsWith(".wav") } == true

    /** "Conservar": el audio de esta charla no se borra solo nunca (sólo a mano). */
    suspend fun keepAudio(episodeId: Long) = db.episodes().setAudioDecision(episodeId, AudioDecision.KEEP.name)

    /** "Borrar audio": se va el audio, quedan el texto, el resumen y los pendientes. */
    suspend fun deleteAudio(episodeId: Long) {
        db.episodes().setAudioDecision(episodeId, AudioDecision.DELETE.name)
        deleteRaw(episodeId)
        // Las líneas siguen, pero ya sin archivo para reproducir.
        db.episodes().byId(episodeId)?.let { ep ->
            val lines = SegmentLine.fromJson(ep.segmentsJson).map { it.copy(file = null) }
            if (lines.isNotEmpty()) db.episodes().setSegments(episodeId, SegmentLine.toJson(lines), SegmentLine.transcript(lines))
        }
    }

    /** Borrar la charla completa: texto, resumen, pendientes, fragmentos de búsqueda, hechos y audio. */
    suspend fun deleteEpisode(episodeId: Long) {
        db.episodes().deleteIds(listOf(episodeId))
        ctx.graph.traces.delete(episodeId)
        episodeDir(episodeId).deleteRecursively()
    }

    /**
     * «Soy yo»: esas frases son tuyas ([startMs] = una sola; null = todas las de [speaker]). Corrige la charla y la
     * búsqueda, y si todavía está el audio aprende tu voz. Devuelve true si pudo aprender.
     */
    suspend fun claimAsMine(episodeId: Long, speaker: String, startMs: Long?, models: com.memoriaos.core.ModelStore, env: ai.onnxruntime.OrtEnvironment): Boolean {
        val ep = db.episodes().byId(episodeId) ?: return false
        val old = SegmentLine.fromJson(ep.segmentsJson)
        val hit = old.filter { it.speaker == speaker && (startMs == null || it.startMs == startMs) }
        if (hit.isEmpty()) return false
        saveLines(ep, old.map { if (it in hit) it.copy(speaker = "Yo") else it })
        val anchor = com.memoriaos.audio.OwnerVoiceAnchor.load(models.ownerAnchor) ?: return false
        val wavs = hit.filter { it.endMs - it.startMs >= 1_500 }.sortedByDescending { it.endMs - it.startMs }.take(6)
            .mapNotNull { l -> l.file?.let { File(episodeDir(episodeId), it) }?.takeIf { it.exists() } }
        if (wavs.isEmpty()) return false
        val embs = com.memoriaos.audio.SpeakerEmbedder(env, models.speakerEmbedding).use { e -> wavs.mapNotNull { e.score(anchor.embedding, Wav.read(it)).embedding } }
        val c = com.memoriaos.work.PersonVoices.centroid(embs) ?: return false
        // Muy distinta de tu voz (un toque por error, o varias voces mezcladas): se corrige el texto pero no se aprende.
        if (com.memoriaos.work.PersonVoices.cosine(c, anchor.embedding) < 0.30f) return false
        val learned = anchor.learn(c)
        learned.save(models.ownerAnchor)
        com.memoriaos.service.MemoryForegroundService.reloadOwnerVoice(learned)
        return true
    }

    /**
     * Borrar UNA frase: se quita de la charla, su audio y el índice de búsqueda se regeneran.
     * El resumen y los pendientes ya generados no se reescriben (se pueden borrar aparte).
     */
    suspend fun deleteLine(episodeId: Long, startMs: Long) {
        val ep = db.episodes().byId(episodeId) ?: return
        val lines = SegmentLine.fromJson(ep.segmentsJson).toMutableList()
        val removed = lines.filter { it.startMs == startMs }
        if (removed.isEmpty()) return
        lines.removeAll { it.startMs == startMs }
        removed.forEach { dropAudio(episodeId, it) }
        saveLines(ep, lines)
    }

    fun dropAudio(episodeId: Long, line: SegmentLine) { line.file?.let { f ->
        val base = File(episodeDir(episodeId), f)
        base.delete(); File(base.path.removeSuffix(".wav") + ".txt").delete(); File(base.path.removeSuffix(".wav") + ".emb").delete()
    } }

    suspend fun clearChunks(episodeId: Long) = db.chunks().deleteForEpisode(episodeId)

    internal suspend fun saveLines(ep: EpisodeEntity, lines: List<SegmentLine>) {
        val episodeId = ep.id
        val transcript = SegmentLine.transcript(lines)
        val single = db.participants().personIdsForEpisode(episodeId).singleOrNull()
        db.withTransaction {
            db.episodes().setSegments(episodeId, SegmentLine.toJson(lines), transcript)
            db.chunks().deleteForEpisode(episodeId)
            db.chunks().insertAll(Chunker.chunk(lines.map { it.asTranscriptLine() }).map { t ->
                MemoryChunkEntity(episodeId = episodeId, personId = single, text = t, embeddingVec = embedder.toBytes(embedder.embed(t)), createdAt = ep.startedAt)
            })
        }
    }

    /**
     * Si el audio conservado se acerca al tope de disco, se libera primero lo más viejo que NO fijaste.
     * Nunca toca charlas marcadas "Conservar" ni audio todavía sin procesar.
     */
    suspend fun enforceBudget() {
        val max = settings.maxRawBytes
        var used = rawBytesOnDisk()
        if (used < max * 0.8) return
        val candidates = db.episodes().withRawAudio()
            .filter { it.keepDecision == KeepDecision.KEEP.name && it.audioDecision != AudioDecision.KEEP.name }
            .sortedBy { it.startedAt }
        for (ep in candidates) {
            if (used < max * 0.6) break
            val size = episodeDir(ep.id).walkTopDown().filter { it.isFile }.sumOf { it.length() }
            deleteAudio(ep.id)
            used -= size
        }
    }

    /** Nota rápida dictada: entra como episodio QUICK_NOTE ya transcripto. */
    suspend fun createQuickNote(raw: String): Long {
        // Cualquier forma de pedir un recordatorio queda como "Recordame …" (la que entienden fecha y tarea).
        val text = if (com.memoriaos.nlp.VoiceCommands.isReminder(raw)) com.memoriaos.nlp.VoiceCommands.canonicalReminder(raw.trim()) else raw
        val now = System.currentTimeMillis()
        val id = db.episodes().insert(EpisodeEntity(sourceType = SourceType.QUICK_NOTE.name, startedAt = now, endedAt = now,
            ownerPresent = true, processingStatus = ProcessingStatus.RECORDED.name, transcriptText = "[Yo] $text"))
        return id
    }

    private suspend fun applyRetention(episodeId: Long) {
        if (settings.retention == RetentionPolicy.DELETE_RAW_AFTER_TRANSCRIBE) deleteRaw(episodeId)
    }

    suspend fun deleteRaw(episodeId: Long) {
        episodeDir(episodeId).deleteRecursively()
        db.episodes().clearRawPath(episodeId)
    }

    /** Persona por nombre (la crea si no existe). Para remitentes de WhatsApp y mail. */
    suspend fun personFor(name: String): Long = resolveOrCreate(name, db.persons().all().toMutableList())

    /** Reemplaza los fragmentos de búsqueda de una charla (mensajes que se van sumando durante el día). */
    suspend fun replaceChunks(episodeId: Long, items: List<Pair<String, Long?>>, createdAt: Long) {
        db.chunks().deleteForEpisode(episodeId)
        db.chunks().insertAll(items.map { (t, pid) ->
            MemoryChunkEntity(episodeId = episodeId, personId = pid, text = t, embeddingVec = embedder.toBytes(embedder.embed(t)), createdAt = createdAt)
        })
    }

    /** Suma un fragmento a la búsqueda, con la hora en que se escuchó. */
    suspend fun addChunk(episodeId: Long, text: String, at: Long) = db.chunks().insertAll(listOf(
        MemoryChunkEntity(episodeId = episodeId, personId = null, text = text, embeddingVec = embedder.toBytes(embedder.embed(text)), createdAt = at)))

    /**
     * Lo que se extrajo de los mensajes del día (se puede llamar varias veces: no duplica pendientes ni datos).
     */
    suspend fun applyMessageExtraction(episodeId: Long, ex: Extraction) {
        val episode = db.episodes().byId(episodeId) ?: return
        val ownerId = ensureOwner()
        val persons = db.persons().all().toMutableList()
        val existing = db.actionItems().forEpisode(episodeId).map { TextNorm.normalize(it.description) }.toSet()
        val single = db.participants().personIdsForEpisode(episodeId).singleOrNull()
        db.withTransaction {
            db.actionItems().insertAll(ex.commitments.filter { TextNorm.normalize(it.description) !in existing }.map { c ->
                ActionItemEntity(episodeId = episodeId, personId = c.personName?.let { resolveOrCreate(it, persons) } ?: single,
                    description = c.description, dueAt = c.dueAt, confidence = c.confidence.name,
                    status = ActionStatus.PENDING_CONFIRMATION.name, owed = c.owed.name)
            })
            for (ev in ex.lifeEvents) {
                val pid = ev.personName?.let { resolveOrCreate(it, persons) } ?: single ?: continue
                if (db.followUps().countRecent(pid, ev.noun, episode.startedAt - 14 * 86_400_000L) > 0) continue
                db.followUps().insert(FollowUpEntity(personId = pid, episodeId = episodeId, noun = ev.noun, question = ev.question, eventAt = ev.atMs, evidence = ev.evidence))
            }
            for (f in ex.facts) {
                val pid = f.personName?.let { resolveOrCreate(it, persons) } ?: single ?: ownerId
                if (db.facts().activeForPerson(pid).any { it.kind == f.kind.name && it.key == f.key && it.value == f.value }) continue
                db.facts().supersede(pid, f.kind.name, f.key)
                db.facts().insert(MemoryFactEntity(personId = pid, episodeId = episodeId, kind = f.kind.name, key = f.key, value = f.value, confidence = f.confidence.name))
            }
        }
    }

    suspend fun ensureOwner(): Long =
        db.persons().owner()?.id ?: db.persons().insert(PersonEntity(displayName = "Yo", relationship = "self"))

    private suspend fun resolveOrCreate(name: String, persons: MutableList<PersonEntity>): Long {
        val n = TextNorm.normalize(name)
        persons.firstOrNull { p -> (p.aliases() + p.displayName).any { TextNorm.normalize(it) == n } }?.let { return it.id }
        val created = PersonEntity(displayName = name.trim().replaceFirstChar(Char::uppercase), relationship = "auto",
            aliasesJson = JSONArray(listOf(name)).toString())
        val id = db.persons().insert(created)
        persons += created.copy(id = id)
        return id
    }

    /**
     * Borrado total por persona: todos los episodios donde participó (con transcript, chunks, pendientes),
     * sus hechos y su audio crudo. La Bóveda sólo con includeVault=true (es legado, borrar es irreversible).
     */
    suspend fun purgePerson(personId: Long, includeVault: Boolean) {
        val episodeIds = db.participants().episodeIdsForPerson(personId)
        val vaultItems = db.vault().forPerson(personId)
        val gone = db.persons().byId(personId)
        db.withTransaction {
            db.chunks().deleteForPerson(personId)
            db.actionItems().deleteForPerson(personId)
            db.facts().deleteForPerson(personId)
            if (episodeIds.isNotEmpty()) db.episodes().deleteIds(episodeIds)
            if (includeVault) vaultItems.forEach { db.vault().delete(it.id) }
            if (includeVault || vaultItems.isEmpty()) db.persons().delete(personId)
            else db.persons().byId(personId)?.let { db.persons().update(it.copy(consentStatus = ConsentStatus.EXCLUDED.name)) }
        }
        episodeIds.forEach { episodeDir(it).deleteRecursively(); ctx.graph.traces.delete(it) }
        gone?.let { ctx.graph.voices.forget(it.displayName) }
        com.memoriaos.work.PersonVoices.file(ctx, personId).delete()
        if (includeVault) vaultItems.forEach { File(it.audioPath).delete() }
    }

    suspend fun purgeRange(fromMs: Long, toMs: Long) {
        val ids = db.episodes().idsInRange(fromMs, toMs)
        if (ids.isEmpty()) return
        db.episodes().deleteIds(ids)
        ids.forEach { episodeDir(it).deleteRecursively(); ctx.graph.traces.delete(it) }
    }
}

/**
 * Adaptador EpisodeSink: el pipeline llama desde el hilo de audio; la escritura a disco va a un
 * executor propio (mismo orden garantizado) para no bloquear la lectura del micrófono.
 */
class EpisodeRecorder(
    private val repo: EpisodeRepository,
    private val bucket: () -> String,
    /** Frase escrita en disco (para la transcripción adelantada). */
    private val onWritten: (episodeId: Long) -> Unit = {},
) : EpisodeSink {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "memoriaos-writer") }
    private val bytes = AtomicLong(repo.rawBytesOnDisk())
    private val maxBytes = repo.settings.maxRawBytes

    override fun onConversationStarted(startedAtMs: Long, forced: Boolean): Long =
        repo.createEpisodeBlocking(startedAtMs, bucket(), if (forced) SourceType.FORCED else SourceType.AMBIENT)

    private var writes = 0

    override fun onSegment(episodeId: Long, segment: SpeechSegment) {
        bytes.addAndGet(segment.samples.size * 2L + 44)
        io.execute {
            runCatching { repo.appendSegment(episodeId, segment); onWritten(episodeId) }
            // Recontar el disco real cada 20 escrituras: los borrados de otros workers liberan cupo.
            if (++writes % 20 == 0) bytes.set(repo.rawBytesOnDisk())
        }
    }

    override fun onConversationEnded(episodeId: Long, endedAtMs: Long, ownerPresent: Boolean, speechMs: Long) {
        io.execute { runCatching { repo.finishEpisodeBlocking(episodeId, endedAtMs, ownerPresent, speechMs) } }
    }

    /** Presupuesto de disco: si se llena, se deja de escribir (no se borra audio pendiente en silencio). */
    override fun canAcceptMoreAudio(): Boolean = bytes.get() < maxBytes

    fun close() {
        io.shutdown()
        io.awaitTermination(5, TimeUnit.SECONDS)
    }
}
