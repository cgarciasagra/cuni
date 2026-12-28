package com.memoriaos.ui

import androidx.compose.ui.platform.LocalContext

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.memoriaos.R
import com.memoriaos.data.AudioDecision
import com.memoriaos.graph
import com.memoriaos.nlp.SegmentLine
import com.memoriaos.nlp.SummarySections
import com.memoriaos.nlp.TranscriptLine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val esAR = Locale("es", "AR")

private fun dayLabel(ms: Long): String {
    val c = Calendar.getInstance().apply { timeInMillis = ms }
    val today = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    return when {
        same(c, today) -> "Hoy"
        same(c, yesterday) -> "Ayer"
        else -> SimpleDateFormat("EEEE d 'de' MMMM", esAR).format(Date(ms)).replaceFirstChar { it.uppercase() }
    }
}

private fun hour(ms: Long) = SimpleDateFormat("HH:mm", esAR).format(Date(ms))

@Composable
internal fun MainActivity.EpisodesScreen() {
    val all by graph.db.episodes().observeKept().collectAsState(initial = emptyList())
    var filter by remember { mutableStateOf(0) }
    val episodes = if (filter == 0) all else all.filter { com.memoriaos.work.MediaMemory.category(it).ordinal == filter - 1 }
    val scope = rememberCoroutineScope()
    // Cuni pregunta por una voz que no conoce (pocas veces por día) y aprende con la respuesta.
    var asks by remember { mutableStateOf(0) }
    var question by remember { mutableStateOf<com.memoriaos.work.VoiceTeacher.Question?>(null) }
    var other by remember { mutableStateOf<com.memoriaos.work.VoiceTeacher.Question?>(null) }
    androidx.compose.runtime.LaunchedEffect(asks, all.size) {
        question = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { com.memoriaos.work.VoiceTeacher.question(this@EpisodesScreen) }.getOrNull() }
    }
    other?.let { q -> NameDialog(onDismiss = { other = null }) { name ->
        other = null; question = null
        scope.launch { com.memoriaos.work.VoiceTeacher.answered(this@EpisodesScreen, q); teach(q.episodeId, q.line, false, com.memoriaos.audio.VoiceKind.OTHER, name); asks++ }
    } }
    LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { ScreenHeader("Charlas", if (episodes.isEmpty()) null else "${episodes.size} guardadas") }
        item { LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(listOf("Todo") + com.memoriaos.work.MediaMemory.Category.entries.map { it.label }) { name ->
                val i = if (name == "Todo") 0 else com.memoriaos.work.MediaMemory.Category.entries.indexOfFirst { it.label == name } + 1
                androidx.compose.material3.FilterChip(selected = filter == i, onClick = { filter = i }, label = { Text(name, style = MaterialTheme.typography.titleSmall) })
            }
        } }
        question?.let { q -> item(key = "quien") {
            MCard(color = MaterialTheme.colorScheme.secondaryContainer) {
                Text("¿Quién era?", style = MaterialTheme.typography.titleMedium)
                Text("A las ${hour(q.line.startMs)} escuché: «${q.line.text.take(140)}»", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = 8.dp))
                fun done(kind: com.memoriaos.audio.VoiceKind?, name: String = "") { question = null; scope.launch {
                    com.memoriaos.work.VoiceTeacher.answered(this@EpisodesScreen, q)
                    if (kind != null) teach(q.episodeId, q.line, false, kind, name)
                    asks++
                } }
                @Composable fun Choice(text: String, onClick: () -> Unit) = androidx.compose.material3.Button(onClick = onClick,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).heightIn(min = 52.dp)) { Text(text, style = MaterialTheme.typography.titleMedium) }
                Choice("Era yo") { done(com.memoriaos.audio.VoiceKind.ME) }
                Choice("La tele o un video") { done(com.memoriaos.audio.VoiceKind.TV) }
                Choice("Otra persona") { other = q }
                TextButton(onClick = { done(null) }, modifier = Modifier.fillMaxWidth()) { Text("No sé") }
            }
        } }
        item { ProcessingSection() }
        if (episodes.isEmpty()) item {
            EmptyState(R.drawable.ic_forum, title = "Todavía no hay charlas",
                body = "Cuando converses con alguien, Cuni va a guardar acá el resumen, la transcripción y los pendientes.")
        }
        val groups = episodes.groupBy { dayLabel(it.startedAt) }
        groups.forEach { (day, list) ->
            item(key = "h-$day") { SectionLabel(day, Modifier.padding(top = 4.dp)) }
            items(list, key = { it.id }) { ep ->
                val sec = SummarySections.parse(ep.summaryMd)
                val persons = sec["Personas"].orEmpty()
                val isMsg = ep.sourceType == com.memoriaos.data.SourceType.MESSAGES.name
                val msgApp = if (isMsg) ep.locationBucket.substringBefore(" · ") else null
                val title = if (isMsg) ep.locationBucket.substringAfter(" · ") else persons.joinToString().ifBlank { com.memoriaos.work.MediaMemory.title(ep) }
                val hasAudio = graph.episodes.hasAudio(ep.id)
                MCard(onClick = { openEpisode.value = ep.id }, padding = 14.dp) {
                    Row(verticalAlignment = Alignment.Top) {
                        Avatar(if (isMsg) title else persons.firstOrNull() ?: "?")
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                if (msgApp != null) { Spacer(Modifier.width(6.dp)); Pill(msgApp, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer) }
                                Spacer(Modifier.weight(1f))
                                Text(hour(ep.startedAt), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(sec["Resumen"]?.firstOrNull().orEmpty(), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                when {
                                    !hasAudio -> Pill("Sólo texto", MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.onSurfaceVariant)
                                    ep.audioDecision == AudioDecision.KEEP.name -> Pill("Audio conservado", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                                    else -> Pill("¿Conservar audio?", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                                }
                                sec["Compromisos"]?.size?.takeIf { it > 0 }?.let {
                                    Pill("$it pendiente${if (it > 1) "s" else ""}", MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (hasAudio && ep.audioDecision == AudioDecision.PENDING.name) Row {
                                TextButton(onClick = { scope.launch { graph.episodes.keepAudio(ep.id) } }, contentPadding = PaddingValues(horizontal = 10.dp)) { Text("Conservar", maxLines = 1, softWrap = false) }
                                TextButton(onClick = { scope.launch { graph.episodes.deleteAudio(ep.id) } }, contentPadding = PaddingValues(horizontal = 10.dp)) { Text("Borrar audio", maxLines = 1, softWrap = false) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MainActivity.EpisodeDetail(id: Long) {
    val ep by graph.db.episodes().observeById(id).collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<Pair<String, suspend () -> Unit>?>(null) }
    var menu by remember { mutableStateOf(false) }
    val e = ep ?: return
    val sec = SummarySections.parse(e.summaryMd)
    val myName = graph.settings.ownerName
    // Si en la charla dijeron tu nombre, ese sos vos: no es la otra persona.
    val persons = sec["Personas"].orEmpty().filterNot { com.memoriaos.work.ProcessEpisodeWorker.isOwnerName(it, myName) }
    var claim by remember { mutableStateOf<SegmentLine?>(null) }
    val lines = SegmentLine.fromJson(e.segmentsJson).ifEmpty {
        TranscriptLine.parse(e.transcriptText.orEmpty()).map { SegmentLine(e.startedAt, e.startedAt, it.speaker, it.text, null) }
    }
    val otherLabels = lines.filter { !it.isOwner }.map { it.speaker }.toSet()
    val ownerLabel = LocalContext.current.graph.settings.ownerName.ifBlank { "Vos" }
    fun label(spk: String) = when {
        spk == "Yo" -> ownerLabel
        otherLabels.size == 1 && persons.size == 1 -> persons[0]
        else -> spk
    }
    val dir = graph.episodes.episodeDir(e.id)
    val hasAudio = graph.episodes.hasAudio(e.id)

    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { openEpisode.value = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver") }
                Column(Modifier.weight(1f)) {
                    Text(persons.joinToString().ifBlank { com.memoriaos.work.MediaMemory.title(e) }, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${dayLabel(e.startedAt)} · ${hour(e.startedAt)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "Más") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Borrar charla completa") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) }, onClick = {
                            menu = false
                            confirm = "Se borra la charla entera: audio, transcripción, resumen, pendientes y búsqueda. No se puede deshacer." to
                                suspend { graph.episodes.deleteEpisode(e.id); openEpisode.value = null }
                        })
                    }
                }
            }
        }
        item {
            MCard(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Text("Resumen", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(6.dp))
                Text(sec["Resumen"]?.joinToString(" ").orEmpty().ifBlank { "Sin resumen." }, style = MaterialTheme.typography.bodyLarge)
                sec["Temas"]?.takeIf { it.isNotEmpty() }?.let { topics ->
                    Spacer(Modifier.height(10.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(topics) { Pill(it, MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
                sec["Compromisos"]?.takeIf { it.isNotEmpty() }?.let { items ->
                    Spacer(Modifier.height(12.dp))
                    Text("Pendientes", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                    items.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp)) }
                }
            }
        }
        if (hasAudio) item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (e.audioDecision != AudioDecision.KEEP.name)
                    FilledTonalButton(onClick = { scope.launch { graph.episodes.keepAudio(e.id) } }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.Star, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Conservar audio")
                    }
                else Pill("Audio conservado para siempre", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer,
                    Modifier.weight(1f).padding(top = 10.dp))
                OutlinedButton(onClick = {
                    confirm = "Se borra el audio. La transcripción, el resumen y los pendientes quedan y se pueden seguir consultando." to
                        suspend { graph.episodes.deleteAudio(e.id) }
                }) { Text("Borrar audio") }
            }
        }
        item { SectionLabel("Transcripción · mantené apretada una frase para borrarla. Si no dice bien quién habló, tocá «¿Quién era?»", Modifier.padding(top = 4.dp)) }
        items(lines, key = { "${it.startMs}-${it.speaker}-${it.text.hashCode()}" }) { l ->
            val mine = l.isOwner
            val file = l.file?.let { java.io.File(dir, it) }?.takeIf { it.exists() }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                Surface(
                    color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = if (mine) 18.dp else 4.dp, bottomEnd = if (mine) 4.dp else 18.dp),
                    modifier = Modifier.widthIn(max = 320.dp).combinedClickable(
                        onClick = { file?.let { play(it) } },
                        onLongClick = {
                            confirm = "Se borra esta frase y su audio. El resumen y los pendientes ya generados no se reescriben." to
                                suspend { graph.episodes.deleteLine(e.id, l.startMs) }
                        },
                    ),
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(label(l.speaker), style = MaterialTheme.typography.labelSmall,
                                color = if (mine) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
                            if (e.sourceType != "CUNI" && !l.text.startsWith("(") && (!mine || e.sourceType == "MEDIA")) Text("¿Quién era?", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable { claim = l }.padding(horizontal = 12.dp, vertical = 8.dp))
                            if (file != null) {
                                Spacer(Modifier.width(6.dp))
                                Icon(Icons.Outlined.PlayArrow, "Escuchar", Modifier.size(16.dp),
                                    tint = if (mine) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
                            }
                        }
                        Text(l.text, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
    claim?.let { l ->
        WhoDialog(l.text, more = lines.count { it.speaker == l.speaker }.takeIf { it > 1 && e.sourceType != "MEDIA" }, speaker = label(l.speaker), onDismiss = { claim = null }) { kind, name, all ->
            claim = null
            scope.launch { if (teach(e.id, l, all, kind, name)) openEpisode.value = null }
        }
    }
    confirm?.let { (msg, action) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("¿Confirmás?") }, text = { Text(msg) },
            confirmButton = { TextButton(onClick = { scope.launch { action() }; confirm = null }) { Text("Borrar", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancelar") } })
    }
}

/** Corrige y aprende; avisa qué hizo. Devuelve true si ese registro quedó vacío (ya no existe). */
private suspend fun MainActivity.teach(episodeId: Long, l: SegmentLine, all: Boolean, kind: com.memoriaos.audio.VoiceKind, name: String): Boolean {
    val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { com.memoriaos.work.VoiceTeacher.teach(this@teach, episodeId, l, all, kind, name) }.getOrNull()
    }
    val msg = when {
        r == null -> "No se pudo corregir. Probá de nuevo."
        !r.learned -> "Listo, lo corregí. De esta frase no me quedó la voz para aprenderla."
        r.others > 0 -> "Listo, aprendí esa voz y corregí ${r.others} ${if (r.others == 1) "frase parecida" else "frases parecidas"}."
        else -> "Listo, aprendí esa voz. La próxima ya sé dónde va."
    }
    android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
    return r?.gone == true
}

@Composable
private fun WhoDialog(text: String, more: Int?, speaker: String, onDismiss: () -> Unit, onPick: (com.memoriaos.audio.VoiceKind, String, Boolean) -> Unit) {
    var all by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    if (naming) { NameDialog(onDismiss) { onPick(com.memoriaos.audio.VoiceKind.OTHER, it, all) }; return }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("¿Quién era?") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("«${text.take(120)}»", style = MaterialTheme.typography.bodyLarge)
            if (more != null) Row(Modifier.fillMaxWidth().clickable { all = !all }, verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(all, { all = it }); Text("Las $more frases de «$speaker»")
            }
            FilledTonalButton(onClick = { onPick(com.memoriaos.audio.VoiceKind.ME, "", all) }, modifier = Modifier.fillMaxWidth()) { Text("Era yo") }
            FilledTonalButton(onClick = { onPick(com.memoriaos.audio.VoiceKind.TV, "", all) }, modifier = Modifier.fillMaxWidth()) { Text("Era la tele o un video") }
            FilledTonalButton(onClick = { naming = true }, modifier = Modifier.fillMaxWidth()) { Text("Era otra persona") }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } })
}

@Composable
private fun NameDialog(onDismiss: () -> Unit, onName: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("¿Quién era?") }, text = {
        androidx.compose.material3.OutlinedTextField(name, { name = it.take(40) }, singleLine = true, label = { Text("Nombre (si querés)") })
    }, confirmButton = { TextButton(onClick = { onName(name.trim()) }) { Text("Listo") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } })
}
