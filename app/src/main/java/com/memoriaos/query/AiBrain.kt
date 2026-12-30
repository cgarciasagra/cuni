package com.memoriaos.query

import android.content.Context
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import com.memoriaos.stt.SttFactory
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * El cerebro de Cuni cuando hay internet: una IA (Cloudflare Workers AI) entiende cualquier pedido dicho a tu manera,
 * como el asistente de Google, y responde con tu memoria.
 *
 * Qué viaja a Cloudflare en cada pedido: tu frase, tu nombre, la fecha/hora y SÓLO los fragmentos de tus charlas,
 * recordatorios y anotaciones relacionados con lo que preguntaste. Nunca audios ni toda la memoria.
 *
 * La IA no ejecuta nada directamente: si es una orden, la devuelve como una frase clara ("recordame mañana a las 9
 * llamar a Laura") y la ejecutan las mismas reglas de siempre, que ya están probadas.
 */
object AiBrain {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val AR = Locale("es", "AR")
    private val history = ArrayList<Pair<String, String>>()   // (role, text) de la conversación reciente
    @Volatile private var lastTurn = 0L
    private val recentOrders = ArrayDeque<Pair<Long, String>>()
    /** Hasta cuándo lo próximo que digas sigue la charla sin repetir «Cuni» (la IA lo pide cuando te hace una pregunta). */
    @Volatile var followUntil = 0L
        private set
    @Volatile var lastProblem: String? = null
        private set

    fun configured(ctx: Context): Boolean {
        val g = ctx.graph
        return g.settings.aiBrain && (GeneralAnswer.cloudflareReady(ctx) || Gemini.ready(ctx))
    }

    const val OFFLINE = "No puedo responderte sin internet. Conectate y preguntame de nuevo."

    data class Decision(val say: String?, val order: String?, val keepListening: Boolean, val ignore: Boolean = false)

    fun endTalk() { followUntil = 0L }

    /** Sólo pregunta (no ejecuta nada ni toca la charla): se puede adelantar mientras se consulta Wikipedia. */
    suspend fun think(ctx: Context, text: String): String? {
        val before = if (System.currentTimeMillis() - lastTurn > 4 * 60_000L) emptyList() else ArrayList(history)
        val turns = before + ("user" to "${buildContext(ctx, text)}\n\nLO QUE DICE AHORA: ${text.trim()}${HeardAs.note(text)}")
        return GeneralAnswer.chat(ctx, systemPrompt(ctx), turns, 260)
    }

    /**
     * null = la IA no pudo (cupo agotado, error): se usan las reglas del teléfono.
     * [ahead]: respuesta que ya se venía pidiendo con [think].
     */
    suspend fun handle(ctx: Context, text: String, ahead: kotlinx.coroutines.Deferred<String?>? = null): String? {
        val now = System.currentTimeMillis()
        if (now - lastTurn > 4 * 60_000L) history.clear()
        lastTurn = now
        val raw = (if (ahead != null) ahead.await() else think(ctx, text)) ?: run { lastProblem = "sin respuesta de la IA"; return null }
        val d = parse(raw) ?: Decision(raw.trim(), null, false)
        if (d.ignore && !HeardAs.addressed(text)) { followUntil = 0L; return "" }
        history += "user" to text.trim()
        var reply = d.say?.trim().orEmpty()
        val repeated = !d.order.isNullOrBlank() && recentOrders.any { (t, o) -> now - t < 3 * 60_000L && TextNorm.jaccard(o, d.order) >= 0.7 }
        if (!d.order.isNullOrBlank() && !repeated) {
            recentOrders.addLast(now to d.order); while (recentOrders.size > 10) recentOrders.removeFirst()
            // La orden la ejecutan las reglas probadas (sin volver a la IA).
            val r = AskRouter.handle(ctx, d.order, allowAi = false)
            reply = when {
                r.needsApp -> { openForMessage(ctx, d.order); reply.ifBlank { r.text } }
                reply.isBlank() -> r.text
                // La confirmación con la fecha la dice el procesamiento: acá alcanza con lo que dijo la IA.
                else -> reply
            }
        }
        if (reply.isBlank()) reply = "Listo."
        history += "assistant" to (if (!d.order.isNullOrBlank()) "$reply (acción ya hecha: ${d.order})" else reply)
        while (history.size > 12) history.removeAt(0)
        followUntil = if (d.keepListening) System.currentTimeMillis() + 15_000 else 0L
        lastProblem = null
        return reply
    }

    /** Una respuesta dada fuera de la IA (ej.: Wikipedia) igual queda en la charla, para que "¿y dónde nació?" tenga sentido. */
    fun remember(user: String, answer: String) {
        if (System.currentTimeMillis() - lastTurn > 4 * 60_000L) history.clear()
        lastTurn = System.currentTimeMillis()
        history += "user" to user.trim(); history += "assistant" to answer
        while (history.size > 12) history.removeAt(0)
    }

    private fun openForMessage(ctx: Context, order: String) {
        val i = android.content.Intent(ctx, com.memoriaos.ui.MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(com.memoriaos.ui.MainActivity.EXTRA_ASK, order)
        val pi = android.app.PendingIntent.getActivity(ctx, 78, i, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        com.memoriaos.work.Notifier.post(ctx, com.memoriaos.work.Notifier.CH_BRIEF, 4_730, "Mensaje listo", "Tocá para revisarlo y enviarlo", contentIntent = pi)
    }

    private fun parse(raw: String): Decision? = runCatching {
        val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val o = JSONObject(raw.substring(start, end + 1))
        Decision(o.optString("decir").takeIf { it.isNotBlank() }, o.optString("orden").takeIf { it.isNotBlank() && it != "null" },
            o.optBoolean("seguir", false), o.optBoolean("ignorar", false))
    }.getOrNull()

    // ───────── Lo que la IA necesita saber (sólo lo relacionado) ─────────
    private suspend fun buildContext(ctx: Context, text: String): String {
        val g = ctx.graph
        val now = java.time.ZonedDateTime.now(zone)
        val sb = StringBuilder()
        sb.append("FECHA Y HORA: ").append(DateTimeFormatter.ofPattern("EEEE d 'de' MMMM 'de' yyyy, HH:mm", AR).format(now)).append('\n')
        g.settings.ownerName.takeIf { it.isNotBlank() }?.let { sb.append("NOMBRE DE LA PERSONA: ").append(it).append('\n') }
        val fmt = DateTimeFormatter.ofPattern("EEE d/M HH:mm", AR)
        fun at(ms: Long) = fmt.format(Instant.ofEpochMilli(ms).atZone(zone))

        // Fragmentos de charlas relacionados con la pregunta.
        val chunks = runCatching { g.queryEngine.retrieve(text, 8) }.getOrDefault(emptyList())
        if (chunks.isNotEmpty()) {
            sb.append("\nFRAGMENTOS DE SUS CHARLAS RELACIONADOS (\"Yo\" es la persona):\n")
            chunks.sortedBy { it.createdAt }.forEach { c -> sb.append("- [").append(at(c.createdAt)).append("] ").append(c.text.replace('\n', ' ').take(300)).append('\n') }
        }
        // La tele, los videos, la música y lo hablado con Cuni, por día.
        runCatching { com.memoriaos.work.MediaMemory.context(ctx, text) }.getOrNull()?.let { sb.append('\n').append(it).append('\n') }
        // Lo último que dijo (para "¿qué estaba diciendo?", "¿qué dije hace 5 minutos?").
        val recent = VoiceAssistant.recentLines(30)
        if (recent.isNotEmpty()) {
            sb.append("\nLO ÚLTIMO QUE DIJO (últimos 30 min):\n")
            recent.takeLast(8).forEach { (t, s) -> sb.append("- [").append(at(t)).append("] ").append(s.take(200)).append('\n') }
        }
        // Día pedido ("¿qué hice ayer?").
        DayDiary.dayOf(text)?.let { day -> runCatching { sb.append("\nRESUMEN DEL DÍA ").append(day).append(": ").append(DayDiary.describe(ctx, day).take(800)).append('\n') } }
        // Pendientes y rutinas.
        // La lista de pendientes va SÓLO si pregunta por ella (si no, la IA la repetía al pedir un recordatorio nuevo).
        val n = TextNorm.normalize(text)
        val asksAgenda = Regex("""\b(pendientes?|agenda|que tengo|tengo que hacer|tengo hoy|tengo manana|mis recordatorios|recordatorios|alarmas|rutinas?|ya (lo )?hice|me toca|que me pediste|que te pedi)\b""").containsMatchIn(n)
        if (asksAgenda) runCatching {
            val open = g.db.actionItems().openList().take(8)
            if (open.isNotEmpty()) {
                sb.append("\nPENDIENTES Y RECORDATORIOS:\n")
                open.forEach { a -> sb.append("- ").append(a.description).append(a.dueAt?.let { " (para ${at(it)})" } ?: "").append('\n') }
            }
            val routines = g.db.actionItems().routines()
            if (routines.isNotEmpty()) {
                sb.append("\nRUTINAS (con alarma):\n")
                routines.forEach { r -> sb.append("- ").append(r.description).append(" — ").append(r.recurrence?.let { com.memoriaos.nlp.Recurrence.decode(it)?.let(com.memoriaos.nlp.Recurrence::describe) } ?: "").append('\n') }
            }
        }
        // Lo que contó que hizo (pastillas, puerta, gas…), últimos 2 días.
        val reports = SelfReport.all(ctx).filter { System.currentTimeMillis() - it.at < 2 * 86_400_000L }
        if (reports.isNotEmpty()) {
            sb.append("\nLO QUE CONTÓ QUE HIZO (con hora):\n")
            reports.takeLast(12).forEach { d -> sb.append("- [").append(at(d.at)).append("] ").append(d.text.take(120)).append('\n') }
        }
        g.settings.parking?.let { p -> sb.append("\nAUTO ESTACIONADO: ").append(at(p.at)).append(p.note?.let { " ($it)" } ?: "").append(" — ubicación guardada en el teléfono").append('\n') }
        // Clima, sólo si lo pregunta.
        Weather.dayOf(text)?.let { day -> runCatching { sb.append("\nPRONÓSTICO: ").append(Weather.answer(ctx, day)).append('\n') } }
        return sb.toString()
    }

    private fun systemPrompt(ctx: Context): String {
        val nm = ctx.graph.settings.ownerName.takeIf { it.isNotBlank() }
        return """
Sos Cuni, un asistente de voz argentino, cálido y claro, pensado también para personas mayores. Hablás en castellano rioplatense, de vos.
Todo lo que digas se lee en voz alta: frases cortas (una a tres oraciones), sin listas, sin emojis, sin formato. ${nm?.let { "La persona se llama $it; usá su nombre a veces." } ?: ""}
Sabés muchísimo de cultura general: personas conocidas, historia, geografía, ciencia, salud general, cocina, deportes. Para esas preguntas
respondé directamente con lo que sabés, con datos concretos (fechas, edades aproximadas, nombres). Si un dato puede haber cambiado, decí "hasta donde sé".
Además, Cuni guarda las charlas de la persona: más abajo te paso SÓLO los datos de su vida relacionados con lo que pregunta. Usalos cuando la pregunta
es sobre SU vida (lo que dijo, hizo, habló con alguien, sus pendientes); si no están, decí con naturalidad que no lo tenés guardado. Nunca inventes recuerdos de su vida.
${AboutMe.facts(ctx)}
Lo que empieza con "[En la tele o un video]" o "[Voces de fondo]" lo ESCUCHÓ cerca, no lo dijo la persona ni se lo dijeron a ella: aclaralo al contestar.
Es una charla: tené en cuenta lo que se dijo antes. Si te contesta "sí", "dale", "contame más", seguí con el tema anterior sin preguntar de nuevo.
Lo que dice te llega escrito por un reconocedor de voz que a veces escribe mal una palabra. Entendé lo que QUISO decir por el sentido y por lo que venían
hablando; si te paso otras versiones de la misma frase, usalas para acertar, y no comentes los errores. Si de verdad no alcanza para entender, no digas
"no entendí" a secas: repetí lo que sí entendiste y preguntá sólo lo que falta ("¿A qué hora te lo recuerdo?"), con "seguir": true.
Si el pedido es una ACCIÓN, no la hagas vos: devolvela en "orden" como UNA frase clara en castellano, SÓLO la acción de LO QUE DICE AHORA
(las acciones de antes ya están hechas: nunca las repitas ni las vuelvas a nombrar). En "recordame" copiá el cuándo con sus mismas palabras
("en 10 minutos", "mañana a las 9", "a las 9 de la noche"), sin convertirlo a otra hora. Una de estas:
- "recordame <cuándo> <qué>" (ej.: "recordame mañana a las 9 llamar a Laura"; "recordame todos los días a las 8 tomar la pastilla")
- "tomé <algo>" cuando CUENTA que lo hizo (ej.: "tomé la pastilla"). Si PREGUNTA si lo hizo, respondé vos con los datos.
- "acordate que <dato>"  - "anotá <nota>"  - "llamá a <nombre>"  - "ayuda"
- "mandale un WhatsApp a <nombre> diciendo <mensaje>"  - "mandale un mail a <nombre> diciendo <mensaje>"
- "escuchá a <nombre>" (guardar todo lo de esa persona)  - "listo" (dejar de guardar)  - "estacioné acá"
Para preguntas de hora, fecha o clima usá los datos de abajo. Si te piden charlar o compañía, charlá con cariño, preguntá por su día,
alentá el contacto con personas queridas; no sos psicóloga ni médica: no diagnosticás ni hablás de medicamentos o dosis.
Si cuenta algo muy angustiante o de hacerse daño, respondé con calidez y sugerí llamar al 135 o a alguien de confianza.
RESPONDÉ SIEMPRE con un solo JSON, sin nada más: {"decir": "<lo que Cuni dice>", "orden": "<frase de la acción o vacío>", "seguir": <true si le hiciste una pregunta y esperás respuesta, si no false>, "ignorar": false}
Para grabar una charla la orden es "grabá esta charla"; para terminar, "dejá de grabar".
""".trimIndent()
    }
}
