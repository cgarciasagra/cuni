package com.memoriaos.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.memoriaos.work.Checkup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Ajustes → «Revisar que todo funcione»: un botón, y una lista con lo que anda, lo que no y cómo arreglarlo. */
@Composable
internal fun MainActivity.CheckupCard() {
    val scope = rememberCoroutineScope()
    val items = remember { mutableStateListOf<Checkup.Item>() }
    var running by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    var alarm by remember { mutableStateOf<String?>(null) }
    fun check() {
        if (running) return
        running = true; done = false; items.clear()
        scope.launch {
            runCatching { Checkup.run(this@CheckupCard) { withContext(Dispatchers.Main) { items += it } } }
            running = false; done = true
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { check() }
    MCard {
        Text("Revisar que todo funcione", style = MaterialTheme.typography.titleMedium)
        Text("Prueba en tu teléfono el micrófono, las alarmas, la ayuda y qué tan rápido te entiende. Tarda menos de un minuto.",
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 6.dp))
        if (running) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp))
        if (done) {
            val bad = items.count { it.level == Checkup.Level.BAD }; val warn = items.count { it.level == Checkup.Level.WARN }
            Text(if (bad + warn == 0) "Todo funciona." else listOfNotNull(
                    if (bad > 0) "$bad para arreglar" else null, if (warn > 0) "$warn para mirar" else null).joinToString(" y ") + ".",
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 4.dp))
        }
        // Lo que hay que arreglar, primero.
        (if (done) items.sortedByDescending { it.level.ordinal } else items.toList()).forEach { i ->
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Text((when (i.level) { Checkup.Level.OK -> "✅ "; Checkup.Level.WARN -> "⚠️ "; Checkup.Level.BAD -> "❌ " }) + i.title, style = MaterialTheme.typography.titleSmall)
                Text(i.detail, style = MaterialTheme.typography.bodyMedium)
                val p = i.permission; val o = i.open
                if (p != null || o != null) TextButton(onClick = {
                    // Si Android ya no vuelve a preguntar, se abre su pantalla.
                    if (p != null) ask.launch(p) else runCatching { startActivity(o!!) }
                }) { Text(if (i.level == Checkup.Level.OK) "Ver en Android" else "Arreglar") }
            }
        }
        Button(onClick = { check() }, enabled = !running, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(if (running) "Revisando…" else if (done) "Revisar de nuevo" else "Revisar ahora") }
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = {
            alarm = "Listo: en unos 2 minutos tiene que sonar. Bloqueá la pantalla y esperá."
            scope.launch { runCatching { withContext(Dispatchers.IO) { Checkup.tryAlarm(this@CheckupCard) } } }
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Probar una alarma") }
        alarm?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp)) }
    }
}
