package com.memoriaos.query

import android.content.Context
import com.memoriaos.core.ConsentMode
import com.memoriaos.data.KeepDecision
import com.memoriaos.graph
import com.memoriaos.nlp.TextNorm
import com.memoriaos.work.MediaMemory
import java.time.LocalDate
import java.time.ZoneId

/** Lo que Cuni dice de sí misma: qué escucha y qué guarda. Sale de los ajustes reales, nunca de lo que suponga la IA. */
object AboutMe {
    private val asks = Regex("""^(?:(?:che|y|entonces|pero|vos|siempre|me|nos|estas|podes|puedes|vas a|sabes si|es verdad que|decime si|cuni) )*(?:guardas|guardaste|guardar|guardando|grabas|grabando|registras|registrando|escuchas|escuchando)(?: (?:siempre|todo|todos|todas|toda|lo|la|las|los|mi|mis|nuestras|que|hablo|digo|dice|dicen|decimos|hablamos|hablan|escuchas|escucho|se|habla|conversacion|conversaciones|charla|charlas|el|tiempo|dia|dias|en|casa|oigo|oyes|cuando|con|otra|otras|gente|persona|personas|alguien|otros|o|no|y|tele|television|musica|hago|cosas))+$|^que (?:cosas )?(?:guardas|grabas|registras|escuchas)(?: (?:de mi|de lo que (?:digo|hablo)|vos))?$""")

    internal fun isAbout(text: String) = asks.matches(TextNorm.normalize(text).replace(Regex("[^a-z0-9ñ ]"), " ").replace(Regex("\\s+"), " ").trim())

    private fun media(ctx: Context) = ctx.graph.settings.let { it.rememberBackground && it.consentMode != ConsentMode.OWNER_ONLY }
    private fun onlyOwner(ctx: Context) = ctx.graph.settings.consentMode == ConsentMode.OWNER_ONLY

    suspend fun answer(ctx: Context, text: String): String? {
        if (!isAbout(text)) return null
        val z = ZoneId.systemDefault()
        val today = runCatching {
            ctx.graph.db.episodes().between(LocalDate.now().atStartOfDay(z).toInstant().toEpochMilli(), System.currentTimeMillis() + 1)
                .count { it.keepDecision == KeepDecision.KEEP.name && it.sourceType !in setOf("QUICK_NOTE", "MESSAGES") && MediaMemory.category(it) == MediaMemory.Category.TALK }
        }.getOrDefault(0)
        return "Sí: mientras la escucha está prendida guardo tus charlas, también las cortas, lo que decís solo y lo que hablás conmigo. " +
            (if (onlyOwner(ctx)) "De los demás no guardo nada, porque así está elegido en Ajustes. "
            else if (media(ctx)) "De la tele y de charlas de otros guardo una parte. " else "La tele no la guardo, porque está apagado en Ajustes. ") +
            (if (!com.memoriaos.service.MemoryForegroundService.ui.value.running) "Ojo: ahora la escucha está apagada. " else "") +
            when (today) { 0 -> "Hoy todavía no tengo ninguna charla."; 1 -> "Hoy ya tengo una charla."; else -> "Hoy ya tengo $today charlas." }
    }

    /** Para la IA, por si lo preguntan de otra manera. */
    fun facts(ctx: Context): String = "Sobre vos misma: mientras la escucha está prendida guardás TODAS las charlas de la persona (también las cortas), lo que dice sola y lo que habla con vos" +
        (if (onlyOwner(ctx)) "; de los demás no guardás nada (así lo eligió)" else if (media(ctx)) "; de la tele, los videos y las charlas de otros, una parte" else "; la tele no") +
        ". Lo recién hablado puede tardar unos minutos en estar. Que no te pase un dato acá NO significa que no guardes las charlas: decí sólo que eso puntual no lo encontraste."
}
