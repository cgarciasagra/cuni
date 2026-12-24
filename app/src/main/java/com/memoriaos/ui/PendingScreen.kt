package com.memoriaos.ui

import android.content.Intent
import android.provider.CalendarContract
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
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
import androidx.compose.ui.unit.dp
import com.memoriaos.data.ActionItemEntity
import com.memoriaos.data.ActionStatus
import com.memoriaos.data.Owed
import com.memoriaos.graph
import com.memoriaos.work.ActionItems
import com.memoriaos.work.ReminderScheduler
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun MainActivity.PendingScreen() {
    val toConfirm by graph.db.actionItems().observePendingConfirmation().collectAsState(initial = emptyList())
    val open by graph.db.actionItems().observeOpenLoops().collectAsState(initial = emptyList())
    val persons by graph.db.persons().observeAll().collectAsState(initial = emptyList())
    val names = persons.associate { it.id to it.displayName }
    var tabIdx by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val fmt = remember { SimpleDateFormat("EEE d MMM · HH:mm", Locale("es", "AR")) }

    fun set(item: ActionItemEntity, st: ActionStatus) = scope.launch {
        if (st == ActionStatus.CONFIRMED) ActionItems.confirm(this@PendingScreen, item)
        else {
            graph.db.actionItems().setStatus(item.id, st.name)
            if (st == ActionStatus.SENT_TO_CALENDAR) item.dueAt?.let { ReminderScheduler.schedule(this@PendingScreen, item.id, it) }
        }
    }

    val iOwe = open.filter { it.owed == Owed.BY_ME.name }
    val theyOwe = open.filter { it.owed == Owed.TO_ME.name }
    val situations by graph.db.contextReminders().observeActive().collectAsState(initial = emptyList())
    val followUps by graph.db.followUps().observePending().collectAsState(initial = emptyList())
    val tabs = listOf("Confirmar" to toConfirm.size, "Yo debo" to iOwe.size, "Me deben" to theyOwe.size, "Cuando…" to (situations.size + followUps.size))

    Column {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            ScreenHeader("Pendientes", "Lo que prometiste y lo que te prometieron")
        }
        androidx.compose.material3.ScrollableTabRow(selectedTabIndex = tabIdx, containerColor = MaterialTheme.colorScheme.background, edgePadding = 12.dp) {
            tabs.forEachIndexed { i, (label, n) ->
                Tab(selected = tabIdx == i, onClick = { tabIdx = i }, text = { Text(if (n > 0) "$label · $n" else label) })
            }
        }
        if (tabIdx == 3) {
            LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (situations.isEmpty() && followUps.isEmpty()) item {
                    EmptyState(vector = Icons.Outlined.CheckCircle, title = "Nada esperando",
                        body = "Decí «Cuni, recordame cuando vea a Juan…» o «…cuando llegue a casa» y aparece acá hasta que llegue el momento.")
                }
                items(situations, key = { "c${it.id}" }) { c ->
                    MCard(padding = 14.dp) {
                        Text(c.task, style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Pill(situationLabel(c.kind, c.personName), MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = { scope.launch { graph.db.contextReminders().setStatus(listOf(c.id), "DONE", System.currentTimeMillis()) } }) { Text("Listo") }
                        }
                    }
                }
                if (followUps.isNotEmpty()) item { SectionLabel("Para preguntar la próxima vez") }
                items(followUps, key = { "f${it.id}" }) { f ->
                    val who = names[f.personId] ?: "?"
                    MCard(padding = 14.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(who, 32.dp); Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text("A $who: ${f.question}", style = MaterialTheme.typography.bodyLarge)
                                Text("«${f.evidence}»", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { scope.launch { graph.db.followUps().setStatus(listOf(f.id), "ASKED") } }) { Text("Ya le pregunté") }
                            TextButton(onClick = { scope.launch { graph.db.followUps().setStatus(listOf(f.id), "DISMISSED") } }) { Text("Descartar") }
                        }
                    }
                }
            }
            return@Column
        }
        val list = when (tabIdx) { 0 -> toConfirm; 1 -> iOwe; else -> theyOwe }
        LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (list.isEmpty()) item {
                EmptyState(vector = Icons.Outlined.CheckCircle, title = if (tabIdx == 0) "Nada para confirmar" else "Todo al día",
                    body = if (tabIdx == 0) "Cuando detecte un compromiso en una charla, aparece acá para que lo confirmes con un toque."
                    else "No hay pendientes abiertos en esta lista.")
            }
            items(list, key = { it.id }) { a ->
                val who = a.personId?.let { names[it] }
                MCard(padding = 14.dp) {
                    Row(verticalAlignment = Alignment.Top) {
                        if (tabIdx != 0) {
                            Checkbox(checked = false, onCheckedChange = { set(a, ActionStatus.DONE) })
                            Spacer(Modifier.width(4.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(a.description, style = MaterialTheme.typography.bodyLarge)
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (who != null) { Avatar(who, 22.dp); Text(who, style = MaterialTheme.typography.labelMedium) }
                                a.dueAt?.let {
                                    Icon(Icons.Outlined.DateRange, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(fmt.format(Date(it)), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (tabIdx == 0) {
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Pill(if (a.owed == Owed.BY_ME.name) "Lo debés vos" else "Te lo deben",
                                        MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.onSurfaceVariant)
                                    when (a.confidence) {
                                        "ALTA" -> Pill("Confianza alta", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                                        "MEDIA" -> Pill("Confianza media", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                                        else -> Pill("Revisar", MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                                androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) {
                                    val compact = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    TextButton(onClick = { set(a, ActionStatus.DISMISSED) }, contentPadding = compact) { Text("Descartar", maxLines = 1, softWrap = false) }
                                    if (a.dueAt != null && !graph.settings.autoCalendar) TextButton(onClick = {
                                        // El usuario ve y aprueba el evento en su calendario; no hace falta WRITE_CALENDAR.
                                        startActivity(Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                                            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, a.dueAt)
                                            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, a.dueAt + 30 * 60_000L)
                                            .putExtra(CalendarContract.Events.TITLE, a.description))
                                        set(a, ActionStatus.SENT_TO_CALENDAR)
                                    }, contentPadding = compact) { Text("Agendar", maxLines = 1, softWrap = false) }
                                    FilledTonalButton(onClick = { set(a, ActionStatus.CONFIRMED) }, contentPadding = compact) { Text("Confirmar", maxLines = 1, softWrap = false) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
