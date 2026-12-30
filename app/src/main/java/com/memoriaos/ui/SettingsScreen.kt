package com.memoriaos.ui

import android.Manifest
import androidx.compose.material3.Button
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.memoriaos.R
import com.memoriaos.core.ConsentMode
import com.memoriaos.core.RetentionPolicy
import com.memoriaos.data.PersonEntity
import com.memoriaos.graph
import com.memoriaos.work.ProcessEpisodeWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun Divider() = HorizontalDivider(Modifier.padding(start = 66.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun <T> ChoiceDialog(title: String, options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, confirmButton = { TextButton(onClick = onDismiss) { Text("Listo") } },
        text = {
            Column {
                options.forEach { (v, label) ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == v, { onPick(v) }); Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        })
}

/** Ajustes → Transcripción → Groq: instrucciones, clave, prueba y cupo. */
@Composable
private fun MainActivity.GroqSettings() {
    val s = graph.settings
    val key = com.memoriaos.stt.SttFactory.GROQ_KEY
    val scope = rememberCoroutineScope()
    var typed by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val hasKey = remember(status) { graph.secrets.has(key) }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("1. Groq (el principal)", style = MaterialTheme.typography.titleSmall)
        Text("Cómo conseguir tu clave (2 minutos, sin tarjeta):\n" +
            "1. Entrá a console.groq.com y creá tu cuenta gratis\n" +
            "2. Tocá «API Keys» → «Create API Key»\n" +
            "3. Copiala y pegala acá abajo (no la mandes por chat ni WhatsApp)\n\n" +
            "Privacidad: Groq recibe el audio de tus charlas para pasarlo a texto. Groq informa que no lo guarda, salvo casos puntuales. " +
            "Para pedirle que no lo guarde nunca, en su página entrá a Settings → Data Controls y activá «Zero Data Retention».",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(typed, { typed = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(if (hasKey) "Clave de Groq (ya guardada; pegá otra para cambiarla)" else "Clave de Groq") },
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.Button(enabled = !testing && (typed.isNotBlank() || hasKey), onClick = {
                if (typed.isNotBlank()) graph.secrets.put(key, com.memoriaos.query.GeminiCore.cleanKey(typed))
                typed = ""; testing = true; status = "Probando…"
                scope.launch {
                    status = runCatching {
                        // 1 s de silencio: si Groq responde bien, la clave es correcta.
                        val stt = com.memoriaos.stt.GroqStt(graph.secrets.get(key).orEmpty(), onQuota = s::setGroqRequests)
                        val test = FloatArray(16_000)
                        stt.transcribe(test)
                        s.addGroqMinutes(stt.billedSeconds(listOf(test)) / 60.0)
                        s.lastGroqError = null; s.groqBlockedUntil = 0L
                        "✓ Groq funciona. Desde ahora tus charlas se transcriben primero con Groq."
                    }.getOrElse { e ->
                        val c = e as? com.memoriaos.stt.CloudflareStt.CloudSttException
                        s.noteGroqError(e.message, c?.quota == true, c?.retryAfterSec)
                        "✗ ${e.message}"
                    }
                    testing = false
                }
            }) { Text("Guardar y probar") }
            if (hasKey) androidx.compose.material3.OutlinedButton(enabled = !testing, onClick = {
                graph.secrets.put(key, null); s.lastGroqError = null; s.groqBlockedUntil = 0L
                status = "Clave de Groq borrada."
            }) { Text("Quitar") }
        }
        status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        val paused = s.groqBlockedUntil > System.currentTimeMillis()
        val until = java.text.SimpleDateFormat("HH:mm", java.util.Locale("es", "AR")).format(java.util.Date(s.groqBlockedUntil))
        Text((if (!hasKey) "Groq: sin cargar" else if (paused) "Groq: sin cupo por ahora. Vuelvo a probar a las $until" else "Groq: lista") +
            "\nHoy usaste ${"%.1f".format(s.groqMinutesToday())} minutos." +
            (s.groqRequests()?.let { (left, limit) -> " Te quedan $left de $limit pedidos." } ?: "") +
            "\nEl cupo gratis lo fija Groq y puede cambiar. Si se termina, Cuni sigue sola con Cloudflare o con el teléfono." +
            (s.lastGroqError?.let { "\nÚltimo aviso: $it" } ?: ""),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun MainActivity.SettingsScreen() {
    val s = graph.settings
    val scope = rememberCoroutineScope()
    var retention by remember { mutableStateOf(s.retention) }
    var consent by remember { mutableStateOf(s.consentMode) }
    var charging by remember { mutableStateOf(s.processOnlyWhileCharging) }
    var llm by remember { mutableStateOf(s.llmExperimentalOverride) }
    var askKeep by remember { mutableStateOf(s.askToKeepAudio) }
    var manualHome by remember { mutableStateOf(s.manualAtHome) }
    var enrollProgress by remember { mutableStateOf<Float?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var purgeName by remember { mutableStateOf("") }
    var confirmPurge by remember { mutableStateOf<PersonEntity?>(null) }
    var confirm24h by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var engine by remember { mutableStateOf(s.sttEngine) }
    var cfAccount by remember { mutableStateOf(s.cloudflareAccountId) }
    var cfToken by remember { mutableStateOf("") }
    var cfStatus by remember { mutableStateOf<String?>(null) }
    var cfTesting by remember { mutableStateOf(false) }
    val hasToken = remember(cfStatus) { graph.secrets.has(com.memoriaos.stt.SttFactory.TOKEN_KEY) }
    var window by remember { mutableStateOf(s.ownerWindowMin) }
    var autoCal by remember { mutableStateOf(s.autoCalendar) }
    var speakConfirm by remember { mutableStateOf(s.speakConfirmations) }
    var alarmMode by remember { mutableStateOf(s.alarmReminders) }
    var webOn by remember { mutableStateOf(s.webAnswers) }
    var wakeOn by remember { mutableStateOf(s.requireWakeWord) }
    var briefMin by remember { mutableStateOf(s.morningBriefMinute) }
    var fullScreenOk by remember { mutableStateOf(com.memoriaos.work.AlarmRingService.fullScreenAllowed(this)) }
    androidx.compose.runtime.LaunchedEffect(Unit) {   // al volver de la pantalla de permisos
        while (true) { kotlinx.coroutines.delay(1_500); fullScreenOk = com.memoriaos.work.AlarmRingService.fullScreenAllowed(this@SettingsScreen) }
    }
    val p = graph.profile
    val enrolled = graph.models.ownerAnchor.exists()

    val retentionLabels = listOf(
        RetentionPolicy.KEEP_RAW_7_DAYS to "7 días (recomendado)",
        RetentionPolicy.DELETE_RAW_AFTER_TRANSCRIBE to "Borrar al transcribir",
        RetentionPolicy.KEEP_RAW_UNTIL_MANUAL_DELETE to "Hasta que lo borre",
    )
    val consentLabels = listOf(
        ConsentMode.VISIBLE_INDICATOR to "Indicador visible",
        ConsentMode.ANNOUNCE_ON_CONVERSATION to "Avisar en voz al empezar",
        ConsentMode.OWNER_ONLY to "Guardar sólo mi voz",
    )
    val importLauncher = registerForActivityResultOnce(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) scope.launch {
            val res = withContext(Dispatchers.IO) { uris.map { graph.models.importFrom(it) } }
            msg = "Importados: ${res.filterNotNull().joinToString().ifBlank { "ninguno" }}"
        }
    }

    LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 32.dp)) {
        item {
            ScreenHeader("Ajustes")
            CheckupCard()
            Spacer(Modifier.height(12.dp))
            MCard(onClick = { showGuide.value = true }, color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(res = R.drawable.ic_wave, tint = MaterialTheme.colorScheme.secondary)
                    androidx.compose.foundation.layout.Spacer(Modifier.padding(start = 14.dp))
                    Column {
                        Text("Guía de uso", style = MaterialTheme.typography.titleSmall)
                        Text("Todo lo que hace Cuni, con ejemplos", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        msg?.let { m -> item { MCard(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)) { Text(m) }; Spacer(Modifier.height(8.dp)) } }

        item {
            SectionLabel("Tu nombre")
            var myName by remember { mutableStateOf(graph.settings.ownerName) }
            MCard {
                Text("Cuni te llama por tu nombre y lo usa en tus charlas.", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(myName, { myName = it; graph.settings.ownerName = it; graph.settings.ownerNameAsked = true },
                    Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true, label = { Text("¿Cómo te llamás?") })
            }
        }
        item {
            SectionLabel("Tu voz")
            var learnedVoices by remember { mutableStateOf(graph.voices.voices) }
            var forgetVoices by remember { mutableStateOf(false) }
            if (forgetVoices) AlertDialog(onDismissRequest = { forgetVoices = false }, title = { Text("¿Olvidar las voces?") },
                text = { Text("Cuni olvida lo que le enseñaste con «¿Quién era?». Tu voz registrada y tus charlas quedan.") },
                confirmButton = { TextButton(onClick = { graph.voices.forgetAll(); learnedVoices = emptyList(); forgetVoices = false }) { Text("Olvidar") } },
                dismissButton = { TextButton(onClick = { forgetVoices = false }) { Text("Cancelar") } })
            SettingGroup {
                SettingRow("Voces que aprendí", if (learnedVoices.isEmpty()) "Todavía ninguna. En Charlas, tocá «¿Quién era?» y elegí"
                    else learnedVoices.groupBy { it.kind }.entries.joinToString(" · ") { (k, v) -> when (k) {
                        com.memoriaos.audio.VoiceKind.ME -> "vos (${v.sumOf { it.count }})"; com.memoriaos.audio.VoiceKind.TV -> "tele (${v.sumOf { it.count }})"
                        else -> v.map { it.name.ifBlank { "otra persona" } }.distinct().joinToString() } } + ". Tocá para olvidarlas",
                    res = R.drawable.ic_mic, onClick = if (learnedVoices.isEmpty()) null else ({ forgetVoices = true }))
                Divider()
                SettingRow(if (enrolled) "Voz registrada" else "Registrar mi voz",
                    if (enrolled) "Volvé a grabarla si cambió tu voz o si no te reconoce bien" else "45 segundos. Necesario para empezar a escuchar",
                    res = R.drawable.ic_mic,
                    onClick = if (enrollProgress == null) ({
                        requestBasePermissions()
                        enrollProgress = 0f
                        scope.launch {
                            msg = EnrollmentRecorder.enroll(this@SettingsScreen) { enrollProgress = it }
                                .fold({ "Voz registrada. Umbral calibrado: ${"%.2f".format(it)}" }, { "No se pudo: ${it.message}" })
                            enrollProgress = null
                        }
                    }) else null,
                    trailing = { if (enrolled && enrollProgress == null) Pill("Listo", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer) })
                enrollProgress?.let {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        Text(EnrollmentRecorder.READING_TEXT, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        item {
            SectionLabel("Transcripción")
            SettingGroup {
                SettingRow("En el teléfono", "Privado y sin internet. Más lento y menos preciso", res = R.drawable.ic_shield,
                    onClick = { engine = "LOCAL"; s.sttEngine = "LOCAL" },
                    trailing = { RadioButton(engine == "LOCAL", { engine = "LOCAL"; s.sttEngine = "LOCAL" }) })
                Divider()
                SettingRow("Por internet (gratis, con tus cuentas)", "Rápido y mucho más preciso. Usa Groq; si no puede, Cloudflare; y si no, el teléfono",
                    res = R.drawable.ic_wave,
                    onClick = { engine = "CLOUD"; s.sttEngine = "CLOUD" },
                    trailing = { RadioButton(engine == "CLOUD", { engine = "CLOUD"; s.sttEngine = "CLOUD" }) })
                if (engine == "CLOUD") { Divider(); GroqSettings(); Divider() }
                if (engine == "CLOUD") Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("2. Cloudflare (respaldo)", style = MaterialTheme.typography.titleSmall)
                    Text("Cómo conseguir tus datos (5 minutos, sin tarjeta):\n" +
                        "1. Creá una cuenta gratis en dash.cloudflare.com\n" +
                        "2. Copiá tu Account ID (aparece en la página de inicio de tu cuenta o en Workers AI)\n" +
                        "3. Perfil → API Tokens → Create Token: usá la plantilla de Workers AI, o uno personalizado con permiso Workers AI\n" +
                        "4. Pegá los dos datos acá abajo",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(cfAccount, { cfAccount = it.trim() }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Account ID") })
                    OutlinedTextField(cfToken, { cfToken = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(if (hasToken) "API Token (ya guardado; pegá otro para cambiarlo)" else "API Token") },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                    androidx.compose.material3.Button(enabled = !cfTesting && cfAccount.isNotBlank() && (cfToken.isNotBlank() || hasToken), onClick = {
                        s.cloudflareAccountId = cfAccount
                        if (cfToken.isNotBlank()) graph.secrets.put(com.memoriaos.stt.SttFactory.TOKEN_KEY, cfToken)
                        cfToken = ""; cfTesting = true; cfStatus = "Probando…"
                        scope.launch {
                            val token = graph.secrets.get(com.memoriaos.stt.SttFactory.TOKEN_KEY).orEmpty()
                            cfStatus = runCatching {
                                // 1 s de silencio: si Cloudflare responde bien, la clave y la cuenta son correctas.
                                com.memoriaos.stt.CloudflareStt(cfAccount, token).transcribe(FloatArray(16_000))
                                s.lastCloudError = null
                                if (graph.secrets.has(com.memoriaos.stt.SttFactory.GROQ_KEY)) "✓ Conexión correcta. Cloudflare queda de respaldo de Groq."
                                    else "✓ Conexión correcta. Desde ahora tus charlas se transcriben con Cloudflare."
                            }.getOrElse { "✗ ${it.message}" }
                            cfTesting = false
                        }
                    }) { Text("Guardar y probar") }
                    cfStatus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    val used = s.cloudMinutesToday()
                    Text("Hoy usaste ${"%.1f".format(used)} de ~214 minutos gratis." + (s.lastCloudError?.let { "\nÚltimo aviso: $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        item {
            SectionLabel("Inteligencia artificial")
            var gemKey by remember { mutableStateOf("") }
            var gemStatus by remember { mutableStateOf<String?>(null) }
            var gemTesting by remember { mutableStateOf(false) }
            val hasGem = remember(gemStatus) { graph.secrets.has(com.memoriaos.query.Gemini.KEY) }
            SettingGroup {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Gemini de Google (gratis): Cuni lo usa primero y, si se queda sin cupo, usa Cloudflare.",
                        style = MaterialTheme.typography.bodyMedium)
                    Text("Cómo conseguir tu clave (2 minutos, sin tarjeta):\n" +
                        "1. Entrá a aistudio.google.com con tu cuenta de Google\n" +
                        "2. Tocá «Get API key» → «Create API key»\n" +
                        "3. Copiala y pegala acá abajo (no la mandes por chat ni WhatsApp)\n\n" +
                        "Privacidad: en el plan gratis Google puede usar lo que se le manda para mejorar sus productos. " +
                        "Cuni sólo manda tu pregunta y los pedacitos de tus charlas necesarios para contestarla; nunca audios ni tu memoria completa.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(gemKey, { gemKey = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(if (hasGem) "Clave de Gemini (ya guardada; pegá otra para cambiarla)" else "Clave de Gemini") },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        androidx.compose.material3.Button(enabled = !gemTesting && (gemKey.isNotBlank() || hasGem), onClick = {
                            if (gemKey.isNotBlank()) com.memoriaos.query.Gemini.setKey(this@SettingsScreen, gemKey)
                            gemKey = ""; gemTesting = true; gemStatus = "Probando…"
                            scope.launch {
                                val r = com.memoriaos.query.Gemini.generate(this@SettingsScreen, "Respondé sólo: Hola.", listOf("user" to "Hola"), 20)
                                gemStatus = if (r != null) "✓ Gemini funciona. Desde ahora Cuni le pregunta primero a Gemini."
                                    else "✗ ${com.memoriaos.query.Gemini.lastError ?: "No respondió. Revisá la clave y la conexión."}"
                                gemTesting = false
                            }
                        }) { Text("Guardar y probar") }
                        if (hasGem) androidx.compose.material3.OutlinedButton(onClick = {
                            com.memoriaos.query.Gemini.setKey(this@SettingsScreen, null); gemStatus = "Clave de Gemini borrada. Cuni usa sólo Cloudflare."
                        }) { Text("Quitar") }
                    }
                    gemStatus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    val cfQuota = com.memoriaos.query.GeneralAnswer.cloudflareOutOfQuota()
                    Text((if (hasGem) "Gemini: cargada" + (com.memoriaos.query.Gemini.lastError?.let { " · $it" } ?: "") else "Gemini: sin cargar") +
                        "\nCloudflare: " + (if (s.cloudflareAccountId.isBlank()) "sin cargar" else if (cfQuota) "cupo de hoy agotado (vuelve a las 21 hs)" else "lista"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        item {
            SectionLabel("Privacidad")
            var bg by remember { mutableStateOf(s.rememberBackground) }
            var auto by remember { mutableStateOf(s.autoRecord) }
            SettingGroup {
                SettingRow("Grabar todas las charlas sola", if (auto) "Prendido: guarda sola todas tus charlas. Gasta más batería y puede guardar cosas de más."
                    else "Apagado: siempre atenta a «Cuni», pero graba sólo si se lo pedís: «Cuni, grabá esta charla».",
                    res = R.drawable.ic_forum, trailing = { Switch(auto, { auto = it; s.autoRecord = it; com.memoriaos.service.MemoryForegroundService.refresh() }) })
                Divider()
                if (auto) {
                SettingRow("Recordar tele, videos y música", "Queda sólo el texto, aparte de tus charlas. Usa Wi-Fi y hasta ${com.memoriaos.work.MediaMemory.DAY_MIN} min por día, para no gastar el cupo de tus charlas",
                    res = R.drawable.ic_wave, trailing = { Switch(bg, { bg = it; s.rememberBackground = it }) })
                Divider()
                }
                SettingRow("Conservar el audio", retentionLabels.first { it.first == retention }.second, vector = Icons.Outlined.Lock, onClick = { dialog = "retention" })
                Divider()
                SettingRow("Preguntarme por cada charla", "«¿Conservás el audio de la charla con…?»", vector = Icons.Outlined.Notifications,
                    trailing = { Switch(askKeep, { askKeep = it; s.askToKeepAudio = it }) })
                Divider()
                SettingRow("Otras personas", consentLabels.first { it.first == consent }.second, res = R.drawable.ic_forum, onClick = { dialog = "consent" })
                Divider()
                SettingRow("Seguir guardando voces ajenas", "Hasta $window min después de que hablaste. Más tiempo = menos cortes, algo más de riesgo de TV",
                    vector = Icons.Outlined.Settings, onClick = { dialog = "window" })
            }
            Text("La transcripción siempre queda para consultar, aunque se borre el audio.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 8.dp))
        }

        item {
            SectionLabel("Lugares")
            SettingGroup {
                SettingRow("Este Wi-Fi es mi casa", "En casa se refuerza el filtro anti-TV", vector = Icons.Outlined.Home, onClick = {
                    val h = s.lastSeenWifiHash
                    if (h != null) { s.homeWifiHash = h; msg = "Listo: este Wi-Fi quedó marcado como tu casa." }
                    else { permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)); msg = "Dá permiso de ubicación (sólo para leer el nombre del Wi-Fi) y volvé a tocar." }
                })
                Divider()
                SettingRow("Ubicación manual", when (manualHome) { true -> "En casa"; false -> "Afuera"; null -> "Automática" }, vector = Icons.Outlined.Settings,
                    onClick = { manualHome = when (manualHome) { null -> true; true -> false; false -> null }; s.manualAtHome = manualHome })
            }
        }

        item {
            SectionLabel("Segundo cerebro")
            SettingGroup {
                SettingRow("Calendario automático", "Agenda solo lo que tiene día y hora claros, en un calendario aparte “Cuni”",
                    vector = Icons.Outlined.DateRange, trailing = {
                        Switch(autoCal, { on ->
                            if (on) permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
                            autoCal = on; s.autoCalendar = on
                        })
                    })
                Divider()
                SettingRow("Órdenes sólo con «Cuni, …»", if (wakeOn) "«Recordame…» dicho en una charla no se anota: sólo si empezás con «Cuni»"
                    else "También toma «Recordame…» sin el nombre (puede anotar cosas dichas en una charla)", res = R.drawable.ic_mic,
                    trailing = { Switch(wakeOn, { wakeOn = it; s.requireWakeWord = it }) })
                Divider()
                SettingRow("Tu día, cada mañana", if (briefMin < 0) "Apagado" else "A las %d:%02d: hora, clima, rutinas, pendientes y a quién ves".format(briefMin / 60, briefMin % 60),
                    res = R.drawable.ic_wave)
                androidx.compose.foundation.lazy.LazyRow(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(listOf(-1, 390, 420, 450, 480, 510, 540)) { m ->
                        androidx.compose.material3.FilterChip(selected = briefMin == m, onClick = {
                            briefMin = m; s.morningBriefMinute = m; com.memoriaos.work.MorningBriefing.schedule(this@SettingsScreen)
                        }, label = { Text(if (m < 0) "No" else "%d:%02d".format(m / 60, m % 60)) })
                    }
                }
                Divider()
                SettingRow("Recordatorios como alarma", if (alarmMode) "Suena como el despertador (aunque esté en silencio), enciende la pantalla con el motivo y lo dice en voz alta"
                    else "Sólo una notificación a la hora", res = R.drawable.ic_wave,
                    trailing = { Switch(alarmMode, { alarmMode = it; s.alarmReminders = it }) })
                if (alarmMode && !fullScreenOk) {
                    SettingRow("Permitir que encienda la pantalla", "Android pide tu permiso para mostrar la alarma a pantalla completa. Sin él igual suena, pero la pantalla no se enciende.",
                        vector = Icons.Outlined.Warning, onClick = { runCatching { startActivity(com.memoriaos.work.AlarmRingService.fullScreenSettingsIntent(this@SettingsScreen)) } })
                }
                Divider()
                SettingRow("Preguntas de cultura general", if (webOn) "«Cuni, ¿qué edad tiene…?» se busca en Wikipedia. Sólo sale la pregunta: nunca tus charlas."
                    else "Apagado: sólo respondo sobre tu memoria, sin internet", vector = Icons.Outlined.Search,
                    trailing = { Switch(webOn, { webOn = it; s.webAnswers = it }) })
                Divider()
                SettingRow("Confirmar recordatorios en voz alta", "Además de la notificación: «Listo, te lo recuerdo mañana a las 10»",
                    res = R.drawable.ic_mic, trailing = { Switch(speakConfirm, { speakConfirm = it; s.speakConfirmations = it }) })
                Divider()
                SettingRow("Agregar “Nota rápida” al panel", "Un toque desde el panel de ajustes rápidos", res = R.drawable.ic_mic, onClick = { addQuickTile() })
                Divider()
                SettingRow("Avisarme antes de ver a alguien", "Lee tu calendario local y te recuerda lo que quedó pendiente", vector = Icons.Outlined.DateRange,
                    onClick = { permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR)) })
                Divider()
                SettingRow("Procesar ahora", "Transcribe las charlas pendientes sin esperar a que cargues", vector = Icons.Outlined.Refresh, onClick = {
                    scope.launch {
                        val pending = graph.db.episodes().pendingProcessing()
                        pending.forEach { ProcessEpisodeWorker.enqueueNow(this@SettingsScreen, it.id) }
                        msg = if (pending.isEmpty()) "No hay charlas pendientes." else "Procesando ${pending.size} charla(s)."
                    }
                })
            }
        }

        item {
            SectionLabel("Cuidado")
            var tName by remember { mutableStateOf(s.trustedName) }
            var tPhone by remember { mutableStateOf(s.trustedPhone) }
            var readAloud by remember { mutableStateOf(s.readMessagesAloud) }
            var alerts by remember { mutableStateOf(s.familyAlerts) }
            var quietH by remember { mutableStateOf(s.quietAlertHour) }
            fun ask(vararg perms: String) = androidx.core.app.ActivityCompat.requestPermissions(this@SettingsScreen, arrayOf(*perms), 4711)
            MCard {
                Text("Persona de confianza", style = MaterialTheme.typography.titleSmall)
                Text("«Cuni, ayuda» o «Cuni, llamá a mi hija» la llama, después de preguntarte. Si pediste ayuda y no contestás en unos segundos, la llama igual. Los avisos van a ella.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(tName, { tName = it; s.trustedName = it }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true, label = { Text("Nombre (ej.: Laura, mi hija)") })
                OutlinedTextField(tPhone, { tPhone = it; s.trustedPhone = it }, Modifier.fillMaxWidth().padding(top = 4.dp), singleLine = true, label = { Text("Teléfono") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Phone))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = tName.isNotBlank(), onClick = {
                        ask(android.Manifest.permission.READ_CONTACTS)
                        com.memoriaos.work.MessageComposer.lookup(this@SettingsScreen, tName.split(',').first().trim())?.phone?.let { tPhone = it; s.trustedPhone = it }
                            ?: toast("No la encontré en tus contactos: escribí el número.")
                    }) { Text("Buscar en contactos") }
                    TextButton(onClick = { ask(android.Manifest.permission.CALL_PHONE) }) { Text("Permitir llamar") }
                }
            }
            Spacer(Modifier.height(8.dp))
            var sos by remember { mutableStateOf(s.sosMessage) }
            var info by remember { mutableStateOf(s.sosInfo) }
            var preview by remember { mutableStateOf<String?>(null) }
            var sending by remember { mutableStateOf(false) }
            val sosScope = rememberCoroutineScope()
            MCard(padding = 0.dp) {
                SettingRow("En una ayuda, mandarle dónde estoy", "Además de llamarla, le manda un SMS con tu nombre, la hora, la dirección, el mapa y los datos de abajo. Le llega aunque no pueda atender, y no necesita internet. Si te movés, le manda el nuevo lugar cada 5 minutos durante media hora («Cuni, estoy bien» lo corta).",
                    res = R.drawable.ic_shield, trailing = { Switch(sos, { sos = it; s.sosMessage = it }) })
                if (sos) Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
                    OutlinedTextField(info, { info = it.take(300); s.sosInfo = info }, Modifier.fillMaxWidth(), minLines = 2, label = { Text("Datos para quien te ayude") },
                        placeholder = { Text("Domicilio, obra social, alergias, otro contacto…") })
                    val smsOk = androidx.core.content.ContextCompat.checkSelfPermission(this@SettingsScreen, android.Manifest.permission.SEND_SMS) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    val placeOk = androidx.core.content.ContextCompat.checkSelfPermission(this@SettingsScreen, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    Button(onClick = {
                        ask(android.Manifest.permission.SEND_SMS, android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text(if (smsOk && placeOk) "Permisos listos" else "Permitir SMS y ubicación") }
                    androidx.compose.material3.OutlinedButton(enabled = !sending, onClick = {
                        sending = true
                        // Con el permiso recién dado, la escucha pasa a poder ubicarte con la pantalla bloqueada.
                        if (com.memoriaos.service.MemoryForegroundService.ui.value.running) com.memoriaos.service.MemoryForegroundService.start(this@SettingsScreen)
                        sosScope.launch { preview = com.memoriaos.work.Sos.preview(this@SettingsScreen, false); sending = false }
                    }, modifier = Modifier.fillMaxWidth()) { Text(if (sending) "Buscando dónde estás…" else "Ver el mensaje") }
                }
            }
            preview?.let { text ->
                androidx.compose.material3.AlertDialog(onDismissRequest = { preview = null }, title = { Text("Así le llegaría") }, text = { Text(text) },
                    confirmButton = { TextButton(onClick = {
                        preview = null
                        if (tPhone.isBlank()) toast("Primero cargá el teléfono de tu persona de confianza.")
                        else sosScope.launch { toast(if (com.memoriaos.work.Sos.sendTest(this@SettingsScreen)) "Le mandé una prueba a ${s.trustedName}." else "No salió. Revisá el permiso de SMS, la señal y el crédito.") }
                    }) { Text("Mandarle una prueba") } },
                    dismissButton = { TextButton(onClick = { preview = null }) { Text("Cerrar") } })
            }
            Spacer(Modifier.height(8.dp))
            MCard(padding = 0.dp) {
                SettingRow("Leer los mensajes en voz alta", "«Te escribió Laura por WhatsApp: …». De 8 a 22 h. Necesita «Guardar mensajes» activo.",
                    res = R.drawable.ic_forum, trailing = { Switch(readAloud, { readAloud = it; s.readMessagesAloud = it }) })
                Divider()
                SettingRow("Avisar a mi persona de confianza", "Por SMS, sólo si no confirmás una pastilla 1 h después de la alarma, o si no te escucho en todo el día. " +
                    "Antes te pregunto en voz alta y espero 15 min: con «Cuni, estoy bien» no aviso.", res = R.drawable.ic_shield,
                    trailing = { Switch(alerts, { on ->
                        if (on && tPhone.isBlank()) { toast("Primero cargá el teléfono de tu persona de confianza."); return@Switch }
                        alerts = on; s.familyAlerts = on
                        if (on) { ask(android.Manifest.permission.SEND_SMS); com.memoriaos.work.FamilyAlert.schedule(this@SettingsScreen) }
                    }) })
                if (alerts) {
                    Divider()
                    Column(Modifier.padding(16.dp)) {
                        Text("Si no te escuché en todo el día, avisar a las:", style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(12, 14, 17, -1).forEach { h ->
                                androidx.compose.material3.FilterChip(selected = quietH == h, onClick = { quietH = h; s.quietAlertHour = h },
                                    label = { Text(if (h < 0) "Nunca" else "$h h") })
                            }
                        }
                        TextButton(onClick = {
                            val ok = com.memoriaos.work.FamilyAlert.sendSms(this@SettingsScreen, s.trustedPhone,
                                "Mensaje de prueba de Cuni: si ${s.ownerName.ifBlank { "la persona" }} no confirma una pastilla o no la escucho en el día, te aviso por acá.")
                            toast(if (ok) "Le mandé un SMS de prueba a ${s.trustedName}." else "Falta el permiso de SMS.")
                            if (!ok) ask(android.Manifest.permission.SEND_SMS)
                        }) { Text("Enviar un SMS de prueba") }
                    }
                }
            }
        }
        item {
            SectionLabel("WhatsApp y mails")
            var listening by remember { mutableStateOf(com.memoriaos.work.MessageIngest.listenerEnabled(this@SettingsScreen)) }
            var wa by remember { mutableStateOf(s.saveWhatsApp) }
            var mail by remember { mutableStateOf(s.saveMail) }
            var tree by remember { mutableStateOf(s.voiceNotesTree) }
            androidx.compose.runtime.LaunchedEffect(Unit) {   // al volver de Ajustes de Android
                while (true) { kotlinx.coroutines.delay(1_500); listening = com.memoriaos.work.MessageIngest.listenerEnabled(this@SettingsScreen); tree = s.voiceNotesTree }
            }
            MCard(padding = 0.dp) {
                SettingRow("Guardar mensajes", if (listening) "Activo: guardo lo que te llega por WhatsApp y mail (sólo esas apps; el resto se descarta)"
                    else "Tocá y activá «Cuni» en «Acceso a notificaciones». Es la única forma que da Android.",
                    vector = Icons.Outlined.Warning.takeIf { !listening }, res = if (listening) R.drawable.ic_forum else null,
                    onClick = { runCatching { startActivity(com.memoriaos.work.MessageIngest.listenerSettingsIntent(this@SettingsScreen)) } })
                Divider()
                SettingRow("WhatsApp", "Mensajes y audios recibidos, con quién y cuándo", res = R.drawable.ic_forum,
                    trailing = { Switch(wa, { wa = it; s.saveWhatsApp = it }) })
                Divider()
                SettingRow("Mails", "Remitente, asunto y el texto que muestra la notificación (Gmail, Outlook…)", res = R.drawable.ic_send,
                    trailing = { Switch(mail, { mail = it; s.saveMail = it }) })
                Divider()
                SettingRow("Audios de WhatsApp", if (tree != null) "Conectado: transcribo los audios nuevos y sé de quién es cada uno"
                    else "Tocá y elegí la carpeta «WhatsApp Voice Notes» → «Usar esta carpeta». Sólo lectura.",
                    res = R.drawable.ic_mic, onClick = { runCatching { voiceTreePicker.launch(com.memoriaos.work.MessageIngest.voiceFolderPickerUri()) } })
                Divider()
                SettingRow("Importar un chat completo", "En WhatsApp abrí el chat → ⋮ → Más → Exportar chat → Cuni. Trae tus mensajes y los del otro, y transcribe los audios.",
                    res = R.drawable.ic_shield)
            }
        }
        item {
            SectionLabel("Lo que escuché (órdenes)")
            val heard by com.memoriaos.service.CommandLog.entries.collectAsState()
            // Qué reconocedor entiende tus órdenes: el de Google del teléfono (lo mejor) o Whisper.
            var gState by remember { mutableStateOf(com.memoriaos.stt.GoogleStt.state) }
            val gScope = rememberCoroutineScope()
            LaunchedEffect(Unit) { gState = com.memoriaos.stt.GoogleStt.prepare(this@SettingsScreen) }
            MCard {
                Text(when (gState) {
                    com.memoriaos.stt.GoogleStt.State.READY -> "✅ Tus órdenes las entiende el reconocedor de Google del teléfono, sin internet (${com.memoriaos.stt.GoogleStt.language})."
                    com.memoriaos.stt.GoogleStt.State.NEEDS_DOWNLOAD -> "⚠️ Falta bajar el castellano para el reconocedor de Google. Con eso Cuni te entiende mucho mejor."
                    com.memoriaos.stt.GoogleStt.State.UNAVAILABLE -> "Este teléfono no tiene el reconocedor de Google sin internet (necesita Android 13 o más). Cuni usa su propio reconocedor" +
                        (if (s.cloudflareAccountId.isNotBlank()) " y Cloudflare para afinar las órdenes." else "; cargá Cloudflare para que entienda mejor las órdenes.")
                    else -> "Revisando el reconocedor de voz…"
                }, style = MaterialTheme.typography.bodyMedium)
                if (gState == com.memoriaos.stt.GoogleStt.State.NEEDS_DOWNLOAD) Button(onClick = {
                    gScope.launch {
                        com.memoriaos.stt.GoogleStt.downloadLanguage(this@SettingsScreen)
                        toast("Se está bajando el castellano. Tarda unos minutos con Wi-Fi.")
                    }
                }, modifier = Modifier.padding(top = 8.dp)) { Text("Bajar el castellano") }
            }
            Spacer(Modifier.height(8.dp))
            var brain by remember { mutableStateOf(s.aiBrain) }
            val cfOk = com.memoriaos.query.GeneralAnswer.cloudflareReady(this@SettingsScreen) || com.memoriaos.query.Gemini.ready(this@SettingsScreen)
            MCard(padding = 0.dp) {
                SettingRow("Cerebro de IA (como el asistente de Google)",
                    if (!cfOk) "Falta cargar tu clave de Gemini (en Inteligencia artificial) o tu cuenta de Cloudflare. Sin eso Cuni sólo entiende frases fijas."
                    else "Entiende cualquier pedido dicho a tu manera y responde con tus charlas. Viajan a Gemini o a Cloudflare sólo tu frase y los fragmentos relacionados. Sin internet, te avisa.",
                    res = R.drawable.ic_shield, trailing = { Switch(brain && cfOk, { brain = it; s.aiBrain = it }, enabled = cfOk) })
            }
            Spacer(Modifier.height(8.dp))
            // Qué se guardó y qué se descartó (para entender si una charla quedó incompleta).
            val svc by com.memoriaos.service.MemoryForegroundService.ui.collectAsState()
            svc.stats?.let { st ->
                MCard {
                    Text("Desde que empezó a escuchar", style = MaterialTheme.typography.titleSmall)
                    Text("Frases guardadas: ${st.keptSegments}\n" +
                        "Descartadas por ser tele o video de fondo: ${st.droppedTv + st.droppedLoudspeaker}\n" +
                        "Descartadas por sonar en este celular: ${st.droppedPhone}\n" +
                        "Descartadas por música: ${st.droppedMusic}\n" +
                        "Voces ajenas sin vos cerca: ${st.droppedNoOwner + st.droppedOwnerOnly}\n" +
                        "Parecido de la última frase con tu voz: ${(st.lastOwnerSim * 100).toInt()}% (sos vos desde ${(st.ownerThreshold * 100).toInt()}%)" +
                        if (st.tvOn) "\nAhora hay una tele o un video de fondo: estoy más estricta" else "",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
            }
            MCard {
                if (heard.isEmpty()) Text("Todavía nada en los últimos 30 minutos. Decí, por ejemplo, «Cuni, ¿qué hora es?» con la escucha activa y acá vas a ver qué entendí y cuánto tardé.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                heard.forEachIndexed { i, e ->
                    if (i > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("es", "AR")).format(java.util.Date(e.at))
                    Text("$time · «${e.text}»", style = MaterialTheme.typography.bodyMedium)
                    Text(e.outcome, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    e.answer?.let { Text("Respondí: $it", style = MaterialTheme.typography.bodySmall) }
                    val secs = { ms: Long -> "%.1f s".format(java.util.Locale("es", "AR"), ms / 1000.0) }
                    e.totalMs?.let { t -> Text("Tardé ${secs(e.waitMs + t)} en total", style = MaterialTheme.typography.titleSmall) }
                    Text("Esperé que termines: ${secs(e.waitMs)} · te entendí en ${secs(e.sttMs)}" +
                        (e.totalMs?.let { " · busqué la respuesta en ${secs((it - e.sttMs).coerceAtLeast(0))}" + (e.source?.let { x -> " (con $x)" } ?: "") } ?: "") +
                        " · voz ${(e.sim * 100).toInt()}%" + (if (e.trusted) " (tuya)" else " (dudosa)"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            SectionLabel("Rendimiento")
            SettingGroup {
                SettingRow("Transcribir sólo cargando", "Cuida la batería y la temperatura", res = R.drawable.ic_wave,
                    trailing = { Switch(charging, { charging = it; s.processOnlyWhileCharging = it }) })
                Divider()
                SettingRow("IA local en equipos de 6 GB", "Experimental: resúmenes más ricos, más consumo", vector = Icons.Outlined.Star,
                    trailing = { Switch(llm, { llm = it; s.llmExperimentalOverride = it }) })
                Divider()
                SettingRow("Que Android no cierre Cuni", "Excluir de la optimización de batería", vector = Icons.Outlined.Settings, onClick = {
                    val pm = getSystemService(PowerManager::class.java)
                    if (!pm.isIgnoringBatteryOptimizations(packageName))
                        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    else msg = "Ya está excluida de la optimización de batería."
                })
            }
        }

        item {
            SectionLabel("Borrado")
            SettingGroup {
                Column(Modifier.padding(16.dp)) {
                    OutlinedTextField(purgeName, { purgeName = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Nombre de la persona") })
                    TextButton(onClick = {
                        scope.launch {
                            confirmPurge = graph.queryEngine.resolvePerson(purgeName).singleOrNull()
                            if (confirmPurge == null) msg = "No encontré una única persona con ese nombre."
                        }
                    }) { Text("Borrar todo lo de esta persona", color = MaterialTheme.colorScheme.error) }
                }
                Divider()
                SettingRow("Borrar las últimas 24 horas", "Charlas, transcripciones y audio", vector = Icons.Outlined.Delete, onClick = { confirm24h = true })
            }
        }

        item {
            SectionLabel("Acerca de")
            SettingGroup {
                SettingRow("Diagnóstico", "Equipo ${p.tier.name.lowercase()} · ${"%.1f".format(p.totalRamBytes / 1e9)} GB de RAM", vector = Icons.Outlined.Info,
                    onClick = { showDiag = !showDiag },
                    trailing = { Icon(if (showDiag) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null) })
                if (showDiag) Column(Modifier.padding(start = 66.dp, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    graph.models.status().forEach { (n, ok) ->
                        Text("${if (ok) "●" else "○"}  $n", style = MaterialTheme.typography.bodySmall,
                            color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) { Text("Reemplazar o agregar modelos") }
                }
            }
            Spacer(Modifier.height(16.dp))
            val version = remember { runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?" }
            Text("Cuni $version · " + if (engine == "CLOUD") "Transcripción con tu cuenta de Cloudflare" else "Todo se procesa en tu teléfono", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(start = 4.dp))
        }
    }

    when (dialog) {
        "retention" -> ChoiceDialog("Conservar el audio", retentionLabels, retention, { retention = it; s.retention = it }) { dialog = null }
        "consent" -> ChoiceDialog("Voces de otras personas", consentLabels, consent, { consent = it; s.consentMode = it }) { dialog = null }
        "window" -> ChoiceDialog("Seguir guardando voces ajenas", listOf(1 to "1 minuto (más estricto con la TV)", 2 to "2 minutos (recomendado)", 5 to "5 minutos (casi no corta)"),
            window, { window = it; s.ownerWindowMin = it }) { dialog = null }
    }
    confirmPurge?.let { person ->
        AlertDialog(onDismissRequest = { confirmPurge = null }, title = { Text("Borrar a ${person.displayName}") },
            text = { Text("Se borran para siempre sus charlas, pendientes, datos y audio. Los recuerdos de la Bóveda se conservan. No se puede deshacer.") },
            confirmButton = { TextButton(onClick = {
                scope.launch { graph.episodes.purgePerson(person.id, includeVault = false); msg = "Se borró todo lo de ${person.displayName}." }
                confirmPurge = null
            }) { Text("Borrar", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmPurge = null }) { Text("Cancelar") } })
    }
    if (confirm24h) AlertDialog(onDismissRequest = { confirm24h = false }, title = { Text("Borrar las últimas 24 horas") },
        text = { Text("Se borran las charlas, transcripciones y audios de las últimas 24 horas. No se puede deshacer.") },
        confirmButton = { TextButton(onClick = {
            scope.launch { val now = System.currentTimeMillis(); graph.episodes.purgeRange(now - 86_400_000L, now); msg = "Se borraron las últimas 24 horas." }
            confirm24h = false
        }) { Text("Borrar", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirm24h = false }) { Text("Cancelar") } })
}
