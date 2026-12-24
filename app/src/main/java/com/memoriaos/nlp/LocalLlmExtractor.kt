package com.memoriaos.nlp

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.memoriaos.data.Confidence
import com.memoriaos.data.Owed
import com.memoriaos.data.PersonEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * LLM local (MediaPipe LLM Inference + Gemma 1B int4, ~0.55 GB en disco, ~1–1.3 GB RAM).
 * Diseño anti-alucinación:
 *  - Primero corren las REGLAS (base garantizada). El LLM sólo mejora resumen, temas, acuerdos y ganchos.
 *  - Un compromiso del LLM se acepta sólo si su "evidencia" aparece literalmente en el transcript.
 *  - La fecha NUNCA viene del LLM: se recalcula con SpanishDateParser sobre la evidencia.
 *  - Cualquier error (OOM, JSON inválido, modelo ausente) => se devuelve el resultado de reglas.
 */
class LocalLlmExtractor(
    private val ctx: Context,
    private val modelFile: File,
    private val rules: RuleBasedExtractor = RuleBasedExtractor(),
    private val dates: SpanishDateParser = SpanishDateParser(),
) : Extractor {
    override val name = "gemma-local+reglas"

    override suspend fun extract(transcript: String, knownPersons: List<PersonEntity>, episodeStartMs: Long): Extraction =
        withContext(Dispatchers.Default) {
            val base = rules.extract(transcript, knownPersons, episodeStartMs)
            val llm = try {
                LlmInference.createFromOptions(ctx, LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(modelFile.absolutePath)
                    .setMaxTokens(2048)
                    .build())
            } catch (t: Throwable) {
                Log.w("LocalLlm", "No se pudo cargar el LLM, uso reglas", t); return@withContext base
            }
            try {
                val normTranscript = TextNorm.normalize(transcript)
                val pieces = transcript.chunked(3_500).take(4)   // ~1k tokens por pieza; episodios largos se truncan
                val summaries = mutableListOf<String>()
                val topics = LinkedHashSet<String>()
                val agreements = LinkedHashSet<String>()
                val hooks = LinkedHashSet<String>()
                val extraCommitments = mutableListOf<ExtractedCommitment>()
                for (piece in pieces) {
                    val json = parseJson(llm.generateResponse(prompt(piece))) ?: continue
                    json.optString("resumen").takeIf { it.isNotBlank() }?.let(summaries::add)
                    json.optJSONArray("temas")?.let { a -> for (i in 0 until a.length()) topics += a.getString(i) }
                    json.optJSONArray("acuerdos")?.let { a -> for (i in 0 until a.length()) agreements += a.getString(i) }
                    json.optJSONArray("preguntas")?.let { a -> for (i in 0 until a.length()) hooks += a.getString(i) }
                    json.optJSONArray("compromisos")?.let { a ->
                        for (i in 0 until a.length()) {
                            val c = a.getJSONObject(i)
                            val evidence = c.optString("evidencia")
                            if (evidence.length < 8 || !normTranscript.contains(TextNorm.normalize(evidence))) continue
                            val date = dates.parse(evidence, episodeStartMs)
                            extraCommitments += ExtractedCommitment(
                                description = c.optString("descripcion").take(140).ifBlank { evidence.take(140) },
                                owed = if (c.optString("quien") == "yo") Owed.BY_ME else Owed.TO_ME,
                                personName = base.personNames.singleOrNull(),
                                dueAt = date?.epochMs,
                                confidence = date?.confidence ?: Confidence.BAJA,
                                evidence = evidence,
                            )
                        }
                    }
                }
                val merged = (base.commitments + extraCommitments).distinctBy { TextNorm.normalize(it.evidence) }.take(10)
                base.copy(
                    summary = summaries.joinToString(" ").ifBlank { base.summary },
                    topics = (topics.toList() + base.topics).distinct().take(6),
                    agreements = (agreements.toList() + base.agreements).distinct().take(6),
                    hookQuestions = (hooks.toList() + base.hookQuestions).distinct().take(2),
                    commitments = merged,
                    engine = name,
                )
            } catch (t: Throwable) {
                Log.w("LocalLlm", "Fallo de inferencia, uso reglas", t); base
            } finally {
                llm.close()
            }
        }

    private fun prompt(piece: String) = """<start_of_turn>user
Sos un asistente que resume charlas en español rioplatense. Las líneas [Yo] son del dueño; [Otro] de otra persona.
Respondé SOLO un JSON válido, sin texto extra, con esta forma:
{"resumen":"2 frases","temas":["..."],"acuerdos":["..."],"compromisos":[{"quien":"yo|otro","descripcion":"...","evidencia":"frase copiada textual"}],"preguntas":["1 o 2 preguntas para retomar la charla"]}
Si algo no está en el texto, dejá la lista vacía. No inventes fechas.
Charla:
$piece<end_of_turn>
<start_of_turn>model
"""

    private fun parseJson(raw: String): JSONObject? {
        val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
    }
}
