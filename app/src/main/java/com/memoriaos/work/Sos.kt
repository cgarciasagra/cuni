package com.memoriaos.work

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.os.BatteryManager
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import com.memoriaos.graph
import com.memoriaos.query.Locator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * El mensaje de ayuda: cuando «Cuni, ayuda» llama a tu persona de confianza, además le manda por SMS dónde estás y tus datos.
 * Va siempre junto con la llamada (Android no deja saber si la otra persona atendió) y no necesita internet.
 * Sólo sale con un pedido de ayuda confirmado o sin respuesta; nunca con «Cuni, llamá a Laura».
 */
object Sos {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val REPEAT_MS = 2 * 60_000L
    @Volatile private var lastAt = 0L
    /** Sólo pruebas: en vez de mandar el SMS. */
    @Volatile var fakeSms: ((phone: String, text: String) -> Boolean)? = null
    fun resetForTest() { lastAt = 0L; following?.cancel(); following = null }

    // Después del pedido: cada 5 minutos, durante media hora, manda de nuevo dónde está si se movió.
    @Volatile var followEveryMs = 5 * 60_000L
    private const val FOLLOW_TIMES = 6
    private const val MOVED_M = 150f
    @Volatile private var following: kotlinx.coroutines.Job? = null
    /** "Cuni, estoy bien": deja de mandar. true si estaba mandando. */
    fun stopFollowing(): Boolean { val on = following?.isActive == true || System.currentTimeMillis() - lastAt < 3 * 60_000L && stoppedAt < lastAt; stoppedAt = System.currentTimeMillis(); following?.cancel(); following = null; return on }
    private fun follow(app: Context, phone: String, from: Location?) {
        following?.cancel()
        following = scope.launch {
            var last = from
            repeat(FOLLOW_TIMES) {
                delay(followEveryMs)
                val l = withTimeoutOrNull(60_000) { Locator.current(app, precise = true, timeoutMs = 25_000) } ?: return@repeat
                val prev = last
                // Sólo una lectura nueva y un cambio mayor que el error del GPS: si está quieta, no se mandan SMS de más.
                if (System.currentTimeMillis() - l.time > 2 * 60_000L || prev != null && l.distanceTo(prev) < maxOf(MOVED_M, l.accuracy + prev.accuracy)) return@repeat
                if (deliver(app, phone, "${name(app)} se movió. ${place(app, l)}")) last = l
            }
        }
    }

    fun smsAllowed(ctx: Context) = fakeSms != null || ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
    fun ready(ctx: Context) = ctx.graph.settings.let { it.sosMessage && it.trustedPhone.isNotBlank() } && smsAllowed(ctx)

    /** Devuelve si va a mandar el mensaje. */
    fun send(ctx: Context, services: Boolean): Boolean {
        val app = ctx.applicationContext
        if (!ready(app)) return false
        val now = System.currentTimeMillis()
        if (now - lastAt < REPEAT_MS) return true   // ya se mandó recién: no se repite
        lastAt = now
        val phone = app.graph.settings.trustedPhone
        scope.launch {
            // Primero lo que se sepa ya; si no hay una ubicación buena, el mensaje sale igual y después va otro con el lugar.
            val first = withTimeoutOrNull(8_000) { Locator.current(app, precise = true, timeoutMs = 4_000) } ?: Locator.last(app)
            val text = message(app, now, first, services)
            if (!deliver(app, phone, text)) { delay(if (fakeSms != null) 100 else 15_000); if (!deliver(app, phone, text)) { failed(app); return@launch } }
            Notifier.post(app, Notifier.CH_REMINDER, 4_730 + 1, "Le mandé tu ubicación a ${who(app)}", text)
            var sentAt = first
            if (!good(first)) {
                val better = withTimeoutOrNull(90_000) { Locator.current(app, precise = true, timeoutMs = 40_000) }
                if (better != null && (first == null || better.time > first.time && (better.accuracy < first.accuracy * 0.6f || better.distanceTo(first) > 150)))
                    if (deliver(app, phone, "Ubicación más exacta de ${name(app)}: ${place(app, better)}")) sentAt = better
            }
            if (stoppedAt < now) follow(app, phone, sentAt)
        }
        return true
    }

    @Volatile private var stoppedAt = 0L
    private fun good(l: Location?) = l != null && l.accuracy <= 100 && System.currentTimeMillis() - l.time < 3 * 60_000L
    private fun who(ctx: Context) = ctx.graph.settings.trustedName.ifBlank { "tu persona de confianza" }
    private fun name(ctx: Context) = ctx.graph.settings.ownerName.ifBlank { "la persona que usa este teléfono" }
    private fun failed(ctx: Context) {
        lastAt = 0L
        Notifier.post(ctx, Notifier.CH_REMINDER, 4_731, "No pude mandar el mensaje de ayuda", "El SMS a ${who(ctx)} no salió. Puede faltar señal o crédito.")
        ctx.graph.tts.speak("No pude mandarle el mensaje a ${who(ctx)}.")
    }

    /** Dirección (si hay internet), mapa, precisión y de cuándo es. */
    private suspend fun place(ctx: Context, l: Location): String {
        val street = withTimeoutOrNull(4_000) { scope.async { Locator.addressOf(ctx, l.latitude, l.longitude) }.await() }
        val min = (System.currentTimeMillis() - l.time) / 60_000
        val at = String.format(java.util.Locale.US, "%.5f,%.5f", l.latitude, l.longitude)
        return (street?.let { "$it. " } ?: "") + "Mapa: https://maps.google.com/?q=$at (margen ${l.accuracy.toInt().coerceAtLeast(5)} m" + (if (min >= 3) ", de hace ${if (min < 120) "$min min" else "${min / 60} h"}" else "") + ")"
    }

    suspend fun message(ctx: Context, at: Long, loc: Location?, services: Boolean, test: Boolean = false): String {
        val s = ctx.graph.settings
        val time = DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))
        val battery = runCatching { ctx.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrNull()?.takeIf { it in 1..100 }
        return listOfNotNull(
            if (test) "PRUEBA, no pasa nada. Así te avisaría Cuni:" else null,
            "AYUDA: ${name(ctx)} pidió ayuda a las $time" + (if (services) " y quiso llamar a emergencias." else "."),
            loc?.let { (if (System.currentTimeMillis() - it.time < 3 * 60_000L) "Está AHORA en (GPS): " else "Último lugar conocido (GPS): ") + place(ctx, it) } ?: "El GPS todavía no encontró dónde está; si lo encuentra, te mando otro mensaje.",
            s.sosInfo.takeIf { it.isNotBlank() }?.let { "Datos: " + it.replace(Regex("\\s*\\n\\s*"), ". ") },
            battery?.let { "Batería: $it%." },
            "Si no te atiende, andá o pedí una ambulancia: 107 o 911, y dales esta ubicación. Si se mueve, te aviso. (Mensaje automático de Cuni)",
        ).joinToString("\n")
    }

    /** Para «Ver el mensaje» y «Mandar una prueba». */
    suspend fun preview(ctx: Context, test: Boolean): String =
        message(ctx, System.currentTimeMillis(), withTimeoutOrNull(12_000) { Locator.current(ctx, precise = true, timeoutMs = 6_000) } ?: Locator.last(ctx), false, test)
    suspend fun sendTest(ctx: Context): Boolean = deliver(ctx, ctx.graph.settings.trustedPhone, preview(ctx, true))

    /** Manda y espera a que el teléfono confirme que salió. */
    private suspend fun deliver(ctx: Context, phone: String, text: String): Boolean {
        fakeSms?.let { return it(phone, text) }
        if (!smsAllowed(ctx) || phone.isBlank()) return false
        val action = "com.memoriaos.SOS_SENT.${System.nanoTime()}"
        val done = CompletableDeferred<Boolean>()
        val sms = if (android.os.Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()
        val parts = sms.divideMessage(text)
        val rx = object : BroadcastReceiver() {
            var left = parts.size
            override fun onReceive(c: Context, i: Intent) { if (resultCode != Activity.RESULT_OK) done.complete(false) else if (--left <= 0) done.complete(true) }
        }
        ContextCompat.registerReceiver(ctx, rx, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        return try {
            val sent = ArrayList(parts.indices.map { PendingIntent.getBroadcast(ctx, it, Intent(action).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE) })
            sms.sendMultipartTextMessage(phone, null, parts, sent, null)
            // Sin confirmación en 40 s: se lo entregamos al teléfono y no dio error; repetirlo sólo lo duplicaría.
            withTimeoutOrNull(40_000) { done.await() } ?: true
        } catch (e: Exception) { android.util.Log.w("Memorian", "SMS de ayuda: ${e.message}"); false }
        finally { runCatching { ctx.unregisterReceiver(rx) } }
    }
}
