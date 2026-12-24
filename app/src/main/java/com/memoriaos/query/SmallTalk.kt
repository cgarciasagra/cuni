package com.memoriaos.query

import android.content.Context
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm

/**
 * El trato de todos los días: "¿me escuchás?", "hola", "¿cómo estás?", "gracias", "¿qué podés hacer?".
 * Antes caían en la búsqueda de la memoria y Cuni contestaba "No encontré nada sobre me escuchás".
 */
object SmallTalk {
    private fun norm(t: String) = TextNorm.normalize(t).replace(Regex("[^a-z0-9ñ ]"), " ").replace(Regex("\\s+"), " ").trim()
        .replace(Regex("^(?:che|oye|hey|ey)\\s+"), "").replace(Regex("\\s+(?:cuni|kuni)$"), "")

    private val presence = Regex("""^(?:me (?:escuchas|escuches|oyes|ois|oes|estas escuchando|entendes)|estas(?: ahi| ahi cuni| despierta| despierto)?|hola|holis|hola que tal|que tal|buen dia|buenos dias|buenas|buenas tardes|buenas noches|estas funcionando|funcionas|andas)$""")
    private val howAreYou = Regex("""^(?:como (?:estas|andas|te va|va)|todo bien|que haces|como amaneciste)$""")
    private val thanks = Regex("""^(?:gracias|muchas gracias|mil gracias|genial gracias|perfecto gracias|bueno gracias|dale gracias|ok gracias)$""")
    private val whoAreYou = Regex("""^(?:quien sos|que sos|como te llamas|que (?:podes|sabes) hacer|para que servis|en que me (?:podes )?ayudar|que haces vos|ayuda con la app|como (?:te uso|funcionas))$""")

    fun answer(ctx: Context, text: String): String? {
        val n = norm(text)
        if (n.isEmpty()) return null
        val name = ctx.graph.settings.ownerName.takeIf { it.isNotBlank() }
        val nm = name?.let { ", $it" } ?: ""
        return when {
            presence.matches(n) -> when {
                n.startsWith("buen dia") || n.startsWith("buenos dias") -> "¡Buen día$nm! Acá estoy. ¿En qué te ayudo?"
                n == "buenas tardes" -> "¡Buenas tardes$nm! Te escucho."
                n == "buenas noches" -> "¡Buenas noches$nm! Te escucho."
                n.startsWith("hola") || n == "que tal" || n == "buenas" -> "¡Hola$nm! Te escucho. ¿Qué necesitás?"
                else -> "Sí, te escucho$nm. Decime qué necesitás."
            }
            howAreYou.matches(n) -> "¡Muy bien, gracias por preguntar! ¿Y vos cómo estás$nm?"
            thanks.matches(n) -> "De nada$nm. Cuando quieras."
            whoAreYou.matches(n) -> "Soy Cuni, tu segundo cerebro. Te recuerdo cosas, como «Cuni, recordame mañana a las 9 llamar a Laura», " +
                "te digo si ya tomaste la pastilla, te cuento qué hablaste con alguien, te digo la hora y el clima, y si querés charlamos un rato. " +
                "En la app, en Ajustes, tenés la guía completa, y también te la puedo leer."
            else -> null
        }
    }
}
