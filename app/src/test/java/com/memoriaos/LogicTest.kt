package com.memoriaos

import com.memoriaos.audio.SpeakerClustering
import com.memoriaos.data.Confidence
import com.memoriaos.data.FactKind
import com.memoriaos.data.Owed
import com.memoriaos.data.PersonEntity
import com.memoriaos.nlp.PromptText
import com.memoriaos.nlp.ContextReminderParser
import com.memoriaos.nlp.ContextTrigger
import com.memoriaos.nlp.LifeEventParser
import com.memoriaos.nlp.MessageDrafts
import com.memoriaos.nlp.VoiceCommands
import com.memoriaos.nlp.RuleBasedExtractor
import com.memoriaos.nlp.SpanishDateParser
import com.memoriaos.service.CaptureState
import com.memoriaos.service.CaptureStateMachine
import com.memoriaos.service.ContextSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

class LogicTest {
    private val zone = ZoneId.of("America/Argentina/Buenos_Aires")
    private val ref = ZonedDateTime.of(2026, 12, 19, 22, 40, 0, 0, zone).toInstant().toEpochMilli() // sábado
    private val parser = SpanishDateParser(zone)
    private fun ldt(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime()

    @Test fun fechas() {
        val m = parser.parse("Te paso el presupuesto mañana a las 10", ref)!!
        assertEquals(LocalDateTime.of(2026, 12, 20, 10, 0), ldt(m.epochMs)); assertEquals(Confidence.ALTA, m.confidence)
        assertEquals(LocalDateTime.of(2026, 12, 22, 18, 0), ldt(parser.parse("el martes a las 6 de la tarde", ref)!!.epochMs))
        assertNull(parser.parse("Fui a correr a la mañana", ref))
        assertEquals(Confidence.BAJA, parser.parse("la semana que viene lo vemos", ref)!!.confidence)
    }

    @Test fun extraccion() = runTest {
        val t = """
            [Yo] Hola Juan, ¿cómo andás? ¿Cómo te fue con la mudanza?
            [Otro] Bien, me mudé a Palermo. Mi hija se llama Sofía.
            [Yo] Te paso el presupuesto mañana a las 10.
            [Otro] Yo te mando los planos el lunes.
            [Yo] Dejé las llaves en el cajón de la entrada.
        """.trimIndent()
        val r = RuleBasedExtractor(parser).extract(t, listOf(PersonEntity(id = 2, displayName = "Juan")), ref)
        assertEquals(listOf("Juan"), r.personNames)
        assertTrue(r.commitments.any { it.owed == Owed.BY_ME && it.confidence == Confidence.ALTA })
        assertTrue(r.commitments.any { it.owed == Owed.TO_ME && it.dueAt != null })
        assertTrue(r.facts.any { it.kind == FactKind.OBJECT_LOCATION && it.key == "llaves" })
        assertTrue(r.facts.any { it.kind == FactKind.FAMILY && it.personName == "Juan" })
    }

    @Test fun maquinaDeEstados() {
        val sm = CaptureStateMachine()
        val home = ContextSnapshot(atHome = true)
        sm.reduce(ContextSnapshot(atHome = false), 0)
        assertEquals(CaptureState.AMBIENT_WATCH, sm.reduce(home, 60_000))
        assertEquals(CaptureState.IDLE_HOME, sm.reduce(home, 60_000 + 4 * 60_000))
        assertEquals(CaptureState.PRIVATE_MODE, sm.reduce(home.copy(privateRequested = true, conversationActive = true), 400_000))
        assertEquals(CaptureState.BATTERY_SAVER, sm.reduce(home.copy(batteryPct = 14), 400_000))
        assertEquals(CaptureState.BATTERY_SAVER, sm.reduce(home.copy(batteryPct = 20), 400_000))
        assertEquals(CaptureState.IDLE_HOME, sm.reduce(home.copy(batteryPct = 26), 400_000))
    }

    @Test fun separacionDeVoces() {
        fun v(vararg x: Float): FloatArray { val n = kotlin.math.sqrt(x.sumOf { (it * it).toDouble() }).toFloat(); return FloatArray(x.size) { x[it] / n } }
        val l = SpeakerClustering.cluster(listOf(v(1f, .1f, 0f), v(0f, 1f, .1f), null, v(.9f, .2f, .05f), v(.1f, .95f, 0f)))
        assertEquals(listOf(1, 2, 2, 1, 2), l.toList())
    }

    @Test fun preguntaConservarAudio() {
        val today = java.time.LocalDate.of(2026, 12, 19)
        val at = ZonedDateTime.of(2026, 12, 19, 15, 30, 0, 0, zone).toInstant().toEpochMilli()
        val old = ZonedDateTime.of(2026, 12, 12, 9, 5, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("¿Conservás el audio de la charla con Juan (hoy 15:30)?", PromptText.keepAudioQuestion(listOf("Juan"), at, zone, today))
        assertEquals("¿Conservás el audio de la charla del sábado 12 a las 09:05?", PromptText.keepAudioQuestion(emptyList(), old, zone, today))
    }

    @Test fun recordatoriosRelativos() {
        fun mins(t: String) = parser.parse(t, ref)?.let { (it.epochMs - ref) / 60_000 }
        assertEquals(20L, mins("recordame en 20 minutos sacar la ropa"))
        assertEquals(120L, mins("recordame en dos horas llamar a mamá"))
        assertEquals(30L, mins("en media hora"))
        assertEquals(90L, mins("recordame en una hora y media apagar el horno")); assertEquals(8L, mins("en ocho minutos"))
        fun at(t: String) = ldt(parser.parse(t, ref)!!.epochMs).toLocalTime().toString()
        assertEquals("17:30", at("recordame mañana a las 17 y treinta ir al banco")); assertEquals("20:00", at("recordame mañana a las 8 p.m. llamar"))
        assertEquals("08:20", at("recordame mañana a las 8 y 20 salir")); assertEquals("18:00", at("alarma para las 6 de la tarde"))
        assertEquals("09:00", at("recordame mañana a las 9 a.m. la pastilla"))
        assertNull(parser.parse("las llaves están en el cajón", ref))
        assertTrue(VoiceCommands.isReminder("Recordame mañana a las 10 llamar al plomero"))
        assertTrue(!VoiceCommands.isReminder("me acuerdo de cuando éramos chicos"))
    }

    @Test fun recordatoriosPorSituacion() {
        val a = ContextReminderParser.parse("Recordame cuando vea a Juan que le devuelva el libro")!!
        assertEquals(ContextTrigger.Person("juan"), a.trigger)
        val b = ContextReminderParser.parse("Cuando llegue a casa recordame sacar la carne del freezer")!!
        assertEquals(ContextTrigger.ArriveHome, b.trigger)
        assertEquals("Sacar la carne del freezer", b.task)
        assertNull(ContextReminderParser.parse("Recordame mañana a las 10 llamar al plomero"))
    }

    @Test fun seguimientoYMensajes() {
        assertEquals("¿Cómo te fue en la entrevista?", LifeEventParser.parse("El jueves tengo la entrevista", parser, ref)!!.question)
        assertTrue(MessageDrafts.remindThem("Juan", "Te paso el contacto del plomero").contains("¿Pudiste pasarme el contacto del plomero?"))
    }

    @Test fun cloudflareRespuesta() {
        assertEquals("hola, ¿qué tal?", com.memoriaos.stt.CloudflareStt.parseText("""{"result":{"text":" hola, ¿qué tal?","word_count":3},"success":true,"errors":[]}"""))
        assertNull(com.memoriaos.stt.CloudflareStt.parseText("""{"success":false,"errors":[{"code":10000}]}"""))
        assertEquals(44 + 32_000, com.memoriaos.stt.CloudflareStt.wav(FloatArray(16_000)).size)
    }

    @Test fun promptEchoGuard() {
        assertTrue(VoiceCommands.looksLikePromptEcho("Recordame, acordame. Recordame, avisame, avisame, avisame."))
        assertFalse(VoiceCommands.looksLikePromptEcho("Recordame en 20 minutos sacar la ropa del lavarropas."))
        assertFalse(VoiceCommands.looksLikePromptEcho("Hola Juan, cómo andás, todo bien."))
        assertTrue(VoiceCommands.isReminder("Recuérdame comprar pan"))
    }

    @Test fun voiceCommandsParse() {
        fun p(t: String) = VoiceCommands.parse(t)
        assertEquals(VoiceCommands.Command.StartPerson("Mamá"), p("Ahora vas a escuchar a mamá, guardá todos sus audios a partir de ahora."))
        assertEquals(VoiceCommands.Command.StartPerson("Abuela Rosa"), p("Memorian, escuchá a la abuela Rosa"))
        assertEquals(VoiceCommands.Command.StartPerson("Papá"), p("Guardá todo lo de mi papá desde ahora"))
        assertNull(p("Escuchá a Juan que tiene razón"))          // sin "Memorian" no es una orden
        assertNull(p("Terminamos la reunión"))
        assertNull(p("Hola Juan, cómo andás"))
        assertEquals(VoiceCommands.Command.StopPerson(null, false), p("Listo, Memorian."))
        assertEquals(VoiceCommands.Command.StopPerson(null, false), p("listo de memoriax."))
        assertEquals(VoiceCommands.Command.StopPerson("Mamá", true), p("Dejá de guardar a mamá"))
        assertEquals(VoiceCommands.Command.Message(VoiceCommands.Channel.WHATSAPP, "Juan", "Llego tarde."), p("Mandale un WhatsApp a Juan diciendo que llego tarde"))
        assertEquals(VoiceCommands.Command.Message(VoiceCommands.Channel.WHATSAPP, "Juan", "Llego tarde a la reunión."), p("Mandale un whatsapp a Juan llego tarde a la reunión"))
        assertEquals(VoiceCommands.Command.Message(VoiceCommands.Channel.EMAIL, "Laura", "Mañana le paso el informe."), p("Mandale un mail a Laura que mañana le paso el informe"))
        assertTrue(p("Recordame mandarle un WhatsApp a Juan") is VoiceCommands.Command.Reminder)
    }

    @Test fun etaText() {
        assertEquals("casi listo", com.memoriaos.work.ProgressNotice.etaText(3))
        assertEquals("falta ~40 s", com.memoriaos.work.ProgressNotice.etaText(37))
        assertEquals("falta ~3 min", com.memoriaos.work.ProgressNotice.etaText(170))
    }

    @Test fun askAndWeb() {
        assertEquals(VoiceCommands.Command.Ask("Qué hablamos con Juan ayer"), VoiceCommands.parse("Memorian, ¿qué hablamos con Juan ayer?"))
        assertNull(VoiceCommands.parse("La memoria no me da"))
        assertEquals(com.memoriaos.query.WebKnowledge.Ask.Age("Meryl Streep"), com.memoriaos.query.WebKnowledge.parse("¿Qué edad tiene Meryl Streep?"))
        assertEquals(com.memoriaos.query.WebKnowledge.Ask.WhoWhat("Ricardo Darín"), com.memoriaos.query.WebKnowledge.parse("Quién es Ricardo Darín"))
        assertNull(com.memoriaos.query.WebKnowledge.parse("qué me dijo Juan"))
        assertEquals("Meryl Streep (actriz) tiene 77 años: nació el 22 de junio de 1949.",
            com.memoriaos.query.WebKnowledge.ageText("Meryl Streep", "actriz", java.time.LocalDate.of(1949, 6, 22), null, java.time.LocalDate.of(2026, 12, 21)))
        assertEquals(com.memoriaos.query.VoiceAssistant.Choice.EACH, com.memoriaos.query.VoiceAssistant.choiceOf("Lo que dijo cada uno."))
        assertEquals(com.memoriaos.query.VoiceAssistant.Choice.SUMMARY, com.memoriaos.query.VoiceAssistant.choiceOf("Dame el resumen, por favor."))
    }

    @Test fun wakeWordRequired() {
        fun p(t: String) = VoiceCommands.parse(t, requireWake = true)
        assertNull(p("Recordame en 20 minutos sacar la ropa"))                 // dicho en una charla: no
        assertNull(p("tengo mala memoria, recordame eso"))                    // "memoria" sola no es el nombre
        assertNull(p("Memoria, recordame comprar pan"))
        assertTrue(p("Memoriax, recordame en 20 minutos sacar la ropa") is VoiceCommands.Command.Reminder)
        assertTrue(p("Memoriacs, recordame comprar pan") is VoiceCommands.Command.Reminder)
        assertEquals(VoiceCommands.Command.StopPerson(null, false), p("listo Memoriax."))
        assertEquals(VoiceCommands.Command.Note("Dejé el pasaporte en el cajón del escritorio"), p("Memoriax, dejé el pasaporte en el cajón del escritorio"))
        assertEquals(VoiceCommands.Command.Note("El de la ferretería se llama Carlos"), p("Memoriax, acordate que el de la ferretería se llama Carlos"))
        assertEquals(VoiceCommands.Command.Parked, p("Memoriax, estacioné acá"))
    }

    @Test fun routines() {
        val now = java.time.ZonedDateTime.of(2026, 12, 21, 10, 40, 0, 0, java.time.ZoneId.of("America/Argentina/Buenos_Aires"))
        val r = com.memoriaos.nlp.Recurrence.parse("Recordame todos los días a las 9 tomar la pastilla")!!
        assertEquals("D 09:00", r.encode())
        assertEquals(22, r.next(now).dayOfMonth)
        val w = com.memoriaos.nlp.Recurrence.parse("recordame los martes y jueves a las 6 de la tarde ir a natación")!!
        assertEquals("W 2,4 18:00", w.encode())
        assertEquals(w, com.memoriaos.nlp.Recurrence.decode(w.encode()))
        assertNull(com.memoriaos.nlp.Recurrence.parse("recordame mañana a las 10 llamar al plomero"))
        assertEquals("Recordame tomar la pastilla", com.memoriaos.nlp.Recurrence.strip("Recordame todos los días a las 9 tomar la pastilla"))
    }

    @Test fun dailyHelpers() {
        assertTrue(com.memoriaos.query.Clock.answer("qué hora es")!!.contains(":"))
        assertTrue(com.memoriaos.query.Clock.answer("que horas")!!.contains(":"))
        // Al instante, sólo si la frase entera pregunta eso.
        for (q in listOf("¿Qué hora es?", "che, ¿me decís la hora por favor?", "qué día es hoy", "¿cuánto falta para Navidad?")) assertTrue(q, com.memoriaos.query.Clock.fast(q) != null)
        for (q in listOf("¿qué día es el cumpleaños de mamá?", "a qué hora es la reunión", "qué hora es en Japón", "contame un cuento")) assertNull(q, com.memoriaos.query.Clock.fast(q))
        assertNull(com.memoriaos.query.Clock.answer("a qué hora es la reunión con Juan"))
        assertEquals("Faltan 4 días para navidad (viernes 25 de diciembre de 2026).",
            com.memoriaos.query.Clock.answer("cuánto falta para Navidad", java.time.LocalDate.of(2026, 12, 21)))
        assertEquals(1, com.memoriaos.query.Weather.dayOf("¿Cómo va a estar el tiempo mañana?"))
        assertEquals(0, com.memoriaos.query.Weather.dayOf("¿Llueve hoy?"))
        assertNull(com.memoriaos.query.Weather.dayOf("¿Qué me dijo Juan de la lluvia?"))
        assertTrue(com.memoriaos.query.MorningBrief.isRequest("Buen día"))
        assertEquals(java.time.LocalDate.of(2026, 12, 20), com.memoriaos.query.DayDiary.dayOf("¿Qué hice ayer?", java.time.LocalDate.of(2026, 12, 21)))
        assertEquals("¿Cómo se llama la hija de Juan?" to "Sofía", com.memoriaos.query.MemoryReview.questionFor("FAMILY", "hija", "Sofía", "Juan"))
    }

    @Test fun wakeVariants() {
        val V = com.memoriaos.nlp.VoiceCommands
        assertTrue(V.parse("Memorias, ¿qué hora es?", true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)
        assertTrue(V.parse("Memoria equis, decime la hora", true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)
        assertEquals(null, V.parse("Tengo memorias de mi infancia", true))
        assertEquals(null, V.parse("Memoria, ¿qué hora es?", true))
        assertEquals(null, V.parse("tengo memoria de elefante", true))
        assertTrue(V.isOnlyWake("Memoriax.")); assertTrue(V.isOnlyWake("Che, Memoriacs?")); assertTrue(V.isOnlyWake("Memorias"))
        assertFalse(V.isOnlyWake("Memoriax, ¿qué hora es?")); assertFalse(V.isOnlyWake("Memoria."))
    }

    @Test fun commandAudioAndWakeLikeness() {
        val V = com.memoriaos.nlp.VoiceCommands
        assertTrue(V.maybeWake("Memoria, ¿qué hora es?")); assertTrue(V.maybeWake("Mi moriax decime la hora")); assertFalse(V.maybeWake("Tengo memoria de elefante"))
        val quiet = FloatArray(1600) { if (it % 2 == 0) 0.02f else -0.02f }
        val n = com.memoriaos.stt.Understanding.normalizeGain(quiet)
        assertEquals(0.4f, n[0], 0.01f)   // ×20 como máximo
        val loud = FloatArray(10) { 0.7f }
        assertTrue(com.memoriaos.stt.Understanding.normalizeGain(loud) === loud)
    }

    @Test fun cuniWakeWord() {
        val V = com.memoriaos.nlp.VoiceCommands
        assertTrue(V.parse("Cuni, ¿qué hora es?", true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)
        assertTrue(V.parse("Kuni, recordame mañana a las 9 llamar a Juan", true) is com.memoriaos.nlp.VoiceCommands.Command.Reminder)
        assertTrue(V.parse("Che Cuny, decime la hora", true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)
        assertEquals(com.memoriaos.nlp.VoiceCommands.Command.StopPerson(null, false), V.parse("listo Cuni.", true))
        assertTrue(V.isOnlyWake("Cuni.")); assertTrue(V.isOnlyWake("¿Kuni?"))
        // «Cuni» sola (0,6 s) no puede ser "Cuni, ¿qué hora es?"; dicha de verdad (0,8 s o más), sí.
        assertTrue(V.isOnlyWake("Cuni, Cuni.")); assertTrue(V.isOnlyWake("cuni cuni cuni")); assertTrue(V.isOnlyWake("Hola Cuni")); assertFalse(V.isOnlyWake("Cuni, Cuni, ¿qué hora es?"))
        for (q in listOf("Cuni, ayuda", "Cuni ayuda.", "Cuni, auxilio", "Cuni Cuni ayuda", "coni ayuda")) assertTrue(q, V.parse(q, true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)
        assertTrue(V.parse("Cuni Cuni, ¿qué hora es?", true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)
        for (q in listOf("coni qué hora es", "cumi recordame mañana a las 9 llamar a Juan", "cumi ayuda por favor")) assertTrue(q, V.parse(q, true) != null)
        for (q in listOf("una que hora es", "nunca que yo sepa", "uno como vos no sabe", "coni vino a casa ayer")) assertNull(q, V.parse(q, true))
        assertFalse(V.plausible("Cuni, ¿qué hora es?", 600))
        assertTrue(V.plausible("Cuni, ¿qué hora es?", 900)); assertTrue(V.plausible("Cuni", 300))
        assertEquals(null, V.parse("Coni vino ayer a casa", true))
        assertEquals(null, V.parse("Pusimos la cuna del bebé", true))
        assertTrue(V.parse("Memoriax, ¿qué hora es?", true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)   // el nombre anterior sigue andando
        assertTrue(V.parse("Unic, que ahora es?", true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)
        assertTrue(V.parse("Uni que vara es", true) is com.memoriaos.nlp.VoiceCommands.Command.Ask)
        assertEquals(null, V.parse("Uno, nunca sabe qué pasa", true))
        assertEquals(null, V.parse("Mami, vení", true))
    }

    @Test fun selfReports() {
        val S = com.memoriaos.query.SelfReport
        assertEquals(com.memoriaos.query.SelfReport.Kind.STATEMENT, S.parse("Tomé la pastilla.")?.kind)
        assertEquals("tomaste la pastilla", S.parse("Cuni, tomé la pastilla")?.youDid)
        assertEquals(com.memoriaos.query.SelfReport.Kind.QUESTION, S.parse("No me acuerdo si tomé la pastilla")?.kind)
        assertEquals(com.memoriaos.query.SelfReport.Kind.QUESTION, S.parse("¿Cerré la puerta?")?.kind)
        assertEquals(com.memoriaos.query.SelfReport.Kind.AMBIGUOUS, S.parse("Ya tomé la pastilla")?.kind)   // nunca se anota sola
        assertEquals(null, S.parse("Ayer tomé un café con Juan."))
        assertEquals(null, S.parse("¿Qué hablé con Juan?"))
        assertEquals(null, S.parse("¿Dónde dejé las llaves?"))
        assertEquals("apagaste el gas", S.parse("Apagué el gas.")?.youDid)
        // "remedio" y "pastilla" son lo mismo para la pregunta
        assertTrue((S.parse("Tomé la pastilla.")!!.obj intersect S.parse("¿Tomé el remedio?")!!.obj).isNotEmpty())
    }

    @Test fun careParsing() {
        val C = com.memoriaos.work.CallHelper
        assertEquals(true, C.parse("Ayuda")?.emergency)
        assertEquals(true, C.parse("¡Me caí!")?.emergency)
        assertEquals("mi hija", C.parse("Llamá a mi hija")?.name)
        assertEquals("laura", C.parse("llamala a Laura")?.name)
        assertEquals(null, C.parse("Ayer llamé a Laura"))
        val K = com.memoriaos.work.Companion
        assertTrue(K.isCrisis("A veces no quiero vivir más")); assertTrue(K.isCrisis("pienso en quitarme la vida"))
        assertFalse(K.isCrisis("me muero de risa")); assertTrue(K.wantsStart("Cuni, me siento sola"))
        assertTrue(com.memoriaos.work.FamilyAlert.isOk("Sí, estoy bien"))
    }

    @Test fun generalQuestions() {
        val G = com.memoriaos.query.GeneralAnswer
        assertTrue(G.looksGeneral("¿Cuál es la capital de Australia?"))
        assertTrue(G.looksGeneral("¿Cuántos litros tiene un galón?"))
        assertTrue(G.looksGeneral("¿De qué color es el cielo?"))
        assertTrue(G.looksGeneral("¿En qué año llegó el hombre a la luna?"))
        assertFalse(G.looksGeneral("¿Qué me dijo Juan ayer?"))
        assertFalse(G.looksGeneral("¿Dónde dejé las llaves?"))
        assertFalse(G.looksGeneral("planos"))
    }

    @Test fun messageParsing() {
        val wa = com.memoriaos.nlp.NotifData("com.whatsapp", "Juan", "x", null, null, false,
            listOf(Triple("Juan", "Te mando los planos el lunes", 1000L), Triple("Juan", "🎤 Mensaje de voz (0:12)", 2000L),
                Triple(null, "Dale, gracias", 3000L), Triple("Juan", "3 mensajes nuevos", 4000L)), false, 5000L)
        val m = com.memoriaos.nlp.MessageParsing.fromNotification(wa)
        assertEquals(3, m.size)
        assertEquals("Yo", m[2].sender)
        assertEquals(com.memoriaos.nlp.IncomingMessage.Kind.VOICE, m[1].kind)
        assertEquals(12, m[1].voiceSeconds)
        assertTrue(com.memoriaos.nlp.MessageParsing.fromNotification(wa.copy(isGroupSummary = true)).isEmpty())
        assertTrue(com.memoriaos.nlp.MessageParsing.fromNotification(wa.copy(pkg = "com.otra.app")).isEmpty())
        val gm = com.memoriaos.nlp.NotifData("com.google.android.gm", "Laura", "Informe", "Informe\nTe lo paso el jueves.", null, false, emptyList(), false, 9L)
        assertEquals("Asunto: Informe — Te lo paso el jueves.", com.memoriaos.nlp.MessageParsing.fromNotification(gm).single().text)
        val exp = "21/12/26, 15:30 - Juan Pérez: Hola!\n21/12/26, 15:31 - Carlos: Dale\ngracias\n21/12/26, 15:32 - Juan Pérez: \u200ePTT-20261221-WA0003.opus (archivo adjunto)"
        val lines = com.memoriaos.nlp.MessageParsing.parseExport(exp)
        assertEquals(3, lines.size)
        assertEquals("Dale\ngracias", lines[1].text)
        assertEquals("PTT-20261221-WA0003.opus", lines[2].attachment)
        assertEquals("Juan Pérez", com.memoriaos.nlp.MessageParsing.chatNameFromFile("Chat de WhatsApp con Juan Pérez.txt"))
        assertEquals("Carlos", com.memoriaos.nlp.MessageParsing.ownerInExport(lines, "Juan Pérez", emptySet()))
    }

    // Lo que se escucha de fondo y lo hablado con Cuni: qué pregunta es de qué tipo, y de qué día.
    @Test fun mediaMemoryQuestions() {
        val M = com.memoriaos.work.MediaMemory
        for (q in listOf("¿Qué dijeron en la tele?", "qué escuché ayer", "¿de qué hablaba el video que vi?", "¿qué música sonó anoche?")) assertEquals(q, com.memoriaos.work.MediaMemory.Category.MEDIA, M.wants(q))
        assertEquals(com.memoriaos.work.MediaMemory.Category.CUNI, M.wants("¿Qué te pregunté ayer?"))
        assertEquals(com.memoriaos.work.MediaMemory.Category.SELF, M.wants("¿Qué dije cuando hablaba solo?"))
        for (q in listOf("¿qué hora es?", "¿quién fue Favaloro?", "¿qué me dijo Juan?", "recordame ver el partido")) assertNull(q, M.wants(q))
        val today = java.time.LocalDate.of(2026, 12, 28)   // lunes
        assertEquals(java.time.LocalDate.of(2026, 12, 27), M.dayIn("qué escuché anoche en la tele", today))
        assertEquals(java.time.LocalDate.of(2026, 12, 25), M.dayIn("qué vi el viernes", today))
        assertEquals(today, M.dayIn("qué dijeron en la tele", today))
    }

    @Test fun helpWords() {
        val H = com.memoriaos.work.HelpWords
        for (q in listOf("ayuda", "Ayuda por favor", "necesito ayuda", "Ayudame, por favor, ya", "me caí", "me caí y no me puedo levantar", "no puedo respirar", "me duele mucho el pecho", "me siento muy mal", "¡Auxilio!"))
            assertEquals(q, com.memoriaos.work.HelpWords.Need.TRUSTED, H.need(q))
        for (q in listOf("llamá al 911", "llamá a una ambulancia", "necesito una ambulancia", "llamá a emergencias", "llamá a la policía"))
            assertEquals(q, com.memoriaos.work.HelpWords.Need.SERVICES, H.need(q))
        for (q in listOf("necesito ayuda con la tarea de mi nieto", "ayer me caí en la calle", "qué hago si me caí", "llamá a Laura", "recordame llamar a la ambulancia mañana", "me ayudás con una receta", "quién inventó la ambulancia"))
            assertNull(q, H.need(q))
        for (q in listOf("sí", "dale", "Sí, por favor, llamá a la ambulancia ya", "no puedo respirar", "no me puedo levantar", "no aguanto más", "ayuda", "llamala"))
            assertEquals(q, com.memoriaos.work.HelpWords.Reply.YES, H.reply(q))
        for (q in listOf("no", "No, estoy bien", "no gracias", "falsa alarma", "dejá", "no llames, fue un error de la tele"))
            assertEquals(q, com.memoriaos.work.HelpWords.Reply.NO, H.reply(q))
        for (q in listOf("no estoy bien", "no sé")) assertEquals(q, com.memoriaos.work.HelpWords.Reply.UNCLEAR, H.reply(q))
        for (q in listOf("en el partido de ayer no hubo ningún gol", "el presidente dijo que sí iba a viajar mañana", "no sé qué va a pasar con el dólar")) assertNull(q, H.reply(q))
    }

    @Test fun loQueLeDicenACuni() {
        val V = com.memoriaos.nlp.VoiceCommands
        assertEquals("qué hora es", V.afterWake("bueno a ver cuni qué hora es"))
        assertEquals("qué hora es", V.afterWake("coni qué hora es"))
        assertEquals("¿qué hora es", V.afterWake("¿Qué hora es, Cuni?")?.lowercase())
        assertEquals("", V.afterWake("Cuni."))
        assertTrue(V.soundsLikeWake("Cone."))
        assertFalse(V.soundsLikeWake("Como"))
        assertFalse(V.soundsLikeWake("casi"))
        assertEquals(null, V.afterWake("le conté a Cuni lo del médico"))
        assertEquals(null, V.afterWake("mirá lo que pasó en la cancha"))
        assertTrue(V.unfinished("Cuni, recordame que"))
        assertTrue(V.unfinished("Cuni, mandale un WhatsApp a Juan"))
        assertTrue(!V.unfinished("Cuni, ¿qué hora es?"))
        assertTrue(!V.unfinished("Cuni, recordame a las 5 llamar a mamá"))
    }

    @Test fun todaCharlaSeGuarda() {
        fun keep(t: String, mine: Long, others: Long) = com.memoriaos.nlp.RelevanceFilter.decide(listOf(com.memoriaos.nlp.TranscriptLine(true, t, "Yo")), mine, others, 0f, emptyList()).keep
        assertTrue(keep("Hola, ¿qué tal?", 900, 0))
        assertTrue(keep("Bueno, dale, nos vemos", 1_000, 30_000))
        assertFalse(keep("", 0, 0))
        assertFalse(keep("No te pierdas a continuación el último momento", 0, 30_000))
    }
    @Test fun preguntasSobreElla() {
        val A = com.memoriaos.query.AboutMe
        for (t in listOf("¿Guardás todas las conversaciones?", "vos guardás todo lo que hablo", "¿Me escuchás todo el tiempo?", "¿Grabás las charlas?", "qué guardás", "¿Estás guardando todas las charlas?")) assertTrue(t, A.isAbout(t))
        for (t in listOf("¿Me escuchás?", "guardá esto", "¿Qué dijo Juan de las charlas?", "¿Escuchás a mamá?", "guardaste el teléfono de Ana")) assertFalse(t, A.isAbout(t))
    }

    @Test fun grabarSoloCuandoSeLoPiden() {
        val V = com.memoriaos.nlp.VoiceCommands; val C = com.memoriaos.nlp.VoiceCommands.Command.Record
        for (t in listOf("Cuni, grabá esta charla", "Cuni, grabá la conversación", "Cuni, empezá a grabar", "Cuni, tomá notas", "Cuni, guardá esta conversación",
            "Cuni, podés grabar lo que hablamos", "Cuni, grabame esta reunión", "Cuni, quiero que grabes esta consulta", "cuni graba", "Cuni, escuchá esta charla")) assertEquals(t, C, V.parse(t, true))
        for (t in listOf("grabá esta charla", "Cuni, grabá a mamá", "Cuni, guardá que el auto está en el taller", "Cuni, ¿qué grabaste ayer?", "Cuni, anotá comprar pan", "Cuni, ¿de qué hablé en la charla con Juan?"))
            assertTrue(t, V.parse(t, true) != C)
        for (t in listOf("Cuni, listo", "Cuni, dejá de grabar", "Cuni, terminá la grabación", "Cuni, dejá de tomar notas", "Cuni, pará de grabar", "Cuni, terminó la reunión"))
            assertTrue(t, V.parse(t, true) is com.memoriaos.nlp.VoiceCommands.Command.StopPerson)
    }

    @Test fun aQuienLlamarEnUnaEmergencia() {
        val H = com.memoriaos.work.HelpWords
        for ((q, n) in listOf("llamá a una ambulancia" to "107", "necesito una ambulancia ya" to "107", "llamá al 107" to "107", "llamá al SAME" to "107", "ambulancia" to "107",
            "llamá a los bomberos" to "100", "bomberos" to "100", "llamá al 911" to "911", "llamá a la policía" to "911", "llamá a emergencias" to "911")) {
            assertEquals(q, com.memoriaos.work.HelpWords.Need.SERVICES, H.need(q)); assertEquals(q, n, H.which(q))
        }
        for (q in listOf("quién inventó la ambulancia", "pasó una ambulancia por la puerta", "recordame llamar a la ambulancia mañana")) assertEquals(q, null, H.need(q))
        assertEquals("107", H.instead("mejor una ambulancia")); assertEquals("911", H.instead("no, al 911")); assertEquals(null, H.instead("sí, dale")); assertEquals(null, H.instead("no necesito ambulancia"))
        for (q in listOf("ya estoy bien", "estoy bien", "falsa alarma", "Cuni, estoy bien")) assertTrue(q, H.fine(q))
        for (q in listOf("no estoy bien", "me siento mal", "quiero saber si estoy bien")) assertFalse(q, H.fine(q))
    }
}
