package com.memoriaos.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.memoriaos.graph
import com.memoriaos.query.MemoryReview

/** "Entrená tu memoria": una tarjeta por vez, pregunta → respuesta → "Me acordaba / No me acordaba". */
@Composable
internal fun MainActivity.MemoryReviewScreen(onClose: () -> Unit) {
    val cards by produceState<List<MemoryReview.Card>?>(null) { value = MemoryReview.dueToday(this@MemoryReviewScreen) }
    var idx by remember { mutableIntStateOf(0) }
    var shown by remember { mutableStateOf(false) }
    var right by remember { mutableIntStateOf(0) }
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onClose) { Text("‹ Volver") }
            }
            ScreenHeader("Entrená tu memoria", "Repaso espaciado con lo que guardaste de tu gente")
            val list = cards
            when {
                list == null -> Text("Preparando…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                list.isEmpty() -> MCard {
                    Text("Estás al día", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text("Cuando Cuni aprende algo de tu gente (cómo se llaman sus hijos, cuándo cumplen, dónde trabajan), aparece acá para que lo repases. " +
                        "Lo que recordás vuelve cada vez menos; lo que olvidás, al día siguiente.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                idx >= list.size -> MCard {
                    Text("¡Listo por hoy!", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(6.dp))
                    Text("Te acordaste de $right de ${list.size}. Lo que no recordaste vuelve mañana.",
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("Volver") }
                }
                else -> {
                    val c = list[idx]
                    LinearProgressIndicator(progress = { idx.toFloat() / list.size }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Text("${idx + 1} de ${list.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(16.dp))
                    MCard(padding = 24.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(c.person.displayName, size = 40.dp)
                            Spacer(Modifier.width(12.dp))
                            Text(c.person.displayName, style = MaterialTheme.typography.titleMedium)
                        }
                        Spacer(Modifier.height(20.dp))
                        Text(c.question, style = MaterialTheme.typography.headlineSmall)
                        Spacer(Modifier.height(20.dp))
                        if (shown) {
                            Text(c.answer, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
                        } else {
                            Text("Pensalo un momento…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                    if (!shown) Button(onClick = { shown = true }, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Mostrar respuesta") }
                    else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledTonalButton(onClick = { MemoryReview.grade(graph.settings, c.fact.id, false); shown = false; idx++ },
                            modifier = Modifier.weight(1f).height(52.dp)) { Text("No me acordaba", textAlign = TextAlign.Center) }
                        Button(onClick = { MemoryReview.grade(graph.settings, c.fact.id, true); right++; shown = false; idx++ },
                            modifier = Modifier.weight(1f).height(52.dp)) { Text("Me acordaba", textAlign = TextAlign.Center) }
                    }
                }
            }
        }
    }
}
