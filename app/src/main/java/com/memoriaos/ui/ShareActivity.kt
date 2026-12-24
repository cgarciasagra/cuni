package com.memoriaos.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.memoriaos.graph
import com.memoriaos.nlp.IncomingMessage
import com.memoriaos.nlp.MessageParsing
import com.memoriaos.ui.theme.MemorianTheme
import com.memoriaos.work.AudioDecoder
import com.memoriaos.work.ImportChatWorker
import com.memoriaos.work.MessageLog
import com.memoriaos.work.ProcessEpisodeWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipInputStream

/**
 * "Compartir → Cuni" desde cualquier app:
 *  - un chat exportado de WhatsApp (.txt o .zip, con o sin audios) → se importa entero;
 *  - un audio (por ejemplo, uno de WhatsApp) → te pregunta de quién es, lo transcribe y lo guarda;
 *  - un texto → queda anotado.
 */
class ShareActivity : ComponentActivity() {
    private sealed class Step {
        data class AskOwner(val dir: File, val chat: String, val senders: List<String>) : Step()
        data class AskAudioOwner(val files: List<File>) : Step()
        data class Working(val msg: String) : Step()
        data class Done(val msg: String) : Step()
    }
    private val step = mutableStateOf<Step?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MemorianTheme { Ui() } }
        lifecycleScope.launch { route(intent) }
    }

    private suspend fun route(i: Intent) {
        val uris = buildList {
            if (i.action == Intent.ACTION_SEND_MULTIPLE) @Suppress("DEPRECATION") i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { addAll(it) }
            else @Suppress("DEPRECATION") (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { add(it) }
        }
        val text = i.getStringExtra(Intent.EXTRA_TEXT)
        if (uris.isEmpty()) {
            if (!text.isNullOrBlank()) {
                val id = graph.episodes.createQuickNote(text.take(2_000))
                ProcessEpisodeWorker.enqueueNow(this, id)
                done("Anotado en tu memoria.")
            } else done("No recibí nada para guardar.")
            return
        }
        val dir = File(filesDir, "import/${System.currentTimeMillis()}").apply { mkdirs() }
        withContext(Dispatchers.IO) { uris.forEach { copy(it, dir) } }
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        val txt = files.firstOrNull { it.name.endsWith(".txt", true) }
        val audios = files.filter { it.name.matches(Regex("(?i).+\\.(opus|ogg|m4a|mp3|aac|wav)")) }
        when {
            txt != null -> {
                val lines = MessageParsing.parseExport(txt.readText())
                if (lines.isEmpty()) { dir.deleteRecursively(); done("Ese texto no parece un chat exportado de WhatsApp."); return }
                val chat = MessageParsing.chatNameFromFile(txt.name) ?: uris.firstNotNullOfOrNull { nameOf(it)?.let(MessageParsing::chatNameFromFile) }
                    ?: lines.map { it.sender }.distinct().joinToString(", ")
                val owner = MessageParsing.ownerInExport(lines, chat, graph.settings.myNames)
                val senders = lines.map { it.sender }.distinct()
                if (owner == null && senders.size > 1) step.value = Step.AskOwner(dir, chat, senders)
                else startImport(dir, chat, owner, lines.size)
            }
            audios.isNotEmpty() -> step.value = Step.AskAudioOwner(audios)
            else -> { dir.deleteRecursively(); done("No reconozco ese archivo (compartí un chat exportado o un audio).") }
        }
    }

    private fun startImport(dir: File, chat: String, owner: String?, count: Int) {
        if (owner != null) graph.settings.myNames = graph.settings.myNames + owner
        ImportChatWorker.enqueue(this, dir, chat, owner)
        done("Importando el chat con $chat ($count mensajes). Si trae audios, los transcribo y te aviso cuando termine.")
    }

    private fun nameOf(u: Uri): String? = runCatching {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: u.lastPathSegment

    private fun copy(u: Uri, dir: File) {
        val name = (nameOf(u) ?: "archivo").replace(Regex("[\\\\/:]"), "_")
        contentResolver.openInputStream(u)?.use { input ->
            if (name.endsWith(".zip", true)) ZipInputStream(input).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    val safe = File(e.name).name   // sin rutas dentro del zip
                    if (!e.isDirectory && safe.isNotBlank()) File(dir, safe).outputStream().use { z.copyTo(it) }
                    e = z.nextEntry
                }
            } else File(dir, name).outputStream().use { input.copyTo(it) }
        }
    }

    private fun done(msg: String) { step.value = Step.Done(msg) }

    @androidx.compose.runtime.Composable
    private fun Ui() {
        when (val s = step.value) {
            null -> {}
            is Step.Done -> androidx.compose.runtime.LaunchedEffect(s) { Toast.makeText(this@ShareActivity, s.msg, Toast.LENGTH_LONG).show(); finish() }
            is Step.Working -> AlertDialog(onDismissRequest = {}, title = { Text("Cuni") }, confirmButton = {},
                text = { Column { Text(s.msg); Spacer(Modifier.height(12.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) } })
            is Step.AskOwner -> AlertDialog(onDismissRequest = { finish() }, title = { Text("¿Cuál sos vos?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Para importar el chat «${s.chat}» necesito saber cuáles son tus mensajes. Lo recuerdo para la próxima.",
                            style = MaterialTheme.typography.bodyMedium)
                        s.senders.forEach { who -> TextButton(onClick = { startImport(s.dir, s.chat, who, 0) }) { Text(who) } }
                        TextButton(onClick = { startImport(s.dir, s.chat, null, 0) }) { Text("No estoy en la lista") }
                    }
                }, confirmButton = {})
            is Step.AskAudioOwner -> {
                var who by remember { mutableStateOf("") }
                val recent = remember { kotlinx.coroutines.runBlocking { graph.db.persons().all() }.filter { it.relationship != "self" }.take(8) }
                AlertDialog(onDismissRequest = { finish() }, title = { Text("¿De quién es este audio?") },
                    text = {
                        Column {
                            Text("Lo transcribo y lo guardo como mensaje de esa persona.", style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(10.dp))
                            OutlinedTextField(who, { who = it }, label = { Text("Nombre") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            if (recent.isNotEmpty()) LazyRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(recent) { p -> AssistChip(onClick = { who = p.displayName }, label = { Text(p.displayName) }) }
                            }
                        }
                    },
                    confirmButton = { Button(enabled = who.isNotBlank(), onClick = { transcribeShared(s.files, who.trim()) }) { Text("Transcribir") } },
                    dismissButton = { TextButton(onClick = { finish() }) { Text("Cancelar") } })
            }
        }
    }

    private fun transcribeShared(files: List<File>, who: String) {
        step.value = Step.Working("Transcribiendo el audio de $who…")
        lifecycleScope.launch(Dispatchers.IO) {
            val texts = files.mapNotNull { f -> AudioDecoder.decode(this@ShareActivity, Uri.fromFile(f))?.let { AudioDecoder.transcribe(this@ShareActivity, it) } }
            files.firstOrNull()?.parentFile?.deleteRecursively()
            if (texts.isEmpty()) { withContext(Dispatchers.Main) { done("No pude transcribir ese audio.") }; return@launch }
            val now = System.currentTimeMillis()
            MessageLog.add(this@ShareActivity, texts.mapIndexed { i, t ->
                IncomingMessage("WhatsApp", who, who, "🎤 Audio: «${t.trimEnd('.')}»", now + i, IncomingMessage.Kind.VOICE) })
            withContext(Dispatchers.Main) { done("Guardado: «${texts.first().take(120)}»") }
        }
    }
}
