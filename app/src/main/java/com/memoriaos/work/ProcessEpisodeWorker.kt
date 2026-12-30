package com.memoriaos.work

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.memoriaos.audio.SAMPLE_RATE
import com.memoriaos.audio.SpeakerClustering
import com.memoriaos.audio.SpeakerEmbedder
import com.memoriaos.audio.Wav
import com.memoriaos.core.RetentionPolicy
import com.memoriaos.data.Confidence
import com.memoriaos.data.ProcessingStatus
import com.memoriaos.data.SegmentMeta
import com.memoriaos.data.SourceType
import com.memoriaos.graph
import com.memoriaos.nlp.LocalLlmExtractor
import com.memoriaos.nlp.RelevanceFilter
import com.memoriaos.nlp.RuleBasedExtractor
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.nlp.TextNorm
import com.memoriaos.nlp.TranscriptLine
import com.memoriaos.stt.SttFactory
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * STT + separación de voces + Capa 4 + extracción, fuera del hilo de captura:
 *  - Presupuesto de 8 min por corrida (límite duro 10): si no termina, se encola una continuación.
 *  - Progreso por segmento en disco (.txt / .emb): un kill no repite trabajo.
 *  - Con DELETE_RAW, cada WAV se borra apenas tiene texto y embedding (exposición mínima).
 *  - Al guardar la charla, si hay audio, pregunta por notificación si se conserva.
 */
class ProcessEpisodeWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getLong(KEY_ID, -1L)
        if (id < 0) return Result.success()
        // Nunca más "procesando eternamente": cualquier error queda registrado y se muestra en pantalla.
        return try { process(id) } catch (t: Throwable) {
            android.util.Log.e("MemorianSTT", "Falló el procesamiento del episodio $id", t)
            applicationContext.graph.settings.setProgress(id, 0.0, 0.0, "", "error interno (${t.javaClass.simpleName}: ${t.message?.take(120)})")
            Result.failure()
        } finally { ProgressNotice.clear(applicationContext, id) }
    }

    private suspend fun process(id: Long): Result {
        val g = applicationContext.graph
        val ep = g.db.episodes().byId(id) ?: return Result.success()
        if (ep.processingStatus == ProcessingStatus.DONE.name) return Result.success()
        val pm = applicationContext.getSystemService(PowerManager::class.java)
        val cloudReady = SttFactory.cloudConfigured(g.settings, g.secrets) && SttFactory.online(applicationContext)
        // Con Groq o Cloudflare el teléfono no hace el trabajo pesado: la temperatura no importa.
        // Un "recordame" o una nota es texto, no audio: se procesa siempre en el momento, aunque el teléfono esté caliente.
        if (ep.sourceType != SourceType.QUICK_NOTE.name && !cloudReady && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            g.settings.setProgress(id, 0.0, 0.0, "local", "El teléfono está caliente: reintento en unos minutos")
            return Result.retry()
        }

        val isNote = ep.sourceType == SourceType.QUICK_NOTE.name
        var ownerMs = 0L
        var otherMs = 0L
        var lsMean = 0f
        var identified: Set<com.memoriaos.data.PersonEntity> = emptySet()
        val segments: List<SegmentLine>

        if (isNote) {
            val text = TranscriptLine.parse(ep.transcriptText.orEmpty()).joinToString(" ") { it.text }
            segments = listOf(SegmentLine(ep.startedAt, ep.startedAt, "Yo", text, null))
        } else {
            g.db.episodes().setStatus(id, ProcessingStatus.TRANSCRIBING.name)
            val segs = g.episodes.listSegments(id)
            if (segs.isEmpty()) { g.episodes.commitDiscard(id, "no quedó audio con voz"); return Result.success() }
            val todo = segs.filter { !it.transcriptFile.exists() }
            val totalSec = segs.sumOf { it.durationMs } / 1000.0
            var doneSec = segs.filter { it.transcriptFile.exists() }.sumOf { it.durationMs } / 1000.0
            val progress = ProgressNotice(applicationContext, id, ep.startedAt)
            if (todo.isNotEmpty()) {
                val stt = SttFactory.create(applicationContext, g.profile, g.models, g.settings, g.secrets) ?: run {
                    g.settings.setProgress(id, 0.0, totalSec, "local", "No hay motor de transcripción disponible")
                    return Result.retry()
                }
                g.settings.setProgress(id, doneSec, totalSec, stt.name)
                progress.update(doneSec, totalSec, stt.name)
                val deadline = SystemClock.elapsedRealtime() + 8 * 60_000L
                try {
                    var i = 0
                    while (i < todo.size) {
                        if (isStopped) return Result.retry()
                        if (SystemClock.elapsedRealtime() > deadline) { enqueueContinuation(applicationContext, id); return Result.success() }
                        // Armar un bloque de frases consecutivas (~28 s; con Groq, hasta 90 s para cuidar el cupo de pedidos).
                        val batch = mutableListOf<Pair<SegmentMeta, FloatArray>>()
                        var samples = 0
                        while (i < todo.size) {
                            val pcm = Wav.read(todo[i].wav)
                            if (batch.isNotEmpty() && samples + pcm.size > stt.blockSamples) break
                            batch += todo[i] to pcm; samples += pcm.size; i++
                        }
                        val t0 = SystemClock.elapsedRealtime()
                        val batchSec = samples / 16_000.0
                        g.settings.setProgress(id, doneSec, totalSec, stt.name, batchSec = batchSec)
                        // La notificación sigue avanzando mientras se transcribe el bloque (no sólo al terminarlo).
                        val texts = kotlinx.coroutines.coroutineScope {
                            val ticker = launch {
                                while (true) {
                                    kotlinx.coroutines.delay(2_000)
                                    val live = g.settings.progressFor(id)?.liveDone(g.settings.speedOf(stt.lastEngine)) ?: doneSec
                                    progress.update(live, totalSec, stt.lastEngine)
                                }
                            }
                            try { stt.transcribeMany(batch.map { it.second }) } finally { ticker.cancel() }
                        }
                        val wall = (SystemClock.elapsedRealtime() - t0) / 1000.0
                        g.settings.recordSpeed(stt.lastEngine, samples / 16_000.0, wall)
                        android.util.Log.i("MemorianSTT", "bloque de ${batch.size} frases (${samples / 16} ms de audio) en ${(wall * 1000).toInt()} ms con ${stt.lastEngine}")
                        batch.forEachIndexed { k, (seg, _) ->
                            seg.transcriptFile.writeText(texts.getOrElse(k) { "" })
                        }
                        doneSec += samples / 16_000.0
                        g.settings.setProgress(id, doneSec, totalSec, stt.name)
                        progress.update(doneSec, totalSec, stt.lastEngine)
                    }
                } finally { stt.close() }
            }
            // Huellas de las voces ajenas (también de frases que ya venían transcriptas de antemano).
            val needEmb = segs.filter { !it.isOwner && !embFile(it).exists() && it.wav.exists() }
            if (needEmb.isNotEmpty() && g.models.speakerEmbedding.exists()) {
                runCatching { SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding) }.getOrNull()?.use { e ->
                    needEmb.forEach { s -> embedCenter(e, Wav.read(s.wav))?.let { writeEmb(embFile(s), it) } }
                }
            }
            g.settings.setProgress(id, totalSec, totalSec, "", stage = "summary")
            progress.update(totalSec, totalSec, "", finishing = true)
            if (g.settings.retention == RetentionPolicy.DELETE_RAW_AFTER_TRANSCRIBE && !keepsAudioFor(ep.startedAt, ep.endedAt))
                segs.forEach { it.wav.delete() }
            // Separar voces ajenas de ESTA charla en Otro 1, Otro 2… y ponerles nombre si las conocemos.
            // Primero, tus propias frases que en vivo no alcanzaron el umbral (cortas o de lejos): juntas sí se reconocen.
            val anchor = com.memoriaos.audio.OwnerVoiceAnchor.load(g.models.ownerAnchor)
            val doubtful = segs.filter { !it.isOwner }
            val mine = segs.filter { it.isOwner }.map { it.startMs }.toMutableSet()
            mine += ownerAmong(doubtful, doubtful.map { readEmb(embFile(it)) }, anchor).map { it.startMs }
            mine += doubtful.filter { g.voices.classify(readEmb(embFile(it)))?.kind == com.memoriaos.audio.VoiceKind.ME }.map { it.startMs }
            val others = segs.filter { it.startMs !in mine }
            val embs = others.map { readEmb(embFile(it)) }
            val labels = SpeakerClustering.cluster(embs)
            val labelOf = others.withIndex().associate { (i, s) -> s.startMs to labels[i] }
            val multi = labels.toSet().size > 1
            val named = nameSpeakers(ep, labels, embs)
            identified = named.values.toSet()
            // 3ª defensa anti-autoindexación: descartar lo que coincide con frases dichas por el TTS.
            val spoken = g.settings.recentTtsTexts()
            segments = segs.mapNotNull { s ->
                val t = s.transcriptFile.takeIf { it.exists() }?.readText()?.trim().orEmpty()
                if (t.isBlank() || spoken.any { TextNorm.jaccard(it, t) >= 0.6 }) return@mapNotNull null
                // Lo que le dijiste a Cuni ("Cuni, ¿qué hora es?") es una orden, no parte de la charla: no va al resumen.
                if (s.startMs in mine && (com.memoriaos.nlp.VoiceCommands.isOnlyWake(t) || com.memoriaos.nlp.VoiceCommands.parse(t, requireWake = true) != null)) return@mapNotNull null
                val label = labelOf[s.startMs]
                val spk = when {
                    s.startMs in mine || (label != null && isOwnerName(named[label]?.displayName, g.settings.ownerName)) -> "Yo"
                    label != null && named[label] != null -> named[label]!!.displayName
                    multi -> "Otro $label"
                    else -> "Otro"
                }
                SegmentLine(s.startMs, s.endMs, spk, t, s.wav.name.takeIf { s.wav.exists() })
            }
            ownerMs = segs.filter { it.startMs in mine }.sumOf { it.durationMs }
            otherMs = segs.filter { it.startMs !in mine }.sumOf { it.durationMs }
            lsMean = segs.map { it.loudspeaker }.average().toFloat()
        }

        val lines = segments.map { it.asTranscriptLine() }
        val transcript = SegmentLine.transcript(segments)
        val persons = g.db.persons().all()
        val tagged = g.settings.captureFor(ep.startedAt, ep.endedAt ?: ep.startedAt)
        val isForced = ep.sourceType == SourceType.FORCED.name || tagged != null
        // "Grabar esta charla" lo pidió el usuario: se guarda siempre, sin filtro de relevancia.
        if (!isNote && !isForced) {
            val decision = RelevanceFilter.decide(lines, ownerMs, otherMs, lsMean, persons)
            if (!decision.keep) {
                // Era la tele: no es una charla tuya, pero tampoco se pierde.
                if (g.settings.rememberBackground) segments.forEach { MediaMemory.place(applicationContext, com.memoriaos.audio.AudioFilterPipeline.Heard.TV, it.copy(file = null)) }
                g.episodes.commitDiscard(id, decision.userReason); return Result.success()
            }
        }
        val extractor = if (g.profile.llmUsableNow(applicationContext, g.settings, g.models))
            LocalLlmExtractor(applicationContext, g.models.llm) else RuleBasedExtractor()
        var extraction = extractor.extract(transcript, persons, ep.startedAt)
        // "Recordame cuando vea a Juan / cuando llegue a casa…": recordatorio por situación, no por hora.
        val contextSpec = if (isNote) com.memoriaos.nlp.ContextReminderParser.parse(segments.firstOrNull()?.text.orEmpty()) else null
        if (contextSpec != null) extraction = extraction.copy(commitments = emptyList())
        if (!isNote) {
            // Los "recordame…" ya ejecutados en vivo no se duplican como pendientes de la charla.
            val done = g.settings.recentCommandTexts()
            extraction = extraction.copy(commitments = extraction.commitments.filterNot { c -> done.any { TextNorm.jaccard(it, c.evidence) >= 0.5 } })
        }
        g.episodes.commitKeep(id, segments, extraction)

        // Rutina ("todos los días a las 9 tomar la pastilla"): el pendiente se repite y la alarma se reprograma sola.
        val noteText = segments.firstOrNull()?.text.orEmpty()
        val routine = if (isNote && contextSpec == null) com.memoriaos.nlp.Recurrence.parse(noteText) else null
        if (routine != null) {
            val existing = g.db.actionItems().forEpisode(id).firstOrNull()
            val desc = com.memoriaos.nlp.Recurrence.strip(existing?.description ?: com.memoriaos.nlp.VoiceCommands.clean(noteText)
                .replace(Regex("""(?i)^(recordame|recuérdame|recordarme|acordame|haceme acordar)\s+(que\s+)?"""), ""))
            val next = routine.nextMs()
            val itemId = existing?.id ?: g.db.actionItems().insert(com.memoriaos.data.ActionItemEntity(episodeId = id, personId = null,
                description = desc, dueAt = next, confidence = Confidence.ALTA.name))
            // Una rutina pedida en voz alta es explícita: va confirmada (si no, a la hora no sonaría).
            if (existing != null) g.db.actionItems().update(existing.copy(description = desc.ifBlank { existing.description }, confidence = Confidence.ALTA.name))
            g.db.actionItems().setRecurrence(itemId, routine.encode(), next)
        }
        val items = g.db.actionItems().forEpisode(id)
        val evidenceOf = extraction.commitments.associate { it.description to it.evidence }
        for (item in items) {
            val auto = (isNote && (item.confidence != Confidence.BAJA.name || item.dueAt != null)) ||
                (g.settings.autoCalendar && item.confidence == Confidence.ALTA.name && item.dueAt != null)
            if (auto) ActionItems.confirm(applicationContext, item, evidenceOf[item.description])
        }
        ReminderScheduler.rescheduleAll(applicationContext)
        if (contextSpec != null) {
            val msg = ContextTriggers.create(applicationContext, contextSpec)
            if (!sayConfirm("Listo. $msg."))
                Notifier.post(applicationContext, Notifier.CH_BRIEF, 3_500 + (System.currentTimeMillis() % 1000).toInt(), msg, contextSpec.task, tab = "pendientes")
        } else if (isNote && routine != null) {
            val item = g.db.actionItems().forEpisode(id).firstOrNull()
            val phrase = "Listo: ${item?.description ?: "lo anoté"}, ${routine.describe()}."
            if (!sayConfirm(phrase))
                Notifier.post(applicationContext, Notifier.CH_BRIEF, 3_000 + (System.currentTimeMillis() % 1000).toInt(), "Rutina: ${routine.describe()}",
                    (item?.description ?: noteText) + "\nSuena como alarma cada vez. Decime «Cuni, ¿ya lo hice hoy?» cuando dudes.", tab = "pendientes")
        } else if (isNote) confirmNote(items.firstOrNull(), segments.firstOrNull()?.text.orEmpty())
        // Personas que pediste guardar ("escuchá a mamá"): audio para siempre + copia en la Bóveda familiar.
        val keepFor = identified.filter { it.id in g.settings.alwaysKeepPersons || it.id == tagged?.personId }
        if (!isNote && identified.isNotEmpty())
            g.db.participants().insertAll(identified.map { com.memoriaos.data.EpisodeParticipantEntity(id, it.id) })
        if (!isNote && keepFor.isNotEmpty() && g.episodes.hasAudio(id)) {
            g.episodes.keepAudio(id)
            keepFor.forEach { p ->
                runCatching { saveToVault(id, p, ep.startedAt) }.onFailure { android.util.Log.e("MemorianSTT", "No se pudo copiar a la Bóveda", it) }
            }
            val names = keepFor.joinToString(" y ") { it.displayName }
            Notifier.post(applicationContext, Notifier.CH_BRIEF, 3_800 + (id % 100).toInt(), "Guardé la charla con $names",
                "Está en la Bóveda familiar, con su audio original y huella de integridad.", tab = "boveda")
        } else if (!isNote && g.settings.askToKeepAudio && g.episodes.hasAudio(id)) AudioKeepPrompt.ask(applicationContext, id)
        return Result.success()
    }

    /** ¿Esta charla cae en una sesión "escuchá a…" o tiene a alguien que se guarda siempre? (el audio no se borra antes). */
    private fun keepsAudioFor(start: Long, end: Long?): Boolean =
        applicationContext.graph.settings.captureFor(start, end ?: start) != null || applicationContext.graph.settings.alwaysKeepPersons.isNotEmpty()

    /**
     * Nombre de cada voz ajena: si la charla es de una sesión "escuchá a X", la voz principal es X y se aprende su
     * huella; si no, se compara con las huellas conocidas (sólo coincidencias claras).
     */
    private suspend fun nameSpeakers(ep: com.memoriaos.data.EpisodeEntity, labels: IntArray, embs: List<FloatArray?>): Map<Int, com.memoriaos.data.PersonEntity> {
        val g = applicationContext.graph
        if (labels.isEmpty()) return emptyMap()
        val byLabel = labels.indices.groupBy { labels[it] }.mapValues { (_, idx) -> idx.mapNotNull { embs[it] } }.filterValues { it.isNotEmpty() }
        val out = HashMap<Int, com.memoriaos.data.PersonEntity>()
        val tagged = g.settings.captureFor(ep.startedAt, ep.endedAt ?: ep.startedAt)
        if (tagged != null) {
            val main = byLabel.maxByOrNull { it.value.size } ?: return emptyMap()
            val p = g.db.persons().byId(tagged.personId) ?: return emptyMap()
            out[main.key] = p
            PersonVoices.centroid(main.value)?.let { c ->
                val f = PersonVoices.learn(applicationContext, p.id, c)
                if (p.voiceEmbeddingRef != f.absolutePath) g.db.persons().update(p.copy(voiceEmbeddingRef = f.absolutePath))
            }
        }
        val prints = g.db.persons().all().filter { it.relationship != "self" && it.voiceEmbeddingRef != null }
            .mapNotNull { p -> PersonVoices.load(File(p.voiceEmbeddingRef!!))?.let { p to it } }
        for ((label, list) in byLabel) {
            if (label in out) continue
            val c = PersonVoices.centroid(list) ?: continue
            val pid = PersonVoices.identify(c, prints.associate { it.first.id to it.second }) ?: continue
            val person = prints.first { it.first.id == pid }.first
            if (out.values.none { it.id == pid }) {
                out[label] = person
                if (pid in g.settings.alwaysKeepPersons) PersonVoices.learn(applicationContext, pid, c)
            }
        }
        return out
    }

    /** Copia la charla completa (ambas voces, en orden) a la Bóveda, con SHA-256 para verificarla en el respaldo. */
    private suspend fun saveToVault(id: Long, p: com.memoriaos.data.PersonEntity, startedAt: Long) {
        val g = applicationContext.graph
        val segs = g.episodes.listSegments(id).filter { it.wav.exists() }.sortedBy { it.startMs }
        if (segs.isEmpty()) return
        val gap = FloatArray(SAMPLE_RATE / 3)
        val parts = segs.flatMap { listOf(Wav.read(it.wav), gap) }
        val all = FloatArray(parts.sumOf { it.size }).also { out -> var o = 0; parts.forEach { a -> a.copyInto(out, o); o += a.size } }
        val f = File(applicationContext.filesDir, "vault/charla_${id}_p${p.id}.wav").apply { parentFile?.mkdirs() }
        if (f.exists()) return
        Wav.write(f, all)
        val whenText = java.text.SimpleDateFormat("d MMM · HH:mm", java.util.Locale("es", "AR")).format(java.util.Date(startedAt))
        g.db.vault().insert(com.memoriaos.data.FamilyVaultItemEntity(personId = p.id, title = "Charla con ${p.displayName} · $whenText",
            promptQuestion = "Charla grabada", audioPath = f.absolutePath, sha256 = com.memoriaos.data.FamilyVaultRepository.sha256(f),
            recordedAt = startedAt, tagsJson = "[\"charla\"]"))
    }

    /** Confirma en voz alta (si está activado). true si se dijo. */
    private suspend fun sayConfirm(phrase: String): Boolean {
        val g = applicationContext.graph
        if (!g.settings.speakConfirmations) return false
        if (g.tts.speak(phrase)) { com.memoriaos.query.VoiceAssistant.markAnswered(); return true }
        kotlinx.coroutines.delay(1_500)
        return g.tts.speak(phrase).also { if (it) com.memoriaos.query.VoiceAssistant.markAnswered() }
    }

    /** Feedback inmediato de una nota o un "recordame…": cuándo va a sonar, o que quedó sin hora. */
    private suspend fun confirmNote(item: com.memoriaos.data.ActionItemEntity?, text: String) {
        val g = applicationContext.graph
        val due = item?.dueAt
        // Cómo lo diría una persona: "en 5 minutos", "hoy a las 18:30", "mañana a las 9:00", "el lunes 29 a las 10:00".
        val whenText = due?.let { d ->
            val z = java.time.ZoneId.systemDefault()
            val mins = ((d - System.currentTimeMillis() + 30_000L) / 60_000L).toInt()
            val t = java.time.Instant.ofEpochMilli(d).atZone(z)
            val days = java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.now(z), t.toLocalDate())
            val hm = java.time.format.DateTimeFormatter.ofPattern("H:mm").format(t)
            when {
                mins in 0..59 -> if (mins <= 1) "en un minuto" else "en $mins minutos"
                days == 0L -> "hoy a las $hm"
                days == 1L -> "mañana a las $hm"
                else -> java.time.format.DateTimeFormatter.ofPattern("'el' EEEE d 'a las' H:mm", java.util.Locale("es", "AR")).format(t)
            }
        }
        val title = if (whenText != null) "Te lo recuerdo $whenText" else "Anotado"
        val body = item?.description ?: text
        val phrase = when {
            whenText != null -> "Listo${g.settings.ownerName.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""}, te lo recuerdo $whenText: ${item?.description ?: text}. Va a sonar como alarma."
            item != null -> "Lo anoté, pero no entendí para cuándo. Queda en Pendientes."
            else -> "Listo, lo anoté."
        }
        // En voz alta; la notificación sólo si no se pudo hablar o si falta revisar la fecha.
        if (!sayConfirm(phrase) || (whenText == null && item != null))
            Notifier.post(applicationContext, Notifier.CH_BRIEF, 3_000 + (System.currentTimeMillis() % 1000).toInt(), title,
                body + if (whenText == null && item != null) "\nNo entendí una fecha: queda en Pendientes para que la revises." else "",
                tab = if (item != null) "pendientes" else "inicio")
    }

    private fun embFile(s: SegmentMeta) = File(s.wav.path.removeSuffix(".wav") + ".emb")

    private fun embedCenter(e: SpeakerEmbedder, pcm: FloatArray): FloatArray? {
        val win = 3 * SAMPLE_RATE
        return if (pcm.size <= win) e.embed(pcm) else e.embed(pcm, (pcm.size - win) / 2, win)
    }

    private fun writeEmb(f: File, v: FloatArray) =
        DataOutputStream(f.outputStream()).use { o -> o.writeInt(v.size); v.forEach(o::writeFloat) }

    private fun readEmb(f: File): FloatArray? = if (!f.exists()) null else runCatching {
        DataInputStream(f.inputStream()).use { i -> FloatArray(i.readInt()) { i.readFloat() } }
    }.getOrNull()

    companion object {
        /** De las voces dudosas, cuáles sos vos: se comparan agrupadas, que es mucho más seguro que frase por frase. */
        fun ownerAmong(segs: List<SegmentMeta>, embs: List<FloatArray?>, anchor: com.memoriaos.audio.OwnerVoiceAnchor?): List<SegmentMeta> {
            if (anchor == null || segs.isEmpty()) return emptyList()
            val labels = SpeakerClustering.cluster(embs)
            val mine = labels.indices.groupBy { labels[it] }.filterValues { idx ->
                PersonVoices.centroid(idx.mapNotNull { embs[it] })?.let { PersonVoices.cosine(it, anchor.embedding) >= anchor.threshold } == true
            }.values.flatten().toSet()
            return segs.filterIndexed { i, _ -> i in mine }
        }

        /** La persona «Christian» sos vos si así te llamás en Ajustes: no es otro. */
        fun isOwnerName(name: String?, ownerName: String): Boolean =
            name != null && ownerName.isNotBlank() && TextNorm.normalize(name) == TextNorm.normalize(ownerName)

        private const val KEY_ID = "episode_id"

        private fun request(id: Long, charging: Boolean) = OneTimeWorkRequestBuilder<ProcessEpisodeWorker>()
            .setInputData(workDataOf(KEY_ID to id))
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(charging).setRequiresCharging(charging).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .addTag("process")
            .build()

        fun enqueue(ctx: Context, id: Long, onlyWhileCharging: Boolean) =
            WorkManager.getInstance(ctx).enqueueUniqueWork("process_$id", ExistingWorkPolicy.KEEP, request(id, onlyWhileCharging))

        /**
         * "Procesar ahora" desde la UI: sin requisito de carga. Si ya está corriendo no se reinicia (antes, preguntar
         * dos veces cancelaba la transcripción en curso); si está esperando un reintento, se adelanta.
         */
        fun enqueueNow(ctx: Context, id: Long) {
            Thread {
                val wm = WorkManager.getInstance(ctx)
                val running = runCatching { wm.getWorkInfosForUniqueWork("process_$id").get() }.getOrNull()
                    ?.any { it.state == androidx.work.WorkInfo.State.RUNNING } == true
                wm.enqueueUniqueWork("process_$id", if (running) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE, request(id, false))
            }.start()
        }

        private fun enqueueContinuation(ctx: Context, id: Long) {
            val charging = ctx.graph.settings.processOnlyWhileCharging
            WorkManager.getInstance(ctx).enqueueUniqueWork("process_$id", ExistingWorkPolicy.APPEND_OR_REPLACE, request(id, charging))
        }
    }
}
