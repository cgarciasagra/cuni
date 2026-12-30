package com.memoriaos.query

import android.content.Context
import com.memoriaos.graph
import com.memoriaos.nlp.VoiceCommands
import com.memoriaos.work.ProcessEpisodeWorker

/**
 * Lo que se dijo con el botón "Hablar con Cuni" (o se escribió): una orden o una pregunta.
 * Devuelve qué mostrar/decir. Sin pantallas de por medio: así la respuesta llega siempre, en voz y en texto.
 */
object AskRouter {
    data class Reply(val text: String, val speak: Boolean = true, val needsApp: Boolean = false)

    suspend fun handle(ctx: Context, raw: String, allowAi: Boolean = true): Reply {
        val q = raw.trim()
        if (q.isBlank()) return Reply("No te escuché. Probá de nuevo.")
        val g = ctx.graph
        return when (val cmd = VoiceCommands.parse(q)) {
            is VoiceCommands.Command.Ask -> handle(ctx, cmd.question, allowAi)
            is VoiceCommands.Command.Message -> Reply("Abro el mensaje para ${cmd.name}.", needsApp = true)
            is VoiceCommands.Command.StartPerson -> { com.memoriaos.work.PersonCapture.start(ctx, cmd.name, announce = true)
                Reply("Listo: guardo todo lo de ${cmd.name} desde ahora.", speak = false) }
            is VoiceCommands.Command.StopPerson -> Reply(com.memoriaos.work.TalkRecorder.stop(ctx, cmd.name, cmd.forget, announce = true) ?: "No estaba grabando nada.", speak = false)
            VoiceCommands.Command.Record -> Reply(com.memoriaos.work.TalkRecorder.start(ctx))
            VoiceCommands.Command.Parked -> Reply(Parking.park(ctx))
            is VoiceCommands.Command.Note, is VoiceCommands.Command.Reminder -> {
                val text = (cmd as? VoiceCommands.Command.Note)?.text ?: (cmd as VoiceCommands.Command.Reminder).text
                val id = g.episodes.createQuickNote(text)
                ProcessEpisodeWorker.enqueueNow(ctx, id)
                // La confirmación con la fecha ("Listo, te lo recuerdo el…") la dice el procesamiento en unos segundos.
                Reply("Anotado: $text", speak = false)
            }
            null -> {
                val r = runCatching { Assistant.answer(ctx, q, allowAi) }.getOrElse { QueryResult.Text("No pude responder: ${it.message}") }
                Reply(when (r) {
                    is QueryResult.BriefingResult -> r.briefing.spoken()
                    else -> r.spokenText
                })
            }
        }
    }
}
