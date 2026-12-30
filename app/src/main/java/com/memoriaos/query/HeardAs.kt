package com.memoriaos.query

import com.memoriaos.nlp.TextNorm

/** Cómo se oyó la última frase: otras versiones del reconocedor y si nombró a Cuni. La IA lo usa para entender mejor. */
object HeardAs {
    private class Last(val key: String, val others: List<String>, val addressed: Boolean, val at: Long)
    @Volatile private var last: Last? = null

    fun set(text: String, others: List<String>, addressed: Boolean) { last = Last(key(text), others, addressed, System.currentTimeMillis()) }
    private fun key(t: String) = TextNorm.normalize(t).filter { it.isLetterOrDigit() }
    private fun of(text: String) = last?.takeIf { it.key == key(text) && System.currentTimeMillis() - it.at < 60_000 }

    /** false = lo dijo en medio de la charla, sin nombrar a Cuni: podría no ser para ella. */
    fun addressed(text: String) = of(text)?.addressed ?: true

    fun note(text: String): String {
        val l = of(text) ?: return ""
        return (if (l.others.isEmpty()) "" else "\n(El reconocedor también oyó: " + l.others.joinToString(" / ") { "«$it»" } + ")") +
            if (l.addressed) "" else "\n(Lo dijo enseguida de tu respuesta, sin nombrarte. Casi siempre sigue la charla con vos: contestale. Sólo si está clarísimo que " +
                "le habla a otra persona o que es la tele, respondé {\"decir\": \"\", \"orden\": \"\", \"seguir\": false, \"ignorar\": true}.)"
    }
}
