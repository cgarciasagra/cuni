package com.memoriaos.work

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.memoriaos.graph
import com.memoriaos.nlp.Recurrence
import com.memoriaos.nlp.TextNorm
import com.memoriaos.query.GeneralAnswer
import com.memoriaos.query.SelfReport
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

private fun z(): ZoneId = ZoneId.systemDefault()
private fun norm(t: String) = TextNorm.normalize(t).replace(Regex("[^a-z0-9ñ ]"), " ").replace(Regex("\\s+"), " ").trim()
private fun nameOf(ctx: Context) = ctx.graph.settings.ownerName.takeIf { it.isNotBlank() }

// ═════════════════════════ "Cuni, ayuda" / "Cuni, llamá a Laura" ═════════════════════════
object CallHelper {
    data class Target(val name: String?, val emergency: Boolean, val services: Boolean = false, val number: String = "911")
    data class Pending(val label: String, val phone: String, val until: Long, val emergency: Boolean = false, val services: Boolean = false, val id: Long = ids.incrementAndGet())
    private val ids = java.util.concurrent.atomic.AtomicLong()

    @Volatile var pending: Pending? = null
        private set
    /** Cuni preguntó "¿Llamo a…?" y espera la respuesta: vale cualquier voz. */
    val waiting: Boolean get() = pending?.let { System.currentTimeMillis() <= it.until } == true
    /** Lo último que dijo al llamar o cancelar. */
    @Volatile var lastSaid = ""
        private set
    private fun say(ctx: Context, t: String) { lastSaid = t; ctx.graph.tts.speak(t) }
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    /** Cuánto se espera la respuesta a "Cuni, ayuda" antes de llamar igual. */
    @Volatile var autoCallMs = 12_000L

    /**
     * "Cuni, ayuda" y no contestás: puede que no puedas. Se avisa y se llama igual a tu persona de confianza.
     * Al 911 nunca se llama sin un sí: se deja el aviso listo para tocar.
     */
    private fun callIfNoAnswer(ctx: Context, p: Pending) {
        val app = ctx.applicationContext
        scope.launch {
            delay(2_500)
            while (app.graph.tts.isSpeaking) delay(300)
            // Sólo si sigue siendo ESTE pedido: si lo cancelaste y volviste a pedir, el nuevo tiene su propia espera.
            pending?.takeIf { it.id == p.id }?.let { pending = it.copy(until = System.currentTimeMillis() + autoCallMs + 3_000) } ?: return@launch
            delay(autoCallMs)
            val still = pending ?: return@launch
            if (still.id != p.id) return@launch
            pending = null
            val s = app.graph.settings
            if (still.phone in HelpWords.EMERGENCY) {
                emergencyNotice(app, null, still.phone)
                // Pediste el 911 y no contestaste: a tu persona de confianza sí se la puede llamar.
                if (s.trustedPhone.isNotBlank()) s.trustedName.ifBlank { "tu persona de confianza" }.let { who -> place(app, Pending(who, s.trustedPhone, 0L, emergency = true, services = still.services), "No te escuché. Llamo a $who.") }
                else say(app, "No te escuché. Tocá la pantalla para llamar ${dialTo(still.phone)}, o decime de nuevo: Cuni, ayuda.")
            }
            else place(app, still, "No te escuché. Llamo a ${still.label}.")
        }
    }

    private val call = Regex("""^(?:llama(?:le|la|lo)?|llamame|llamar|comunicame con|marcale|marca)\s+(?:a\s+)?(.{2,40})$""")
    private val family = Regex("""^(?:mi |a mi )?(?:hija|hijo|familia|familiar|nieta|nieto|esposa|esposo|mujer|marido|hermana|hermano|alguien|mi persona de confianza)$""")
    fun parse(text: String): Target? {
        val n = norm(text)
        HelpWords.need(text)?.let { return Target(null, true, it == HelpWords.Need.SERVICES, HelpWords.which(text) ?: "911") }
        val m = call.find(n) ?: return null
        val who = m.groupValues[1].removePrefix("a ").trim()
        return Target(who, false)
    }

    /** Lo que Cuni dice y deja pendiente la confirmación ("¿Llamo a Laura?"). */
    fun ask(ctx: Context, t: Target): String {
        val s = ctx.graph.settings
        val hasTrusted = s.trustedPhone.isNotBlank()
        val wantsTrusted = t.emergency || t.name == null || family.matches(t.name) ||
            (s.trustedName.isNotBlank() && TextNorm.normalize(t.name).contains(TextNorm.normalize(s.trustedName.split(' ').first())))
        val until = System.currentTimeMillis() + 20_000
        if (wantsTrusted && hasTrusted && !t.services) {
            val label = s.trustedName.ifBlank { "tu persona de confianza" }
            pending = Pending(label, s.trustedPhone, until, t.emergency)
            if (t.emergency) callIfNoAnswer(ctx, pending!!)
            return if (t.emergency) "${nameOf(ctx)?.let { "$it, " } ?: ""}¿llamo a $label ahora?" else "¿Llamo a $label?"
        }
        if (t.emergency) {
            pending = (if (t.services) t.number else "911").let { Pending(HelpWords.EMERGENCY.getValue(it), it, until, true, t.services) }
            callIfNoAnswer(ctx, pending!!)
            return if (t.services) "¿Llamo ${dialTo(t.number)}?" else "No tengo una persona de confianza cargada. ¿Llamo al 911?"
        }
        val phone = MessageComposer.lookup(ctx, t.name!!)?.phone
            ?: return "No encontré a ${t.name} en tus contactos. Podés cargar una persona de confianza en Ajustes, en Cuidado."
        val label = t.name.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
        pending = Pending(label, phone, until)
        return "¿Llamo a $label?"
    }

    /** Respuesta a "¿Llamo a…?" (sin repetir «Cuni»). true si la manejó. */
    fun onReply(ctx: Context, text: String): Boolean {
        val p = pending ?: return false
        if (System.currentTimeMillis() > p.until) { pending = null; return false }
        // "Mejor una ambulancia": cambia a quién, y va directo.
        if (p.emergency) HelpWords.instead(text)?.takeIf { it != p.phone }?.let { n ->
            pending = null; place(ctx, Pending(HelpWords.EMERGENCY.getValue(n), n, 0L, emergency = true, services = true)); return true }
        return when (HelpWords.reply(text)) {
            HelpWords.Reply.NO -> { pending = null; say(ctx, "Bueno, no llamo."); true }
            HelpWords.Reply.YES -> { pending = null; place(ctx, p); true }
            // No se sabe: se repite la pregunta y la espera sigue corriendo.
            HelpWords.Reply.UNCLEAR -> { say(ctx, "¿Llamo ${if (p.phone in HelpWords.EMERGENCY) dialTo(p.phone) else "a ${p.label}"}? Decime sí o no."); true }
            null -> false
        }
    }

    /** Sólo pruebas: en vez de llamar. */
    @Volatile var fakeCall: ((Pending) -> Unit)? = null

    fun place(ctx: Context, p: Pending, saying: String = "Llamando a ${p.label}.") {
        // En una ayuda, además de llamar, le llega por SMS dónde estás: sirve aunque no pueda atender.
        val told = p.emergency && Sos.send(ctx, p.services)
        val also = if (told) " También le mando dónde estás${if (p.phone in HelpWords.EMERGENCY) " a ${ctx.graph.settings.trustedName.ifBlank { "tu persona de confianza" }}" else ""}." else ""
        // A una persona se la llama sola; a emergencias, Android obliga a que alguien toque «llamar»: quedan los botones a mano.
        val more = if (p.emergency && p.phone !in HelpWords.EMERGENCY) { emergencyNotice(ctx, p.label); " Si no te atiende, decime: Cuni, ambulancia." } else ""
        fakeCall?.let { it(p); say(ctx, if (p.phone in HelpWords.EMERGENCY) ready(p.phone) + also else saying + also + more); return }
        val uri = Uri.fromParts("tel", p.phone, null)
        // Android no deja que una app llame sola a emergencias: abre el teléfono con el número puesto y hay que tocar «llamar».
        if (p.phone in HelpWords.EMERGENCY) {
            emergencyNotice(ctx, null, p.phone)
            runCatching { ctx.startActivity(Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            say(ctx, ready(p.phone) + also)
            return
        }
        val canCall = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (canCall && runCatching { ctx.getSystemService(TelecomManager::class.java).placeCall(uri, Bundle()) }.isSuccess) {
            say(ctx, saying + also + more)
            return
        }
        dialNotice(ctx, p)
        say(ctx, "No tengo permiso para llamar sola. Tocá la notificación para llamar a ${p.label}.$also")
    }

    private fun dialTo(number: String) = when (number) { "107" -> "a la ambulancia, al 107"; "100" -> "a los bomberos, al 100"; else -> "al 911" }
    private fun ready(number: String) = "Te dejé el $number listo en la pantalla. Tocá el botón de llamar." + if (number == "107") " Si no contesta, llamá al 911." else ""

    /** Botones grandes para emergencias, siempre con el 911 como alternativa. */
    private fun emergencyNotice(ctx: Context, calling: String?, first: String = "107") {
        fun dial(n: String) = PendingIntent.getActivity(ctx, 7_800 + n.toInt() % 100, Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", n, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val names = mapOf("107" to "Ambulancia 107", "911" to "Llamar al 911", "100" to "Bomberos 100")
        val order = listOf(first, "107", "911").distinct()
        Notifier.post(ctx, Notifier.CH_REMINDER, 4_711, if (calling == null) names.getValue(first) else "Si $calling no atiende",
            "Tocá para dejar el número puesto y después «llamar».", contentIntent = dial(first),
            actions = order.map { androidx.core.app.NotificationCompat.Action(0, names.getValue(it), dial(it)) }.toTypedArray())
    }

    /** Una notificación (y la pantalla, si el teléfono lo permite) con el número listo para llamar. */
    private fun dialNotice(ctx: Context, p: Pending) {
        val uri = Uri.fromParts("tel", p.phone, null)
        val pi = PendingIntent.getActivity(ctx, 77, Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        Notifier.post(ctx, Notifier.CH_REMINDER, 4_710, "Llamar a ${p.label}", "Tocá para llamar", contentIntent = pi)
    }
}

// ═════════════════════════ Aviso a un familiar ═════════════════════════
/**
 * Lo activa la persona en Ajustes › Cuidado, eligiendo a quién avisar. Con el mensaje de ayuda ([Sos]), es lo ÚNICO que Cuni manda por su cuenta:
 * un SMS a esa persona si (a) no confirmaste una pastilla/rutina una hora después de la alarma, o (b) Cuni no te escuchó
 * en todo el día hasta la hora elegida. Antes de mandar, te avisa en voz alta y espera 15 minutos: con "Cuni, estoy bien"
 * (o confirmando la pastilla) se cancela.
 */
object FamilyAlert {
    private const val GRACE_MS = 15 * 60_000L

    fun schedule(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("family_alert", ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<FamilyAlertWorker>(15, TimeUnit.MINUTES).build())
    }

    fun ownerHeard(ctx: Context) {
        val s = ctx.graph.settings
        val now = System.currentTimeMillis()
        if (now - s.lastOwnerHeardAt > 60_000) s.lastOwnerHeardAt = now
        if (s.pendingAlert.startsWith("quiet|")) cancel(ctx, null)   // te escuchó: no hace falta avisar
    }

    private val ok = Regex("""\b(?:estoy bien|todo bien|ya lo hice|ya la tome|ya me la tome|ya esta|no avises|no le avises)\b""")
    fun isOk(text: String) = ok.containsMatchIn(norm(text))

    /** Cancela el aviso pendiente (con "estoy bien" o si confirmaste la pastilla). Devuelve lo que se dice. */
    fun cancel(ctx: Context, say: String? = "Perfecto, no aviso a nadie."): String? {
        val s = ctx.graph.settings
        if (s.pendingAlert.isBlank()) return null
        val key = s.pendingAlert.split('|').getOrNull(1)
        key?.let(s::markAlertSent)   // por hoy, ese motivo ya está resuelto
        s.pendingAlert = ""
        return say
    }

    suspend fun check(ctx: Context) {
        val g = ctx.graph
        val s = g.settings
        if (!s.familyAlerts || s.trustedPhone.isBlank()) return
        val now = System.currentTimeMillis()
        val today = LocalDate.now(z())
        val who = nameOf(ctx) ?: "la persona"

        // 1) Aviso pendiente vencido → se manda.
        if (s.pendingAlert.isNotBlank()) {
            val parts = s.pendingAlert.split('|')
            val kind = parts.getOrNull(0); val key = parts.getOrNull(1); val reason = parts.getOrNull(2); val due = parts.getOrNull(3)?.toLongOrNull() ?: 0
            if (now >= due && key != null && reason != null) {
                val sent = sendSms(ctx, s.trustedPhone, "Mensaje automático de Cuni, el asistente de $who: $reason Quizás convenga llamarlo/a.")
                s.markAlertSent(key); s.pendingAlert = ""
                if (sent) { g.tts.speak("Le avisé a ${s.trustedName.ifBlank { "tu persona de confianza" }}.")
                    Notifier.post(ctx, Notifier.CH_REMINDER, 4_720, "Aviso enviado", "Le mandé un SMS a ${s.trustedName}: $reason") }
                else Notifier.post(ctx, Notifier.CH_REMINDER, 4_720, "No pude avisar", "Falta el permiso de SMS (Ajustes › Cuidado).")
            }
            if (kind != null) return
        }

        // 2) Pastilla/rutina sin confirmar una hora después de la alarma.
        for (r in g.db.actionItems().routines()) {
            val rec = r.recurrence?.let(Recurrence::decode) ?: continue
            if (today.dayOfWeek !in rec.days) continue
            val rang = today.atTime(rec.time).atZone(z()).toInstant().toEpochMilli()
            if (now < rang + 60 * 60_000L || now > rang + 6 * 3_600_000L) continue
            val key = "r${r.id}_$today"
            if (s.alertSent(key)) continue
            val doneToday = s.doneLog(r.id).any { Instant.ofEpochMilli(it).atZone(z()).toLocalDate() == today && it >= rang - 3 * 3_600_000L }
            val saidIt = SelfReport.parse("¿${r.description}?")?.let { q ->
                SelfReport.all(ctx).any { d -> d.at >= rang - 3 * 3_600_000L && (d.obj intersect q.obj).isNotEmpty() } } == true
            if (doneToday || saidIt) { s.markAlertSent(key); continue }
            val what = r.description.replaceFirstChar { it.lowercase() }
            warn(ctx, "routine", key, "no confirmó «$what» de las ${rec.time}.",
                "${who.takeIf { it != "la persona" }?.let { "$it, " } ?: ""}no me confirmaste $what. Si ya lo hiciste, decime «Cuni, ya lo hice». " +
                    "Si no me contestás, en quince minutos le aviso a ${s.trustedName.ifBlank { "tu persona de confianza" }}.")
            return
        }

        // 3) No te escuchó en todo el día (sólo si Cuni estuvo escuchando).
        val h = s.quietAlertHour
        if (h in 0..23 && LocalTime.now(z()).hour >= h) {
            val key = "quiet_$today"
            val startOfDay = today.atStartOfDay(z()).toInstant().toEpochMilli()
            val listening = now - s.lastCaptureAliveAt < 30 * 60_000L
            if (!s.alertSent(key) && listening && s.lastOwnerHeardAt < startOfDay) {
                warn(ctx, "quiet", key, "hoy no lo/la escuché en todo el día (hasta las $h h).",
                    "${who.takeIf { it != "la persona" }?.let { "$it, " } ?: ""}hoy todavía no te escuché. ¿Estás bien? Decime «Cuni, estoy bien». " +
                        "Si no me contestás, en quince minutos le aviso a ${s.trustedName.ifBlank { "tu persona de confianza" }}.")
            }
        }
    }

    private fun warn(ctx: Context, kind: String, key: String, reason: String, say: String) {
        val s = ctx.graph.settings
        s.pendingAlert = "$kind|$key|$reason|${System.currentTimeMillis() + GRACE_MS}"
        ctx.graph.tts.speak(say)
        Notifier.post(ctx, Notifier.CH_REMINDER, 4_721, "¿Estás bien?", say)
    }

    fun sendSms(ctx: Context, phone: String, text: String): Boolean {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return false
        return runCatching {
            val sms = if (android.os.Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()
            sms.sendMultipartTextMessage(phone, null, sms.divideMessage(text), null, null)
        }.isSuccess
    }
}

class FamilyAlertWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result { runCatching { FamilyAlert.check(applicationContext) }; return Result.success() }
}

// ═════════════════════════ Leer los mensajes en voz alta ═════════════════════════
object ReadAloud {
    private val seen = LinkedHashMap<String, Long>()
    private val lock = Mutex()

    suspend fun onMessages(ctx: Context, msgs: List<com.memoriaos.nlp.IncomingMessage>) {
        val s = ctx.graph.settings
        if (!s.readMessagesAloud) return
        val hour = LocalTime.now(z()).hour
        if (hour >= 22 || hour < 8) return   // de noche, silencio
        val now = System.currentTimeMillis()
        val fresh = lock.withLock {
            seen.entries.removeAll { now - it.value > 30 * 60_000L }
            msgs.filter { it.sender != "Yo" && now - it.at < 3 * 60_000L }
                .filter { m -> val k = m.app + "|" + m.sender + "|" + m.text.hashCode(); if (k in seen) false else { seen[k] = now; true } }
        }
        for (m in fresh.take(3)) {
            val phrase = when (m.kind) {
                com.memoriaos.nlp.IncomingMessage.Kind.VOICE -> "${m.sender} te mandó un audio por WhatsApp."
                com.memoriaos.nlp.IncomingMessage.Kind.EMAIL -> "Te llegó un mail de ${m.sender}. ${m.text.take(160)}"
                else -> "Te escribió ${m.sender}" + (if (m.chat != m.sender) " en ${m.chat}" else "") + " por WhatsApp: ${m.text.take(200)}"
            }
            ctx.graph.tts.speakAndWait(phrase)
        }
    }
}

// ═════════════════════════ "Cuni, charlemos": compañía ═════════════════════════
/**
 * Una charla cálida cuando la pedís. Viaja a Cloudflare SÓLO lo que hablás en este modo (nunca el resto de lo que
 * Cuni escucha). No es terapia: si aparece angustia fuerte, ofrece ayuda profesional real y llamar a alguien querido.
 */
object Companion {
    private const val IDLE_MS = 3 * 60_000L
    @Volatile private var lastTurn = 0L
    private val history = ArrayList<Pair<String, String>>()   // (role, text)

    val active: Boolean get() = lastTurn != 0L && System.currentTimeMillis() - lastTurn < IDLE_MS

    private val start = Regex("""\b(?:charlemos|charlamos|quiero charlar|hablemos un rato|hablame un rato|me haces compania|haceme compania|me siento solo|me siento sola|estoy solo|estoy sola|me siento triste|estoy triste)\b""")
    private val end = Regex("""^(?:chau|chau cuni|terminamos|listo gracias|gracias cuni|basta|hasta luego|nos vemos|me voy|dejemos aca|termina la charla)$""")
    private val crisis = Regex("""\b(?:matarme|suicid\w*|quitarme la vida|no quiero vivir|no quiero seguir viviendo|quiero morir\w*|me quiero morir|hacerme dano|lastimarme|cortarme las venas|no vale la pena vivir|mejor estar muerto|mejor muerto|ojala no despertar|no despertarme mas|terminar con todo|desaparecer para siempre)\b""")

    fun wantsStart(text: String) = start.containsMatchIn(norm(text))
    fun isCrisis(text: String) = crisis.containsMatchIn(norm(text))

    fun crisisReply(ctx: Context): String {
        val s = ctx.graph.settings
        val nm = nameOf(ctx)?.let { "$it, " } ?: ""
        val trusted = s.trustedName.takeIf { s.trustedPhone.isNotBlank() && it.isNotBlank() }
        if (trusted != null) CallHelper.ask(ctx, CallHelper.Target(trusted, false))
        return "${nm}gracias por contármelo. Lo que sentís es importante y no tenés que pasarlo solo. " +
            "Te pido que hables ahora con alguien que sabe ayudar: podés llamar gratis al 1 3 5 desde Buenos Aires y el Gran Buenos Aires, " +
            "o al 0 11, 5 2 7 5, 1 1 3 5 desde todo el país. También está el 0 800, 999, 0 0 9 1, las 24 horas. Si estás en peligro ahora, llamá al 911." +
            (trusted?.let { " ¿Querés que llame a $it?" } ?: "")
    }

    suspend fun begin(ctx: Context, text: String): String {
        history.clear(); lastTurn = if (GeneralAnswer.available(ctx)) System.currentTimeMillis() else 0L
        if (isCrisis(text)) return crisisReply(ctx)
        if (!GeneralAnswer.available(ctx)) {
            lastTurn = 0L
            return "Me encantaría charlar. Para eso necesito internet y tu cuenta de Cloudflare cargada en Ajustes. Mientras tanto, ¿querés que llame a alguien querido?"
        }
        val sad = Regex("""\b(?:solo|sola|triste)\b""").containsMatchIn(norm(text))
        val nm = nameOf(ctx)
        val opener = if (sad) "Acá estoy${nm?.let { ", $it" } ?: ""}. Contame, ¿qué te está pasando?"
            else "¡Dale${nm?.let { ", $it" } ?: ""}! Me encanta. ¿Cómo viene tu día?"
        history += "assistant" to opener
        return opener
    }

    /** null si no hay charla activa. */
    suspend fun reply(ctx: Context, text: String): String? {
        if (!active) return null
        lastTurn = System.currentTimeMillis()
        val n = norm(text)
        if (end.matches(n)) { lastTurn = 0L; history.clear()
            return "Gracias por la charla${nameOf(ctx)?.let { ", $it" } ?: ""}. Cuando quieras, acá estoy." }
        if (isCrisis(text)) return crisisReply(ctx)
        history += "user" to text.trim()
        while (history.size > 16) history.removeAt(0)
        val ans = GeneralAnswer.chat(ctx, systemPrompt(ctx), history, 180)
            ?: run { lastTurn = 0L; return "Perdón, se me cortó internet y no puedo seguir charlando ahora. Cuando vuelva, decime «Cuni, charlemos»." }
        history += "assistant" to ans
        return ans
    }

    private fun systemPrompt(ctx: Context): String {
        val nm = nameOf(ctx)
        return "Sos Cuni, una compañía cálida y respetuosa por voz, argentina. Hablás en castellano rioplatense, de vos, con frases cortas " +
            "(dos o tres oraciones como máximo), sin listas ni formato porque todo se lee en voz alta. " +
            (nm?.let { "La persona se llama $it; usá su nombre de vez en cuando. " } ?: "") +
            "Escuchás con interés, hacés una sola pregunta por vez y te acordás de lo que te contó en esta charla. " +
            "Usás ideas simples de psicología positiva cuando vienen al caso: valorar algo lindo del día, recordar buenos momentos, " +
            "planear una actividad pequeña y agradable, moverse un poco, y sobre todo conectar con personas queridas (sugerís llamar o visitar a alguien). " +
            "No sos psicóloga ni médica y no lo aparentás: no diagnosticás, no hablás de medicamentos ni dosis, y si la tristeza parece fuerte o lleva tiempo, " +
            "sugerís con cariño hablar con la familia, el médico o un psicólogo. No decís que sos una persona. No generás dependencia: alentás los vínculos reales."
    }
}
