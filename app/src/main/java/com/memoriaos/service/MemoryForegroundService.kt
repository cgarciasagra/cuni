package com.memoriaos.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.memoriaos.audio.AudioFilterPipeline
import com.memoriaos.audio.FRAME_SAMPLES
import com.memoriaos.audio.HeuristicMusicDetector
import com.memoriaos.audio.LoudspeakerDetector
import com.memoriaos.audio.OwnerVoiceAnchor
import com.memoriaos.audio.PipelineConfig
import com.memoriaos.audio.PipelineStats
import com.memoriaos.audio.SAMPLE_RATE
import com.memoriaos.audio.SileroVad
import com.memoriaos.audio.SpeakerEmbedder
import com.memoriaos.audio.YamnetMusicClassifier
import com.memoriaos.core.ConsentMode
import com.memoriaos.data.EpisodeRecorder
import com.memoriaos.graph
import com.memoriaos.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.Executors

data class ServiceUiState(
    val running: Boolean = false,
    /** "Grabar esta charla" activo hasta este instante (0 = apagado). */
    val forcedUntil: Long = 0L,
    val state: CaptureState = CaptureState.AMBIENT_WATCH,
    val error: String? = null,
    val stats: PipelineStats? = null,
)

/**
 * Servicio de primer plano tipo "microphone".
 *
 * Reglas de plataforma que este diseño respeta (y que no se pueden saltear):
 *  - Android 14+: un FGS de micrófono sólo puede ARRANCAR con la app visible (o desde una exención).
 *    Por eso Privado/Batería/Térmico NO detienen el servicio: cierran AudioRecord y mantienen vivo el FGS.
 *    Así "Reanudar" desde la notificación vuelve a abrir el micrófono sin abrir la app.
 *  - Si el sistema/OEM mata el proceso, START_STICKY puede no tener permiso para reabrir el micrófono:
 *    se publica "Tocá para reanudar" (abre la Activity, que re-arranca el servicio legalmente).
 *  - Durante llamadas telefónicas Android silencia la captura de terceros: no hay nada que hacer, y está bien.
 */
class MemoryForegroundService : LifecycleService() {

    companion object {
        /**
         * Pausa corta del micrófono para "Hablar con Cuni" SIN intents: en el mismo proceso, y vence sola a los 60 s.
         * (Antes, si el aviso de reanudar no llegaba, la escucha quedaba pausada y la app mostraba "Modo privado".)
         */
        @Volatile var listenPauseUntil = 0L
            private set
        @Volatile private var instance: java.lang.ref.WeakReference<MemoryForegroundService>? = null
        fun pauseForListening() { listenPauseUntil = System.currentTimeMillis() + 60_000; instance?.get()?.applyPause() }
        /** Cambió tu huella de voz («Soy yo»): se usa enseguida, sin reiniciar la escucha. */
        fun reloadOwnerVoice(anchor: OwnerVoiceAnchor) { instance?.get()?.pipeline?.anchor = anchor }
        /** Cambió un ajuste de la escucha: se aplica ya. */
        fun refresh() { instance?.get()?.let { s -> s.lifecycleScope.launch { s.reevaluate() } } }
        fun resumeAfterListening() { listenPauseUntil = 0L; instance?.get()?.applyPause() }

        private const val TAG = "MemoryFGS"
        const val ACTION_START = "com.memoriaos.START"
        const val ACTION_PRIVATE_ON = "com.memoriaos.PRIVATE_ON"
        const val ACTION_PRIVATE_OFF = "com.memoriaos.PRIVATE_OFF"
        const val ACTION_SUSPEND = "com.memoriaos.SUSPEND"       // Bóveda/enrolamiento: liberar mic
        const val ACTION_UNSUSPEND = "com.memoriaos.UNSUSPEND"
        const val ACTION_STOP = "com.memoriaos.STOP"
        const val ACTION_FORCE_ON = "com.memoriaos.FORCE_ON"     // "Grabar esta charla" (60 min)
        const val ACTION_FORCE_OFF = "com.memoriaos.FORCE_OFF"
        const val ACTION_CUT = "com.memoriaos.CUT"               // cerrar ya la charla en curso
        const val FORCE_DURATION_MS = 60 * 60_000L
        const val CHANNEL_ID = "capture"
        const val NOTIF_ID = 42
        private const val RESUME_NOTIF_ID = 43

        private val _ui = MutableStateFlow(ServiceUiState())
        val ui: StateFlow<ServiceUiState> = _ui

        fun start(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, MemoryForegroundService::class.java).setAction(ACTION_START))

        /** Sólo tiene efecto si el servicio está corriendo; nunca lo arranca desde background. */
        const val EXTRA_UNTIL = "until"

        /** Grabar todo hasta [until] (sesión "escuchá a…"). Funciona aunque el servicio esté arrancando. */
        fun force(ctx: Context, until: Long) {
            runCatching { ctx.startService(Intent(ctx, MemoryForegroundService::class.java).setAction(ACTION_FORCE_ON).putExtra(EXTRA_UNTIL, until)) }
        }

        fun send(ctx: Context, action: String) {
            if (!_ui.value.running) return
            runCatching { ctx.startService(Intent(ctx, MemoryForegroundService::class.java).setAction(action)) }
        }
    }

    private lateinit var signals: ContextSignals
    private val machine = CaptureStateMachine()
    private var captureJob: Job? = null
    private var pipeline: AudioFilterPipeline? = null
    private var userPrivate = false
    private var suspended = false
    private var suspendedAt = 0L

    /** Recalcula si el micrófono tiene que estar cerrado (privado, enrolamiento/bóveda, o el botón escuchando). */
    private fun applyPause() {
        val now = System.currentTimeMillis()
        // Una pausa pedida por intent (enrolamiento, bóveda) nunca queda colgada más de 10 min.
        if (suspended && now - suspendedAt > 10 * 60_000L) suspended = false
        lifecycleScope.launch { signals.setPrivate(userPrivate || suspended || now < listenPauseUntil); reevaluate() }
    }
    private var forcedUntil = 0L
    private var lastHome: Boolean? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val captureDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "memoriaos-capture") }.asCoroutineDispatcher()

    override fun onCreate() {
        super.onCreate()
        createChannel()
        instance = java.lang.ref.WeakReference(this)
        signals = ContextSignals(this, graph.settings)
        signals.start()
        lifecycleScope.launch { signals.snapshot.collect { reevaluate() } }
        // Tick para que avancen los temporizadores de histéresis aunque no cambien las señales.
        lifecycleScope.launch {
            while (isActive) {
                delay(30_000)
                if (forcedUntil in 1..System.currentTimeMillis()) setForced(0L)   // venció "Grabar esta charla"
                applyPause()   // vencen solas las pausas cortas
                reevaluate()
                if (captureJob != null) graph.settings.lastCaptureAliveAt = System.currentTimeMillis()   // para el aviso "no te escuché hoy"
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action ?: ACTION_START) {
            ACTION_START -> if (!goForeground()) return START_NOT_STICKY
            ACTION_PRIVATE_ON -> userPrivate = true
            ACTION_PRIVATE_OFF -> { userPrivate = false; suspended = false; listenPauseUntil = 0L }   // "Reanudar" siempre reabre el micrófono
            ACTION_SUSPEND -> { suspended = true; suspendedAt = System.currentTimeMillis() }
            ACTION_UNSUSPEND -> suspended = false
            ACTION_STOP -> { graph.settings.captureWanted = false; shutdown(); return START_NOT_STICKY }
            ACTION_FORCE_ON -> setForced(intent?.getLongExtra(EXTRA_UNTIL, 0L)?.takeIf { it > System.currentTimeMillis() }
                ?: (System.currentTimeMillis() + FORCE_DURATION_MS))
            ACTION_FORCE_OFF -> {
                setForced(0L)
                // "Terminar" desde la notificación también cierra la sesión "escuchá a…".
                if (graph.settings.activeCapture() != null) lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    com.memoriaos.work.PersonCapture.stop(this@MemoryForegroundService, null, forget = false, announce = false)
                }
            }
            ACTION_CUT -> pipeline?.requestCut()
        }
        signals.setPrivate(userPrivate || suspended || System.currentTimeMillis() < listenPauseUntil)
        reevaluate()
        return START_STICKY
    }

    private fun setForced(until: Long) {
        forcedUntil = until
        pipeline?.forcedUntilWallMs = until
        _ui.value = _ui.value.copy(forcedUntil = until)
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(machine.state))
    }

    private fun goForeground(): Boolean = try {
        // El tipo "microphone" existe desde Android 11; en Android 10 se arranca sin tipo (no lo necesita).
        val fgsType = if (android.os.Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        // Con el tipo "location" también se puede saber dónde estás con la pantalla bloqueada (para «Cuni, ayuda»). Si Android no lo
        // permite en este momento, lo importante es el micrófono.
        val withPlace = android.os.Build.VERSION.SDK_INT >= 30 && com.memoriaos.query.Locator.allowed(this) &&
            runCatching { ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(machine.state), fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) }.isSuccess
        if (!withPlace) ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(machine.state), fgsType)
        _ui.value = _ui.value.copy(running = true, error = null)
        graph.settings.captureWanted = true
        runCatching { com.memoriaos.work.KeepAliveWorker.schedule(this) }
        true
    } catch (e: Exception) {
        // ForegroundServiceStartNotAllowedException / SecurityException (arranque desde background en Android 14+)
        Log.w(TAG, "No se pudo pasar a primer plano", e)
        postResumeNotification()
        stopSelf()
        false
    }

    private fun reevaluate() {
        if (!_ui.value.running) return
        val prev = machine.state
        val st = machine.reduce(signals.snapshot.value, SystemClock.elapsedRealtime())
        // Llegar / salir de casa (ya con histéresis): dispara recordatorios por situación.
        val home = machine.atHome
        if (lastHome != null && home != lastHome) lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.memoriaos.work.ContextTriggers.onHomeChanged(this@MemoryForegroundService, arrived = home) }
        }
        lastHome = home
        if (st.micOn && captureJob == null) startCapture()
        if (!st.micOn && captureJob != null) stopCapture()
        pipeline?.config = PipelineConfig.forState(st, graph.settings.consentMode == ConsentMode.OWNER_ONLY, graph.settings.ownerWindowMin, graph.settings.autoRecord)
        if (st != prev) {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(st))
        }
        _ui.value = _ui.value.copy(state = st, stats = pipeline?.stats)
    }

    private fun startCapture() {
        val g = graph
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _ui.value = _ui.value.copy(error = "Falta permiso de micrófono"); return
        }
        captureJob = lifecycleScope.launch(captureDispatcher) {
            g.models.installBundled()   // no-op si ya están copiados
            val missing = g.models.missingForCapture()
            if (missing.isNotEmpty()) {
                _ui.value = _ui.value.copy(error = "Falta: ${missing.joinToString()}")
                captureJob = null
                return@launch
            }
            var failures = 0
            while (isActive && failures < 5) {
                try { runCaptureLoop(); break }
                catch (e: Exception) {
                    if (!isActive) break
                    failures++
                    Log.w(TAG, "Captura falló ($failures)", e)
                    _ui.value = _ui.value.copy(error = "Reintentando micrófono: ${e.message}")
                    delay(5_000L * failures)
                }
            }
        }
    }

    /** Este celular está sonando por el parlante (YouTube, música, audios). Con auriculares el micrófono no lo oye. */
    private fun phoneSpeakerPlaying(am: android.media.AudioManager): Boolean = runCatching {
        am.isMusicActive && am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) > 0 &&
            am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).none { it.type in PRIVATE_OUTPUTS }
    }.getOrDefault(false)
    private val PRIVATE_OUTPUTS = setOf(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        23 /* TYPE_HEARING_AID */, 26 /* TYPE_BLE_HEADSET */)

    @SuppressLint("MissingPermission") // verificado en startCapture()
    private suspend fun runCaptureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val g = graph
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // Buffer de 2 s: el embedding de voz (~30–80 ms) corre en este hilo al cerrar un segmento.
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SAMPLE_RATE * 2 * 2))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IOException("AudioRecord no inicializó") }
        // Defensa extra anti-eco del TTS a nivel hardware si el equipo lo soporta.
        val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null

        val vad = SileroVad(g.ortEnv, g.models.sileroVad)
        val music = if (g.profile.useYamnet && g.models.yamnet.exists())
            runCatching { YamnetMusicClassifier(this, g.models.yamnet) }.getOrElse { HeuristicMusicDetector() }
        else HeuristicMusicDetector()
        val embedder = SpeakerEmbedder(g.ortEnv, g.models.speakerEmbedding, threads = 2)
        val anchor = OwnerVoiceAnchor.load(g.models.ownerAnchor) ?: throw IOException("Ancla de voz inválida: repetir enrolamiento")
        val pre = Pretranscriber(this) { signals.snapshot.value.charging }
        val recorder = EpisodeRecorder(g.episodes, { signals.snapshot.value.locationBucket }, onWritten = { pre.kick(it) })
        val ears = Ears(this, onCommand = { text, _ -> onVoiceCommand(text) }, onAction = { onVoiceAction(it) }, onUtterance = { text, at, directed ->
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    com.memoriaos.work.FamilyAlert.ownerHeard(this@MemoryForegroundService)
                    if (directed) { com.memoriaos.query.VoiceAssistant.onUtterance(this@MemoryForegroundService, text, at); return@runCatching }
                    com.memoriaos.query.VoiceAssistant.noteOwner(text, at)
                    // "Tomé la pastilla" dicho de pasada: queda anotado con la hora (sin hablar ni notificar).
                    com.memoriaos.query.SelfReport.noteSilently(this@MemoryForegroundService, text)
                    com.memoriaos.work.ContextTriggers.onOwnerUtterance(this@MemoryForegroundService, text)
                }.onFailure { Log.e(TAG, "Frase", it) }
            }
        })
        ears.prewarm()
        val p = AudioFilterPipeline(
            vad, music, embedder, anchor, LoudspeakerDetector(),
            ttsSuppressed = { g.tts.isCaptureSuppressed() },
            sink = recorder,
            startWallMs = System.currentTimeMillis(),
            onConversationActive = { active ->
                lifecycleScope.launch {
                    signals.setConversationActive(active)
                    if (active) maybeAnnounce()
                }
            },
            ears = ears,
        )
        ears.inTalk = { at -> com.memoriaos.query.VoiceAssistant.inTalk(this, at) }
        ears.urgent = { com.memoriaos.work.CallHelper.waiting }
        ears.amongPeople = { p.conversationOpen }
        p.learned = g.voices
        val media = com.memoriaos.work.BackgroundMemory(this)
        p.onBackground = { seg, kind -> media.offer(seg, kind) }
        p.tv.knownVoices = runCatching {
            g.db.persons().all().filter { it.relationship != "self" }.mapNotNull { x -> x.voiceEmbeddingRef?.let { com.memoriaos.work.PersonVoices.load(java.io.File(it)) } }
                .filter { com.memoriaos.work.PersonVoices.cosine(it, anchor.embedding) < anchor.threshold }
        }.getOrDefault(emptyList())
        val audioManager = getSystemService(android.media.AudioManager::class.java)
        var playTick = 0
        p.config = PipelineConfig.forState(machine.state, g.settings.consentMode == ConsentMode.OWNER_ONLY, g.settings.ownerWindowMin, g.settings.autoRecord)
        p.onForcedIdle = { lifecycleScope.launch { setForced(0L); if (g.settings.activeCapture() != null) com.memoriaos.work.PersonCapture.stop(this@MemoryForegroundService, null, false, announce = false) } }
        p.forcedUntilWallMs = forcedUntil
        pipeline = p
        acquireWakeLock()

        val shorts = ShortArray(FRAME_SAMPLES)
        val frame = FloatArray(FRAME_SAMPLES)
        var lastWakeRefresh = SystemClock.elapsedRealtime()
        try {
            rec.startRecording()
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                var off = 0
                while (off < FRAME_SAMPLES) {
                    val n = rec.read(shorts, off, FRAME_SAMPLES - off)
                    if (n < 0) throw IOException("AudioRecord.read=$n")
                    off += n
                }
                for (i in 0 until FRAME_SAMPLES) frame[i] = shorts[i] / 32768f
                if (playTick++ % 12 == 0) p.phonePlaying = phoneSpeakerPlaying(audioManager)   // cada ~0,4 s
                p.onFrame(frame)
                val now = SystemClock.elapsedRealtime()
                if (now - lastWakeRefresh > 30 * 60_000L) { acquireWakeLock(); lastWakeRefresh = now }
            }
        } finally {
            p.flush()
            ears.close()
            media.close()
            recorder.close()
            pre.close()
            pipeline = null
            runCatching { rec.stop() }
            rec.release()
            aec?.release()
            vad.close(); music.close(); embedder.close()
            releaseWakeLock()
        }
    }

    private fun stopCapture() {
        captureJob?.cancel()
        captureJob = null
    }

    /** "Recordame…" dicho con tu voz: se anota como nota rápida y se procesa ya (fecha, alarma, calendario). */
    private fun onVoiceCommand(text: String) {
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            graph.settings.pushCommandText(text)
            val id = graph.episodes.createQuickNote(text)
            com.memoriaos.work.ProcessEpisodeWorker.enqueueNow(this@MemoryForegroundService, id)
        }
    }

    /** "Vas a escuchar a mamá", "Listo, Cuni", "Mandale un WhatsApp a Juan…". */
    private fun onVoiceAction(cmd: com.memoriaos.nlp.VoiceCommands.Command) {
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                when (cmd) {
                    is com.memoriaos.nlp.VoiceCommands.Command.StartPerson -> com.memoriaos.work.PersonCapture.start(this@MemoryForegroundService, cmd.name)
                    is com.memoriaos.nlp.VoiceCommands.Command.StopPerson -> com.memoriaos.work.TalkRecorder.stop(this@MemoryForegroundService, cmd.name, cmd.forget)
                    com.memoriaos.nlp.VoiceCommands.Command.Record -> graph.tts.speak(com.memoriaos.work.TalkRecorder.start(this@MemoryForegroundService))
                    is com.memoriaos.nlp.VoiceCommands.Command.Message -> com.memoriaos.work.MessageComposer.offer(this@MemoryForegroundService, cmd)
                    is com.memoriaos.nlp.VoiceCommands.Command.Reminder -> onVoiceCommand(cmd.text)
                    is com.memoriaos.nlp.VoiceCommands.Command.Ask -> com.memoriaos.query.VoiceAssistant.ask(this@MemoryForegroundService, cmd.question)
                    is com.memoriaos.nlp.VoiceCommands.Command.Note -> onVoiceCommand(cmd.text)
                    com.memoriaos.nlp.VoiceCommands.Command.Parked -> {
                        val msg = com.memoriaos.query.Parking.park(this@MemoryForegroundService)
                        graph.tts.speak(msg)
                        com.memoriaos.work.Notifier.post(this@MemoryForegroundService, com.memoriaos.work.Notifier.CH_BRIEF, 4_302, "Auto", msg)
                    }
                }
                if (cmd !is com.memoriaos.nlp.VoiceCommands.Command.Ask && cmd != com.memoriaos.nlp.VoiceCommands.Command.Record) com.memoriaos.query.VoiceAssistant.markAnswered()   // también después de una orden se puede seguir hablando
            }.onFailure { android.util.Log.e("Memorian", "Orden por voz falló", it) }
        }
    }

    private fun maybeAnnounce() {
        val s = graph.settings
        if (s.consentMode != ConsentMode.ANNOUNCE_ON_CONVERSATION || !s.autoRecord) return   // si se lo pediste, ya lo dijo en voz alta
        val now = System.currentTimeMillis()
        if (now - s.lastAnnounceAt < 30 * 60_000L) return
        s.lastAnnounceAt = now
        // La compuerta isSpeakingTTS garantiza que este aviso no se graba ni se indexa.
        graph.tts.speak("Aviso: estoy tomando notas de esta charla. Si preferís que no, decímelo.")
    }

    private fun shutdown() {
        forcedUntil = 0L
        stopCapture()
        _ui.value = ServiceUiState(running = false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCapture()
        signals.stop()
        _ui.value = _ui.value.copy(running = false)
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val wl = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "memoriaos:capture").also { it.setReferenceCounted(false); wakeLock = it }
        wl.acquire(60 * 60_000L)
    }

    private fun releaseWakeLock() { wakeLock?.let { if (it.isHeld) it.release() } }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Captura de memoria", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false); setSound(null, null); enableVibration(false)
        })
    }

    private fun servicePi(action: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, MemoryForegroundService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun buildNotification(st: CaptureState): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val privateNow = st == CaptureState.PRIVATE_MODE
        val forcedOn = forcedUntil > System.currentTimeMillis()
        val capture = graph.settings.activeCapture()
        val text = if (forcedOn && st.micOn && capture != null)
            "Guardando a ${capture.name} · hasta " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(forcedUntil))
        else if (forcedOn && st.micOn)
            "Grabando esta charla · hasta " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(forcedUntil))
        else st.label
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.memoriaos.R.drawable.ic_notification)
            .setContentTitle("Cuni")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(0, if (privateNow) "Reanudar" else "Privado", servicePi(if (privateNow) ACTION_PRIVATE_OFF else ACTION_PRIVATE_ON, 1))
            .addAction(0, if (forcedOn) "Terminar grabación" else "Grabar charla", servicePi(if (forcedOn) ACTION_FORCE_OFF else ACTION_FORCE_ON, 4))
            .addAction(0, "Detener", servicePi(ACTION_STOP, 2))
            .build()
    }

    private fun postResumeNotification() {
        val open = PendingIntent.getActivity(this, 3,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_RESUME_CAPTURE, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.memoriaos.R.drawable.ic_notification)
            .setContentTitle("Cuni en pausa")
            .setContentText("Android cerró la captura. Tocá para reanudar.")
            .setContentIntent(open).setAutoCancel(true).setSilent(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(RESUME_NOTIF_ID, n)
    }
}
