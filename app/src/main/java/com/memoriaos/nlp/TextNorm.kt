package com.memoriaos.nlp

import java.text.Normalizer

object TextNorm {
    private val marks = Regex("\\p{Mn}+")
    private val nonWord = Regex("[^a-z0-9ñ/:\\s]")
    private val spaces = Regex("\\s+")

    /** minúsculas, sin tildes ni ñ ("mañana" -> "manana"), sin puntuación salvo "/" y ":" (fechas/horas). */
    fun normalize(s: String): String {
        val noAccents = marks.replace(Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD), "")
        return spaces.replace(nonWord.replace(noAccents, " "), " ").trim()
    }

    fun tokens(s: String): List<String> = normalize(s).split(' ').filter { it.isNotBlank() }

    fun contentTokens(s: String): List<String> = tokens(s).filter { it.length >= 3 && it !in STOPWORDS && !it.all(Char::isDigit) }

    fun sentences(s: String): List<String> = s.split(Regex("(?<=[.!?¿¡\\n])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }

    fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]; dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }

    fun jaccard(a: String, b: String): Double {
        val sa = contentTokens(a).toSet(); val sb = contentTokens(b).toSet()
        if (sa.isEmpty() || sb.isEmpty()) return 0.0
        return sa.intersect(sb).size.toDouble() / sa.union(sb).size
    }

    val STOPWORDS = setOf(
        "que", "los", "las", "del", "con", "por", "para", "una", "uno", "unos", "unas", "como", "pero", "mas", "este",
        "esta", "esto", "estos", "estas", "ese", "esa", "eso", "esos", "esas", "aqui", "ahi", "alla", "hay", "fue",
        "ser", "son", "era", "eran", "esta", "estan", "estoy", "estas", "tengo", "tiene", "tenes", "tenemos", "hace",
        "hacer", "hizo", "muy", "bien", "mal", "todo", "toda", "todos", "todas", "nada", "algo", "ya", "asi", "cuando",
        "donde", "quien", "cual", "porque", "entonces", "bueno", "dale", "che", "vos", "nos", "les", "le", "lo", "la",
        "me", "te", "se", "mi", "tu", "su", "sus", "mis", "tus", "si", "no", "yo", "el", "ella", "ellos", "ellas",
        "nosotros", "ustedes", "sea", "sobre", "entre", "hasta", "desde", "sin", "tambien", "solo", "despues", "antes",
        "ahora", "otra", "otro", "otros", "otras", "mismo", "misma", "cosa", "cosas", "vez", "veces", "igual", "tipo",
        "onda", "viste", "sabes", "digo", "dije", "dijo", "decis", "mira", "claro", "obvio", "vamos", "voy", "va",
        "van", "estaba", "habia", "puede", "puedo", "podes", "quiero", "queres", "creo", "parece", "medio", "re",
        "nomas", "capaz", "aca", "alli", "eh", "ah", "mmm", "tenia", "estuve", "estuvo", "fui", "ver", "sabe", "anda",
    )
}
