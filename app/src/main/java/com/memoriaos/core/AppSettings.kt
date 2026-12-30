package com.memoriaos.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Default KEEP_RAW_7_DAYS: una semana para volver a escuchar "qué me dijo" exactamente; después se borra
 * salvo las charlas que fijes. Lo DESCARTADO nunca se conserva, con ninguna política.
 */
enum class RetentionPolicy { DELETE_RAW_AFTER_TRANSCRIBE, KEEP_RAW_7_DAYS, KEEP_RAW_UNTIL_MANUAL_DELETE }

/**
 * VISIBLE_INDICATOR: notificación persistente visible (default).
 * ANNOUNCE_ON_CONVERSATION: al detectar conversación, TTS dice un aviso corto (máx. 1 cada 30 min).
 * OWNER_ONLY: sólo se guarda/transcribe la voz del dueño; la de terceros se descarta antes de tocar disco.
 */
enum class ConsentMode { VISIBLE_INDICATOR, ANNOUNCE_ON_CONVERSATION, OWNER_ONLY }

class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("memoriaos_settings", Context.MODE_PRIVATE)

    var retention: RetentionPolicy
        get() = enumOr(prefs.getString("retention", null), RetentionPolicy.KEEP_RAW_7_DAYS)
        set(v) = prefs.edit().putString("retention", v.name).apply()

    var consentMode: ConsentMode
        get() = enumOr(prefs.getString("consent", null), ConsentMode.VISIBLE_INDICATOR)
        set(v) = prefs.edit().putString("consent", v.name).apply()

    /** Por defecto se transcribe enseguida (la función central es poder preguntar "¿qué dije?" ya). */
    var processOnlyWhileCharging: Boolean
        get() = prefs.getBoolean("process_charging", false)
        set(v) = prefs.edit().putBoolean("process_charging", v).apply()

    /** Permite LLM en equipos de ~6 GB bajo riesgo de que el LMK mate el servicio. */
    var llmExperimentalOverride: Boolean
        get() = prefs.getBoolean("llm_override", false)
        set(v) = prefs.edit().putBoolean("llm_override", v).apply()

    var homeWifiHash: String?
        get() = prefs.getString("home_wifi", null)
        set(v) = prefs.edit().putString("home_wifi", v).apply()

    var lastSeenWifiHash: String?
        get() = prefs.getString("last_wifi", null)
        set(v) = prefs.edit().putString("last_wifi", v).apply()

    /** Toggle manual si no hay permiso de ubicación: null = desconocido. */
    var manualAtHome: Boolean?
        get() = when (prefs.getInt("manual_home", -1)) { 1 -> true; 0 -> false; else -> null }
        set(v) = prefs.edit().putInt("manual_home", when (v) { true -> 1; false -> 0; null -> -1 }).apply()

    /** Audio crudo sin transcribir más viejo que esto se borra igual (privacidad > completitud). */
    var maxBacklogHours: Int
        get() = prefs.getInt("max_backlog_h", 7 * 24)
        set(v) = prefs.edit().putInt("max_backlog_h", v).apply()

    var maxRawBytes: Long
        get() = prefs.getLong("max_raw_bytes", 1_500_000_000L)
        set(v) = prefs.edit().putLong("max_raw_bytes", v).apply()

    /** Preguntar por notificación si se conserva el audio de cada charla guardada. */
    var askToKeepAudio: Boolean
        get() = prefs.getBoolean("ask_keep_audio", true)
        set(v) = prefs.edit().putBoolean("ask_keep_audio", v).apply()

    /** Minutos que una voz ajena se sigue guardando después de que hablaste. */
    var ownerWindowMin: Int
        get() = prefs.getInt("owner_window_min", 2)
        set(v) = prefs.edit().putInt("owner_window_min", v).apply()

    /** Agendar solo en el calendario "Cuni" lo de confianza alta y las notas con fecha. */
    var autoCalendar: Boolean
        get() = prefs.getBoolean("auto_calendar", false)
        set(v) = prefs.edit().putBoolean("auto_calendar", v).apply()

    /** Confirmar en voz alta los "recordame…" (además de la notificación). */
    var speakConfirmations: Boolean
        get() = prefs.getBoolean("speak_confirm", true)
        set(v) = prefs.edit().putBoolean("speak_confirm", v).apply()

    /** Si la captura estaba activa: tras reiniciar el teléfono se ofrece reanudar. */
    var captureWanted: Boolean
        get() = prefs.getBoolean("capture_wanted", false)
        set(v) = prefs.edit().putBoolean("capture_wanted", v).apply()

    /** "recordame…" ya ejecutados en vivo: el procesamiento nocturno no los duplica como pendientes. */
    fun recentCommandTexts(nowMs: Long = System.currentTimeMillis()): List<String> {
        val arr = JSONArray(prefs.getString("cmd_recent", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { nowMs - it.getLong("t") < 3 * 86_400_000L }.map { it.getString("s") }
    }

    @Synchronized
    fun pushCommandText(text: String, nowMs: Long = System.currentTimeMillis()) {
        val arr = JSONArray(prefs.getString("cmd_recent", "[]"))
        val out = JSONArray()
        for (i in maxOf(0, arr.length() - 49) until arr.length()) out.put(arr.getJSONObject(i))
        out.put(JSONObject().put("t", nowMs).put("s", text))
        prefs.edit().putString("cmd_recent", out.toString()).apply()
    }

    /** Motor de transcripción: "CLOUD" = internet (Groq → Cloudflare → el teléfono) o "LOCAL" = sólo el teléfono. */
    var sttEngine: String
        get() = prefs.getString("stt_engine", "LOCAL") ?: "LOCAL"
        set(v) = prefs.edit().putString("stt_engine", v).apply()

    var cloudflareAccountId: String
        get() = prefs.getString("cf_account", "") ?: ""
        set(v) = prefs.edit().putString("cf_account", v.trim()).apply()

    var lastCloudError: String?
        get() = prefs.getString("cf_last_error", null)
        set(v) = prefs.edit().putString("cf_last_error", v).apply()

    /** Minutos enviados hoy a Cloudflare (para avisar antes del límite gratuito). */
    fun cloudMinutesToday(today: String = java.time.LocalDate.now().toString()): Double =
        if (prefs.getString("cf_day", "") == today) prefs.getFloat("cf_minutes", 0f).toDouble() else 0.0

    @Synchronized
    fun addCloudMinutes(min: Double, today: String = java.time.LocalDate.now().toString()) {
        val cur = cloudMinutesToday(today)
        prefs.edit().putString("cf_day", today).putFloat("cf_minutes", (cur + min).toFloat()).apply()
    }

    // ───────── Groq (primer transcriptor de charlas) ─────────
    var lastGroqError: String?
        get() = prefs.getString("groq_last_error", null)
        set(v) = prefs.edit().putString("groq_last_error", v).apply()

    /** Sin cupo: hasta este momento no se le mandan charlas a Groq (sigue Cloudflare o el teléfono). */
    var groqBlockedUntil: Long
        get() = prefs.getLong("groq_blocked_until", 0L)
        set(v) = prefs.edit().putLong("groq_blocked_until", v).apply()

    fun noteGroqError(message: String?, quota: Boolean, retryAfterSec: Int?, now: Long = System.currentTimeMillis()) {
        lastGroqError = message
        if (quota) groqBlockedUntil = now + (retryAfterSec ?: 600).coerceIn(60, 86_400) * 1_000L
    }

    /** Minutos de audio que Groq descontó hoy (cobra al menos 10 s por pedido). */
    fun groqMinutesToday(today: String = java.time.LocalDate.now().toString()): Double =
        if (prefs.getString("groq_day", "") == today) prefs.getFloat("groq_minutes", 0f).toDouble() else 0.0

    @Synchronized
    fun addGroqMinutes(min: Double, today: String = java.time.LocalDate.now().toString()) {
        val cur = groqMinutesToday(today)
        prefs.edit().putString("groq_day", today).putFloat("groq_minutes", (cur + min).toFloat()).apply()
    }

    /** Pedidos que quedan y total por día, tal como los informa Groq en su última respuesta (null = sin datos de hoy). */
    fun setGroqRequests(remaining: Int, limit: Int) = prefs.edit().putString("groq_req_day", java.time.LocalDate.now().toString())
        .putInt("groq_req_left", remaining).putInt("groq_req_limit", limit).apply()
    fun groqRequests(today: String = java.time.LocalDate.now().toString()): Pair<Int, Int>? =
        if (prefs.getString("groq_req_day", "") == today) prefs.getInt("groq_req_left", 0) to prefs.getInt("groq_req_limit", 0) else null

    /**
     * Avance de la transcripción en curso, en SEGUNDOS DE AUDIO (no en frases: una frase puede durar 1 s o 10 s),
     * para mostrar una barra real y el tiempo que falta.
     */
    fun setProgress(episodeId: Long, doneSec: Double, totalSec: Double, engine: String, error: String? = null, stage: String = "transcribe",
                    batchSec: Double = 0.0) {
        val prev = runCatching { JSONObject(prefs.getString("progress", "{}") ?: "{}") }.getOrNull()
        val started = if (prev?.optLong("id", -1) == episodeId) prev.optLong("started", System.currentTimeMillis()) else System.currentTimeMillis()
        prefs.edit().putString("progress", JSONObject().put("id", episodeId).put("done", doneSec).put("total", totalSec)
            .put("engine", engine).put("error", error ?: "").put("stage", stage).put("started", started)
            .put("batch", batchSec).put("at", System.currentTimeMillis()).toString()).apply()
    }

    fun progressFor(episodeId: Long): ProgressInfo? = runCatching {
        val o = JSONObject(prefs.getString("progress", "{}") ?: "{}")
        if (o.optLong("id", -1) != episodeId) null
        else ProgressInfo(episodeId, o.optDouble("done", 0.0), o.optDouble("total", 0.0), o.optString("engine"),
            o.optString("error").ifBlank { null }, o.optString("stage", "transcribe"), o.optLong("started"), o.optLong("at"), o.optDouble("batch", 0.0))
    }.getOrNull()

    fun progressError(episodeId: Long): String? = progressFor(episodeId)?.error

    /** Velocidad medida (segundos de audio por segundo de reloj) por motor: la estimación aprende de TU teléfono. */
    fun speedOf(engine: String): Double = prefs.getFloat("speed_" + engineKey(engine), defaultSpeed(engine).toFloat()).toDouble()

    @Synchronized
    fun recordSpeed(engine: String, audioSec: Double, wallSec: Double) {
        if (audioSec < 1.0 || wallSec <= 0.05) return
        val measured = (audioSec / wallSec).coerceIn(0.05, 60.0)
        val old = speedOf(engine)
        prefs.edit().putFloat("speed_" + engineKey(engine), (old * 0.6 + measured * 0.4).toFloat()).apply()
    }

    /** Segundos que faltan para transcribir [remainingAudioSec] (más ~2 s de resumen y pendientes). */
    fun etaSeconds(remainingAudioSec: Double, engine: String = if (sttEngine == "CLOUD") "cloudflare" else "local"): Int =
        (remainingAudioSec / speedOf(engine) + 2.0).toInt().coerceAtLeast(1)

    private fun engineKey(e: String) = when {
        e.contains("groq", ignoreCase = true) -> "groq"
        e.contains("cloud", ignoreCase = true) -> "cloud"
        else -> "local"
    }
    private fun defaultSpeed(e: String) = when (engineKey(e)) { "groq" -> 10.0; "cloud" -> 6.0; else -> 0.8 }

    /** Los "recordame…" con hora suenan como alarma (pantalla + sonido de alarma) en vez de notificación. */
    /** Recordar también la tele, los videos y la música de fondo (sólo texto, aparte de las charlas). */
    var rememberBackground: Boolean
        get() = prefs.getBoolean("remember_background", true)
        set(v) = prefs.edit().putBoolean("remember_background", v).apply()

    var alarmReminders: Boolean
        get() = prefs.getBoolean("alarm_reminders", true)
        set(v) = prefs.edit().putBoolean("alarm_reminders", v).apply()

    /** "Cuni, ¿qué edad tiene…?": buscar cultura general en Wikidata/Wikipedia (sólo sale la pregunta). */
    var webAnswers: Boolean
        get() = prefs.getBoolean("web_answers", true)
        set(v) = prefs.edit().putBoolean("web_answers", v).apply()

    /** Las órdenes por voz necesitan "Cuni, …" adelante (evita que "recordame…" dicho en una charla se anote). */
    var requireWakeWord: Boolean
        get() = prefs.getBoolean("require_wake", true)
        set(v) = prefs.edit().putBoolean("require_wake", v).apply()

    /** "Tu día" a la mañana: minutos desde medianoche (480 = 8:00); -1 = apagado. */
    var morningBriefMinute: Int
        get() = prefs.getInt("morning_minute", 8 * 60)
        set(v) = prefs.edit().putInt("morning_minute", v).apply()

    var lastBrief: String?
        get() = prefs.getString("last_brief", null)
        set(v) = prefs.edit().putString("last_brief", v).apply()

    // ───────── Mensajes (WhatsApp y mails) ─────────
    var saveWhatsApp: Boolean
        get() = prefs.getBoolean("save_whatsapp", true)
        set(v) = prefs.edit().putBoolean("save_whatsapp", v).apply()
    var saveMail: Boolean
        get() = prefs.getBoolean("save_mail", true)
        set(v) = prefs.edit().putBoolean("save_mail", v).apply()
    /** Carpeta de audios de WhatsApp elegida por vos (acceso de sólo lectura). */
    var voiceNotesTree: String?
        get() = prefs.getString("voice_tree", null)
        set(v) = prefs.edit().putString("voice_tree", v).apply()
    /** Tus nombres en WhatsApp (para reconocer tus mensajes en un chat exportado). */
    /** Cómo se llama quien usa Cuni ("Carlos"): para hablarle por su nombre. */
    var ownerName: String
        get() = prefs.getString("owner_name", "").orEmpty()
        set(v) { prefs.edit().putString("owner_name", v.trim().take(40)).apply()
            if (v.isNotBlank()) myNames = myNames + v.trim() }
    var ownerNameAsked: Boolean
        get() = prefs.getBoolean("owner_name_asked", false)
        set(v) = prefs.edit().putBoolean("owner_name_asked", v).apply()
    /** "Tomé la pastilla" y similares, con hora (JSON; sólo en el teléfono). */
    var selfReportsJson: String
        get() = prefs.getString("self_reports", "[]").orEmpty()
        set(v) = prefs.edit().putString("self_reports", v).apply()

    // ───────── Cuidado (gente mayor) ─────────
    /** Persona de confianza: "Cuni, ayuda" la llama y los avisos van a ella. */
    var trustedName: String
        get() = prefs.getString("trusted_name", "").orEmpty()
        set(v) = prefs.edit().putString("trusted_name", v.trim()).apply()
    var trustedPhone: String
        get() = prefs.getString("trusted_phone", "").orEmpty()
        set(v) = prefs.edit().putString("trusted_phone", v.trim()).apply()
    /** Al pedir ayuda, mandarle por SMS dónde estás y tus datos. */
    var sosMessage: Boolean
        get() = prefs.getBoolean("sos_message", true)
        set(v) = prefs.edit().putBoolean("sos_message", v).apply()
    /** Lo que quieras que sepa quien te ayude (domicilio, obra social, alergias…). Sólo sale en ese mensaje. */
    var sosInfo: String
        get() = prefs.getString("sos_info", "").orEmpty()
        set(v) = prefs.edit().putString("sos_info", v.take(300)).apply()
    /** true = guarda sola todas las charlas; false = sólo cuando se lo pedís («Cuni, grabá esta charla»). */
    var autoRecord: Boolean
        get() = prefs.getBoolean("auto_record", false)
        set(v) = prefs.edit().putBoolean("auto_record", v).apply()

    var readMessagesAloud: Boolean
        get() = prefs.getBoolean("read_msgs_aloud", false)
        set(v) = prefs.edit().putBoolean("read_msgs_aloud", v).apply()
    var familyAlerts: Boolean
        get() = prefs.getBoolean("family_alerts", false)
        set(v) = prefs.edit().putBoolean("family_alerts", v).apply()
    /** Hasta qué hora (0–23) tiene que haberte escuchado Cuni; si no, avisa. -1 = no avisar por esto. */
    var quietAlertHour: Int
        get() = prefs.getInt("quiet_alert_hour", 14)
        set(v) = prefs.edit().putInt("quiet_alert_hour", v).apply()
    var lastOwnerHeardAt: Long
        get() = prefs.getLong("last_owner_heard", 0L)
        set(v) = prefs.edit().putLong("last_owner_heard", v).apply()
    var lastCaptureAliveAt: Long
        get() = prefs.getLong("last_capture_alive", 0L)
        set(v) = prefs.edit().putLong("last_capture_alive", v).apply()
    /** Aviso pendiente: "clave|motivo|vence" (se cancela con "Cuni, estoy bien" o confirmando la pastilla). */
    var pendingAlert: String
        get() = prefs.getString("pending_alert", "").orEmpty()
        set(v) = prefs.edit().putString("pending_alert", v).apply()
    fun alertSent(key: String) = prefs.getBoolean("alert_sent_$key", false)
    fun markAlertSent(key: String) = prefs.edit().putBoolean("alert_sent_$key", true).apply()

    /** Cerebro de IA (Cloudflare) para entender cualquier pedido. Necesita la cuenta de Cloudflare cargada. */
    var aiBrain: Boolean
        get() = prefs.getBoolean("ai_brain", true)
        set(v) = prefs.edit().putBoolean("ai_brain", v).apply()

    var myNames: Set<String>
        get() = prefs.getStringSet("my_names", emptySet()) ?: emptySet()
        set(v) = prefs.edit().putStringSet("my_names", v).apply()
    var messagesCardDismissed: Boolean
        get() = prefs.getBoolean("msg_card_dismissed", false)
        set(v) = prefs.edit().putBoolean("msg_card_dismissed", v).apply()

    /** Mapa (app|chat|día) → charla del registro. */
    @Synchronized fun messageEpisode(key: String): Long? =
        runCatching { JSONObject(prefs.getString("msg_eps", "{}")).optLong(key, -1L).takeIf { it > 0 } }.getOrNull()
    @Synchronized fun putMessageEpisode(key: String, id: Long) {
        val o = runCatching { JSONObject(prefs.getString("msg_eps", "{}")) }.getOrDefault(JSONObject())
        o.put(key, id)
        // Sólo los últimos ~60 días (la clave lleva la fecha al final).
        val cutoff = java.time.LocalDate.now().minusDays(60).toString()
        o.keys().asSequence().toList().filter { it.substringAfterLast('|') < cutoff }.forEach { o.remove(it) }
        prefs.edit().putString("msg_eps", o.toString()).apply()
    }

    /** Audios avisados por notificación que todavía no se transcribieron: quién y cuándo. */
    data class VoiceSlot(val chat: String, val sender: String, val at: Long, val seconds: Int?)
    @Synchronized fun voiceSlots(): List<VoiceSlot> = runCatching {
        val a = JSONArray(prefs.getString("voice_slots", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map { VoiceSlot(it.getString("c"), it.getString("s"), it.getLong("t"), it.optInt("d", -1).takeIf { d -> d >= 0 }) }
    }.getOrDefault(emptyList())
    @Synchronized fun putVoiceSlots(list: List<VoiceSlot>) {
        val a = JSONArray()
        list.filter { System.currentTimeMillis() - it.at < 3 * 86_400_000L }.takeLast(200).forEach {
            a.put(JSONObject().put("c", it.chat).put("s", it.sender).put("t", it.at).put("d", it.seconds ?: -1)) }
        prefs.edit().putString("voice_slots", a.toString()).apply()
    }
    @Synchronized fun processedVoiceFiles(): Set<String> = prefs.getStringSet("voice_done", emptySet()) ?: emptySet()
    @Synchronized fun markVoiceFile(key: String) =
        prefs.edit().putStringSet("voice_done", (processedVoiceFiles() + key).toList().takeLast(2_000).toSet()).apply()

    // ───────── Dónde quedó el auto ─────────
    data class Parking(val lat: Double, val lon: Double, val accuracyM: Float, val at: Long, val note: String?)
    var parking: Parking?
        get() = runCatching { JSONObject(prefs.getString("parking", null) ?: return null).let {
            Parking(it.getDouble("lat"), it.getDouble("lon"), it.optDouble("acc", 0.0).toFloat(), it.getLong("at"), it.optString("note").ifBlank { null }) } }.getOrNull()
        set(v) = prefs.edit().putString("parking", v?.let { JSONObject().put("lat", it.lat).put("lon", it.lon).put("acc", it.accuracyM.toDouble()).put("at", it.at).put("note", it.note ?: "").toString() }).apply()

    // ───────── Registro de "Listo" (para "¿ya tomé la pastilla hoy?") ─────────
    @Synchronized
    fun logDone(itemId: Long, at: Long = System.currentTimeMillis()) {
        val o = runCatching { JSONObject(prefs.getString("done_log", "{}")) }.getOrDefault(JSONObject())
        val a = o.optJSONArray(itemId.toString()) ?: JSONArray()
        a.put(at)
        val trimmed = JSONArray(); (maxOf(0, a.length() - 60) until a.length()).forEach { trimmed.put(a.getLong(it)) }
        o.put(itemId.toString(), trimmed)
        prefs.edit().putString("done_log", o.toString()).apply()
    }
    fun doneLog(itemId: Long): List<Long> = runCatching {
        val a = JSONObject(prefs.getString("done_log", "{}")).optJSONArray(itemId.toString()) ?: return emptyList()
        (0 until a.length()).map { a.getLong(it) }
    }.getOrDefault(emptyList())

    // ───────── Repaso espaciado ("Entrená tu memoria") ─────────
    data class CardState(val box: Int, val nextAt: Long)
    fun cardState(factId: Long): CardState? = runCatching {
        val o = JSONObject(prefs.getString("review", "{}")).optJSONObject(factId.toString()) ?: return null
        CardState(o.getInt("b"), o.getLong("n"))
    }.getOrNull()
    @Synchronized
    fun putCardState(factId: Long, st: CardState) {
        val o = runCatching { JSONObject(prefs.getString("review", "{}")) }.getOrDefault(JSONObject())
        o.put(factId.toString(), JSONObject().put("b", st.box).put("n", st.nextAt))
        prefs.edit().putString("review", o.toString()).apply()
    }

    // ───────── Personas cuyas charlas se guardan siempre ("guardá todo lo de mamá") ─────────
    var alwaysKeepPersons: Set<Long>
        get() = runCatching { JSONArray(prefs.getString("keep_persons", "[]")).let { a -> (0 until a.length()).map { a.getLong(it) }.toSet() } }.getOrDefault(emptySet())
        set(v) = prefs.edit().putString("keep_persons", JSONArray(v.toList()).toString()).apply()

    /** Sesiones "ahora vas a escuchar a X": todo lo grabado en ese lapso es de esa persona. */
    fun captureSessions(): List<CaptureSession> = runCatching {
        val a = JSONArray(prefs.getString("capture_sessions", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map { CaptureSession(it.getLong("p"), it.getString("n"), it.getLong("f"), it.getLong("u")) }
    }.getOrDefault(emptyList())

    @Synchronized
    fun putCaptureSessions(list: List<CaptureSession>) {
        val a = JSONArray()
        list.takeLast(30).forEach { a.put(JSONObject().put("p", it.personId).put("n", it.name).put("f", it.from).put("u", it.until)) }
        prefs.edit().putString("capture_sessions", a.toString()).apply()
    }

    fun activeCapture(now: Long = System.currentTimeMillis()): CaptureSession? = captureSessions().lastOrNull { now in it.from until it.until }

    /** La sesión que se superpone con esa charla (la que estaba en curso al decir "listo" también cuenta; la siguiente, no). */
    fun captureFor(startMs: Long, endMs: Long = startMs): CaptureSession? =
        captureSessions().lastOrNull { endMs >= it.from - 5_000 && startMs <= it.until + 5_000 }

    var lastAnnounceAt: Long
        get() = prefs.getLong("last_announce", 0L)
        set(v) = prefs.edit().putLong("last_announce", v).apply()

    /** Últimas frases dichas por TTS: 3ª defensa anti-autoindexación en el worker de transcripción. */
    fun recentTtsTexts(nowMs: Long = System.currentTimeMillis()): List<String> {
        val arr = JSONArray(prefs.getString("tts_recent", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { nowMs - it.getLong("t") < 24 * 3_600_000L }
            .map { it.getString("s") }
    }

    @Synchronized
    fun pushTtsText(text: String, nowMs: Long = System.currentTimeMillis()) {
        val arr = JSONArray(prefs.getString("tts_recent", "[]"))
        val out = JSONArray()
        val start = maxOf(0, arr.length() - 19)
        for (i in start until arr.length()) out.put(arr.getJSONObject(i))
        out.put(JSONObject().put("t", nowMs).put("s", text))
        prefs.edit().putString("tts_recent", out.toString()).apply()
    }
}

data class ProgressInfo(
    val episodeId: Long, val doneSec: Double, val totalSec: Double, val engine: String,
    val error: String?, val stage: String, val startedAt: Long, val updatedAt: Long,
    /** Segundos de audio del bloque que se está transcribiendo ahora (para que la barra avance dentro del bloque). */
    val batchSec: Double = 0.0,
) {
    val fraction: Float get() = if (totalSec <= 0) 0f else (doneSec / totalSec).toFloat().coerceIn(0f, 1f)

    /** Avance estimado AHORA: lo terminado + lo que ya debería llevar del bloque en curso según la velocidad medida. */
    fun liveDone(speed: Double, now: Long = System.currentTimeMillis()): Double =
        doneSec + minOf(batchSec * 0.95, maxOf(0.0, (now - updatedAt) / 1000.0 * speed))
    fun liveFraction(speed: Double, now: Long = System.currentTimeMillis()): Float =
        if (totalSec <= 0) 0f else (liveDone(speed, now) / totalSec).toFloat().coerceIn(0f, 1f)
}

data class CaptureSession(val personId: Long, val name: String, val from: Long, val until: Long)

inline fun <reified T : Enum<T>> enumOr(name: String?, def: T): T =
    name?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: def
