package com.memoriaos.nlp

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** Un mensaje para el registro: WhatsApp (texto o audio) o mail. sender = "Yo" si lo escribiste vos. */
data class IncomingMessage(
    val app: String,            // "WhatsApp" | "Mail"
    val chat: String,           // contacto o grupo (WhatsApp) / remitente (mail)
    val sender: String,
    val text: String,
    val at: Long,
    val kind: Kind = Kind.TEXT,
    val voiceSeconds: Int? = null,
) {
    enum class Kind { TEXT, VOICE, EMAIL }
}

/** Lo que trae una notificación (independiente de Android, para poder probarlo). */
data class NotifData(
    val pkg: String,
    val title: String?,
    val text: String?,
    val bigText: String?,
    val conversationTitle: String?,
    val isGroupConversation: Boolean,
    val messages: List<Triple<String?, String, Long>>,   // (remitente o null = vos, texto, hora)
    val isGroupSummary: Boolean,
    val postTime: Long,
)

object MessageParsing {
    val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")
    val MAIL = setOf("com.google.android.gm", "com.microsoft.office.outlook", "com.samsung.android.email.provider",
        "com.yahoo.mobile.client.android.mail", "ch.protonmail.android", "com.google.android.apps.inbox")

    // Avisos de WhatsApp que no son mensajes.
    private val systemTexts = Regex("""(?i)^(\d+ mensajes? nuevos?.*|buscando mensajes nuevos|whatsapp web.*|.*mensajes? de \d+ chats?.*|este mensaje fue eliminado|se eliminó este mensaje|llamada (perdida|de voz|de video).*|videollamada.*|llamando…?|.*está escribiendo.*|grabando audio…?|null)$""")
    private val voice = Regex("""(?i)^(?:🎤\s*)?(?:mensaje de voz|audio|nota de voz)\s*(?:\((\d+):(\d{2})\))?$""")

    /** Notificación → mensajes (vacío si no corresponde). Reglas puras y deterministas. */
    fun fromNotification(n: NotifData): List<IncomingMessage> {
        if (n.isGroupSummary) return emptyList()
        return when (n.pkg) {
            in WHATSAPP -> whatsapp(n)
            in MAIL -> mail(n)
            else -> emptyList()
        }
    }

    private fun clean(s: String?) = s.orEmpty().replace("\u200e", "").replace("\u200f", "").trim()

    private fun whatsapp(n: NotifData): List<IncomingMessage> {
        val app = "WhatsApp"
        // "Familia (3 mensajes): Juan" → "Familia"
        val convTitle = clean(n.conversationTitle).replace(Regex("""\s*\(\d+ mensajes?\)\s*$"""), "").ifBlank { null }
        val list = if (n.messages.isNotEmpty()) n.messages else listOfNotNull(
            n.text?.let { Triple(clean(n.title).substringAfter(": ").ifBlank { null }, it, n.postTime) })
        return list.mapNotNull { (who, txt, at) ->
            val text = clean(txt)
            if (text.isBlank() || systemTexts.matches(text)) return@mapNotNull null
            val sender = clean(who).ifBlank { "Yo" }
            val chat = convTitle ?: if (sender == "Yo") clean(n.title).ifBlank { return@mapNotNull null } else sender
            voice.matchEntire(text)?.let { m ->
                val secs = m.groupValues[1].takeIf { it.isNotBlank() }?.let { it.toInt() * 60 + m.groupValues[2].toInt() }
                return@mapNotNull IncomingMessage(app, chat, sender, "🎤 Audio" + (secs?.let { " (${it / 60}:%02d)".format(it % 60) } ?: ""), at, IncomingMessage.Kind.VOICE, secs)
            }
            IncomingMessage(app, chat, sender, text, at)
        }
    }

    private fun mail(n: NotifData): List<IncomingMessage> {
        val from = clean(n.title).ifBlank { return emptyList() }
        val subject = clean(n.text)
        val body = clean(n.bigText).ifBlank { subject }
        if (body.isBlank()) return emptyList()
        // En Gmail el texto ampliado empieza con el asunto; se lo separa para leerlo mejor.
        val text = if (subject.isNotBlank() && body.startsWith(subject) && body.length > subject.length)
            "Asunto: $subject — " + body.removePrefix(subject).trim().replace(Regex("\\s+"), " ")
        else if (subject.isNotBlank() && subject != body) "Asunto: $subject — ${body.replace(Regex("\\s+"), " ")}"
        else body.replace(Regex("\\s+"), " ")
        return listOf(IncomingMessage("Mail", from, from, text.take(2_000), n.postTime, IncomingMessage.Kind.EMAIL))
    }

    // ───────── Chat exportado de WhatsApp ("Exportar chat") ─────────
    data class ExportLine(val at: LocalDateTime, val sender: String, val text: String, val attachment: String?)

    // Android: "21/12/26, 15:30 - Juan: hola" · iOS: "[21/12/26, 15:30:12] Juan: hola" · también "a. m."/"p. m."
    private val reAndroid = Regex("""^(\d{1,2})/(\d{1,2})/(\d{2,4}),?\s+(\d{1,2}):(\d{2})(?::\d{2})?\s*([ap]\.?\s?m\.?)?\s+-\s+([^:]{1,60}?):\s(.*)$""", RegexOption.IGNORE_CASE)
    private val reIos = Regex("""^\[(\d{1,2})/(\d{1,2})/(\d{2,4}),?\s+(\d{1,2}):(\d{2})(?::\d{2})?\s*([ap]\.?\s?m\.?)?]\s+([^:]{1,60}?):\s(.*)$""", RegexOption.IGNORE_CASE)
    private val reAttach = Regex("""^(?:<(?:adjunto|attached): )?([\w\-. ]+\.(?:opus|ogg|m4a|mp3|aac|jpg|jpeg|png|webp|mp4|pdf|vcf))>?(?: \((?:archivo adjunto|file attached)\))?$""", RegexOption.IGNORE_CASE)
    private val reNewMsg = Regex("""^\[?\d{1,2}/\d{1,2}/\d{2,4}""")

    fun parseExport(text: String): List<ExportLine> {
        val out = mutableListOf<ExportLine>()
        for (raw in text.lines()) {
            val line = clean(raw)
            if (line.isBlank()) continue
            val m = reAndroid.matchEntire(line) ?: reIos.matchEntire(line)
            if (m == null) {
                // Renglón que sigue al mensaje anterior (mensajes de varias líneas). Avisos del sistema sin remitente: se ignoran.
                if (out.isNotEmpty() && !reNewMsg.containsMatchIn(line)) {
                    val last = out.removeAt(out.size - 1); out += last.copy(text = last.text + "\n" + line)
                }
                continue
            }
            val g = m.groupValues
            val year = g[3].toInt().let { if (it < 100) 2000 + it else it }
            var hour = g[4].toInt()
            val ampm = g[6].lowercase().replace(Regex("[^ap]"), "")
            if (ampm == "p" && hour < 12) hour += 12
            if (ampm == "a" && hour == 12) hour = 0
            val at = runCatching { LocalDateTime.of(LocalDate.of(year, g[2].toInt(), g[1].toInt()), LocalTime.of(hour, g[5].toInt())) }.getOrNull() ?: continue
            val body = clean(g[8])
            val attach = reAttach.matchEntire(body)?.groupValues?.get(1)?.trim()
            if (attach == null && (body.isBlank() || systemTexts.matches(body) || body == "<Multimedia omitido>" || body == "<Media omitted>")) continue
            out += ExportLine(at, clean(g[7]), body, attach)
        }
        return out
    }

    /** "Chat de WhatsApp con Juan.txt" / "WhatsApp Chat - Juan.zip" → "Juan". */
    fun chatNameFromFile(name: String): String? =
        Regex("""(?i)(?:chat de whatsapp con|whatsapp chat with|whatsapp chat -)\s*(.+?)(?:\.txt|\.zip)?$""").find(name.trim())?.groupValues?.get(1)?.trim()

    /** Quién sos vos en el chat exportado: en un chat de a dos, el que NO es el contacto. */
    fun ownerInExport(lines: List<ExportLine>, chat: String?, knownOwnerNames: Set<String>): String? {
        val senders = lines.map { it.sender }.distinct()
        senders.firstOrNull { s -> knownOwnerNames.any { TextNorm.normalize(it) == TextNorm.normalize(s) } }?.let { return it }
        if (chat != null && senders.size == 2) senders.firstOrNull { TextNorm.normalize(it) != TextNorm.normalize(chat) }?.let { return it }
        return null
    }

    fun toMessages(lines: List<ExportLine>, chat: String, owner: String?, zone: ZoneId = ZoneId.systemDefault()): List<IncomingMessage> =
        lines.map { l ->
            val sender = if (owner != null && l.sender == owner) "Yo" else l.sender
            val at = l.at.atZone(zone).toInstant().toEpochMilli()
            if (l.attachment != null && Regex("(?i)\\.(opus|ogg|m4a|mp3|aac)$").containsMatchIn(l.attachment))
                IncomingMessage("WhatsApp", chat, sender, "🎤 Audio [${l.attachment}]", at, IncomingMessage.Kind.VOICE)
            else IncomingMessage("WhatsApp", chat, sender, if (l.attachment != null) "📎 ${l.attachment}" else l.text, at)
        }
}
