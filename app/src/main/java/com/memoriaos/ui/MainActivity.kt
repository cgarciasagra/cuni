package com.memoriaos.ui

import android.Manifest
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.memoriaos.R
import com.memoriaos.data.PersonEntity
import com.memoriaos.graph
import com.memoriaos.query.QueryResult
import com.memoriaos.service.CaptureState
import com.memoriaos.service.MemoryForegroundService
import com.memoriaos.ui.theme.Brand
import com.memoriaos.ui.theme.MemorianTheme
import com.memoriaos.work.ProcessEpisodeWorker
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_TAB = "tab"
        const val EXTRA_RESUME_CAPTURE = "resume_capture"
        const val EXTRA_QUICK_NOTE = "quick_note"
        const val EXTRA_EPISODE = "episode"
        /** Lo dicho en "Hablar con Cuni": se responde en voz alta y en pantalla. */
        const val EXTRA_ASK = "ask"
    }

    internal val tab = mutableStateOf("inicio")
    internal val openEpisode = mutableStateOf<Long?>(null)
    internal val queryAnswer = mutableStateOf<String?>(null)
    internal val asking = mutableStateOf(false)
    private val onboarded = mutableStateOf(true)
    internal val showGuide = mutableStateOf(false)
    internal val showNightReview = mutableStateOf(false)
    internal val dialog = mutableStateOf<String?>(null)
    internal val waitProgress = mutableStateOf<com.memoriaos.core.ProgressInfo?>(null)
    /** "¿Querés un resumen o lo que dijo cada uno?": la charla elegida, mientras se muestran los dos botones. */
    internal val choiceEpisode = mutableStateOf<Long?>(null)
    internal val placeAnswer = mutableStateOf<Pair<Double, Double>?>(null)
    internal val showReview = mutableStateOf(false)
    private var pendingAfterContacts: (() -> Unit)? = null
    private var player: MediaPlayer? = null
    private var speechTarget: (String) -> Unit = {}
    private val prefs by lazy { getSharedPreferences("ui", Context.MODE_PRIVATE) }

    internal val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    /** Carpeta de audios de WhatsApp (sólo lectura, la elegís vos). */
    internal val voiceTreePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            graph.settings.voiceNotesTree = uri.toString()
            com.memoriaos.work.VoiceNotesWorker.schedulePeriodic(this)
            com.memoriaos.work.VoiceNotesWorker.runSoon(this)
            toast("Listo: transcribo los audios de WhatsApp que lleguen")
        }
    }
    private val contactsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingAfterContacts?.invoke(); pendingAfterContacts = null
    }
    private val speech = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { speechTarget(it) }
    }

    // Launchers con contrato que se registran antes de STARTED y se reutilizan entre recomposiciones.
    private val launcherCache = HashMap<String, ActivityResultLauncher<*>>()
    private val callbackCache = HashMap<String, (Any?) -> Unit>()

    init {
        val contracts = listOf(
            ActivityResultContracts.CreateDocument("application/octet-stream"),
            ActivityResultContracts.OpenDocument(),
            ActivityResultContracts.OpenMultipleDocuments(),
        )
        for (c in contracts) {
            @Suppress("UNCHECKED_CAST")
            launcherCache[c.javaClass.name] = registerForActivityResult(c as ActivityResultContract<Any?, Any?>) { callbackCache[c.javaClass.name]?.invoke(it) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun <I, O> registerForActivityResultOnce(contract: ActivityResultContract<I, O>, onResult: (O) -> Unit): ActivityResultLauncher<I> {
        val key = contract.javaClass.name
        callbackCache[key] = { onResult(it as O) }
        return launcherCache[key] as ActivityResultLauncher<I>? ?: error("Launcher $key no pre-registrado")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        onboarded.value = prefs.getBoolean("onboarded", false)
        handleIntent(intent)
        runCatching { com.memoriaos.work.MorningBriefing.schedule(this) }
        if (graph.settings.voiceNotesTree != null) runCatching { com.memoriaos.work.VoiceNotesWorker.schedulePeriodic(this) }
        if (graph.settings.familyAlerts) runCatching { com.memoriaos.work.FamilyAlert.schedule(this) }
        // El reconocedor de Google necesita el castellano sin internet: si falta, se pide bajarlo una vez.
        lifecycleScope.launch {
            if (com.memoriaos.stt.GoogleStt.prepare(this@MainActivity) == com.memoriaos.stt.GoogleStt.State.NEEDS_DOWNLOAD &&
                !prefs.getBoolean("google_es_requested", false)) {
                prefs.edit().putBoolean("google_es_requested", true).apply()
                com.memoriaos.stt.GoogleStt.downloadLanguage(this@MainActivity)
            }
        }
        setContent {
            MemorianTheme {
                when {
                    !onboarded.value -> Onboarding()
                    showGuide.value -> GuideScreen { showGuide.value = false; prefs.edit().putBoolean("guide_seen", true).apply() }
                    showNightReview.value -> NightReviewScreen { showNightReview.value = false }
                    showReview.value -> MemoryReviewScreen { showReview.value = false }
                    else -> Root()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }

    override fun onStop() { player?.release(); player = null; super.onStop() }

    /** Si Cuni estaba escuchando y Android la cerró (de noche, por batería), al abrir la app vuelve sola. */
    override fun onResume() {
        super.onResume()
        val g = graph
        if (g.settings.captureWanted && !MemoryForegroundService.ui.value.running &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            runCatching { MemoryForegroundService.start(this) }
    }

    private fun handleIntent(i: Intent?) {
        i ?: return
        i.getStringExtra(EXTRA_TAB)?.let {
            when (it) {
                "cierre" -> showNightReview.value = true
                "guia" -> showGuide.value = true
                "repaso" -> showReview.value = true
                else -> { showGuide.value = false; showNightReview.value = false; tab.value = it }
            }
        }
        i.getLongExtra(EXTRA_EPISODE, -1L).takeIf { it >= 0 }?.let { openEpisode.value = it; tab.value = "charlas" }
        if (i.getBooleanExtra(EXTRA_RESUME_CAPTURE, false)) MemoryForegroundService.start(this)
        i.getStringExtra(EXTRA_ASK)?.takeIf { it.isNotBlank() }?.let { q ->
            i.removeExtra(EXTRA_ASK)
            tab.value = "inicio"; showGuide.value = false
            ask(q, speak = true)
        }
        if (i.getBooleanExtra(EXTRA_QUICK_NOTE, false)) startQuickNote()
    }

    internal fun requestBasePermissions() {
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        permissions.launch(p.toTypedArray())
    }

    internal fun play(file: java.io.File) {
        player?.release()
        player = runCatching {
            MediaPlayer().apply {
                setDataSource(file.absolutePath); prepare(); start()
                setOnCompletionListener { it.release(); if (player === it) player = null }
            }
        }.getOrElse { toast("No se pudo reproducir"); null }
    }

    internal fun listen(prompt: String, onText: (String) -> Unit) {
        speechTarget = onText
        runCatching {
            speech.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-AR")
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, prompt))
        }.onFailure { toast("No hay reconocedor de voz instalado") }
    }

    internal fun startQuickNote() = listen("Dictá tu nota. Ej: recordame mañana a las 10 llamar al plomero") { text ->
        lifecycleScope.launch {
            val id = graph.episodes.createQuickNote(text)
            ProcessEpisodeWorker.enqueueNow(this@MainActivity, id)
            toast("Anotado: $text")
        }
    }

    internal fun ask(q: String, speak: Boolean) {
        if (q.isBlank()) return
        // Lo escrito o dictado también puede ser una orden: "mandale un WhatsApp a…", "escuchá a mamá", "recordame…".
        when (val cmd = com.memoriaos.nlp.VoiceCommands.parse(q)) {
            is com.memoriaos.nlp.VoiceCommands.Command.Message -> { askContactsThen { sendMessage(cmd) }; queryAnswer.value = "Abro ${if (cmd.channel == com.memoriaos.nlp.VoiceCommands.Channel.EMAIL) "el correo" else "WhatsApp"} con el mensaje para ${cmd.name}: «${cmd.body}»"; return }
            is com.memoriaos.nlp.VoiceCommands.Command.StartPerson -> { lifecycleScope.launch { com.memoriaos.work.PersonCapture.start(this@MainActivity, cmd.name, announce = speak) }; queryAnswer.value = "Listo: guardo todo lo de ${cmd.name} desde ahora. Cuando terminen, tocá Terminar o decí «Listo, Cuni»."; return }
            is com.memoriaos.nlp.VoiceCommands.Command.StopPerson -> { lifecycleScope.launch { queryAnswer.value = com.memoriaos.work.TalkRecorder.stop(this@MainActivity, cmd.name, cmd.forget, announce = speak) ?: "No estaba grabando nada." }; return }
            is com.memoriaos.nlp.VoiceCommands.Command.Ask -> { ask(cmd.question, speak); return }
            is com.memoriaos.nlp.VoiceCommands.Command.Note -> {
                lifecycleScope.launch { val id = graph.episodes.createQuickNote(cmd.text); ProcessEpisodeWorker.enqueueNow(this@MainActivity, id) }
                queryAnswer.value = "Anotado: ${cmd.text}"; return
            }
            com.memoriaos.nlp.VoiceCommands.Command.Record -> { queryAnswer.value = com.memoriaos.work.TalkRecorder.start(this).also { if (speak) graph.tts.speak(it) }; return }
            com.memoriaos.nlp.VoiceCommands.Command.Parked -> {
                lifecycleScope.launch { queryAnswer.value = com.memoriaos.query.Parking.park(this@MainActivity); if (speak) graph.tts.speak(queryAnswer.value.orEmpty()) }; return
            }
            is com.memoriaos.nlp.VoiceCommands.Command.Reminder -> if (com.memoriaos.nlp.VoiceCommands.isReminder(q.take(30))) {
                lifecycleScope.launch { val id = graph.episodes.createQuickNote(cmd.text); ProcessEpisodeWorker.enqueueNow(this@MainActivity, id) }
                queryAnswer.value = "Anotado: ${cmd.text}"; return
            }
            null -> {}
        }
        asking.value = true
        waitProgress.value = null
        choiceEpisode.value = null
        lifecycleScope.launch {
            var r = runCatching { com.memoriaos.query.Assistant.answer(this@MainActivity, q) }.getOrElse { QueryResult.Text("No pude responder: ${it.message}") }
            if (r is QueryResult.Pending) {
                // La charla sigue abierta o sin transcribir: se cierra, se procesa ya y se vuelve a preguntar.
                queryAnswer.value = r.spokenText
                waitForProcessing(r.episodeId)
                r = runCatching { com.memoriaos.query.Assistant.answer(this@MainActivity, q) }.getOrElse { QueryResult.Text("No pude responder: ${it.message}") }
                if (r is QueryResult.Pending) r = QueryResult.Text("Sigue transcribiéndose (las charlas largas tardan unos minutos). Volvé a preguntar en un rato.")
            }
            waitProgress.value = null
            if (r is QueryResult.ConversationChoice) choiceEpisode.value = r.episodeId
            placeAnswer.value = (r as? QueryResult.Place)?.let { it.lat to it.lon }
            queryAnswer.value = when (r) {
                is QueryResult.BriefingResult -> r.briefing.spoken()
                is QueryResult.SearchResults -> r.spokenText + r.hits.drop(1).joinToString("") { "\n\n— " + it.text.take(240) }
                else -> r.spokenText
            }
            asking.value = false
            if (speak) graph.tts.speak(r.spokenText)
        }
    }

    /** Cierra la charla en curso, la manda a transcribir ya y espera (máx. ~8 min) mostrando barra y tiempo restante. */
    private suspend fun waitForProcessing(id: Long) {
        val dao = graph.db.episodes()
        MemoryForegroundService.send(this, MemoryForegroundService.ACTION_CUT)
        var waited = 0L
        while (dao.byId(id)?.processingStatus == com.memoriaos.data.ProcessingStatus.RECORDING.name && waited < 15_000) {
            kotlinx.coroutines.delay(500); waited += 500
        }
        ProcessEpisodeWorker.enqueueNow(this, id)
        dao.pendingProcessing().filter { it.id != id }.forEach { ProcessEpisodeWorker.enqueue(this, it.id, onlyWhileCharging = false) }
        val ep = dao.byId(id)
        waitProgress.value = com.memoriaos.core.ProgressInfo(id, 0.0, (ep?.speechMs ?: 0) / 1000.0, if (graph.settings.sttEngine == "CLOUD") "cloudflare" else "local",
            null, "queued", System.currentTimeMillis(), System.currentTimeMillis())
        waited = 0
        while (waited < 8 * 60_000L) {
            kotlinx.coroutines.delay(1_000); waited += 1_000
            if ((dao.byId(id) ?: return).processingStatus == com.memoriaos.data.ProcessingStatus.DONE.name) return
            graph.settings.progressFor(id)?.let { p ->
                waitProgress.value = p
                if (p.error != null) { queryAnswer.value = "No pude transcribir todavía: ${p.error}."; return }
            }
        }
    }

    internal fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    internal suspend fun findOrCreatePerson(name: String): Long =
        graph.queryEngine.resolvePerson(name).firstOrNull()?.id
            ?: graph.db.persons().insert(PersonEntity(displayName = name.trim(), relationship = "familia"))

    internal fun finishOnboarding(startListening: Boolean) {
        prefs.edit().putBoolean("onboarded", true).apply()
        onboarded.value = true
        showGuide.value = true   // al terminar la instalación se explica todo lo que puede hacer
        if (startListening) MemoryForegroundService.start(this)
    }

    // ───────────────────────── Navegación ─────────────────────────
    private data class Dest(val key: String, val label: String, val icon: @Composable () -> Unit)

    @Composable
    private fun Root() {
        val current by tab
        // 4 secciones (sin etiquetas cortadas); Ajustes se abre con el engranaje de Inicio.
        val dests = listOf(
            Dest("inicio", "Inicio") { Icon(Icons.Outlined.Home, null) },
            Dest("charlas", "Charlas") { Icon(painterResource(R.drawable.ic_forum), null) },
            Dest("pendientes", "Pendientes") { Icon(Icons.Outlined.CheckCircle, null) },
            Dest("boveda", "Bóveda") { Icon(Icons.Outlined.Favorite, null) },
        )
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                    dests.forEach { d ->
                        NavigationBarItem(selected = current == d.key, onClick = { tab.value = d.key; if (d.key != "charlas") openEpisode.value = null },
                            icon = d.icon, label = { Text(d.label, maxLines = 1, softWrap = false,
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp, letterSpacing = 0.sp)) })
                    }
                }
            },
        ) { pad ->
            Box(Modifier.padding(pad).fillMaxSize()) {
                when (current) {
                    "charlas" -> openEpisode.value?.let { EpisodeDetail(it) } ?: EpisodesScreen()
                    "pendientes" -> PendingScreen()
                    "boveda" -> VaultScreen()
                    "ajustes" -> Column {
                        Row(Modifier.padding(start = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { tab.value = "inicio" }) { Text("‹ Inicio") }
                        }
                        Box(Modifier.weight(1f)) { SettingsScreen() }
                    }
                    else -> HomeScreen()
                }
            }
        }
        dialog.value?.let { d ->
            when (d) {
                "persona" -> PersonCaptureDialog { dialog.value = null }
                "mensaje" -> MessageDialog { dialog.value = null }
            }
        }
    }

    // ───────────────────────── Inicio ─────────────────────────
    @Composable
    private fun HomeScreen() {
        val ui by MemoryForegroundService.ui.collectAsState()
        val kept by graph.db.episodes().observeKept().collectAsState(initial = emptyList())
        val toConfirm by graph.db.actionItems().observePendingConfirmation().collectAsState(initial = emptyList())
        val answer by queryAnswer
        val isAsking by asking
        val wait by waitProgress
        var q by remember { mutableStateOf("") }
        var speak by remember { mutableStateOf(false) }
        val startOfDay = remember {
            Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }.timeInMillis
        }
        val today = kept.count { it.startedAt >= startOfDay && it.sourceType !in setOf("MESSAGES", "MEDIA", "CUNI") }
        val filtered = ui.stats?.let { it.droppedMusic + it.droppedLoudspeaker + it.droppedNoOwner + it.droppedTv + it.droppedPhone } ?: 0

        LazyColumn(contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val greet = when (hour) { in 5..11 -> "Buen día"; in 12..19 -> "Buenas tardes"; else -> "Buenas noches" }
                val date = SimpleDateFormat("EEEE d 'de' MMMM", Locale("es", "AR")).format(Date()).replaceFirstChar { it.uppercase() }
                ScreenHeader(greet, date) {
                    IconButton(onClick = { tab.value = "ajustes" }) {
                        Icon(Icons.Outlined.Settings, "Ajustes", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item { HeroStatus(ui.running, ui.state, ui.error, ui.forcedUntil) }
            item {
                // La entrada que nunca falla: tocar y hablar (sin decir «Cuni»). Grande y clara para la gente mayor.
                Button(onClick = { startActivity(Intent(this@MainActivity, ListenActivity::class.java)) },
                    modifier = Modifier.fillMaxWidth().height(72.dp), shape = RoundedCornerShape(22.dp)) {
                    Icon(painterResource(R.drawable.ic_mic), null, Modifier.size(30.dp))
                    Spacer(Modifier.width(12.dp))
                    Text("Hablar con Cuni", fontSize = 22.sp)
                }
            }
            if (graph.settings.alarmReminders && !com.memoriaos.work.AlarmRingService.fullScreenAllowed(this@MainActivity)) item {
                MCard(onClick = { runCatching { startActivity(com.memoriaos.work.AlarmRingService.fullScreenSettingsIntent(this@MainActivity)) } },
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f), padding = 14.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(vector = Icons.Outlined.Warning, tint = MaterialTheme.colorScheme.secondary, size = 36.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Dejá que tus alarmas enciendan la pantalla", style = MaterialTheme.typography.titleSmall)
                            Text("Un permiso de Android para mostrar el motivo a pantalla completa. Tocá para activarlo.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            item { ProcessingSection() }
            item {
                MCard(padding = 14.dp) {
                    OutlinedTextField(
                        value = q, onValueChange = { q = it }, modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Preguntá o pedí algo", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                        leadingIcon = { Icon(Icons.Outlined.Search, null) },
                        trailingIcon = {
                            Surface(onClick = { listen("¿Qué querés recordar?") { q = it; ask(it, speak) } }, shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 6.dp).size(40.dp)) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(painterResource(R.drawable.ic_mic), "Hablar", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(20.dp))
                                }
                            }
                        },
                        singleLine = true, shape = CircleShape,
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                            unfocusedBorderColor = Color.Transparent, focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow, focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { ask(q, speak) }),
                    )
                    Spacer(Modifier.height(10.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(listOf("¿Qué dije?", "¿Qué tengo hoy?", "¿Qué hablamos con…?", "¿Dónde dejé las llaves?", "¿Qué edad tiene…?", "¿Qué le debo a…?")) { s ->
                            AssistChip(onClick = { q = s.removeSuffix("?").removeSuffix("…").removePrefix("¿").let { if (s.endsWith("…?") || s.endsWith("…")) "$it " else s }; if (!s.contains("…")) ask(s, speak) }, label = { Text(s) },
                                shape = CircleShape, border = null,
                                colors = androidx.compose.material3.AssistChipDefaults.assistChipColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)))
                        }
                    }
                }
            }
            if (isAsking || answer != null) item {
                MCard(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.40f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(res = R.drawable.ic_wave, size = 32.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Respuesta", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        if (answer != null && !isAsking) TextButton(onClick = { speak = !speak; if (speak) answer?.let { graph.tts.speak(it) } else graph.tts.stop() }) {
                            Text(if (speak) "Detener voz" else "Escuchar")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val w = wait
                    if (isAsking && w != null) {
                        answer?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.height(10.dp)) }
                        ProgressBlock(w)
                    } else if (isAsking) ProgressLine(0f, "Buscando en tu memoria…", "", indeterminate = true)
                    else Text(answer.orEmpty(), style = MaterialTheme.typography.bodyLarge)
                    placeAnswer.value?.let { (lat, lon) ->
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:$lat,$lon?q=$lat,$lon(Tu auto)"))) } }) {
                            Text("Abrir en el mapa")
                        }
                    }
                    val choice by choiceEpisode
                    choice?.let { epId ->
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { lifecycleScope.launch {
                                choiceEpisode.value = null
                                queryAnswer.value = graph.queryEngine.conversationSummary(epId).also { if (speak) graph.tts.speak(it) }
                            } }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 10.dp)) { Text("Resumen", maxLines = 1) }
                            androidx.compose.material3.FilledTonalButton(onClick = { lifecycleScope.launch {
                                choiceEpisode.value = null
                                queryAnswer.value = graph.queryEngine.conversationBySpeaker(epId).also { if (speak) graph.tts.speak(it) }
                            } }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 10.dp)) { Text("Lo que dijo cada uno", maxLines = 1, softWrap = false) }
                        }
                        TextButton(onClick = { choiceEpisode.value = null; openEpisode.value = epId; tab.value = "charlas" }) { Text("Ver la charla completa") }
                    }
                }
            }
            item {
                SectionLabel("Accesos rápidos")
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        QuickAction("Nota rápida", "«Cuni, recordame…»", res = R.drawable.ic_mic, tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)) { startQuickNote() }
                        val forced = ui.running && ui.forcedUntil > System.currentTimeMillis()
                        QuickAction(if (forced) "Terminar grabación" else "Grabar charla", if (forced) "Se procesa al terminar" else "Médico, clase, reunión",
                            res = if (forced) R.drawable.ic_stop else R.drawable.ic_forum, tint = Brand.Recording, modifier = Modifier.weight(1f)) {
                            if (!ui.running) { requestBasePermissions(); MemoryForegroundService.start(this@MainActivity) }
                            MemoryForegroundService.send(this@MainActivity, if (forced) MemoryForegroundService.ACTION_FORCE_OFF else MemoryForegroundService.ACTION_FORCE_ON)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        QuickAction("Guardar a alguien", "Todas sus charlas, en la Bóveda", vector = Icons.Outlined.Favorite, tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.weight(1f)) { dialog.value = "persona" }
                        QuickAction("Mensaje", "WhatsApp o mail, listo para enviar", res = R.drawable.ic_send, tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.weight(1f)) { dialog.value = "mensaje" }
                    }
                }
            }
            if (graph.settings.ownerName.isBlank() && !graph.settings.ownerNameAsked) item {
                var nm by remember { mutableStateOf("") }
                MCard(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)) {
                    Text("¿Cómo te llamás?", style = MaterialTheme.typography.titleSmall)
                    Text("Cuni te va a hablar por tu nombre: «Buen día, Carlos», «Sí, Carlos: tomaste la pastilla a las 9:12».",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(nm, { nm = it }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true, label = { Text("Tu nombre") })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { graph.settings.ownerNameAsked = true; tab.value = "inicio" }) { Text("Ahora no") }
                        Button(enabled = nm.isNotBlank(), onClick = { graph.settings.ownerName = nm; graph.settings.ownerNameAsked = true; tab.value = "inicio" }) { Text("Guardar") }
                    }
                }
            }
            if (!graph.settings.messagesCardDismissed && !com.memoriaos.work.MessageIngest.listenerEnabled(this@MainActivity)) item {
                MCard(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(res = R.drawable.ic_forum, size = 38.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Sumá WhatsApp y mails a tu memoria", style = MaterialTheme.typography.titleSmall)
                            Text("Así «¿qué me dijo Juan?» también busca en sus mensajes y audios, y lo que te prometan por escrito queda en Pendientes.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { graph.settings.messagesCardDismissed = true; tab.value = "inicio" }) { Text("Ahora no") }
                        Button(onClick = { tab.value = "ajustes" }) { Text("Activar") }
                    }
                }
            }
            item { LastActivityCard() }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatTile("$today", "charlas hoy", Modifier.weight(1f))
                    StatTile("${toConfirm.size}", "a confirmar", Modifier.weight(1f), accent = MaterialTheme.colorScheme.secondary)
                    StatTile("$filtered", "descartados", Modifier.weight(1f), accent = MaterialTheme.colorScheme.tertiary)
                }
            }
            item {
                val due by androidx.compose.runtime.produceState(-1) { value = com.memoriaos.query.MemoryReview.dueCount(this@MainActivity) }
                MCard(onClick = { showReview.value = true }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(vector = Icons.Outlined.Favorite, tint = MaterialTheme.colorScheme.tertiary)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Entrená tu memoria", style = MaterialTheme.typography.titleSmall)
                            Text(when {
                                due > 0 -> "$due datos de tu gente para repasar hoy · 1 minuto"
                                due == 0 -> "Al día. Los datos que guardes de tu gente aparecen acá para repasar."
                                else -> "Repaso espaciado de lo que guardaste"
                            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (due > 0) Pill("$due", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                    }
                }
            }
            if (Calendar.getInstance().get(Calendar.HOUR_OF_DAY) >= 19) item {
                MCard(onClick = { showNightReview.value = true }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(res = R.drawable.ic_shield)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Tu cierre del día", style = MaterialTheme.typography.titleSmall)
                            Text("Un minuto para repasar y soltar lo pendiente", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("›", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item {
                MCard(onClick = { showGuide.value = true }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(res = R.drawable.ic_wave, tint = MaterialTheme.colorScheme.secondary)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Todo lo que podés decirle", style = MaterialTheme.typography.titleSmall)
                            Text("Guía con ejemplos: recordatorios, «escuchá a mamá», WhatsApp…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("›", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_shield), null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    Text(if (graph.settings.sttEngine == "CLOUD") "Sólo charlas en las que participás · transcripción por internet con tu cuenta"
                        else "Todo se procesa en tu teléfono · sólo charlas en las que participás",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
            }
        }
    }

    /** Progreso de una transcripción: barra real (segundos de audio), porcentaje y tiempo que falta. */
    @Composable
    private fun ProgressBlock(p: com.memoriaos.core.ProgressInfo) {
        when {
            p.error != null -> Text("No pude transcribir todavía: ${p.error}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            p.stage == "summary" -> ProgressLine(1f, "Armando resumen y pendientes…", "casi listo", indeterminate = true)
            p.totalSec <= 0 -> ProgressLine(0f, "Preparando…", "", indeterminate = true)
            else -> {
                // Avance continuo: dentro de cada bloque se estima con la velocidad real medida en este teléfono.
                val tick by androidx.compose.runtime.produceState(0L, p) { while (true) { kotlinx.coroutines.delay(500); value++ } }
                val speed = remember(p.engine) { graph.settings.speedOf(p.engine) }
                val now = remember(tick) { System.currentTimeMillis() }
                val f = p.liveFraction(speed, now)
                val eta = com.memoriaos.work.ProgressNotice.etaText(graph.settings.etaSeconds(p.totalSec - p.liveDone(speed, now), p.engine))
                ProgressLine(f, "Transcribiendo · ${(f * 100).toInt()} %", eta)
            }
        }
    }

    /** Todo lo que se está transcribiendo o espera turno, con su barra. Se actualiza cada segundo. */
    @Composable
    internal fun ProcessingSection() {
        val recent by graph.db.episodes().observeRecent(6).collectAsState(initial = emptyList())
        val busy = recent.filter {
            it.sourceType != com.memoriaos.data.SourceType.QUICK_NOTE.name &&
                it.processingStatus != com.memoriaos.data.ProcessingStatus.DONE.name &&
                it.processingStatus != com.memoriaos.data.ProcessingStatus.RECORDING.name &&
                it.keepDecision == com.memoriaos.data.KeepDecision.PENDING.name
        }
        if (busy.isEmpty()) return
        val tick by androidx.compose.runtime.produceState(0L) { while (true) { kotlinx.coroutines.delay(1_000); value++ } }
        MCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(res = R.drawable.ic_wave, size = 32.dp)
                Spacer(Modifier.width(10.dp))
                Text(if (busy.size == 1) "Procesando tu charla" else "Procesando ${busy.size} charlas", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            }
            busy.forEach { ep ->
                Spacer(Modifier.height(12.dp))
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ep.startedAt))
                val p = remember(tick, ep.id) { graph.settings.progressFor(ep.id) }
                Text("Charla de las $time", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                if (p != null && p.updatedAt > System.currentTimeMillis() - 10 * 60_000) ProgressBlock(p)
                else {
                    val eta = com.memoriaos.work.ProgressNotice.etaText(graph.settings.etaSeconds(ep.speechMs / 1000.0))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { ProgressLine(0f, "En espera", "al empezar, $eta") }
                        TextButton(onClick = { ProcessEpisodeWorker.enqueueNow(this@MainActivity, ep.id) }) { Text("Ya") }
                    }
                }
            }
        }
    }

    /** Transparencia: qué pasó con lo último que escuchó (grabando, transcribiendo, lista o descartada y por qué). */
    @Composable
    private fun LastActivityCard() {
        val recent by graph.db.episodes().observeRecent(4).collectAsState(initial = emptyList())
        val ep = recent.firstOrNull { it.sourceType !in setOf("QUICK_NOTE", "MESSAGES", "MEDIA", "CUNI") } ?: return
        if (ep.processingStatus != com.memoriaos.data.ProcessingStatus.DONE.name && ep.processingStatus != com.memoriaos.data.ProcessingStatus.RECORDING.name) return
        val time = remember(ep.startedAt) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ep.startedAt)) }
        val discarded = ep.keepDecision == com.memoriaos.data.KeepDecision.DISCARD.name
        val (title, body) = when {
            ep.processingStatus == com.memoriaos.data.ProcessingStatus.RECORDING.name -> "Grabando una charla" to "Empezó a las $time. Se cierra sola cuando dejás de hablar."
            discarded -> "Lo de las $time no era una charla" to (ep.summaryMd?.removePrefix("Descartada: ")?.replaceFirstChar { it.uppercase() } ?: "No tenía contenido útil") + "."
            ep.keepDecision == com.memoriaos.data.KeepDecision.EXPIRED.name -> "No llegué a transcribir lo de las $time" to "Pasaron 7 días sin poder pasarlo a texto y se borró."
            else -> "Charla de las $time lista" to "Tocá para verla o preguntá «¿Qué dije?»."
        }
        MCard(onClick = if (!discarded && ep.processingStatus == com.memoriaos.data.ProcessingStatus.DONE.name) ({ openEpisode.value = ep.id; tab.value = "charlas" }) else null,
            padding = 14.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(res = R.drawable.ic_forum, tint = if (discarded) Brand.Paused else MaterialTheme.colorScheme.primary, size = 38.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("ÚLTIMA ACTIVIDAD", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    @Composable
    private fun HeroStatus(running: Boolean, state: CaptureState, error: String?, forcedUntil: Long) {
        val forcedOn = running && state.micOn && forcedUntil > System.currentTimeMillis()
        val capture = remember(forcedUntil, running) { graph.settings.activeCapture() }
        val until = remember(forcedUntil) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(forcedUntil)) }
        val idle = if (graph.settings.autoRecord) "También guarda sola tus charlas." else "Para guardar una charla decí «Cuni, grabá esta charla» o tocá Grabar."
        val (color, title, body) = when {
            error != null -> Triple(Brand.Warning, "Necesita tu atención", error)
            forcedOn && capture != null -> Triple(Brand.Recording, "Guardando a ${capture.name}", "Grabo todo y lo llevo a la Bóveda. Decí «Listo, Cuni» o tocá Terminar.")
            forcedOn -> Triple(Brand.Recording, "Grabando esta charla", "Guardo todo lo que se dice. Para terminar decí «Cuni, listo» o tocá Terminar.")
            !running -> Triple(Brand.Paused, "En pausa", "Tocá Empezar para que Cuni te escuche.")
            state == CaptureState.CONVERSATION_ACTIVE -> Triple(Brand.Listening, "Tomando notas", "Detecté una charla en la que participás.")
            state == CaptureState.IDLE_HOME -> Triple(Brand.Listening, "Atenta a «Cuni»", idle)
            state == CaptureState.AMBIENT_WATCH -> Triple(Brand.Listening, "Atenta a «Cuni»", idle)
            state == CaptureState.PRIVATE_MODE -> Triple(Brand.Paused, "Modo privado", "Micrófono cerrado. Nada se escucha ni se guarda.")
            state == CaptureState.BATTERY_SAVER -> Triple(Brand.Warning, "Ahorro de batería", "Micrófono cerrado hasta que cargues el teléfono.")
            else -> Triple(Brand.Warning, "Equipo caliente", "Pausa breve para cuidar el teléfono.")
        }
        val micOn = running && state.micOn && error == null
        val white = Color.White
        HeroCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = white.copy(alpha = 0.12f)) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        StatusOrb(color, animated = micOn, size = 14.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(if (micOn) (if (forcedOn) "GRABANDO" else "EN VIVO") else "CUNI", style = MaterialTheme.typography.labelSmall, color = white)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (running) IconButton(onClick = { MemoryForegroundService.send(this@MainActivity, MemoryForegroundService.ACTION_STOP) }) {
                    Icon(painterResource(R.drawable.ic_stop), "Detener", tint = white.copy(alpha = 0.7f), modifier = Modifier.size(20.dp))
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(title, style = MaterialTheme.typography.headlineMedium, color = white)
            Spacer(Modifier.height(4.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = white.copy(alpha = 0.78f))
            Spacer(Modifier.height(16.dp))
            LiveWave(active = micOn, color = if (forcedOn) Brand.Recording else Brand.Amber, modifier = Modifier.fillMaxWidth().height(40.dp))
            Spacer(Modifier.height(16.dp))
            val btn = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = white, contentColor = Brand.Ink)
            val ghost = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = white.copy(alpha = 0.14f), contentColor = white)
            when {
                error != null && error.contains("enrolamiento") ->
                    Button(onClick = { tab.value = "ajustes" }, colors = btn, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Registrar mi voz") }
                !running -> Button(onClick = { requestBasePermissions(); MemoryForegroundService.start(this@MainActivity) }, colors = btn,
                    modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Icon(painterResource(R.drawable.ic_mic), null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Empezar a escuchar")
                }
                forcedOn -> Button(onClick = {
                    if (capture != null) lifecycleScope.launch { com.memoriaos.work.PersonCapture.stop(this@MainActivity, null, forget = false) }
                    else MemoryForegroundService.send(this@MainActivity, MemoryForegroundService.ACTION_FORCE_OFF)
                }, colors = btn, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                    Icon(painterResource(R.drawable.ic_stop), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Terminar y guardar")
                }
                else -> {
                    val priv = state == CaptureState.PRIVATE_MODE
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = {
                            MemoryForegroundService.send(this@MainActivity, if (priv) MemoryForegroundService.ACTION_PRIVATE_OFF else MemoryForegroundService.ACTION_PRIVATE_ON)
                        }, colors = if (priv) btn else ghost, modifier = Modifier.weight(1f).height(48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                            Icon(painterResource(if (priv) R.drawable.ic_mic else R.drawable.ic_pause), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp)); Text(if (priv) "Reanudar" else "Privado", maxLines = 1, softWrap = false)
                        }
                        Button(onClick = { MemoryForegroundService.send(this@MainActivity, MemoryForegroundService.ACTION_FORCE_ON) },
                            colors = btn, modifier = Modifier.weight(1f).height(48.dp), enabled = !priv, contentPadding = PaddingValues(horizontal = 12.dp)) {
                            Icon(painterResource(R.drawable.ic_forum), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp)); Text("Grabar", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }

    // ───────────────────────── Diálogos ─────────────────────────
    @Composable
    private fun PersonCaptureDialog(onClose: () -> Unit) {
        val persons by graph.db.persons().observeAll().collectAsState(initial = emptyList())
        var name by remember { mutableStateOf("") }
        val keep = remember { graph.settings.alwaysKeepPersons }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = onClose,
            icon = { Icon(Icons.Outlined.Favorite, null, tint = MaterialTheme.colorScheme.secondary) },
            title = { Text("¿A quién querés guardar?") },
            text = {
                Column {
                    Text("Grabo todo lo que diga desde ahora (aunque vos no hables), lo guardo en la Bóveda y aprendo su voz para reconocerla las próximas veces.\n\nTambién podés decirlo: «Ahora vas a escuchar a mamá».",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(name, { name = it }, label = { Text("Nombre (mamá, abuela Rosa…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    val sugg = persons.filter { it.relationship != "self" }.sortedByDescending { it.relationship == "familia" }.take(6)
                    if (sugg.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(sugg) { p -> AssistChip(onClick = { name = p.displayName }, label = { Text(p.displayName + if (p.id in keep) " ✓" else "") }) }
                        }
                    }
                }
            },
            confirmButton = {
                Button(enabled = name.isNotBlank(), onClick = {
                    val n = name.trim().replaceFirstChar { it.uppercase() }
                    requestBasePermissions()
                    lifecycleScope.launch { com.memoriaos.work.PersonCapture.start(this@MainActivity, n, announce = false); toast("Guardando a $n") }
                    onClose()
                }) { Text("Empezar a guardar") }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Cancelar") } },
        )
    }

    @Composable
    private fun MessageDialog(onClose: () -> Unit) {
        var name by remember { mutableStateOf("") }
        var body by remember { mutableStateOf("") }
        var mail by remember { mutableStateOf(false) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = onClose,
            icon = { Icon(painterResource(R.drawable.ic_send), null, tint = MaterialTheme.colorScheme.tertiary) },
            title = { Text("Mensaje listo para enviar") },
            text = {
                Column {
                    Text("Lo dejo escrito y abro ${if (mail) "el correo" else "WhatsApp"}: el último toque para enviar es tuyo.\nPor voz: «Mandale un WhatsApp a Juan diciendo que llego tarde».",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        androidx.compose.material3.FilterChip(selected = !mail, onClick = { mail = false }, label = { Text("WhatsApp") })
                        androidx.compose.material3.FilterChip(selected = mail, onClick = { mail = true }, label = { Text("Mail") })
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(name, { name = it }, label = { Text("Para") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(body, { body = it }, label = { Text("Mensaje") }, minLines = 2, modifier = Modifier.fillMaxWidth(),
                        trailingIcon = { IconButton(onClick = { listen("Dictá el mensaje") { body = it } }) { Icon(painterResource(R.drawable.ic_mic), "Dictar") } })
                }
            },
            confirmButton = {
                Button(enabled = name.isNotBlank() && body.isNotBlank(), onClick = {
                    askContactsThen {
                        sendMessage(com.memoriaos.nlp.VoiceCommands.Command.Message(
                            if (mail) com.memoriaos.nlp.VoiceCommands.Channel.EMAIL else com.memoriaos.nlp.VoiceCommands.Channel.WHATSAPP, name.trim(), body.trim()))
                    }
                    onClose()
                }) { Text(if (mail) "Abrir correo" else "Abrir WhatsApp") }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Cancelar") } },
        )
    }

    internal fun sendMessage(cmd: com.memoriaos.nlp.VoiceCommands.Command.Message) {
        val p = com.memoriaos.work.MessageComposer.prepare(this, cmd)
        runCatching { startActivity(p.intent) }.onFailure { toast("No encontré una app para enviarlo") }
    }

    /** Pide (una vez) leer contactos para abrir directo el chat correcto; si dice que no, igual funciona. */
    private fun askContactsThen(then: () -> Unit) {
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            prefs.getBoolean("contacts_asked", false)) { then(); return }
        prefs.edit().putBoolean("contacts_asked", true).apply()
        pendingAfterContacts = then
        contactsPermission.launch(Manifest.permission.READ_CONTACTS)
    }

    // ───────────────────────── Primer uso ─────────────────────────
    @Composable
    private fun Onboarding() {
        var step by remember { mutableStateOf(0) }
        // Guía por voz: cada paso se lee en voz alta (pensado para quien ve poco o prefiere escuchar).
        var voiceGuide by remember { mutableStateOf(true) }
        LaunchedEffect(step, voiceGuide) {
            graph.tts.stop()
            if (voiceGuide) graph.tts.speakAndWait(onboardingScript(step))
        }
        DisposableEffect(Unit) { onDispose { graph.tts.stop() } }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 48.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(3) { i ->
                        Surface(Modifier.weight(1f).height(4.dp), shape = CircleShape,
                            color = if (i <= step) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant) {}
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { if (voiceGuide) { voiceGuide = false; graph.tts.stop() } else voiceGuide = true }) {
                        Text(if (voiceGuide) "🔇 Silenciar la voz" else "🔊 Escuchar la guía")
                    }
                }
                Spacer(Modifier.height(16.dp))
                Box(Modifier.weight(1f).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    when (step) {
                        0 -> OnboardWelcome()
                        1 -> OnboardPermissions()
                        else -> OnboardVoice { finishOnboarding(startListening = true) }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (step < 2) TextButton(onClick = { finishOnboarding(false) }) { Text("Saltar") }
                    Spacer(Modifier.weight(1f))
                    if (step < 2) Button(onClick = { if (step == 1) requestBasePermissions(); step++ }) {
                        Text(if (step == 0) "Empezar" else "Permitir y seguir")
                    } else TextButton(onClick = { finishOnboarding(false) }) { Text("Lo hago después") }
                }
            }
        }
    }

    private fun onboardingScript(step: Int): String = when (step) {
        0 -> "Hola, soy Cuni, tu segundo cerebro. Escucho tus charlas, te recuerdo lo que tenés que hacer y te contesto cuando me hablás. " +
            "Todo queda guardado en tu teléfono. Cuando quieras, tocá el botón Empezar, abajo a la derecha."
        1 -> "Para ayudarte necesito usar el micrófono y poder mandarte avisos. Tocá Permitir y seguir, y después aceptá cada permiso que te pida el teléfono."
        else -> "Ahora escribí tu nombre, así te hablo por tu nombre. Después tocá Grabar mi voz y leé en voz alta el texto que aparece, " +
            "durante cuarenta y cinco segundos. Así aprendo a reconocerte. Yo me voy a quedar callada mientras grabás."
    }

    private fun onboardingDoneScript(): String {
        val nm = graph.settings.ownerName.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""
        return "¡Listo$nm! Ya te reconozco. Para hablarme, decí Cuni y después lo que necesites. Por ejemplo: Cuni, recordame mañana a las nueve llamar a mi hija. " +
            "O: Cuni, tomé la pastilla. Y si después dudás: Cuni, ¿tomé la pastilla? Tocá Empezar a escuchar cuando estés listo."
    }

    @Composable
    private fun OnboardWelcome() = Column {
        Surface(Modifier.size(72.dp), shape = MaterialTheme.shapes.large, color = Brand.Ink) {
            Box(contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_wave), null, tint = Brand.Amber, modifier = Modifier.size(36.dp)) }
        }
        Spacer(Modifier.height(24.dp))
        Text("Tu segundo cerebro,\nen el bolsillo", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(12.dp))
        Text("Cuni recuerda lo que hablaste, lo que prometiste y lo que te prometieron. Para que no tengas que acordarte de todo.",
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(28.dp))
        Benefit(R.drawable.ic_shield, "Privado por defecto", "Todo se procesa en tu teléfono. Si querés, después podés activar una transcripción más rápida con tu propia cuenta gratuita de Groq o Cloudflare.")
        Benefit(R.drawable.ic_forum, "Sólo tus charlas", "Ignora la TV, la música y las conversaciones ajenas.")
        Benefit(R.drawable.ic_wave, "Vos decidís qué queda", "Borrá una frase, un audio o una charla entera cuando quieras.")
    }

    @Composable
    private fun OnboardPermissions() = Column {
        Text("Dos permisos y listo", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(12.dp))
        Text("Android te los va a pedir a continuación.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(28.dp))
        Benefit(R.drawable.ic_mic, "Micrófono", "Para escuchar tus conversaciones. Vas a ver siempre una notificación mientras está activo.")
        Benefit(null, "Notificaciones", "Un resumen a la mañana, otro a la noche y un aviso antes de ver a alguien. Nada más.", Icons.Outlined.Notifications)
        Benefit(null, "Modo privado, siempre a mano", "Desde la notificación cerrás el micrófono con un toque.", Icons.Outlined.Lock)
    }

    @Composable
    private fun OnboardVoice(onDone: () -> Unit) {
        var progress by remember { mutableStateOf<Float?>(null) }
        var result by remember { mutableStateOf<String?>(null) }
        var ok by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Text("Enseñale tu voz", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Text("45 segundos para que Cuni te reconozca y descarte las demás voces.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
            var myName by remember { mutableStateOf(graph.settings.ownerName) }
            OutlinedTextField(myName, { myName = it; graph.settings.ownerName = it; graph.settings.ownerNameAsked = true },
                Modifier.fillMaxWidth(), singleLine = true, label = { Text("¿Cómo te llamás?") },
                supportingText = { Text("Así Cuni te habla por tu nombre.") })
            Spacer(Modifier.height(16.dp))
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(140.dp)) {
                CircularProgressIndicator(progress = { progress ?: if (ok) 1f else 0f }, modifier = Modifier.size(140.dp), strokeWidth = 6.dp,
                    trackColor = MaterialTheme.colorScheme.outlineVariant)
                Icon(painterResource(if (ok) R.drawable.ic_shield else R.drawable.ic_mic), null, Modifier.size(44.dp),
                    tint = if (ok) Brand.Listening else MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(24.dp))
            AnimatedVisibility(visible = progress != null) {
                MCard(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Text(EnrollmentRecorder.READING_TEXT, style = MaterialTheme.typography.bodyMedium)
                }
            }
            result?.let { Text(it, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp),
                color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error) }
            Spacer(Modifier.height(20.dp))
            if (ok) Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Empezar a escuchar") }
            else Button(enabled = progress == null, modifier = Modifier.fillMaxWidth(), onClick = {
                requestBasePermissions()
                progress = 0f; result = null
                graph.tts.stop()   // que la guía no hable encima de la grabación
                scope.launch {
                    EnrollmentRecorder.enroll(this@MainActivity) { progress = it }
                        .onSuccess { ok = true; result = "¡Listo${graph.settings.ownerName.takeIf { n -> n.isNotBlank() }?.let { n -> ", $n" } ?: ""}! Ya te reconozco."
                            launch { graph.tts.speakAndWait(onboardingDoneScript()) } }
                        .onFailure { result = it.message ?: "No se pudo grabar" }
                    progress = null
                }
            }) { Text(if (progress != null) "Escuchando… seguí hablando" else "Grabar mi voz") }
        }
    }

    @Composable
    private fun Benefit(res: Int?, title: String, body: String, vector: androidx.compose.ui.graphics.vector.ImageVector? = null) {
        Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.Top) {
            IconBadge(res, vector)
            Spacer(Modifier.width(14.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
