package com.memoriaos.audio

import com.memoriaos.service.CaptureState

/**
 * Cascada de filtrado 100% local, ejecutada en el hilo de captura (frames de 32 ms).
 *
 *   Frame ─► [TTS gate] ─► Capa 1a VAD (Silero) ─► segmentador ─► Capa 1b música/TV ─► Capa 2 ancla de voz
 *         ─► Capa 3 parlante ─► reglas de conversación (dueño presente) ─► EpisodeSink (WAV en disco)
 *   Capa 4 (relevancia semántica KEEP/DISCARD) corre después, en ProcessEpisodeWorker, sobre el transcript.
 *
 * Regla central anti-TV: una voz ajena sólo se guarda si el DUEÑO habló hace poco y TvGuard no la reconoce como algo
 * prendido de fondo. Lo que reproduce este mismo celular por el parlante no se guarda.
 * Si estás callado y la TV habla, nada toca el disco.
 */
data class PipelineConfig(
    val vadStart: Float = 0.5f,
    val vadEnd: Float = 0.35f,
    val minSegmentMs: Int = 600,
    val maxSegmentMs: Int = 15_000,
    val hangoverMs: Int = 320,
    val preRollMs: Int = 192,
    val musicThreshold: Float = 0.5f,
    val loudspeakerRejectThreshold: Float = 0.75f,
    val ownerLookbackMs: Long = 60_000,
    val minSpeechToStartMs: Long = 4_000,
    val conversationEndMs: Long = 90_000,
    val maxEpisodeMs: Long = 30 * 60_000L,
    val ownerOnly: Boolean = false,
) {
    companion object {
        /** @param ownerWindowMin minutos que una voz ajena sigue guardándose después de que hablaste (1, 2 o 5). */
        fun forState(state: CaptureState, ownerOnly: Boolean, ownerWindowMin: Int = 2): PipelineConfig {
            val window = ownerWindowMin.coerceIn(1, 10) * 60_000L
            val base = PipelineConfig(ownerOnly = ownerOnly, ownerLookbackMs = window, conversationEndMs = maxOf(90_000L, window + 30_000L))
            // En casa la TV es el enemigo #1: umbral de música más estricto y rechazo de parlante más agresivo.
            return if (state == CaptureState.IDLE_HOME) base.copy(musicThreshold = 0.35f, loudspeakerRejectThreshold = 0.6f) else base
        }
    }
}

class SpeechSegment(
    val startMs: Long,
    val endMs: Long,
    val samples: FloatArray,
    val musicScore: Float,
    val vadMean: Float,
    val ownerSim: Float,
    val isOwner: Boolean,
    val loudspeakerScore: Float,
) {
    val durationMs get() = endMs - startMs
    /** Para órdenes: tu voz segura o la continuación de tu frase. Si es false, sólo vale con la palabra «Cuni». */
    @Volatile var trusted: Boolean = isOwner
    /** Cómo suena la voz (para aprender si la corregís) y si ya la conocía. */
    @Volatile var embedding: FloatArray? = null
    @Volatile var taught: VoiceKind? = null
    internal var voice: TvGuard.Voice? = null
    /** Decisión de TvGuard al llegar (null = todavía no habías hablado: se decide al abrir la charla). */
    internal var allowed: Boolean? = null
}

interface EpisodeSink {
    /** Devuelve el id del episodio. Puede bloquear (insert en Room); se llama fuera del main thread. */
    fun onConversationStarted(startedAtMs: Long, forced: Boolean): Long
    fun onSegment(episodeId: Long, segment: SpeechSegment)
    fun onConversationEnded(episodeId: Long, endedAtMs: Long, ownerPresent: Boolean, speechMs: Long)
    fun canAcceptMoreAudio(): Boolean
}

class PipelineStats {
    @Volatile var framesSuppressedTts = 0L
    @Volatile var droppedMusic = 0
    @Volatile var droppedLoudspeaker = 0
    @Volatile var droppedNoOwner = 0
    @Volatile var droppedTv = 0
    @Volatile var droppedPhone = 0
    @Volatile var tvOn = false
    @Volatile var droppedOwnerOnly = 0
    @Volatile var droppedBudget = 0
    @Volatile var keptSegments = 0
    @Volatile var episodes = 0
    @Volatile var lastOwnerSim = 0f
    @Volatile var ownerThreshold = 0f
}

class AudioFilterPipeline(
    private val vad: SileroVad,
    private val music: MusicClassifier,
    private val embedder: SpeakerEmbedder,
    /** Tu huella. Se puede reemplazar en marcha (cuando tocás «Soy yo» o la volvés a grabar). */
    @Volatile var anchor: OwnerVoiceAnchor,
    private val loudspeaker: LoudspeakerDetector,
    private val ttsSuppressed: () -> Boolean,
    private val sink: EpisodeSink,
    startWallMs: Long,
    private val onConversationActive: (Boolean) -> Unit,
    /** Segmentos cortos de la voz del dueño, para detectar "recordame…" en el momento. */
    private val onOwnerSegment: (SpeechSegment) -> Unit = {},
) {
    @Volatile var config = PipelineConfig()
    /**
     * Frase CORTA que podría ser tuya pero no alcanza el umbral (en <2,5 s la huella de voz es poco segura):
     * típicamente el "Cuni," de "Cuni, recordame…" separado por la pausa de la coma. El detector de órdenes
     * la guarda como posible comienzo y sólo la usa si enseguida llega una frase que SÍ es tuya.
     */
    @Volatile var onPrefixCandidate: ((SpeechSegment) -> Unit)? = null
    /**
     * Con la palabra clave obligatoria, una frase que se PARECE a tu voz pero no llega al umbral (celular lejos,
     * ruido, voz cansada) también se mira: sólo cuenta si empieza con «Cuni», que en una charla o en la tele no aparece.
     */
    @Volatile var wakeOnlyCandidates = false
    /** Cuni acaba de decir "Te escucho": lo próximo que se diga es el pedido, sea de quien sea la voz. */
    @Volatile var acceptAnyVoice: () -> Boolean = { false }
    /** Lo que NO va a las charlas: tele, video del celular, música, voces de fondo o vos hablando solo. */
    @Volatile var onBackground: ((SpeechSegment, Heard) -> Unit)? = null
    /** Las voces que le enseñaste con «¿Quién era?». */
    @Volatile var learned: VoiceMemory? = null
    enum class Heard { TV, PHONE, MUSIC, VOICES, SELF }
    private fun background(seg: SpeechSegment) = onBackground?.invoke(seg, when {
        seg.isOwner -> Heard.SELF
        seg.taught == VoiceKind.OTHER -> Heard.VOICES
        stats.tvOn || tv.isBackground(seg.voice) -> Heard.TV
        else -> Heard.VOICES
    })

    /** Reloj del AUDIO (ms): avanza con cada cuadro procesado, no con el reloj de pared. */
    val audioClockMs: Long get() = now()

    /** Inicio (ms) de la frase que se está escuchando ahora mismo, o null si hay silencio. */
    val speakingSinceMs: Long? get() = if (open != null) openStartMs else null

    /**
     * Avisos en el momento: (true, inicio) al empezar una frase; (false, inicio) si esa frase NO va a llegar al
     * detector de órdenes (corta, música, parlante o voz ajena). Así el detector sabe si tiene que esperarla.
     */
    @Volatile var speechEvents: ((opened: Boolean, startMs: Long) -> Unit)? = null

    /** Diagnóstico (sólo pruebas): qué pasó con cada frase cerrada. */
    @Volatile var trace: ((String) -> Unit)? = null

    /**
     * "Grabar esta charla": hasta este instante (reloj de pared) se guarda TODA la voz detectada,
     * aunque el dueño no hable (médico, clase, reunión). La música/TV se sigue filtrando.
     */
    @Volatile var forcedUntilWallMs = 0L

    /** Cerrar ya la charla en curso (p. ej. el usuario pregunta "¿qué dije?" y la quiere transcripta). */
    @Volatile private var cutRequested = false
    fun requestCut() { cutRequested = true }
    private fun forced(now: Long) = now < forcedUntilWallMs
    private var episodeForced = false
    val stats = PipelineStats().also { it.ownerThreshold = anchor.threshold }
    val tv = TvGuard()

    /** El celular está reproduciendo algo por su parlante (video, música, audio de WhatsApp). Lo actualiza el servicio. */
    @Volatile var phonePlaying = false
    private var openWithPhone = false

    // Reloj por conteo de muestras: inmune a jitter de lectura y a cambios del reloj de pared.
    private val t0 = startWallMs
    private var framesSeen = 0L
    private fun now() = t0 + framesSeen * FRAME_MS

    private val preRoll = ArrayDeque<FloatArray>()
    private var open: MutableList<FloatArray>? = null
    private var openStartMs = 0L
    private var silentFrames = 0
    private var vadSum = 0f
    private var musicSum = 0f
    private var openCount = 0

    private val pending = ArrayDeque<SpeechSegment>()
    private var episodeId: Long? = null
    private var episodeStartMs = 0L
    private var lastOwnerSpeechMs = Long.MIN_VALUE / 2
    private var ownerPresent = false
    private var episodeSpeechMs = 0L

    fun onFrame(frame: FloatArray) {
        framesSeen++
        val now = now()
        if (cutRequested) {
            cutRequested = false
            if (open != null) closeSegment(now)
            if (episodeId == null && pending.any { it.isOwner }) startEpisode(forced = false)  // habla corta todavía en espera
            episodeId?.let { endEpisode(it, now) }
            pending.clear()
        }
        if (ttsSuppressed()) {
            // isSpeakingTTS o cooldown: nada de este audio se analiza ni se guarda.
            stats.framesSuppressedTts++
            discardOpen()
            preRoll.clear()
            vad.reset()
            checkTimeouts(now)
            return
        }
        val p = vad.probability(frame)
        val m = music.onFrame(frame, p)
        val cfg = config
        val cur = open
        if (cur == null) {
            preRoll.addLast(frame.copyOf())
            while (preRoll.size > cfg.preRollMs / FRAME_MS) preRoll.removeFirst()
            if (p >= cfg.vadStart) {
                open = preRoll.toMutableList()
                openStartMs = now - preRoll.size * FRAME_MS
                preRoll.clear()
                speechEvents?.invoke(true, openStartMs)
                silentFrames = 0; vadSum = p; musicSum = m; openCount = 1; openWithPhone = phonePlaying
            }
        } else {
            cur.add(frame.copyOf())
            vadSum += p; musicSum += m; openCount++
            if (phonePlaying) openWithPhone = true
            silentFrames = if (p < cfg.vadEnd) silentFrames + 1 else 0
            if (silentFrames * FRAME_MS >= cfg.hangoverMs || cur.size * FRAME_MS >= cfg.maxSegmentMs) closeSegment(now)
        }
        checkTimeouts(now)
    }

    private var lastOwnerEndMs = Long.MIN_VALUE / 2

    private fun discardOpen() { if (open != null) speechEvents?.invoke(false, openStartMs); open = null; silentFrames = 0 }

    private fun closeSegment(now: Long) {
        val frames = open ?: return
        open = null
        val startedAt = openStartMs
        var offered = false
        try { closeSegmentInner(frames, now) { offered = true } } finally { if (!offered) speechEvents?.invoke(false, startedAt) }
    }

    private fun closeSegmentInner(frames: MutableList<FloatArray>, now: Long, markOffered: () -> Unit) {
        val cfg = config
        val keep = (frames.size - maxOf(0, silentFrames - 2)).coerceAtLeast(0)
        if (keep * FRAME_MS < cfg.minSegmentMs) {
            // "Cuni" dicho solo dura menos de medio segundo: no se guarda en la charla, pero el detector lo mira
            // (sólo vale si dice la palabra clave). Antes se descartaba y "Cuni" sola no respondía nunca.
            if (wakeOnlyCandidates && keep * FRAME_MS >= 280 && vadSum / openCount >= 0.5f) {
                val short = FloatArray(keep * FRAME_SAMPLES)
                for (i in 0 until keep) System.arraycopy(frames[i], 0, short, i * FRAME_SAMPLES, FRAME_SAMPLES)
                val seg = SpeechSegment(openStartMs, openStartMs + keep * FRAME_MS, short, 0f, vadSum / openCount, 0f, false, 0f)
                markOffered(); onOwnerSegment(seg)
            } else trace?.invoke("corta ${keep * FRAME_MS}ms")
            return
        }
        val samples = FloatArray(keep * FRAME_SAMPLES)
        for (i in 0 until keep) System.arraycopy(frames[i], 0, samples, i * FRAME_SAMPLES, FRAME_SAMPLES)
        val musicAvg = musicSum / openCount
        val vadAvg = vadSum / openCount

        // Capa 1b
        if (musicAvg >= cfg.musicThreshold) {
            if (!openWithPhone) tv.media(now, keep * FRAME_MS.toLong())
            stats.droppedMusic++; trace?.invoke("musica ${keep * FRAME_MS}ms m=$musicAvg")
            onBackground?.invoke(SpeechSegment(openStartMs, openStartMs + keep * FRAME_MS, FloatArray(0), musicAvg, vadAvg, 0f, false, 0f), Heard.MUSIC)
            return
        }
        // Capa 2
        val endMs = openStartMs + keep * FRAME_MS
        val tvOn = tv.tvOn(now)
        stats.tvOn = tvOn
        val vs = embedder.score(anchor.embedding, samples)
        // Una voz que ya le enseñaste decide primero (en menos de un segundo la comparación no es confiable).
        val memory = learned
        val taught = if (keep * FRAME_MS >= 1_000) memory?.classify(vs.embedding, vs.best) else null
        val foreignTaught = taught != null && taught.kind != VoiceKind.ME
        val sim = if (taught?.kind == VoiceKind.ME) maxOf(vs.best, taught.sim) else vs.best
        stats.lastOwnerSim = sim
        // Con la tele prendida, una frase larga tiene que parecerse a tu voz en más de un tramo; y si se parece
        // claramente más a una voz que ya venía sonando de fondo, no sos vos.
        val isOwner = taught?.kind == VoiceKind.ME || !foreignTaught && sim >= anchor.threshold && (!tvOn || vs.second >= anchor.threshold - 0.08f) &&
            tv.backgroundSimilarity(vs.embedding) <= sim + 0.10f
        val voice = if (openWithPhone) null else if (isOwner) { tv.owner(openStartMs, endMs); null } else tv.foreign(openStartMs, endMs, vs.embedding, taught?.kind)
        val background = tv.isBackground(voice)
        // Capa 3 (sólo puede descartar voces ajenas; en modo "Grabar esta charla" no descarta: puede ser un altavoz de reunión)
        val ls = loudspeaker.score(samples)
        // Sólo se descarta como "parlante/TV" una voz que claramente NO es la tuya. Tu voz de lejos o con eco puede
        // parecer parlante: si se parece a la tuya, o sigue a una frase tuya dentro de una charla, se guarda.
        val nearOwnerVoice = !tvOn && !foreignTaught && sim >= anchor.threshold - 0.10f
        val followsOwner = taught?.kind != VoiceKind.TV && !tvOn && episodeId != null && openStartMs - lastOwnerEndMs in 0..2_500
        val seg = SpeechSegment(openStartMs, openStartMs + keep * FRAME_MS, samples, musicAvg, vadAvg, sim, isOwner, ls)
        seg.voice = voice; seg.embedding = vs.embedding; seg.taught = taught?.kind
        // Órdenes: tus frases de 0,5–10 s. Un pedacito corto pegado a tu frase anterior (la segunda mitad de
        // "Mandale un WhatsApp a Juan, … diciendo que llego tarde") también va, aunque su huella sea menos segura:
        // en frases cortas la comparación de voz es poco confiable.
        val continuation = !isOwner && !foreignTaught && !background && seg.startMs - lastOwnerEndMs in 0..1_500 && seg.durationMs <= 4_000 && sim >= anchor.threshold - 0.15f
        trace?.invoke("frase ${seg.durationMs}ms sim=$sim owner=$isOwner cont=$continuation")
        // Quien dice «Cuni» recibe respuesta, sea o no una voz reconocida: en una frase de un segundo no se puede saber de
        // quién es. Tampoco alcanza con que "parezca la tele": si tu voz no se reconoce, varias preguntas seguidas tuyas también lo
        // parecen. Con algo prendido sólo se dejan afuera las frases largas que no se parecen a tu voz (nadie pide algo así de largo).
        val awaited = acceptAnyVoice()
        val wakeOnly = !isOwner && !continuation && (wakeOnlyCandidates || awaited) && seg.durationMs in 280..8_000 &&
            (awaited || seg.durationMs <= 4_500 || (!tvOn && !background && !openWithPhone) || sim >= anchor.threshold - 0.25f)
        seg.trusted = isOwner || continuation
        if (((isOwner || continuation) && seg.durationMs in 500..10_000) || wakeOnly) { markOffered(); onOwnerSegment(seg) }
        else if (!isOwner && seg.durationMs in 300..2_500 && sim >= anchor.threshold - 0.15f) onPrefixCandidate?.invoke(seg)
        if (isOwner) lastOwnerEndMs = seg.endMs
        // Para GUARDAR sí importa: una voz de parlante que no es la tuya no entra en las charlas.
        if (!isOwner && !forced(now) && !nearOwnerVoice && !followsOwner && taught?.kind != VoiceKind.OTHER && ls >= cfg.loudspeakerRejectThreshold) {
            stats.droppedLoudspeaker++; trace?.invoke("parlante ${keep * FRAME_MS}ms sim=$sim ls=$ls")
            onBackground?.invoke(seg, if (openWithPhone) Heard.PHONE else Heard.TV); return
        }
        if (openWithPhone && !forced(now)) { stats.droppedPhone++; trace?.invoke("celular ${seg.durationMs}ms"); onBackground?.invoke(seg, Heard.PHONE); return }
        route(seg, now)
    }

    private fun route(seg: SpeechSegment, now: Long) {
        val cfg = config
        // Para abrir una charla hace falta tu voz segura. Para mantenerla abierta alcanza una parecida (hablás de lejos),
        // salvo que haya una tele prendida: ahí una voz parecida puede ser del programa.
        val probablyOwner = seg.isOwner || (episodeId != null && seg.taught == null && seg.ownerSim >= anchor.threshold - 0.06f && !stats.tvOn && !tv.isBackground(seg.voice))
        if (!probablyOwner && seg.startMs - lastOwnerSpeechMs <= cfg.ownerLookbackMs) seg.allowed = tv.allowAfterOwner(seg.startMs, seg.endMs, seg.voice)
        if (probablyOwner) { seg.allowed = true; lastOwnerSpeechMs = seg.endMs }
        val id = episodeId
        if (id != null) { emit(id, seg); return }

        pending.addLast(seg)
        while (pending.isNotEmpty() && now - pending.first().endMs > cfg.ownerLookbackMs) background(pending.removeFirst())
        if (forced(now)) { startEpisode(forced = true); return }
        val hasOwner = pending.any { it.isOwner }
        val speech = pending.sumOf { it.durationMs }
        if (hasOwner && speech >= cfg.minSpeechToStartMs) startEpisode(forced = false)
    }

    private fun startEpisode(forced: Boolean) {
        val first = pending.first()
        val id = sink.onConversationStarted(first.startMs, forced)
        episodeId = id
        episodeForced = forced
        episodeStartMs = first.startMs
        ownerPresent = false
        episodeSpeechMs = 0
        stats.episodes++
        val ownerTimes = pending.filter { it.isOwner }.map { it.endMs }
        val firstOwner = pending.firstOrNull { it.isOwner }?.startMs ?: first.startMs
        for (seg in pending) {
            val nearOwner = forced || seg.isOwner || ownerTimes.any { kotlin.math.abs(it - seg.startMs) <= config.ownerLookbackMs }
            val notTv = forced || seg.isOwner || (!tv.isBackground(seg.voice) && (seg.allowed ?: tv.allowBeforeOwner(seg.endMs, seg.voice, firstOwner)))
            if (!nearOwner) { stats.droppedNoOwner++; background(seg) } else if (!notTv) dropTv(seg) else { seg.allowed = true; emit(id, seg, skipOwnerCheck = true) }
        }
        pending.clear()
        onConversationActive(true)
    }

    private fun dropTv(seg: SpeechSegment) { stats.droppedTv++; trace?.invoke("tele ${seg.durationMs}ms sim=${seg.ownerSim}"); onBackground?.invoke(seg, Heard.TV) }

    private fun emit(id: Long, seg: SpeechSegment, skipOwnerCheck: Boolean = false) {
        val cfg = config
        val isForced = forced(seg.endMs)
        if (!seg.isOwner && !isForced) {
            if (cfg.ownerOnly) { stats.droppedOwnerOnly++; return }
            if (!skipOwnerCheck && seg.startMs - lastOwnerSpeechMs > cfg.ownerLookbackMs) { stats.droppedNoOwner++; background(seg); return }
            if (seg.allowed == false) { dropTv(seg); return }
        }
        if (!sink.canAcceptMoreAudio()) { stats.droppedBudget++; return }
        sink.onSegment(id, seg)
        stats.keptSegments++
        episodeSpeechMs += seg.durationMs
        if (seg.isOwner) ownerPresent = true
    }

    private fun checkTimeouts(now: Long) {
        val id = episodeId ?: return
        val cfg = config
        if (now - episodeStartMs >= cfg.maxEpisodeMs) { endEpisode(id, now); return }
        if (forced(now)) return                         // grabación forzada: no se corta por silencio del dueño
        if (episodeForced) { endEpisode(id, now); return } // terminó el modo forzado: se cierra ese episodio
        if (now - lastOwnerSpeechMs >= cfg.conversationEndMs) endEpisode(id, now)
    }

    private fun endEpisode(id: Long, now: Long) {
        episodeId = null
        sink.onConversationEnded(id, now, ownerPresent, episodeSpeechMs)
        onConversationActive(false)
    }

    /** Al detener la captura (privado, batería, térmico, stop): cierra lo abierto y finaliza el episodio. */
    fun flush() {
        val now = now()
        if (open != null) closeSegment(now)
        episodeId?.let { endEpisode(it, now) }
        pending.forEach { background(it) }
        pending.clear()
        preRoll.clear()
    }
}
