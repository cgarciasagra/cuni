package com.memoriaos.query

import android.content.Context
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import com.memoriaos.stt.SttFactory
import com.memoriaos.work.Notifier
import com.memoriaos.work.ProcessEpisodeWorker

/**
 * Una sola puerta para preguntar, por voz o escrito:
 *  - lo que es de TU memoria (charlas, pendientes, personas) se responde en el teléfono, sin internet;
 *  - cultura general ("¿qué edad tiene…?", "¿quién es…?") va a Wikidata/Wikipedia, si está permitido.
 */
object Assistant {
    /** Quién contestó lo último (se muestra en «Lo que escuché»). */
    @Volatile var source = PHONE; private set
    const val PHONE = "el teléfono"
    private const val WIKI_WAIT_MS = 4_000L

    suspend fun answer(ctx: Context, text: String, allowAi: Boolean = true): QueryResult {
        val r = resolve(ctx, text, allowAi)
        // Lo que hablás con Cuni también se recuerda (menos la hora y los momentos difíciles).
        if (allowAi && r !is QueryResult.Pending && r.spokenText.isNotBlank() && Clock.fast(text) == null && !com.memoriaos.work.Companion.isCrisis(text) && com.memoriaos.work.CallHelper.parse(text) == null)
            runCatching { com.memoriaos.work.MediaMemory.talkedWithCuni(ctx, text, r.spokenText) }
        return r
    }

    private suspend fun resolve(ctx: Context, text: String, allowAi: Boolean): QueryResult {
        val g = ctx.graph
        if (allowAi) source = PHONE
        // Seguridad primero, siempre en el teléfono (sin internet también): crisis, "ayuda", "llamá a…", "estoy bien".
        if (com.memoriaos.work.Companion.isCrisis(text)) { com.memoriaos.work.Companion.begin(ctx, text); return QueryResult.Text(com.memoriaos.work.Companion.crisisReply(ctx)) }
        // "Sí" / "no" a "¿Llamo a Laura?" (también con el botón).
        if (com.memoriaos.work.CallHelper.waiting && com.memoriaos.work.CallHelper.onReply(ctx, text)) return QueryResult.Text(com.memoriaos.work.CallHelper.lastSaid)
        com.memoriaos.work.CallHelper.parse(text)?.let { return QueryResult.Text(com.memoriaos.work.CallHelper.ask(ctx, it)) }
        if (com.memoriaos.work.FamilyAlert.isOk(text)) com.memoriaos.work.FamilyAlert.cancel(ctx)?.let { return QueryResult.Text(it) }
        if (com.memoriaos.work.HelpWords.fine(text) && com.memoriaos.work.Sos.stopFollowing()) return QueryResult.Text("Qué bueno. Dejo de mandar tu ubicación. Avisale vos a ${ctx.graph.settings.trustedName.ifBlank { "tu persona de confianza" }} que estás bien.")
        // La hora y la fecha las sabe el teléfono: al instante y también sin internet.
        Clock.fast(text)?.let { AiBrain.remember(text, it); return QueryResult.Text(it) }
        // Qué guarda y qué no: lo contesta el teléfono con los datos reales (la IA lo inventaba).
        AboutMe.answer(ctx, text)?.let { AiBrain.remember(text, it); return QueryResult.Text(it) }
        // El cerebro de IA (como el asistente de Google). Sin internet: se avisa, no se responde a medias.
        if (allowAi && AiBrain.configured(ctx)) {
            if (!SttFactory.online(ctx)) return QueryResult.Text(AiBrain.OFFLINE)
            var aiTried = false
            // Datos que cambian o que hay que dar exactos (edad, nacimiento, quién es): primero Wikipedia, que está al día.
            if (g.settings.webAnswers) WebKnowledge.parse(text)?.let { web ->
                // Wikipedia y la IA a la vez: si Wikipedia no lo tiene (o tarda), la respuesta de la IA ya viene en camino.
                val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                val ai = bg.async { runCatching { AiBrain.think(ctx, text) }.getOrNull() }
                val wiki = bg.async { runCatching { WebKnowledge.answer(web) }.getOrNull() }
                val w = kotlinx.coroutines.withTimeoutOrNull(WIKI_WAIT_MS) { wiki.await() }
                if (w != null && !w.startsWith("Entendí") && !w.startsWith("No ")) {
                    ai.cancel(); AiBrain.remember(text, w); source = "Wikipedia"; return QueryResult.Text(w)
                }
                wiki.cancel()
                AiBrain.handle(ctx, text, ai)?.let { source = GeneralAnswer.lastEngine; return QueryResult.Text(it) }
                aiTried = true
            }
            if (!aiTried) AiBrain.handle(ctx, text)?.let { source = GeneralAnswer.lastEngine; return QueryResult.Text(it) }
            // Si la IA no respondió (cupo del día agotado, error), siguen las reglas del teléfono; si ellas tampoco
            // saben, se avisa que se terminó el cupo (no "no tengo nada guardado").
        }
        // Ayudas del día a día (sin tocar tu memoria): hora, clima, auto, rutinas, hilo perdido, tu día.
        Clock.answer(text)?.let { return QueryResult.Text(it) }
        if (MorningBrief.isRequest(text)) return QueryResult.Text(MorningBrief.build(ctx))
        Weather.dayOf(text)?.let { return QueryResult.Text(Weather.answer(ctx, it)) }
        if (Parking.isQuestion(text)) return Parking.answer(ctx)
        VoiceAssistant.lostThread(text)?.let { return QueryResult.Text(it) }
        com.memoriaos.work.MediaMemory.answer(ctx, text)?.let { return QueryResult.Text(it) }
        DayDiary.dayOf(text)?.let { return QueryResult.Text(DayDiary.describe(ctx, it)) }
        // Cuidado: "ayuda", "llamá a Laura", "estoy bien", "charlemos".
        if (com.memoriaos.work.Companion.isCrisis(text)) { com.memoriaos.work.Companion.begin(ctx, text); return QueryResult.Text(com.memoriaos.work.Companion.crisisReply(ctx)) }
        com.memoriaos.work.CallHelper.parse(text)?.let { return QueryResult.Text(com.memoriaos.work.CallHelper.ask(ctx, it)) }
        if (com.memoriaos.work.FamilyAlert.isOk(text)) com.memoriaos.work.FamilyAlert.cancel(ctx)?.let { return QueryResult.Text(it) }
        if (com.memoriaos.work.HelpWords.fine(text) && com.memoriaos.work.Sos.stopFollowing()) return QueryResult.Text("Qué bueno. Dejo de mandar tu ubicación. Avisale vos a ${ctx.graph.settings.trustedName.ifBlank { "tu persona de confianza" }} que estás bien.")
        com.memoriaos.work.Companion.reply(ctx, text)?.let { return QueryResult.Text(it) }
        if (com.memoriaos.work.Companion.wantsStart(text)) return QueryResult.Text(com.memoriaos.work.Companion.begin(ctx, text))
        // "Cuni, me llamo Carlos" / "decime Carlos": guarda tu nombre.
        Regex("""^(?:me llamo|mi nombre es|llamame)\s+(\p{L}+(?:\s+\p{L}+)?)[.!]?$""", RegexOption.IGNORE_CASE).find(text.trim())
            ?.takeIf { !it.groupValues[1].contains(Regex("(?i)\\b(la|el|que|como|cuando|donde|hora|si)\\b")) }?.let { m ->
                val nm = m.groupValues[1].split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
                g.settings.ownerName = nm; g.settings.ownerNameAsked = true
                return QueryResult.Text("¡Mucho gusto, $nm! Desde ahora te llamo así.")
            }
        SmallTalk.answer(ctx, text)?.let { return QueryResult.Text(it) }
        VoiceAssistant.saidAgo(ctx, text)?.let { return QueryResult.Text(it) }
        SelfReport.answer(ctx, text)?.let { a ->
            if (a.startsWith("Anotado")) com.memoriaos.work.FamilyAlert.cancel(ctx, null)
            return QueryResult.Text(a)
        }
        DidIt.answer(ctx, text)?.let { return QueryResult.Text(it) }
        val intent = g.queryEngine.parseIntent(text)
        val web = WebKnowledge.parse(text)
        if (web != null && intent is QueryIntent.Search) {
            // "¿Quién es Juan?" y Juan está en tu memoria: eso no se busca afuera.
            val who = when (web) { is WebKnowledge.Ask.WhoWhat -> web.what; else -> null }
            if (who != null && g.queryEngine.resolvePerson(who).isNotEmpty()) return g.queryEngine.answer("datos de $who")
            if (!g.settings.webAnswers) return QueryResult.Text("Las preguntas a internet están apagadas. Podés activarlas en Ajustes.")
            if (!SttFactory.online(ctx)) return QueryResult.Text("Ahora no tengo internet para buscar eso.")
            return QueryResult.Text(WebKnowledge.answer(web))
        }
        val r = g.queryEngine.answer(text)
        if (r is QueryResult.NotFound && allowAi && GeneralAnswer.quotaHit(ctx)) return QueryResult.Text(GeneralAnswer.quotaMessage(ctx))
        // Nada en tu memoria y es una pregunta general: se averigua afuera (sólo viaja la pregunta).
        if (r is QueryResult.NotFound && intent is QueryIntent.Search && GeneralAnswer.looksGeneral(text)) {
            if (!g.settings.webAnswers) return QueryResult.Text("No encontré eso en tu memoria, y las preguntas a internet están apagadas en Ajustes.")
            if (!SttFactory.online(ctx)) return QueryResult.Text("No encontré eso en tu memoria y ahora no tengo internet para averiguarlo.")
            if (!GeneralAnswer.available(ctx)) return QueryResult.Text("No encontré eso en tu memoria. Para preguntas generales como esa, cargá tu clave de Gemini o tu cuenta de Cloudflare en Ajustes y te las respondo.")
            return QueryResult.Text(GeneralAnswer.ask(ctx, text) ?: if (GeneralAnswer.quotaHit(ctx)) GeneralAnswer.quotaMessage(ctx) else "No pude conseguir la respuesta en internet. Probá de nuevo en un rato.")
        }
        return r
    }
}

/**
 * Conversación por voz manos libres: "Cuni, ¿qué hablamos con Juan ayer?" → responde en voz alta y, si
 * corresponde, repregunta "¿Querés un resumen o lo que dijo cada uno?". La respuesta se dice sin repetir
 * "Cuni" dentro de los 25 s siguientes.
 */
object VoiceAssistant {
    private const val FOLLOW_UP_MS = 30_000L
    @Volatile private var pending: Pair<Long, Long>? = null   // (charla, vence)
    // ── "¿Qué estaba diciendo?": tus últimas frases, SÓLO en memoria RAM y por 10 minutos. ──
    private val recent = java.util.ArrayDeque<Pair<Long, String>>()
    private val reLost = Regex("""\b(que (estaba|estabamos) (diciendo|hablando|por decir)|de que (estaba|estabamos) hablando|en que (estaba|estabamos)|que dije recien|perdi el hilo|que te estaba diciendo)\b""")

    @Synchronized fun noteOwner(text: String, at: Long = System.currentTimeMillis()) {
        val t = text.trim()
        if (t.isBlank() || reLost.containsMatchIn(TextNorm.normalize(t))) return
        recent.addLast(at to t)
        val cut = System.currentTimeMillis() - 90 * 60_000L
        while (recent.isNotEmpty() && (recent.first.first < cut || recent.size > 200)) recent.removeFirst()
    }

    /** Lo que dijiste en los últimos [minutes] minutos (para la IA). */
    @Synchronized fun recentLines(minutes: Int): List<Pair<Long, String>> {
        val cut = System.currentTimeMillis() - minutes * 60_000L
        return recent.filter { it.first >= cut }.filterNot { com.memoriaos.nlp.VoiceCommands.parse(it.second, requireWake = true) != null }
    }

    private val reAgo = Regex("""\b(?:que|de que)\s+(?:dije|hable|estuve diciendo|estuve hablando|hablaba|decia|dijimos|hablamos|estabamos hablando)\b.*?\b(?:hace\s+(\d+|un|una|uno|dos|tres|cuatro|cinco|diez|quince|veinte|media)\s*(minutos?|min|horas?|rato|ratito)|(recien|hace poco|hace un rato|hace un ratito))""")
    private val nums = mapOf("un" to 1, "una" to 1, "uno" to 1, "dos" to 2, "tres" to 3, "cuatro" to 4, "cinco" to 5, "diez" to 10, "quince" to 15, "veinte" to 20, "media" to 30)

    /** "¿Qué dije hace 5 minutos?" / "¿de qué hablamos hace un rato?": lo tuyo de ese momento (memoria reciente + charlas ya transcriptas). */
    suspend fun saidAgo(ctx: Context, question: String): String? {
        val n = TextNorm.normalize(question).replace(Regex("[^a-z0-9ñ ]"), " ").replace(Regex("\\s+"), " ")
        val m = reAgo.find(n) ?: return null
        val minutes = when {
            m.groupValues[3].isNotEmpty() -> 10
            m.groupValues[2].startsWith("rat") -> 15
            else -> {
                val q = m.groupValues[1].toIntOrNull() ?: nums[m.groupValues[1]] ?: 5
                if (m.groupValues[2].startsWith("h")) (if (m.groupValues[1] == "media") 30 else q * 60) else q
            }
        }
        val now = System.currentTimeMillis()
        val from = now - (minutes + 3) * 60_000L
        val to = now - maxOf(0, minutes - 3) * 60_000L
        val lines = ArrayList<Pair<Long, String>>()
        synchronized(this) { recent.filter { it.first in from..to }.forEach { lines += it } }
        // Charlas ya transcriptas de ese rato.
        runCatching {
            ctx.graph.db.episodes().between(from - 3_600_000L, to).forEach { ep ->
                com.memoriaos.nlp.SegmentLine.fromJson(ep.segmentsJson).filter { it.isOwner }.forEach { l ->
                    val at = ep.startedAt + l.startMs
                    if (at in from..to && lines.none { TextNorm.jaccard(it.second, l.text) >= 0.6 }) lines += at to l.text
                }
            }
        }
        val said = lines.sortedBy { it.first }.map { it.second }
            .filterNot { com.memoriaos.nlp.VoiceCommands.parse(it, requireWake = true) != null }.takeLast(4)
        val label = if (minutes >= 60) "hace ${minutes / 60} hora${if (minutes >= 120) "s" else ""}" else "hace unos $minutes minutos"
        if (said.isEmpty()) return "No tengo nada tuyo de $label. Puede que no te haya escuchado en ese momento, o que esa charla todavía se esté transcribiendo."
        return ("$label dijiste: " + said.joinToString(" ") { "«${it.trim().trimEnd('.')}»." }).replaceFirstChar { it.uppercase() }
    }

    @Synchronized fun lostThread(question: String): String? {
        if (!reLost.containsMatchIn(TextNorm.normalize(question))) return null
        val cut = System.currentTimeMillis() - 10 * 60_000L
        val last = recent.filter { it.first >= cut }.map { it.second }
            .filterNot { com.memoriaos.nlp.VoiceCommands.parse(it, requireWake = true) != null }.takeLast(3)
        if (last.isEmpty()) return "No tengo nada tuyo de los últimos 10 minutos (sólo recuerdo frases cortas mientras Cuni está escuchando)."
        return if (last.size == 1) "Lo último que dijiste fue: «${last[0]}»."
        else "Lo último que dijiste fue: «${last.last()}». Antes: " + last.dropLast(1).reversed().joinToString(" ") { "«$it»" } + "."
    }

    /** Última respuesta dicha (para la pantalla y las pruebas). */
    @Volatile var lastReply: String? = null; private set

    suspend fun ask(ctx: Context, question: String) {
        val g = ctx.graph
        if (closes(question)) { endTalk(ctx, question); return }
        thinkingSince = System.currentTimeMillis()
        // Una orden dicha en la charla sin «Cuni» ("recordame en 10 minutos…") la ejecutan las reglas del teléfono,
        // una sola vez y con la hora exacta que dijiste (no la reinterpreta la IA).
        when (val cmd = com.memoriaos.nlp.VoiceCommands.parse("Cuni, ${question.trim()}", true)) {
            is com.memoriaos.nlp.VoiceCommands.Command.Reminder, is com.memoriaos.nlp.VoiceCommands.Command.Note -> {
                val t = (cmd as? com.memoriaos.nlp.VoiceCommands.Command.Reminder)?.text ?: (cmd as com.memoriaos.nlp.VoiceCommands.Command.Note).text
                lastReply = "Anotado: $t"; markAnswered()
                AiBrain.remember(question, "Listo, quedó anotado.")
                val id = g.episodes.createQuickNote(t)
                ProcessEpisodeWorker.enqueueNow(ctx, id)   // dice "Listo, te lo recuerdo…" en unos segundos
                return
            }
            is com.memoriaos.nlp.VoiceCommands.Command.Message, is com.memoriaos.nlp.VoiceCommands.Command.StartPerson,
            is com.memoriaos.nlp.VoiceCommands.Command.StopPerson, com.memoriaos.nlp.VoiceCommands.Command.Parked, com.memoriaos.nlp.VoiceCommands.Command.Record -> {
                val r = AskRouter.handle(ctx, "Cuni, ${question.trim()}", allowAi = false)
                if (r.speak || r.text.isNotBlank()) reply(ctx, r.text)
                return
            }
            else -> {}
        }
        // Si tarda (internet), se avisa enseguida para que no quedes esperando en silencio; y nunca más de 25 s.
        val waitCue = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            kotlinx.coroutines.delay(4_000)
            g.tts.speak("Un momento.", cooldownMs = 700)
        }
        var r = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(25_000) { Assistant.answer(ctx, question) }
                ?: QueryResult.Text("Internet está muy lento y no conseguí la respuesta. Preguntame de nuevo en un rato.")
        }.getOrElse { QueryResult.Text("No pude responder: ${it.message}") }
        waitCue.cancel()
        if (r is QueryResult.Pending) {
            reply(ctx, "Dame un momento, estoy terminando de transcribir la charla.")
            ProcessEpisodeWorker.enqueueNow(ctx, r.episodeId)
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 4 * 60_000L) {
                kotlinx.coroutines.delay(2_000)
                if (g.db.episodes().byId(r.episodeId)?.processingStatus == com.memoriaos.data.ProcessingStatus.DONE.name) break
            }
            r = runCatching { Assistant.answer(ctx, question) }.getOrElse { QueryResult.Text("No pude responder: ${it.message}") }
        }
        when (r) {
            is QueryResult.ConversationChoice -> { pending = r.episodeId to (System.currentTimeMillis() + FOLLOW_UP_MS); reply(ctx, r.spokenText) }
            is QueryResult.BriefingResult -> reply(ctx, r.briefing.spoken())
            is QueryResult.Pending -> reply(ctx, "Sigue transcribiéndose; preguntame de nuevo en un rato.")
            is QueryResult.Place -> {
                reply(ctx, r.spokenText)
                val map = android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("geo:${r.lat},${r.lon}?q=${r.lat},${r.lon}(Tu auto)")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                Notifier.post(ctx, Notifier.CH_BRIEF, 4_301, "Dónde estacionaste", r.spokenText + "\nTocá para abrir el mapa.",
                    contentIntent = android.app.PendingIntent.getActivity(ctx, 4_301, map, android.app.PendingIntent.FLAG_IMMUTABLE))
            }
            else -> reply(ctx, r.spokenText)
        }
    }

    /**
     * ¿Esta frase responde a la repregunta? Devuelve true si la usó. Cuenta cuándo EMPEZASTE a decirla
     * ([spokenAt]), no cuándo terminó de transcribirse: en un teléfono lento no se pierde la respuesta.
     */
    suspend fun onUtterance(ctx: Context, text: String, spokenAt: Long = System.currentTimeMillis()): Boolean {
        // Sin repetir «Cuni»: "sí" a "¿Llamo a Laura?", "estoy bien" ante un aviso, y la charla en curso.
        if (com.memoriaos.work.CallHelper.onReply(ctx, text)) return true
        if (Regex("""^\W*(?:no|no no|era una pregunta|te lo preguntaba|borralo|borra eso)\W*$""", RegexOption.IGNORE_CASE).matches(text.trim()) &&
            SelfReport.undoLast(ctx)) {
            reply(ctx, "Perdón, lo borré. ¿Me lo preguntabas? Decime «Cuni, ¿tomé…?» y te digo lo que tengo anotado."); return true
        }
        if (ctx.graph.settings.pendingAlert.isNotBlank() && com.memoriaos.work.FamilyAlert.isOk(text)) {
            com.memoriaos.work.FamilyAlert.cancel(ctx)?.let { reply(ctx, it) }; return true
        }
        // Respuesta a "¿Querés un resumen o lo que dijo cada uno?": va primero, antes que la charla general.
        pending?.let { (episode, until) ->
            val choice = if (spokenAt <= until) choiceOf(text) else null
            if (choice != null) {
                pending = null
                val engine = ctx.graph.queryEngine
                when (choice) {
                    Choice.SUMMARY -> reply(ctx, engine.conversationSummary(episode))
                    Choice.EACH -> reply(ctx, engine.conversationBySpeaker(episode))
                    Choice.NONE -> reply(ctx, "Dale.")
                }
                return true
            }
        }
        // La IA te hizo una pregunta, o Cuni acaba de responder: lo que digas sigue la charla sin repetir «Cuni».
        if (inTalk(ctx, spokenAt) && text.trim().length >= 2) { pending = null; ask(ctx, text); return true }
        if (com.memoriaos.work.Companion.active) {
            com.memoriaos.work.Companion.reply(ctx, text)?.let { reply(ctx, it); return true }
        }
        val (episode, until) = pending ?: return false
        if (spokenAt > until) { pending = null; return false }
        val choice = choiceOf(text) ?: return false
        pending = null
        val engine = ctx.graph.queryEngine
        when (choice) {
            Choice.SUMMARY -> reply(ctx, engine.conversationSummary(episode))
            Choice.EACH -> reply(ctx, engine.conversationBySpeaker(episode))
            Choice.NONE -> reply(ctx, "Dale.")
        }
        return true
    }

    /**
     * ¿Sigue abierta la charla para una frase que EMPEZÓ en [spokenAt]? Después de cada respuesta (y de cada pregunta de Cuni) se
     * puede seguir hablando sin repetir «Cuni». Mientras piensa la respuesta no: sería contestar dos cosas a la vez.
     */
    fun inTalk(ctx: Context, spokenAt: Long): Boolean {
        if (com.memoriaos.work.CallHelper.waiting) return true
        if (spokenAt > thinkingSince && System.currentTimeMillis() - thinkingSince < 12_000) return false
        return spokenAt < AiBrain.followUntil || pending?.let { spokenAt < it.second } == true || inConversation(ctx, spokenAt)
    }
    @Volatile private var thinkingSince = 0L

    /** Cierra la charla con Cuni sin decir nada. */
    fun quiet() { answeredAt = 0L; pending = null; thinkingSince = 0L; AiBrain.endTalk() }

    private val reClose = Regex("""(?:(?:no|bueno|listo|ok|dale|perfecto),? )?(?:(?:muchas |mil |muchisimas )?gracias|nada(?: mas)?|eso es todo|eso nada mas|chau|hasta luego|nos vemos|deja|dejalo|no hace falta|ya esta|listo)(?:,? (?:gracias|cuni|chau|nada mas))*""")
    /** "Gracias", "nada más", "listo": terminó la charla. */
    fun closes(text: String): Boolean = reClose.matches(TextNorm.normalize(text).replace(Regex("[^a-zñ, ]"), "").trim())
    private fun endTalk(ctx: Context, text: String) {
        // "Listo" mientras se guarda lo de una persona: termina eso.
        if (!TextNorm.normalize(text).contains("gracias")) kotlinx.coroutines.runBlocking { com.memoriaos.work.TalkRecorder.stop(ctx, null, false) }?.let { quiet(); lastReply = it; return }
        val bye = if (TextNorm.normalize(text).contains("gracias")) "De nada." else "Dale."
        lastReply = bye; answeredAt = 0L; pending = null; thinkingSince = 0L; AiBrain.endTalk()
        com.memoriaos.service.CommandLog.answered(bye, Assistant.PHONE)
        ctx.graph.tts.speak(bye)
    }

    enum class Choice { SUMMARY, EACH, NONE }

    fun choiceOf(text: String): Choice? {
        val n = " " + TextNorm.normalize(text).replace(Regex("[^a-z ]"), " ").replace(Regex("\\s+"), " ").trim() + " "
        return when {
            Regex(""" (cada uno|cada una|que dijo|lo que dijeron|dijeron|todo|completo|completa|textual|palabra por palabra|las dos) """).containsMatchIn(n) -> Choice.EACH
            Regex(""" (resumen|resumi|resumido|resumida|corto|corta|breve) """).containsMatchIn(n) -> Choice.SUMMARY
            Regex(""" (nada|ninguno|no gracias|deja|dejalo|despues) """).containsMatchIn(n) -> Choice.NONE
            else -> null
        }
    }

    /**
     * Charla seguida (como el asistente de Google): después de CADA respuesta hay 12 s para seguir hablando sin decir «Cuni».
     * Se cuenta desde que Cuni terminó de hablar hasta que EMPEZASTE a decir lo siguiente (no hasta que se transcribió),
     * así un teléfono lento no corta la charla. Si pasan 12 s callado, la charla termina sola.
     */
    const val CHAT_WINDOW_MS = 12_000L
    @Volatile private var answeredAt = 0L
    fun inConversation(ctx: Context, spokenAt: Long = System.currentTimeMillis()): Boolean {
        if (answeredAt == 0L) return false
        val g = ctx.graph
        if (g.tts.isSpeaking && spokenAt >= System.currentTimeMillis() - 500) return false
        val end = maxOf(g.tts.lastFinishedWall, answeredAt)
        return spokenAt - end < CHAT_WINDOW_MS && spokenAt > answeredAt - 2_000
    }
    /** Cuni acaba de decir algo (también la confirmación de un recordatorio): la charla sigue abierta. */
    fun markAnswered() { answeredAt = System.currentTimeMillis(); thinkingSince = 0L }

    private fun reply(ctx: Context, text: String) {
        thinkingSince = 0L
        // La IA entendió que no le hablaban a ella: no dice nada (y no alarga la charla).
        if (text.isBlank()) { com.memoriaos.service.CommandLog.answered("(no era para Cuni)", Assistant.source); return }
        lastReply = text
        answeredAt = System.currentTimeMillis()
        com.memoriaos.service.CommandLog.answered(text, Assistant.source)
        val g = ctx.graph
        // Se contesta en voz alta; la notificación queda sólo si no se pudo hablar (o si es larga para leerla con calma).
        val spoken = g.tts.speak(text, thenListen = com.memoriaos.service.MemoryForegroundService.ui.value.running)
        if (!spoken || text.length > 260) Notifier.post(ctx, Notifier.CH_BRIEF, 4_300, "Cuni", text, tab = "inicio")
    }
}
