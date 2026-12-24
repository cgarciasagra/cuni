package com.memoriaos.nlp

/**
 * Borrador amable para recordarle a alguien lo que te prometió. Lo mandás vos (WhatsApp, SMS…):
 * Cuni nunca envía mensajes por su cuenta.
 */
object MessageDrafts {
    private val verbs = mapOf(
        "paso" to "pasarme", "mando" to "mandarme", "envio" to "enviarme", "llamo" to "llamarme", "aviso" to "avisarme",
        "confirmo" to "confirmarme", "escribo" to "escribirme", "devuelvo" to "devolverme", "traigo" to "traerme",
        "presto" to "prestarme", "busco" to "buscarme", "consigo" to "conseguirme", "averiguo" to "averiguarme",
    )
    private val re = Regex("""^(?:yo\s+)?(?:te\s+)(${verbs.keys.joinToString("|")})\b\s*(.*)$""")

    fun remindThem(name: String, promise: String): String {
        val first = name.trim().split(' ').first().replaceFirstChar { it.uppercase() }
        val clean = promise.trim().trimEnd('.', '!', ' ')
        // Trabajamos sobre la frase original, pero detectamos el verbo en su versión normalizada.
        val words = clean.split(Regex("\\s+"))
        val normWords = words.map { TextNorm.normalize(it) }
        val start = if (normWords.firstOrNull() == "yo") 1 else 0
        if (normWords.getOrNull(start) == "te") {
            val inf = verbs[normWords.getOrNull(start + 1)]
            if (inf != null) {
                val rest = words.drop(start + 2).joinToString(" ")
                return "¡Hola $first! ¿Cómo andás? ¿Pudiste $inf $rest? Avisame cuando puedas. ¡Gracias!".replace("  ", " ").replace(" ?", "?")
            }
        }
        return "¡Hola $first! ¿Cómo andás? Te escribo por lo que habíamos quedado: «$clean». ¡Gracias!"
    }
}
