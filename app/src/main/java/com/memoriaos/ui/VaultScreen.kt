package com.memoriaos.ui

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.memoriaos.R
import com.memoriaos.data.BackupStatus
import com.memoriaos.data.FamilyVaultRepository
import com.memoriaos.graph
import com.memoriaos.service.MemoryForegroundService
import com.memoriaos.ui.theme.Brand
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
internal fun MainActivity.VaultScreen() {
    val items by graph.db.vault().observeAll().collectAsState(initial = emptyList())
    val persons by graph.db.persons().observeAll().collectAsState(initial = emptyList())
    val names = persons.associate { it.id to it.displayName }
    var personName by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var qIdx by remember { mutableStateOf(0) }
    var recording by remember { mutableStateOf<FamilyVaultRepository.Recording?>(null) }
    var elapsed by remember { mutableLongStateOf(0L) }
    var pass by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val questions = FamilyVaultRepository.GUIDED_QUESTIONS
    val question = questions[qIdx % questions.size]

    LaunchedEffect(recording) {
        elapsed = 0L
        while (recording != null) { delay(1000); elapsed++ }
    }

    val exportLauncher = registerForActivityResultOnce(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null) scope.launch {
            status = runCatching { "Respaldo creado: ${graph.vault.exportEncrypted(uri, pass.toCharArray())} recuerdos cifrados." }
                .getOrElse { "No se pudo exportar: ${it.message}" }
        }
    }
    val verifyLauncher = registerForActivityResultOnce(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            status = graph.vault.verifyBackup(uri, pass.toCharArray())
                .fold({ "Respaldo verificado: $it recuerdos íntegros." }, { "La verificación falló: ${it.message}" })
        }
    }

    fun stopAndSave(rec: FamilyVaultRepository.Recording) {
        recording = null
        scope.launch {
            status = runCatching {
                graph.vault.finishRecording(rec, findOrCreatePerson(personName), title, question, listOf("legado"))
                title = ""; "Recuerdo guardado y sellado con SHA-256."
            }.getOrElse { "Error: ${it.message}" }
            MemoryForegroundService.send(this@VaultScreen, MemoryForegroundService.ACTION_UNSUSPEND)
        }
    }

    LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { ScreenHeader("Bóveda familiar", "Voces e historias para guardar para siempre") }
        item {
            var keep by remember { mutableStateOf(graph.settings.alwaysKeepPersons) }
            val kept = persons.filter { it.id in keep }
            MCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(vector = Icons.Outlined.Favorite, tint = MaterialTheme.colorScheme.secondary, size = 38.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Personas que guardo siempre", style = MaterialTheme.typography.titleSmall)
                        Text(if (kept.isEmpty()) "Decí «Ahora vas a escuchar a mamá» y guardo todas sus charlas, con su voz."
                            else "Cuando reconozco su voz, la charla va directo a la Bóveda.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                kept.forEach { p ->
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Avatar(p.displayName, size = 34.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.displayName, style = MaterialTheme.typography.bodyLarge)
                            Text(if (p.voiceEmbeddingRef != null) "Reconozco su voz" else "Aprendo su voz en la próxima charla",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        androidx.compose.material3.Switch(checked = true, onCheckedChange = {
                            graph.settings.alwaysKeepPersons = graph.settings.alwaysKeepPersons - p.id; keep = graph.settings.alwaysKeepPersons
                        })
                    }
                }
                Spacer(Modifier.height(10.dp))
                androidx.compose.material3.FilledTonalButton(onClick = { dialog.value = "persona" }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (kept.isEmpty()) "Guardar a alguien" else "Agregar otra persona")
                }
            }
        }
        item {
            MCard(color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("PREGUNTA PARA HOY", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.weight(1f))
                    IconButton(onClick = { qIdx++ }, enabled = recording == null) { Icon(Icons.Outlined.Refresh, "Otra pregunta") }
                }
                Text("“$question”", style = MaterialTheme.typography.headlineSmall, fontStyle = FontStyle.Italic)
                Spacer(Modifier.height(16.dp))
                OutlinedTextField(personName, { personName = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = recording == null,
                    label = { Text("¿Quién cuenta?") }, placeholder = { Text("Ej: Abuela Marta") })
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = recording == null,
                    label = { Text("Título (opcional)") })
                Spacer(Modifier.height(20.dp))
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    val rec = recording
                    FilledIconButton(
                        enabled = personName.isNotBlank(),
                        onClick = {
                            if (rec != null) stopAndSave(rec) else {
                                requestBasePermissions()
                                MemoryForegroundService.send(this@VaultScreen, MemoryForegroundService.ACTION_SUSPEND)
                                recording = runCatching { graph.vault.startRecording() }.getOrElse { status = "No se pudo grabar: ${it.message}"; null }
                            }
                        },
                        modifier = Modifier.size(84.dp), shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = if (rec != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary),
                    ) { Icon(painterResource(if (rec != null) R.drawable.ic_stop else R.drawable.ic_mic), null, Modifier.size(36.dp)) }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (rec != null) "Grabando  %d:%02d".format(elapsed / 60, elapsed % 60)
                        else if (personName.isBlank()) "Escribí quién cuenta para empezar" else "Tocá para grabar",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (rec != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (rec != null) TextButton(onClick = {
                        graph.vault.cancelRecording(rec); recording = null
                        MemoryForegroundService.send(this@VaultScreen, MemoryForegroundService.ACTION_UNSUSPEND)
                    }) { Text("Descartar grabación") }
                }
            }
        }
        status?.let { s -> item { MCard(color = MaterialTheme.colorScheme.surfaceContainerLow) { Text(s) } } }
        item { SectionLabel("Recuerdos guardados") }
        if (items.isEmpty()) item {
            EmptyState(vector = Icons.Outlined.Favorite, title = "Tu bóveda está vacía",
                body = "Grabá la historia de alguien que querés. Queda en tu teléfono, verificada y lista para respaldar.")
        }
        items(items, key = { it.id }) { v ->
            MCard(padding = 14.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(names[v.personId] ?: "?")
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(v.title, style = MaterialTheme.typography.titleSmall)
                        Text("${names[v.personId] ?: ""} · ${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(v.recordedAt))}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { play(java.io.File(v.audioPath)) }) { Icon(painterResource(R.drawable.ic_wave), "Escuchar") }
                    when (v.backupStatus) {
                        BackupStatus.VERIFIED.name -> Pill("Verificado", Brand.Listening.copy(alpha = 0.15f), Brand.Listening)
                        BackupStatus.EXPORTED.name -> Pill("Respaldado", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                        else -> Pill("Sólo local", MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item {
            SectionLabel("Respaldo cifrado")
            MCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(res = R.drawable.ic_shield, tint = MaterialTheme.colorScheme.tertiary)
                    Spacer(Modifier.width(12.dp))
                    Text("Guardá una copia cifrada en Drive, una tarjeta SD o tu PC. Sin la frase nadie puede abrirla.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(pass, { pass = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Frase de cifrado (mín. 10 caracteres)") },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = pass.length >= 10 && items.isNotEmpty(), onClick = { exportLauncher.launch("memorian-boveda.mosv") }, modifier = Modifier.weight(1f)) { Text("Crear respaldo") }
                    OutlinedButton(enabled = pass.length >= 10, onClick = { verifyLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("Verificar") }
                }
            }
            Box(Modifier.height(8.dp))
        }
    }
}
