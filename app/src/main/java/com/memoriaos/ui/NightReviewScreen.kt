package com.memoriaos.ui

import android.content.Intent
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
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.memoriaos.R
import com.memoriaos.data.ActionStatus
import com.memoriaos.graph
import com.memoriaos.query.NightReview
import com.memoriaos.query.NightReviewBuilder
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Vaciado mental: un minuto para repasar, cerrar bucles con un toque y soltar. */
@Composable
internal fun MainActivity.NightReviewScreen(onClose: () -> Unit) {
    var review by remember { mutableStateOf<NightReview?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var speaking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val done = remember { mutableStateOf(setOf<Long>()) }
    val fmt = remember { SimpleDateFormat("EEE d · HH:mm", Locale("es", "AR")) }
    LaunchedEffect(reload) { review = NightReviewBuilder.build(this@NightReviewScreen) }

    fun share(text: String) = startActivity(Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Enviar recordatorio"))

    Surface(color = MaterialTheme.colorScheme.background) {
        LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                ScreenHeader("Cierre del día", "Repasalo, cerrá lo que puedas y soltalo.", trailing = { TextButton(onClick = onClose) { Text("Cerrar") } })
            }
            val r = review
            if (r == null) { item { CircularProgressIndicator(Modifier.padding(24.dp)) }; return@LazyColumn }
            item {
                MCard(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)) {
                    Text(if (r.isEmpty) "Hoy no quedó nada abierto." else r.summary(), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(10.dp))
                    FilledTonalButton(onClick = {
                        speaking = !speaking
                        if (speaking) graph.tts.speak(r.spoken()) else graph.tts.stop()
                    }) {
                        Icon(painterResource(R.drawable.ic_wave), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                        Text(if (speaking) "Detener" else "Escuchar en 1 minuto")
                    }
                }
            }
            if (r.dueSoon.isNotEmpty()) {
                item { SectionLabel("Vence mañana o antes") }
                items(r.dueSoon, key = { "d${it.id}" }) { a ->
                    MCard(padding = 12.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = a.id in done.value, onCheckedChange = {
                                done.value = done.value + a.id
                                scope.launch { com.memoriaos.work.ActionItems.markDone(this@NightReviewScreen, a.id) }
                            })
                            Column(Modifier.weight(1f)) {
                                Text(a.description, style = MaterialTheme.typography.bodyLarge)
                                a.dueAt?.let { Text(fmt.format(Date(it)), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            }
                        }
                    }
                }
            }
            if (r.theyOwe.isNotEmpty()) {
                item { SectionLabel("Te deben (cerralo con un mensaje)") }
                items(r.theyOwe, key = { "o${it.first.id}" }) { (a, name, msg) ->
                    MCard(padding = 14.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(name, 32.dp); Spacer(Modifier.width(10.dp))
                            Text(name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(a.description, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(8.dp))
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.small) {
                            Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { scope.launch { graph.db.actionItems().setStatus(a.id, ActionStatus.DONE.name); reload++ } }) { Text("Ya me lo dio") }
                            FilledTonalButton(onClick = { share(msg) }) {
                                Icon(Icons.Outlined.Share, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Recordárselo")
                            }
                        }
                    }
                }
            }
            if (r.tomorrow.isNotEmpty()) {
                item { SectionLabel("Mañana ves a") }
                items(r.tomorrow, key = { "t${it.first}" }) { (name, things) ->
                    MCard(padding = 14.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(name, 32.dp); Spacer(Modifier.width(10.dp)); Text(name, style = MaterialTheme.typography.titleSmall)
                        }
                        things.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp)) }
                    }
                }
            }
            if (r.situations.isNotEmpty()) {
                item { SectionLabel("Esperando el momento justo") }
                items(r.situations, key = { "s${it.id}" }) { c ->
                    MCard(padding = 12.dp, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Text(c.task, style = MaterialTheme.typography.bodyLarge)
                        Text(situationLabel(c.kind, c.personName), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (r.promisedToday.isNotEmpty()) {
                item { SectionLabel("Lo que prometiste hoy") }
                items(r.promisedToday, key = { "p${it.id}" }) { a ->
                    Text("• ${a.description}", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }
            item {
                Spacer(Modifier.height(8.dp))
                Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.CheckCircle, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Listo, todo anotado")
                }
            }
        }
    }
}

internal fun situationLabel(kind: String, person: String?) = when (kind) {
    "ARRIVE_HOME" -> "Cuando llegues a casa"
    "LEAVE_HOME" -> "Cuando salgas de casa"
    else -> "Cuando veas a ${person ?: "esa persona"}"
}
