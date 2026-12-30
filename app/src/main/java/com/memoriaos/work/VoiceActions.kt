package com.memoriaos.work

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.memoriaos.core.CaptureSession
import com.memoriaos.data.PersonEntity
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import com.memoriaos.nlp.VoiceCommands
import com.memoriaos.service.MemoryForegroundService
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.URLEncoder

/** "Cuni, grabá esta charla" … "Cuni, listo": guarda la charla en curso, sólo cuando se lo pedís. */
object TalkRecorder {
    /** Se corta con "Cuni, listo", el botón, 10 min sin voces o, a lo sumo, 3 h. */
    const val MAX_MS = 3 * 60 * 60_000L
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    val recording: Boolean get() = MemoryForegroundService.ui.value.forcedUntil > System.currentTimeMillis()
    @Volatile private var askedAt = 0L
    /** Se acaba de pedir: hay que dejarle el micrófono a la grabación. */
    val starting: Boolean get() = System.currentTimeMillis() - askedAt < 15_000

    /** Devuelve lo que hay que decir; empieza a grabar cuando Cuni termina de decirlo. */
    fun start(ctx: Context): String {
        if (!MemoryForegroundService.ui.value.running) return "Primero tocá «Empezar a escuchar» en Inicio, y después pedime que grabe."
        if (recording) return "Ya la estoy grabando. Para terminar, decime: Cuni, listo."
        val app = ctx.applicationContext
        askedAt = System.currentTimeMillis()
        scope.launch {
            kotlinx.coroutines.delay(800)
            val t0 = System.currentTimeMillis()
            while (app.graph.tts.isSpeaking && System.currentTimeMillis() - t0 < 12_000) kotlinx.coroutines.delay(100)
            com.memoriaos.query.VoiceAssistant.quiet()   // lo que se diga ahora es la charla, no una pregunta para Cuni
            MemoryForegroundService.force(app, System.currentTimeMillis() + MAX_MS)
        }
        return "Listo, grabo la charla. Para terminar, decime: Cuni, listo."
    }

    /** "Cuni, listo": termina lo que se esté guardando (una persona o la charla). null = no había nada. */
    suspend fun stop(ctx: Context, name: String?, forget: Boolean, announce: Boolean = true): String? {
        val on = recording; val person = ctx.graph.settings.activeCapture() != null
        val said = PersonCapture.stop(ctx, name, forget, announce)
        if (!on || person) return said
        MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_CUT)
        MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_FORCE_OFF)
        val phrase = "Listo, guardé la charla. En unos minutos me podés preguntar por ella."
        if (announce) ctx.graph.tts.speak(phrase)
        return phrase
    }
}

/**
 * "Ahora vas a escuchar a mamá" → todo lo que se grabe desde ese momento es de Mamá:
 *  - se graba aunque vos no hables (como "Grabar esta charla"), hasta que digas "Listo, Cuni" (o 3 h);
 *  - su audio se conserva siempre y se copia a la Bóveda familiar (con huella SHA-256 y respaldo cifrado);
 *  - Cuni aprende su voz, así que en las próximas charlas la reconoce sola y también las guarda.
 * "Dejá de guardar a mamá" deshace la regla (lo ya guardado queda; se borra a mano).
 */
object PersonCapture {
    const val SESSION_MS = 3 * 60 * 60_000L
    private val familyWords = setOf("mama", "papa", "abuela", "abuelo", "abu", "nona", "nono", "tia", "tio", "hermano", "hermana",
        "hijo", "hija", "vieja", "viejo", "madre", "padre", "suegra", "suegro", "esposa", "esposo", "mujer", "marido")

    suspend fun resolveOrCreate(ctx: Context, name: String): PersonEntity {
        val g = ctx.graph
        g.queryEngine.resolvePerson(name).firstOrNull()?.let { return it }
        val n = TextNorm.normalize(name)
        val rel = if (n.split(" ").any { it in familyWords }) "familia" else "contacto"
        val id = g.db.persons().insert(PersonEntity(displayName = name.trim(), relationship = rel))
        return g.db.persons().byId(id)!!
    }

    suspend fun start(ctx: Context, name: String, announce: Boolean = true): CaptureSession {
        val g = ctx.graph
        val p = resolveOrCreate(ctx, name)
        g.settings.alwaysKeepPersons = g.settings.alwaysKeepPersons + p.id
        val now = System.currentTimeMillis()
        val sessions = g.settings.captureSessions().map { if (it.until > now) it.copy(until = now) else it }
        val s = CaptureSession(p.id, p.displayName, now, now + SESSION_MS)
        g.settings.putCaptureSessions(sessions + s)
        if (MemoryForegroundService.ui.value.running) MemoryForegroundService.force(ctx, s.until)
        else { MemoryForegroundService.start(ctx); MemoryForegroundService.force(ctx, s.until) }
        val msg = "Guardo todo lo de ${p.displayName} desde ahora"
        Notifier.post(ctx, Notifier.CH_PREP, 4_100, msg, "Grabo aunque vos no hables. Cuando terminen, decí «Listo, Cuni» o tocá Terminar.\nSus charlas van a la Bóveda y aprendo su voz para reconocerla la próxima vez.", tab = "inicio")
        if (announce && g.settings.speakConfirmations) g.tts.speak("Listo. $msg. Cuando terminen, decí: listo Cuni.")
        return s
    }

    /** Termina la sesión en curso. Con [forget] además deja de guardar automáticamente a esa persona. */
    suspend fun stop(ctx: Context, name: String?, forget: Boolean, announce: Boolean = true): String? {
        val g = ctx.graph
        val now = System.currentTimeMillis()
        val active = g.settings.activeCapture(now)
        if (active != null) {
            g.settings.putCaptureSessions(g.settings.captureSessions().map { if (it.until > now) it.copy(until = now) else it })
            MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_FORCE_OFF)
            MemoryForegroundService.send(ctx, MemoryForegroundService.ACTION_CUT)   // se procesa ya
        }
        var who = active?.name
        if (forget) {
            val p = name?.let { g.queryEngine.resolvePerson(it).firstOrNull() } ?: active?.let { g.db.persons().byId(it.personId) }
            if (p != null) { g.settings.alwaysKeepPersons = g.settings.alwaysKeepPersons - p.id; who = p.displayName }
        }
        val phrase = when {
            forget && who != null -> "Listo, ya no guardo automáticamente los audios de $who. Lo que ya guardé sigue en la Bóveda."
            active != null -> "Listo, guardo la charla con ${active.name}. En un momento está en la Bóveda."
            else -> null
        }
        if (phrase != null) {
            ctx.getSystemService(android.app.NotificationManager::class.java).cancel(4_100)
            if (announce && g.settings.speakConfirmations) g.tts.speak(phrase)
        }
        return phrase
    }
}

/** Huellas de voz de otras personas: se aprenden en una sesión "escuchá a…" y se reconocen después. */
object PersonVoices {
    const val MATCH = 0.62f

    fun file(ctx: Context, personId: Long) = File(ctx.filesDir, "voices/p_$personId.emb").apply { parentFile?.mkdirs() }

    fun load(f: File): FloatArray? = if (!f.exists()) null else runCatching {
        DataInputStream(f.inputStream()).use { i -> FloatArray(i.readInt()) { i.readFloat() } }
    }.getOrNull()

    /** Promedio móvil: cada charla nueva refina la huella (más robusta a micrófonos y ambientes distintos). */
    fun learn(ctx: Context, personId: Long, centroid: FloatArray): File {
        val f = file(ctx, personId)
        val old = load(f)
        val v = if (old == null || old.size != centroid.size) centroid.copyOf() else FloatArray(old.size) { old[it] * 0.7f + centroid[it] * 0.3f }
        val norm = kotlin.math.sqrt(v.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-6f)
        for (i in v.indices) v[i] /= norm
        DataOutputStream(f.outputStream()).use { o -> o.writeInt(v.size); v.forEach(o::writeFloat) }
        return f
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var d = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        return d / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb) + 1e-9f)
    }

    fun centroid(embs: List<FloatArray>): FloatArray? {
        if (embs.isEmpty()) return null
        val c = FloatArray(embs[0].size)
        for (e in embs) for (i in c.indices) c[i] += e[i]
        val norm = kotlin.math.sqrt(c.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-6f)
        for (i in c.indices) c[i] /= norm
        return c
    }

    /** ¿De quién es esta voz? Sólo si supera el umbral con claridad. */
    fun identify(centroid: FloatArray, prints: Map<Long, FloatArray>): Long? =
        prints.mapValues { cosine(centroid, it.value) }.filter { it.value >= MATCH }.maxByOrNull { it.value }?.key
}

/**
 * "Mandale un WhatsApp a Juan diciendo que llego tarde": deja el mensaje escrito y abre WhatsApp (o el mail)
 * con un toque. Nunca se envía solo: el último toque es tuyo (WhatsApp no permite enviar desde otras apps sin
 * abrirse, y así no hay mensajes mandados por error).
 */
object MessageComposer {
    data class Prepared(val title: String, val intent: Intent, val viaApp: String)

    fun prepare(ctx: Context, cmd: VoiceCommands.Command.Message): Prepared {
        val contact = lookup(ctx, cmd.name)
        val wantsMail = cmd.channel == VoiceCommands.Channel.EMAIL
        return if (wantsMail) {
            val subject = cmd.body.split(" ").take(6).joinToString(" ").trimEnd('.', ',')
            val to = contact?.email.orEmpty()
            val uri = Uri.parse("mailto:" + Uri.encode(to) + "?subject=" + Uri.encode(subject) + "&body=" + Uri.encode(cmd.body))
            Prepared("Mail para ${cmd.name} listo", Intent(Intent.ACTION_SENDTO, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), "tu app de correo")
        } else {
            val wa = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { installed(ctx, it) }
            val phone = contact?.phone?.let { e164(ctx, it) }
            val intent = when {
                wa != null && phone != null -> Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://wa.me/${phone.trimStart('+')}?text=" + URLEncoder.encode(cmd.body, "UTF-8"))).setPackage(wa)
                wa != null -> Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, cmd.body).setPackage(wa)
                else -> Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, cmd.body), "Enviar a ${cmd.name}")
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            Prepared(if (wa != null) "WhatsApp para ${cmd.name} listo" else "Mensaje para ${cmd.name} listo", intent, if (wa != null) "WhatsApp" else "la app que elijas")
        }
    }

    /** Desde la voz (app en segundo plano): notificación que abre el mensaje con un toque. */
    fun offer(ctx: Context, cmd: VoiceCommands.Command.Message) {
        val p = prepare(ctx, cmd)
        val id = 4_200 + (System.currentTimeMillis() % 500).toInt()
        val pi = PendingIntent.getActivity(ctx, id, p.intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val hint = if (p.intent.`package` != null && p.intent.action == Intent.ACTION_SEND) "\nElegí el chat de ${cmd.name} y enviá." else "\nTocá para abrirlo en ${p.viaApp} y enviarlo."
        Notifier.post(ctx, Notifier.CH_PREP, id, p.title, "«${cmd.body}»$hint", contentIntent = pi)
        val g = ctx.graph
        if (g.settings.speakConfirmations) g.tts.speak("Te dejé listo el mensaje para ${cmd.name}. Tocá la notificación para enviarlo.")
    }

    data class Contact(val phone: String?, val email: String?)

    fun lookup(ctx: Context, name: String): Contact? {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val cr = ctx.contentResolver
        val target = TextNorm.normalize(name)
        fun query(uri: Uri, col: String): String? = runCatching {
            cr.query(uri, arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY, col), null, null, null)?.use { c ->
                var best: String? = null
                while (c.moveToNext()) {
                    val dn = TextNorm.normalize(c.getString(0) ?: continue)
                    if (dn == target) return@use c.getString(1)
                    if (best == null && (dn.startsWith("$target ") || dn.split(" ").contains(target))) best = c.getString(1)
                }
                best
            }
        }.getOrNull()
        val phone = query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, ContactsContract.CommonDataKinds.Phone.NUMBER)
        val email = query(ContactsContract.CommonDataKinds.Email.CONTENT_URI, ContactsContract.CommonDataKinds.Email.ADDRESS)
        return if (phone == null && email == null) null else Contact(phone, email)
    }

    private fun installed(ctx: Context, pkg: String) = runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    /** Número internacional para wa.me. En Argentina los celulares llevan el 9 después del 54. */
    fun e164(ctx: Context, raw: String): String? {
        val iso = ctx.getSystemService(TelephonyManager::class.java)?.let { it.networkCountryIso.ifBlank { it.simCountryIso } }?.uppercase().orEmpty().ifBlank { "AR" }
        var e = PhoneNumberUtils.formatNumberToE164(raw, iso) ?: raw.filter { it.isDigit() || it == '+' }.takeIf { it.startsWith("+") } ?: return null
        if (e.startsWith("+54") && !e.startsWith("+549")) e = "+549" + e.removePrefix("+54")
        return e
    }
}
