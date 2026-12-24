package com.memoriaos.nlp

import com.memoriaos.data.PersonEntity

/**
 * Capa 4: KEEP / DISCARD sobre el transcript (local, determinista, explicable).
 * Puntaje con razones legibles para poder calibrar en la prueba de 30 días.
 */
object RelevanceFilter {
    data class Decision(val keep: Boolean, val score: Int, val reasons: List<String>) {
        /** Motivo corto para mostrarle al usuario cuando se descarta. */
        val userReason: String get() = when {
            score == -99 -> "era muy corta"
            reasons.any { it.contains("TV") } -> "sonaba a TV o radio"
            reasons.any { it.contains("casi no participa") } -> "casi no hablaste vos"
            else -> "no tenía contenido útil"
        }
    }

    private val tvMarkers = Regex("""\b(suscribite|no te pierdas|a continuacion|volvemos despues|despues de la pausa|patrocinado|auspicia|llama ya|oferta valida|en vivo desde|ultimo momento|tanda)\b""")
    private val commitment = Regex("""\b(te paso|te mando|quedamos|acordamos|me encargo|no te olvides|acordate|tengo que|recordame)\b""")
    private val directAddress = Regex("""\b(vos|che|sabes|viste|decime|contame)\b""")

    fun decide(lines: List<TranscriptLine>, ownerSpeechMs: Long, otherSpeechMs: Long, meanLoudspeaker: Float, persons: List<PersonEntity>): Decision {
        val reasons = mutableListOf<String>()
        val all = TextNorm.normalize(lines.joinToString(" ") { it.text })
        val contentWords = TextNorm.contentTokens(all).size
        if (contentWords < 4) return Decision(false, -99, listOf("menos de 4 palabras con contenido"))

        var score = 0
        if (ownerSpeechMs >= 5_000) { score += 2; reasons += "+2 el dueño habló ≥5 s" }
        if (otherSpeechMs >= 5_000) { score += 1; reasons += "+1 hay diálogo" }
        if (contentWords >= 40) { score += 1; reasons += "+1 contenido suficiente" }
        if (commitment.containsMatchIn(all)) { score += 2; reasons += "+2 hay compromiso/acuerdo" }
        val mentions = persons.count { p -> (p.aliases() + p.displayName).any { a -> TextNorm.normalize(a).let { it.length >= 3 && all.contains(it) } } }
        if (mentions > 0) { score += 1; reasons += "+1 menciona persona conocida" }
        if (directAddress.findAll(all).count() >= 2) { score += 1; reasons += "+1 interpelación directa" }
        if (tvMarkers.containsMatchIn(all)) { score -= 3; reasons += "-3 marcadores de TV/radio" }
        val total = ownerSpeechMs + otherSpeechMs
        if (total > 0 && ownerSpeechMs.toFloat() / total < 0.10f) { score -= 2; reasons += "-2 el dueño casi no participa" }
        if (meanLoudspeaker > 0.6f) { score -= 1; reasons += "-1 suena a parlante" }
        // Lo que dijiste vos, con algo de contenido y sin pinta de TV, se guarda aunque sea corto o un monólogo.
        val ownerMonologue = ownerSpeechMs >= 3_000 && contentWords >= 4 && !tvMarkers.containsMatchIn(all)
        if (ownerMonologue && score < 3) reasons += "guardada: lo dijiste vos"
        return Decision(score >= 3 || ownerMonologue, score, reasons)
    }
}
