package com.memoriaos.work

import com.memoriaos.nlp.TextNorm

/** Qué cuenta como pedido de ayuda y qué como respuesta a "¿Llamo a…?". Sin Android: se prueba frase por frase. */
object HelpWords {
    enum class Need { TRUSTED, SERVICES }
    enum class Reply { YES, NO, UNCLEAR }

    private fun norm(t: String) = TextNorm.normalize(t).replace(Regex("[^a-z0-9ñ ]"), " ").replace(Regex("\\s+"), " ").trim()

    private val filler = Regex("""\b(?:por favor|porfa|porfavor|urgente|rapido|ya|ahora|cuni)\b""")
    private val whole = Regex("""^(?:(?:ayuda|ayudame|ayudenme|auxilio|socorro|emergencia)(?: (?:ayuda|ayudame|auxilio|socorro|emergencia))*|necesito (?:ayuda|asistencia|que me ayuden)|es una emergencia|tengo una emergencia|estoy (?:muy )?mal|me siento (?:muy |re )?mal)$""")
    private val strong = Regex("""\b(?:me cai|no puedo respirar|no puedo (?:levantarme|moverme|pararme)|no me puedo (?:levantar|mover|parar)|me falta el aire|me duele (?:mucho |fuerte )?el pecho|me estoy (?:ahogando|muriendo|desmayando|descomponiendo)|me voy a desmayar|me desmaye|auxilio|socorro|necesito un medico)\b""")
    private val services = Regex("""\b(?:llam\w*|necesito|pedi|pedime|marca\w*|comunicame con)(?: a| al)?(?: una| la| los| el)? (?:911|9 1 1|nueve once|107|ambulancia|emergencias?|bomberos|policia|same)\b""")
    /** "¿qué hago si me caí?", "ayer me caí": se cuenta, no se pide ayuda. */
    private val telling = Regex("""\b(?:ayer|anoche|anteayer|la semana pasada|el otro dia|hace (?:un|una|dos|tres|unos|\d+) \w+|que (?:hago|pasa|hay que hacer) si|cuando me cai|recorda\w*|anota\w*)\b""")

    fun need(text: String): Need? {
        val n = norm(text)
        if (telling.containsMatchIn(n)) return null
        if (services.containsMatchIn(n)) return Need.SERVICES
        val core = n.replace(filler, " ").replace(Regex("\\s+"), " ").trim()
        return if (whole.matches(core) || (strong.containsMatchIn(n) && n.split(' ').size <= 14)) Need.TRUSTED else null
    }

    private val worse = Regex("""\bno (?:me )?(?:puedo|aguanto|doy mas|respiro|veo|siento bien)\b""")
    private val yesStart = Regex("""^(?:si|sisi|dale|llama\w*|por favor|ayuda\w*|obvio|claro|rapido)\b""")
    private val yes = Regex("""\b(?:si|dale|llama|llamala|llamalo|por favor|obvio|claro|bueno|ayuda|ayudame|rapido)\b""")
    private val noStart = Regex("""^no (?:no|gracias|llames|hace falta|dejalo|deja|es nada|fue nada|fue un error|era)\b""")
    private val no = Regex("""\b(?:no|deja|dejalo|cancela|cancelalo|nada|estoy bien|falsa alarma)\b""")

    /**
     * null = no era una respuesta (una frase larga de la tele). "No puedo respirar" NO es un no: es que hay que llamar.
     * "No estoy bien" sin coma puede ser "no, estoy bien" o lo contrario: UNCLEAR, se vuelve a preguntar.
     */
    fun reply(text: String): Reply? {
        val n = norm(text)
        if (n.isBlank()) return null
        val words = n.split(' ').size
        if (words <= 14 && (worse.containsMatchIn(n) || need(text) != null)) return Reply.YES
        if (Regex("""^no estoy (?:muy |nada |tan )?bien$""").matches(n)) return if (Regex("""(?i)^\s*no\s*[,.;]""").containsMatchIn(text)) Reply.NO else Reply.UNCLEAR
        if (Regex("""^no se\b""").containsMatchIn(n)) return if (words <= 3) Reply.UNCLEAR else null
        if (words > 5) return when { words > 12 -> null; noStart.containsMatchIn(n) -> Reply.NO; yesStart.containsMatchIn(n) -> Reply.YES; else -> null }
        return when { no.containsMatchIn(n) -> Reply.NO; yes.containsMatchIn(n) -> Reply.YES; else -> null }
    }
}
