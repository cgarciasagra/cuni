package com.memoriaos.work

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.memoriaos.audio.Wav
import com.memoriaos.graph
import com.memoriaos.nlp.VoiceCommands
import com.memoriaos.query.GeneralAnswer
import com.memoriaos.service.MemoryForegroundService
import com.memoriaos.stt.CloudflareStt
import com.memoriaos.stt.GoogleStt
import com.memoriaos.stt.GroqStt
import com.memoriaos.stt.SttFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * «Revisar que todo funcione»: prueba EN ESTE teléfono lo que un emulador no puede probar (el reconocedor de Google, tus
 * claves, la velocidad real) y lo que Android puede tener apagado. Cada punto dice qué hacer si falla.
 */
object Checkup {
    enum class Level { OK, WARN, BAD }
    /** [permission] se pide en el momento; [open] abre la pantalla de Android que lo arregla. */
    class Item(val title: String, val level: Level, val detail: String, val permission: String? = null, val open: Intent? = null)

    private fun has(ctx: Context, p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    private fun secs(ms: Long) = "%.1f s".format(java.util.Locale("es", "AR"), ms / 1000.0)

    suspend fun run(ctx: Context, onItem: suspend (Item) -> Unit) = withContext(Dispatchers.Default) {
        val g = ctx.graph; val s = g.settings
        val app = Uri.parse("package:${ctx.packageName}")
        val appScreen = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)

        // ── Escuchar ──
        val mic = has(ctx, Manifest.permission.RECORD_AUDIO)
        onItem(if (!mic) Item("Micrófono", Level.BAD, "Sin permiso: Cuni no puede escucharte.", permission = Manifest.permission.RECORD_AUDIO)
            else if (!MemoryForegroundService.ui.value.running) Item("Micrófono", Level.WARN, "Tiene permiso, pero la escucha está apagada. Prendela en Inicio.")
            else Item("Micrófono", Level.OK, "Cuni está escuchando."))
        val pm = ctx.getSystemService(PowerManager::class.java)
        onItem(if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) Item("Batería", Level.OK, "Android no va a cerrar Cuni para ahorrar batería." +
                if (Build.MANUFACTURER.equals("xiaomi", true)) " En Xiaomi revisá también que «Inicio automático» esté activado para Cuni." else "", open = appScreen.takeIf { Build.MANUFACTURER.equals("xiaomi", true) })
            else Item("Batería", Level.BAD, "Android puede cerrar Cuni para ahorrar batería y dejaría de escucharte.", open = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)))
        onItem(if (g.models.ownerAnchor.exists()) Item("Tu voz", Level.OK, "Registrada." + g.voices.voices.size.let { if (it > 0) " Además aprendí $it muestras con «¿Quién era?»." else "" })
            else Item("Tu voz", Level.WARN, "Falta registrarla en Ajustes, «Tu voz»: sin eso tus charlas no se guardan bien."))

        // ── Alarmas ──
        val am = ctx.getSystemService(android.app.AlarmManager::class.java)
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        onItem(if (exact) Item("Alarmas puntuales", Level.OK, "Android deja que suenen a la hora exacta.")
            else Item("Alarmas puntuales", Level.BAD, "Android no deja que suenen a la hora exacta.", open = if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, app) else null))
        val nm = ctx.getSystemService(NotificationManager::class.java)
        Notifier.ensureChannels(ctx)
        val muted = nm.getNotificationChannel(Notifier.CH_REMINDER)?.importance == NotificationManager.IMPORTANCE_NONE
        onItem(if (!nm.areNotificationsEnabled()) Item("Notificaciones", Level.BAD, "Apagadas: no ves los avisos.",
                permission = if (Build.VERSION.SDK_INT >= 33 && !has(ctx, Manifest.permission.POST_NOTIFICATIONS)) Manifest.permission.POST_NOTIFICATIONS else null,
                open = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            else if (muted) Item("Notificaciones", Level.BAD, "Los «Recordatorios» están silenciados en Android.", open = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            else Item("Notificaciones", Level.OK, "Activadas."))
        onItem(if (AlarmRingService.fullScreenAllowed(ctx)) Item("Pantalla de la alarma", Level.OK, "Se enciende sola con el motivo.")
            else Item("Pantalla de la alarma", Level.WARN, "La alarma suena, pero la pantalla no se enciende.", open = AlarmRingService.fullScreenSettingsIntent(ctx)))
        val au = ctx.getSystemService(AudioManager::class.java)
        val vol = au.getStreamVolume(AudioManager.STREAM_ALARM) * 100 / au.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
        onItem(Item("Volumen de alarma", if (vol >= 40) Level.OK else Level.WARN, if (vol >= 40) "Está en $vol %." else "Está bajo ($vol %). Cuni lo sube mientras suena, pero conviene dejarlo más alto."))

        // ── Ayuda ──
        onItem(if (s.trustedPhone.isBlank()) Item("Ayuda", Level.BAD, "Falta la persona de confianza: cargala en Ajustes, «Cuidado». Sin ella, «Cuni, ayuda» sólo puede dejarte el 911 listo en la pantalla.")
            else if (!has(ctx, Manifest.permission.CALL_PHONE)) Item("Ayuda", Level.BAD, "Cuni no tiene permiso para llamar a ${s.trustedName.ifBlank { "tu persona de confianza" }}.", permission = Manifest.permission.CALL_PHONE)
            else Item("Ayuda", Level.OK, "«Cuni, ayuda» llama a ${s.trustedName.ifBlank { "tu persona de confianza" }}."))
        if (s.trustedPhone.isNotBlank() && s.sosMessage) {
            val who = s.trustedName.ifBlank { "tu persona de confianza" }
            onItem(if (!has(ctx, Manifest.permission.SEND_SMS)) Item("Mensaje de ayuda", Level.BAD, "Cuni no tiene permiso para mandarle un SMS a $who.", permission = Manifest.permission.SEND_SMS)
                else Item("Mensaje de ayuda", Level.OK, "Al pedir ayuda, le mando a $who un SMS con tus datos." + if (s.sosInfo.isBlank()) " Podés agregar tu domicilio u obra social en Ajustes, «Cuidado»." else ""))
            val gps = ctx.getSystemService(android.location.LocationManager::class.java)?.let { it.isLocationEnabled } == true
            onItem(if (!has(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) Item("Ubicación para la ayuda", Level.BAD, "Falta el permiso de ubicación exacta: el mensaje saldría sin decir dónde estás.", permission = Manifest.permission.ACCESS_FINE_LOCATION)
                else if (!gps) Item("Ubicación para la ayuda", Level.BAD, "La ubicación del teléfono está apagada.", open = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                else com.memoriaos.query.Locator.current(ctx, precise = true, timeoutMs = 8_000).let { l -> if (l != null) Item("Ubicación para la ayuda", Level.OK, "Sé dónde estás, con un margen de ${l.accuracy.toInt()} m.")
                    else Item("Ubicación para la ayuda", Level.WARN, "Ahora no pude saber dónde estás. Probá cerca de una ventana.") })
        }
        onItem(if (g.tts.isReady) Item("Voz de Cuni", Level.OK, "Puede hablarte.")
            else Item("Voz de Cuni", Level.BAD, "Falta la voz en castellano del teléfono.", open = Intent("com.android.settings.TTS_SETTINGS")))

        // ── Entenderte: la misma frase grabada, con cada reconocedor, midiendo cuánto tarda en este teléfono ──
        val pcm = runCatching {
            val f = File(ctx.cacheDir, "chequeo.wav")
            ctx.assets.open("chequeo_cuni.wav").use { i -> f.outputStream().use { i.copyTo(it) } }
            Wav.read(f)
        }.getOrNull()
        val online = SttFactory.online(ctx)
        onItem(if (online) Item("Internet", Level.OK, "Hay conexión.") else Item("Internet", Level.WARN, "Sin conexión: sin internet Cuni sólo escucha, avisa con las alarmas y llama por ayuda."))
        var quick = 0
        if (pcm != null) {
            suspend fun hear(title: String, block: suspend () -> String?): Item {
                val t0 = System.currentTimeMillis()
                var error: String? = null
                // En su propia tarea: si la conexión se traba, no se la espera más de 12 s.
                val job = scope.async { runCatching { block() }.onFailure { error = it.message }.getOrNull() }
                val text = withTimeoutOrNull(12_000) { job.await() }?.trim()
                val ms = System.currentTimeMillis() - t0
                if (text.isNullOrBlank()) return Item(title, Level.WARN, if (ms >= 12_000) "No contestó en 12 s." else error ?: "No devolvió nada.")
                val understood = VoiceCommands.parse(VoiceCommands.collapseWake(text), true) != null
                if (understood && ms < 4_000) quick++
                return Item(title, if (understood && ms < 4_000) Level.OK else Level.WARN, "Entendió «$text» en ${secs(ms)}." + if (!understood) " No reconoció el pedido." else if (ms >= 4_000) " Es lento." else "")
            }
            val state = GoogleStt.prepare(ctx)
            onItem(when (state) {
                GoogleStt.State.READY -> hear("Te entiende: Google en el teléfono") { GoogleStt.transcribe(ctx, pcm) ?: throw IllegalStateException("No contestó${GoogleStt.lastError?.let { " ($it)" } ?: ""}.") }
                GoogleStt.State.NEEDS_DOWNLOAD -> Item("Te entiende: Google en el teléfono", Level.WARN, "Falta bajar el castellano: tocá «Bajar el castellano» más abajo, en «Lo que escuché».")
                else -> Item("Te entiende: Google en el teléfono", Level.WARN, "Este teléfono no lo tiene.")
            })
            if (online) {
                val token = g.secrets.get(SttFactory.TOKEN_KEY)
                onItem(if (s.cloudflareAccountId.isBlank() || token == null) Item("Te entiende: Cloudflare", Level.WARN, "Falta tu cuenta de Cloudflare.")
                    else hear("Te entiende: Cloudflare") { CloudflareStt(s.cloudflareAccountId, token, "Cuni, recordame.", 12_000).transcribe(pcm) })
                val groq = g.secrets.get(SttFactory.GROQ_KEY)
                onItem(if (groq == null) Item("Te entiende: Groq", Level.WARN, "Falta tu clave de Groq.")
                    else hear("Te entiende: Groq") { GroqStt(groq, "Cuni, recordame.", onQuota = s::setGroqRequests).transcribe(pcm) })
            }
            onItem(if (quick > 0) Item("Órdenes con «Cuni»", Level.OK, "$quick ${if (quick == 1) "reconocedor contesta" else "reconocedores contestan"} rápido: Cuni usa el que llega primero.")
                else Item("Órdenes con «Cuni»", Level.BAD, "Ningún reconocedor contestó rápido. Mandá una captura de esta pantalla."))
        }

        // ── Contestarte ──
        if (online) {
            val t0 = System.currentTimeMillis()
            val job = scope.async { runCatching { GeneralAnswer.ask(ctx, "¿Cuál es la capital de Francia?") }.getOrNull() }
            val a = withTimeoutOrNull(15_000) { job.await() }
            val ms = System.currentTimeMillis() - t0
            onItem(if (!GeneralAnswer.available(ctx)) Item("Respuestas", Level.WARN, "Falta tu clave de Gemini o tu cuenta de Cloudflare.")
                else if (a == null) Item("Respuestas", Level.BAD, if (GeneralAnswer.quotaHit(ctx)) "Se terminó el cupo gratis de hoy." else "La inteligencia artificial no contestó. Revisá la clave.")
                else Item("Respuestas", if (a.contains("Par", true) && ms < 5_000) Level.OK else Level.WARN, "${GeneralAnswer.lastEngine} contestó en ${secs(ms)}: «${a.take(80)}»."))
        }
    }

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** Una alarma de verdad, por el mismo camino que un recordatorio dicho con la voz: suena en unos 2 minutos. */
    suspend fun tryAlarm(ctx: Context): Long {
        val id = ctx.graph.episodes.createQuickNote("Recordame en 2 minutos probar la alarma de Cuni")
        ProcessEpisodeWorker.enqueueNow(ctx, id)
        return id
    }
}
