package com.memoriaos.nlp

/** Órdenes dichas con la voz del dueño que se ejecutan en el momento (sin esperar al procesamiento nocturno). */
object VoiceCommands {
    private val trigger = Regex("""\b(recordame|recuerdame|recordarme|recorda que|acordame|acuerdame|haceme acordar|haceme recordar|hace que me acuerde|hazme recordar|anota que|anotame|agenda que|agendame|agenda|anota un recordatorio|(?:poneme|pone|ponme|ponele|crea|creame|agrega|agregame|programa|programame|configura) (?:un |una )?(?:recordatorio|alarma|aviso)|no me dejes olvidar|que no me olvide|no quiero olvidarme|necesito acordarme|tengo que acordarme|avisame(?= (?:en|dentro de|a las|manana|pasado|el|esta|hoy)\b)|despertame)\b""")
    private const val WAKE = "(?:[ck]u+n+[ií]|[ck]uny|coon(?:ey|i)|memor[ií][aá](?:x|cs|ks|n)|memorías|memoria\\s+x)"
    private val wake = Regex("""^(?:[\s¿¡]*(?:(?:che|oye|ey|dale)\s*,?\s+)?$WAKE\b[,.:]?\s*)""", RegexOption.IGNORE_CASE)

    fun isReminder(text: String): Boolean = trigger.containsMatchIn(TextNorm.normalize(text))

    /** La pista de vocabulario repetida en vez de lo dicho (alucinación): "Recordame, acordame, acordame…". */
    fun looksLikePromptEcho(text: String): Boolean {
        val t = TextNorm.tokens(text)
        if (t.isEmpty()) return true
        val kw = t.count { it in PROMPT_WORDS }
        return kw >= 2 && kw * 2 >= t.size
    }
    private val PROMPT_WORDS = setOf("hola", "recordame", "acordame", "avisame", "vos", "memorian", "memoriax", "cuni", "whatsapp", "rioplatense", "castellano", "notas")

    sealed class Command {
        data class Reminder(val text: String) : Command()
        /** "Ahora vas a escuchar a mamá" / "Guardá todo lo de mamá": graba y conserva todo lo de esa persona. */
        data class StartPerson(val name: String) : Command()
        /** "Listo, Cuni" / "Dejá de escuchar" (forget=false) o "Dejá de guardar a mamá" (forget=true). */
        data class StopPerson(val name: String?, val forget: Boolean) : Command()
        /** "Mandale un WhatsApp a Juan diciendo que llego tarde": deja el mensaje listo para enviar. */
        data class Message(val channel: Channel, val name: String, val body: String) : Command()
        /** "Cuni, ¿qué hablamos con Juan ayer?" / "Cuni, ¿qué edad tiene Meryl Streep?": pregunta en voz alta. */
        data class Ask(val question: String) : Command()
        /** "Cuni, dejé el pasaporte en el cajón" / "acordate que el de la ferretería se llama Carlos": dato para guardar. */
        data class Note(val text: String) : Command()
        /** "Cuni, estacioné acá": guardar dónde quedó el auto. */
        object Parked : Command()
        /** "Cuni, grabá esta charla": guarda todo lo que se diga hasta "Cuni, listo". */
        object Record : Command()
    }
    enum class Channel { WHATSAPP, EMAIL, ANY }

    private const val L = "[\\p{L}]"
    private const val NAME = "((?:(?:mi|la|el)\\s+)?(?:$L+)(?:\\s+$L+)?)"
    // La palabra clave es "Cuni" (y sus transcripciones: "Kuni", "Cuny", "Cooney"). Se sigue aceptando el nombre
    // anterior "Memoriax" ("memoriacs", "memoria x"), pero NUNCA "memoria" sola.
    private val wakeAny = Regex("""\b(?:che\s+)?$WAKE\b[,.:]?\s*""", RegexOption.IGNORE_CASE)
    private val wakeEnd = Regex("""[,.]?\s*$WAKE[.!?]*\s*$""", RegexOption.IGNORE_CASE)
    private val startNatural = listOf(
        Regex("""(?:ahora\s+|desde\s+ahora\s+)?vas\s+a\s+(?:escuchar|grabar)\s+a\s+$NAME""", RegexOption.IGNORE_CASE),
        Regex("""guard[aá]\s+(?:todo\s+lo\s+(?:que\s+diga\s+)?de|todo\s+de|todos\s+los\s+audios\s+de|los\s+audios\s+de|sus\s+audios,?\s+de|la\s+voz\s+de|las\s+charlas\s+(?:con|de))\s+$NAME""", RegexOption.IGNORE_CASE),
    )
    private val startWithWake = Regex("""(?:escuch[aá]|grab[aá])\s+a\s+$NAME""", RegexOption.IGNORE_CASE)
    private val stopForget = Regex("""(?:dej[aá]|par[aá])\s+de\s+guardar\s+(?:a|los\s+audios\s+de|lo\s+de|todo\s+lo\s+de)\s+$NAME""", RegexOption.IGNORE_CASE)
    private val stopSession = Regex("""(?:dej[aá]|par[aá])\s+de\s+(?:escuchar|grabar)(?:\s+a\s+$NAME)?""", RegexOption.IGNORE_CASE)
    private val stopWake = Regex("""^(?:listo|ya\s+est[aá]|terminamos|ya\s+terminamos)\b""", RegexOption.IGNORE_CASE)
    /** "Cuni," al PRINCIPIO de la frase (también "che/oye Memoriax" o "Memoria," mal transcripto). */
    // Al COMIENZO de la frase se aceptan además otras formas en que Whisper escribe «Cuni» ("Memorias,", "Memoria equis").
    private const val WAKE_START = "(?:$WAKE|memorias|memoriaj|memoriak|memoria\\s+equis|memori\\s+ax|memor[ií]\\s+e\\s*x|memor[ií]\\s+ex|uni|puni)"
    private val wakeStart = Regex("""^[\s¿¡]*(?:(?:che|oye|ey|hey|dale)\s*,?\s+)?$WAKE_START\b[,.:!?]?\s*""", RegexOption.IGNORE_CASE)

    /** Sólo la palabra clave ("Cuni." / "Che, Cuni?"), sin pedido. */
    fun isOnlyWake(text: String): Boolean {
        val t = collapseWake(text)
        val m = wakeStart.find(t) ?: return false
        return t.substring(m.range.last + 1).replace(Regex("[\\s,.!?¿¡:]"), "").isEmpty()
    }

    private val helloWake = Regex("""^[\s¡]*hola[\s,.!]+""", RegexOption.IGNORE_CASE)
    /** "Cuni, Cuni, ¿qué hora es?" → "Cuni, ¿qué hora es?" (y "Cuni Cuni" → "Cuni"). */
    fun collapseWake(text: String): String {
        var t = text.trim()
        helloWake.find(t)?.let { m -> t.substring(m.range.last + 1).let { if (wakeStart.containsMatchIn(it)) t = it } }
        while (true) {
            val m = wakeStart.find(t) ?: return t
            val rest = t.substring(m.range.last + 1).trim()
            if (!wakeStart.containsMatchIn(rest)) return t
            t = rest
        }
    }

    /**
     * ¿Vale lo que devolvió el reconocedor de la nube? Con audios muy cortos inventa una frase entera: "Cuni" solo volvía
     * como "Cuni, ¿qué hora es?". Se rechaza si trae más palabras de las que entran en lo que duró la voz.
     */
    fun plausible(text: String, speechMs: Long): Boolean {
        val words = TextNorm.tokens(text).size
        return words <= 1 || words <= speechMs / 1_000.0 * MAX_WORDS_PER_SEC
    }
    private const val MAX_WORDS_PER_SEC = 5.5

    /** Empieza con algo PARECIDO a «Cuni» ("Memoria", "Mi moriax", "Memorial"): vale la pena reconocerlo con más precisión. */
    private val maybeWakeRe = Regex("""^\s*(?:(?:che|oye|ey|hey|dale)\s*,?\s+)?(?:memo\p{L}*|mi\s*mor\p{L}*|me\s+mor\p{L}*|nemor\p{L}*|[ck]u+n\p{L}{0,2}|[ck]oon\p{L}*|[gt]uni)\b""", RegexOption.IGNORE_CASE)
    fun maybeWake(text: String) = maybeWakeRe.containsMatchIn(text)

    private val wakeSoundAlikes = setOf("cuni", "kuni", "cuny", "kuny", "coni", "cunni", "cumi", "kumi", "uni", "conmi", "cuñi", "cunis", "cooney", "cooni", "qni", "cuini", "puni", "tuni", "cone", "kone", "cony", "cune", "conny", "quni")
    /** Una frase de UNA palabra (o "con mi") que suena como "Cuni". Sólo se usa con frases muy cortas. */
    fun soundsLikeWake(text: String): Boolean {
        val w = TextNorm.normalize(text).replace(Regex("[^a-zñ ]"), "").trim()
        if (w.isEmpty() || w.split(' ').size > 2) return false
        val joined = w.replace(" ", "")
        if (joined in wakeSoundAlikes) return true
        return joined.length in 3..6 && editDistance(joined, "cuni") <= 1
    }
    private fun editDistance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return d[a.length][b.length]
    }

    /** ¿Dijo la palabra clave (aunque no se haya entendido la orden)? */
    fun mentionsWake(text: String) = wakeAny.containsMatchIn(text) || wakeStart.containsMatchIn(text) || wakeEnd.containsMatchIn(text)
    private val noteRe = Regex("""^(?:acordate|acuerdate|recorda|anota|anotá|guarda|guardá|registra|registrá)\s+que\s+(.{6,})""", RegexOption.IGNORE_CASE)
    private val objectRe = Regex("""^(?:deje|dejé|guarde|guardé|puse|meti|metí|escondi|escondí)\s+(?:las|los|el|la|mis|mi)\s+.+\s(?:en|arriba de|abajo de|adentro de|al lado de|detras de|detrás de)\s.+""", RegexOption.IGNORE_CASE)
    private val parkedRe = Regex("""^(?:estacion[eé]|dej[eé] (?:el|mi) (?:auto|coche|carro|moto)|el (?:auto|coche) (?:est[aá]|qued[oó]) ac[aá])(?=[\s,.!?]|$)""", RegexOption.IGNORE_CASE)
    private const val TALK = "(?:charla|conversacion|reunion|consulta|clase|entrevista|visita|platica)"
    private val recordRe = Regex("""^(?:por favor,? )?(?:(?:podes|podrias|quiero que|necesito que|empeza a|empieza a|comenza a|ponete a|anda) )?(?:me )?(?:(?:graba|grabame|grabar|grabes|graves|guarda|guardame|guardar|guardes|registra|registrar|registres|escucha|escuchar|escuches|toma nota|tomar nota|tomes nota|toma notas|tomar notas|tomes notas|anota|anotar|anotes)(?: de| en)?(?: todo)? (?:lo que (?:hablamos|hablemos|decimos|digamos|vamos a hablar|se dice|se diga)|(?:esta|la|nuestra|toda la|toda esta|mi) $TALK)|(?:graba|grabar|empeza a grabar|empieza a grabar|comenza a grabar|ponete a grabar|toma notas|tomar notas|toma nota)(?: ahora| ya| desde ahora| por favor)*[.! ]*$)""")
    private val stopRecordRe = Regex("""^(?:(?:deja|para|termina|basta|corta|frena) (?:de )?(?:grabar|tomar notas?|la grabacion|(?:de )?(?:guardar|escuchar|grabar) (?:la|esta) $TALK)|(?:termino|termina|finaliza|cerra|se termino) (?:la|esta) (?:grabacion|$TALK))""")
    private val stopShort = Regex("""(?:listo|ya esta|terminamos|ya terminamos)\s+(?:de\s+)?(?:memori(?:a|i)(?:n|x|cs|ks)|[ck]un[iy])""")
    private const val CH = "(whats\\s?app|wasap|guasap|wsp|wpp|watsap|mensaje|mail|e-?mail|correo)"
    private val message1 = Regex("""(?:mand[aá]le|mandarle|envi[aá]le|enviarle|escrib[ií]le|escribirle|mand[aá]|envi[aá])\s+(?:un|una)\s+$CH,?\s+(?:a|al|para)\s+$NAME\s*[,:]?\s*(?:diciendo(?:le)?|que\s+diga|con\s+el\s+texto)?\s*(?:que\s+)?(.+)""", RegexOption.IGNORE_CASE)
    private val message2 = Regex("""(?:mand[aá]le|mandarle|envi[aá]le|enviarle|escrib[ií]le|escribirle)\s+a\s+$NAME\s+(?:un|una|por)\s+$CH\s*[,:]?\s*(?:diciendo(?:le)?|que\s+diga)?\s*(?:que\s+)?(.+)""", RegexOption.IGNORE_CASE)
    private val nameStop = setOf("que", "desde", "ahora", "y", "porque", "por", "para", "hasta", "a", "en", "con", "todo", "diciendo", "un", "una")
    private val articles = Regex("""^(?:a\s+)?(?:mi|la|el|los|las)\s+""", RegexOption.IGNORE_CASE)

    /** Interpreta una frase corta dicha con la voz del dueño. null = no es una orden. */
    private val notVocative = setOf("uno", "una", "unos", "unas", "como", "cual", "cuna", "cine", "casi", "cosa", "cada", "cara", "cura",
        "cubo", "nada", "nene", "nena", "mami", "papi", "hijo", "hija", "bueno", "dale", "cine", "cuando", "unir", "anis", "nunca", "cumpli")
    /** "Unic, …", "Kunni, …": la primera palabra, seguida de coma, suena como "Cuni" → se toma como la palabra clave. */
    private fun fuzzyVocative(text: String): String? {
        val m = Regex("""^[\s¿¡]*(?:che\s+)?([\p{L}]{3,6})\s*,\s*(.+)$""").find(text) ?: return null
        val w = TextNorm.normalize(m.groupValues[1])
        if (w in notVocative || editDistance(w, "cuni") > 2) return null
        return "Cuni, " + m.groupValues[2]
    }

    /**
     * El reconocedor de Google no pone comas: "coni qué hora es". Si la primera palabra suena como «Cuni» y lo que sigue
     * empieza como una pregunta o un pedido, vale.
     */
    private val requestStart = setOf("que", "cual", "cuales", "quien", "quienes", "cuando", "cuanto", "cuanta", "cuantos", "cuantas", "donde", "como",
        "por", "recordame", "acordate", "anota", "anotame", "decime", "contame", "mandale", "llama", "llamala", "llamalo", "poneme", "haceme", "sabes",
        "hay", "tengo", "tome", "buscame", "explicame", "charlemos", "ayuda", "estacione")
    /** "Cuni, ayuda": pedidos de UNA palabra. Antes no se entendían por voz. */
    private val oneWordRequests = setOf("ayuda", "ayudame", "ayudenme", "auxilio", "socorro", "emergencia", "charlemos", "charlamos", "gracias", "chau", "clima", "hora", "fecha")
    private fun firstWordWake(text: String): String? {
        val words = text.trim().trimStart('¿', '¡').split(Regex("\\s+"))
        if (words.size < 2) return null
        val w = TextNorm.normalize(words[0]).replace(Regex("[^a-zñ]"), "")
        if (w.length !in 3..6 || w in notVocative || !(w in wakeSoundAlikes || editDistance(w, "cuni") <= 1)) return null
        val next = TextNorm.normalize(words[1]).replace(Regex("[^a-z]"), "")
        if (if (words.size == 2) next !in oneWordRequests else next !in requestStart) return null
        return "Cuni, " + words.drop(1).joinToString(" ")
    }

    private val wakeStrict = Regex("(?<![\\p{L}])$WAKE(?![\\p{L}])[,.:!?]*", RegexOption.IGNORE_CASE)
    /** "Le conté a Cuni…", "eso de Cuni": hablan DE Cuni, no con ella. */
    private val aboutHer = setOf("a", "de", "con", "la", "el", "para", "por", "que", "llama", "llamado", "llamada", "sin", "y", "esta", "este")

    /** La frase desde «Cuni» en adelante ("bueno, Cuni, ¿qué hora es?" → "Cuni, ¿qué hora es?"), o null si no la nombra. */
    fun wakeForm(raw: String): String? {
        val t = collapseWake(raw)
        if (wakeStart.containsMatchIn(t)) return t
        fuzzyVocative(t)?.let { return it }
        firstWordWake(t)?.let { return it }
        val m = wakeStrict.findAll(t).lastOrNull() ?: return null
        val before = t.substring(0, m.range.first).trim().trimEnd(',', ' ')
        val after = t.substring(m.range.last + 1).trim()
        if (t.substring(0, m.range.first).trimEnd().lastOrNull()?.let { it.isLetter() } == true && TextNorm.tokens(before).lastOrNull() in aboutHer) return null
        if (after.any { it.isLetter() }) return "Cuni, $after"
        // Al final: "¿qué hora es, Cuni?"
        return if (TextNorm.tokens(before).size <= 14) "Cuni, $before" else "Cuni"
    }
    /** Lo que le dijeron a Cuni, sin el nombre. null = no la nombraron; "" = sólo el nombre. */
    fun afterWake(raw: String): String? {
        val t = wakeForm(raw) ?: return null
        val m = wakeStart.find(t) ?: return null
        return t.substring(m.range.last + 1).trim().trimStart(',', '.', ' ').takeIf { r -> r.any { it.isLetterOrDigit() } }.orEmpty()
    }

    private val dangling = setOf("que", "a", "al", "de", "del", "para", "por", "y", "o", "el", "la", "los", "las", "un", "una", "con", "en", "mi", "si", "porque",
        "cuando", "donde", "como", "sobre", "diciendo", "recordame", "acordate", "acordame", "avisame", "anota", "anotame", "mandale", "decile", "poneme", "llama", "buscame", "contame", "decime", "explicame")
    /** Quedó a medias ("Cuni, recordame que…"): todavía va a seguir hablando. */
    fun unfinished(raw: String): Boolean {
        val t = raw.trim()
        if (t.endsWith("?") || t.endsWith("!")) return false
        val w = TextNorm.tokens(t)
        return w.size >= 2 && w.last() in dangling || Regex("(?:mand|envi|escrib)\\p{L}*le (?:un|una) \\p{L}+ a \\p{L}+$").containsMatchIn(TextNorm.normalize(t).trimEnd('.', ' '))
    }

    fun parse(raw: String, requireWake: Boolean = false): Command? {
        val text = collapseWake(raw).trimEnd('.', '!', '?').let { t -> if (wakeStart.containsMatchIn(t)) t else fuzzyVocative(t) ?: firstWordWake(t) ?: t }
        val hasWake = wakeAny.containsMatchIn(text) || wakeStart.containsMatchIn(text) || wakeEnd.containsMatchIn(text)
        // Con la palabra obligatoria, "recordame que te debo plata" dicho en una charla no es una orden.
        if (requireWake && !hasWake) return null
        val body = wakeEnd.replace(wakeAny.replace(wakeStart.replace(text, ""), ""), "").trim().trimStart(',', ' ')
        val n = TextNorm.normalize(body)
        // "Recordame mandarle un WhatsApp…" es un recordatorio, no un envío.
        if (trigger.find(n)?.range?.first == 0) return Command.Reminder(canonicalReminder(clean(raw)))
        message1.find(body)?.let { m -> msg(m.groupValues[1], m.groupValues[2], m.groupValues[3])?.let { return it } }
        message2.find(body)?.let { m -> msg(m.groupValues[2], m.groupValues[1], m.groupValues[3])?.let { return it } }
        if (hasWake && recordRe.containsMatchIn(n.trimStart('¿', '¡', ' '))) return Command.Record
        if (stopRecordRe.containsMatchIn(n.trimStart('¿', '¡', ' '))) return Command.StopPerson(null, forget = false)
        if (parkedRe.containsMatchIn(body)) return Command.Parked
        noteRe.find(body)?.let { m -> return Command.Note(m.groupValues[1].trim().replaceFirstChar { it.uppercase() }) }
        if (objectRe.containsMatchIn(body)) return Command.Note(body.replaceFirstChar { it.uppercase() })
        stopForget.find(body)?.let { m -> cleanName(m.groupValues[1])?.let { return Command.StopPerson(it, forget = true) } }
        stopSession.find(body)?.let { m -> return Command.StopPerson(cleanName(m.groupValues[1]), forget = false) }
        if (hasWake && (stopWake.containsMatchIn(body) || body.isBlank() && Regex("""^\s*(?:listo|ya\s+est[aá]|terminamos)""", RegexOption.IGNORE_CASE).containsMatchIn(text)))
            return Command.StopPerson(null, forget = false)
        if (stopShort.matches(n)) return Command.StopPerson(null, forget = false)   // "listo de memoria" (mal transcripto)
        for (r in startNatural) r.find(body)?.let { m -> cleanName(m.groupValues[1])?.let { return Command.StartPerson(it) } }
        if (hasWake) startWithWake.find(body)?.let { m -> cleanName(m.groupValues[1])?.let { return Command.StartPerson(it) } }
        if (isReminder(body)) return Command.Reminder(canonicalReminder(clean(raw)))
        // Cualquier otra cosa dicha empezando con "Cuni, …" es una pregunta.
        wakeStart.find(text)?.let { m ->
            val q = text.substring(m.range.last + 1).trim().trim('¿', '?', ' ')
            if (TextNorm.tokens(q).size >= 2 || TextNorm.normalize(q) in oneWordRequests) return Command.Ask(q.replaceFirstChar { it.uppercase() })
        }
        return null
    }

    private fun msg(channel: String, name: String, bodyText: String): Command.Message? {
        val who = cleanName(name) ?: return null
        // El nombre toma hasta 2 palabras: si la 2ª no era parte del nombre, vuelve al mensaje ("a Juan llego tarde").
        val rawWords = articles.replace(name.trim(), "").split(Regex("\\s+")).filter { it.isNotBlank() }
        val kept = who.split(" ").size
        val leftover = rawWords.drop(kept).filter { TextNorm.normalize(it) !in setOf("diciendo", "diciendole", "que") }
        var b = (leftover.joinToString(" ") + " " + bodyText).trim().trim(',', '.', ':', ' ')
        if (b.startsWith("que ", ignoreCase = true)) b = b.substring(4)
        if (TextNorm.tokens(b).size < 2) return null
        val ch = TextNorm.normalize(channel).replace(" ", "").let {
            when { it.contains("mail") || it.contains("correo") -> Channel.EMAIL; it == "mensaje" -> Channel.ANY; else -> Channel.WHATSAPP }
        }
        return Command.Message(ch, who, b.replaceFirstChar { it.uppercase() } + if (b.last().isLetterOrDigit()) "." else "")
    }

    /** "a mi mamá que…" → "Mamá". Hasta 2 palabras, cortando en palabras que no son nombre. */
    fun cleanName(raw: String?): String? {
        raw ?: return null
        val words = articles.replace(raw.trim(), "").split(Regex("\\s+")).filter { it.isNotBlank() }
            .takeWhile { TextNorm.normalize(it) !in nameStop }.take(2)
            .let { w -> if (w.size == 2 && !w[1].first().isUpperCase()) w.take(1) else w }   // "Juan llego…" ≠ "Juan Pérez"
        if (words.isEmpty()) return null
        val name = words.joinToString(" ") { w -> w.lowercase().replaceFirstChar { it.uppercase() } }
        return name.takeIf { it.length >= 2 }
    }

    /** Texto limpio para la nota: sin "Cuni," al principio. */
    /**
     * Las mil formas de pedir un recordatorio ("haceme recordar…", "poneme una alarma para…", "que no me olvide de…")
     * quedan como "Recordame …", la forma que entienden la fecha y la tarea.
     */
    fun canonicalReminder(text: String): String {
        val leads = listOf(
            """(?:por favor,?\s+)?(?:hac[eé]me|hace|hazme)\s+(?:acordar|recordar)""",
            """(?:hac[eé]|hace)\s+que\s+me\s+acuerde""",
            """(?:pon[eé]me|pone|ponme|ponele|cre[aá]me|crea|cre[aá]|agreg[aá]me|agrega|agreg[aá]|program[aá]me|programa|program[aá]|configur[aá]|anot[aá])\s+(?:un|una)\s+(?:recordatorio|alarma|aviso)""",
            """no\s+me\s+dejes\s+olvidar""", """que\s+no\s+me\s+olvide""", """no\s+quiero\s+olvidarme""",
            """(?:necesito|tengo\s+que)\s+acordarme""", """ac[uo]erdame""", """recu[eé]rdame""", """agend[aá]me""", """agend[aá]""",
            """av[ií]same""", """despert[aá]me""",
        )
        var t = text.trim()
        for (l in leads) {
            val m = Regex("^(?:$l)(?=[\\s,:.]|$)[,:]?\\s*", RegexOption.IGNORE_CASE).find(t) ?: continue
            t = t.substring(m.range.last + 1)
            // "…para las 6 de sacar la ropa", "…de llamar a mamá", "…que mañana tengo médico"
            t = t.replace(Regex("^(?:para|de|que)\\s+", RegexOption.IGNORE_CASE), "")
            // "las 6 de…" → "a las 6 de…" (así la hora se entiende)
            t = t.replace(Regex("^(las?\\s+\\d)", RegexOption.IGNORE_CASE), "a $1")
            if (l.contains("despert")) t = "despertarme $t"
            return "Recordame " + t
        }
        return text
    }

    fun clean(text: String): String = wake.replace(text.trim(), "").trim().replaceFirstChar { it.uppercase() }
}
