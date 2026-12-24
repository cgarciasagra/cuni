package com.memoriaos.work

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.memoriaos.core.AppSettings
import com.memoriaos.graph
import com.memoriaos.nlp.IncomingMessage
import com.memoriaos.nlp.MessageParsing
import com.memoriaos.nlp.NotifData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

/** Entrada única para mensajes que llegan por notificación (también la usa el robot de pruebas). */
object MessageIngest {
    suspend fun handle(ctx: Context, n: NotifData) {
        val s = ctx.graph.settings
        val wantWa = s.saveWhatsApp && n.pkg in MessageParsing.WHATSAPP
        val wantMail = s.saveMail && n.pkg in MessageParsing.MAIL
        if (!wantWa && !wantMail) return
        val msgs = MessageParsing.fromNotification(n)
        if (msgs.isEmpty()) return
        MessageLog.add(ctx, msgs)
        ReadAloud.onMessages(ctx, msgs)
        // Audios: se anota quién y cuándo, para reconocerlos en la carpeta de WhatsApp.
        val voices = msgs.filter { it.kind == IncomingMessage.Kind.VOICE }
        if (voices.isNotEmpty()) {
            val known = s.voiceSlots()
            s.putVoiceSlots(known + voices.filter { v -> known.none { it.sender == v.sender && kotlin.math.abs(it.at - v.at) < 60_000 } }
                .map { AppSettings.VoiceSlot(it.chat, it.sender, it.at, it.voiceSeconds) })
            if (s.voiceNotesTree != null) VoiceNotesWorker.runSoon(ctx)
        }
    }

    fun listenerEnabled(ctx: Context) = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

    fun listenerSettingsIntent(ctx: Context): Intent =
        if (android.os.Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(ctx, MessagesListenerService::class.java).flattenToString())
        else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)

    /** Abre el selector directo en la carpeta de audios de WhatsApp. */
    fun voiceFolderPickerUri(): Uri = Uri.parse("content://com.android.externalstorage.documents/document/" +
        Uri.encode("primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes"))
}

/**
 * Lee SÓLO las notificaciones de WhatsApp y de las apps de mail (el resto se descarta en el momento, sin guardar
 * nada). Requiere el permiso "Acceso a notificaciones", que se da una vez en Ajustes.
 */
class MessagesListenerService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val pkg = sbn.packageName
        if (pkg !in MessageParsing.WHATSAPP && pkg !in MessageParsing.MAIL) return
        val n = sbn.notification ?: return
        val data = runCatching { toData(pkg, n, sbn.postTime) }.getOrNull() ?: return
        scope.launch { runCatching { MessageIngest.handle(applicationContext, data) } }
    }

    private fun toData(pkg: String, n: Notification, postTime: Long): NotifData {
        val e = n.extras
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val me = style?.user?.name?.toString()
        val messages = style?.messages.orEmpty().map { m ->
            val who = m.person?.name?.toString()?.takeIf { it != me }
            Triple(who, m.text?.toString().orEmpty(), m.timestamp)
        }
        return NotifData(pkg, e.getCharSequence(Notification.EXTRA_TITLE)?.toString(), e.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            e.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(), style?.conversationTitle?.toString(), style?.isGroupConversation == true,
            messages, n.flags and Notification.FLAG_GROUP_SUMMARY != 0, postTime)
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

/**
 * Audios de WhatsApp: revisa la carpeta "WhatsApp Voice Notes" (que elegiste una vez), transcribe los nuevos y
 * los atribuye cruzando la hora con la notificación "🎤 Audio" de cada persona.
 */
class VoiceNotesWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        val tree = g.settings.voiceNotesTree?.let(Uri::parse) ?: return Result.success()
        val root = DocumentFile.fromTreeUri(applicationContext, tree) ?: return Result.success()
        val since = System.currentTimeMillis() - 3 * 86_400_000L
        val files = mutableListOf<DocumentFile>()
        fun walk(d: DocumentFile, depth: Int) {
            for (f in runCatching { d.listFiles() }.getOrDefault(emptyArray())) {
                if (f.isDirectory && depth < 3) walk(f, depth + 1)
                else if (f.isFile && f.name.orEmpty().matches(Regex("(?i).+\\.(opus|ogg|m4a)")) && f.lastModified() >= since) files += f
            }
        }
        walk(root, 0)
        val done = g.settings.processedVoiceFiles()
        var slots = g.settings.voiceSlots()
        for (f in files.sortedBy { it.lastModified() }) {
            val k = "${f.name}:${f.length()}"
            if (k in done) continue
            val slot = slots.filter { kotlin.math.abs(it.at - f.lastModified()) < 5 * 60_000 }.minByOrNull { kotlin.math.abs(it.at - f.lastModified()) }
            val text = AudioDecoder.decode(applicationContext, f.uri)?.let { AudioDecoder.transcribe(applicationContext, it) }
            if (text != null) {
                if (slot != null) {
                    if (!MessageLog.fillVoice(applicationContext, "WhatsApp", slot.chat, slot.sender, slot.at, null, text))
                        MessageLog.add(applicationContext, listOf(IncomingMessage("WhatsApp", slot.chat, slot.sender, "🎤 Audio: «$text»", slot.at, IncomingMessage.Kind.VOICE)))
                    slots = slots - slot; g.settings.putVoiceSlots(slots)
                } else {
                    // Sin notificación que lo identifique (p. ej. uno que mandaste vos): igual queda, sin remitente.
                    MessageLog.add(applicationContext, listOf(IncomingMessage("WhatsApp", "Audios de WhatsApp", "Sin identificar",
                        "🎤 Audio: «$text»", f.lastModified(), IncomingMessage.Kind.VOICE)))
                }
            }
            g.settings.markVoiceFile(k)
        }
        return Result.success()
    }

    companion object {
        fun runSoon(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork("voice_notes_now", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<VoiceNotesWorker>().setInitialDelay(30, TimeUnit.SECONDS).build())
        fun schedulePeriodic(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("voice_notes", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<VoiceNotesWorker>(30, TimeUnit.MINUTES).build())
    }
}

/**
 * "Exportar chat" de WhatsApp compartido a Cuni: importa toda la conversación (tus mensajes y los del otro)
 * y transcribe los audios que vengan adentro. Los archivos se copiaron a una carpeta privada de la app.
 */
class ImportChatWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val dir = File(inputData.getString("dir") ?: return Result.failure())
        val owner = inputData.getString("owner")
        val txt = dir.walkTopDown().firstOrNull { it.isFile && it.name.endsWith(".txt", true) } ?: return Result.failure()
        val chat = inputData.getString("chat") ?: MessageParsing.chatNameFromFile(txt.name) ?: "Chat de WhatsApp"
        val lines = MessageParsing.parseExport(txt.readText())
        val msgs = MessageParsing.toMessages(lines, chat, owner)
        MessageLog.add(applicationContext, msgs)
        val audios = msgs.filter { it.kind == IncomingMessage.Kind.VOICE }
        val notifId = 7_900 + (chat.hashCode() and 0xff)
        audios.forEachIndexed { i, m ->
            val name = Regex("""\[(.+)]""").find(m.text)?.groupValues?.get(1) ?: return@forEachIndexed
            val f = dir.walkTopDown().firstOrNull { it.name == name } ?: return@forEachIndexed
            Notifier.post(applicationContext, Notifier.CH_BRIEF, notifId, "Importando chat con $chat", "Transcribiendo audios: ${i + 1} de ${audios.size}")
            val text = AudioDecoder.decode(applicationContext, Uri.fromFile(f))?.let { AudioDecoder.transcribe(applicationContext, it) }
            if (text != null) MessageLog.fillVoice(applicationContext, "WhatsApp", chat, m.sender, m.at, name, text)
        }
        Notifier.post(applicationContext, Notifier.CH_BRIEF, notifId, "Chat con $chat importado",
            "${msgs.size} mensajes" + (if (audios.isNotEmpty()) " y ${audios.size} audios transcriptos" else "") + ". Ya podés preguntar por lo que hablaron.", tab = "charlas")
        dir.deleteRecursively()
        return Result.success()
    }

    companion object {
        fun enqueue(ctx: Context, dir: File, chat: String?, owner: String?) = WorkManager.getInstance(ctx).enqueue(
            OneTimeWorkRequestBuilder<ImportChatWorker>().setInputData(workDataOf("dir" to dir.absolutePath, "chat" to chat, "owner" to owner)).build())
    }
}
