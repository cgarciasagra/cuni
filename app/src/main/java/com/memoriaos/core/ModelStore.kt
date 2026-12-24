package com.memoriaos.core

import android.content.Context
import java.io.File

/**
 * Los modelos NO van en el APK (peso). Se copian gratis con:
 *   adb push silero_vad.onnx /sdcard/Android/data/com.memorian/files/models/
 * Carpeta app-specific: no requiere permisos de almacenamiento y se borra al desinstalar.
 */
class ModelStore(private val ctx: Context) {
    val dir: File
        get() = (ctx.getExternalFilesDir("models") ?: File(ctx.filesDir, "models")).apply { mkdirs() }

    val sileroVad get() = File(dir, "silero_vad.onnx")
    val speakerEmbedding get() = File(dir, "speaker_embedding.onnx")
    val whisperBase get() = File(dir, "ggml-base-q5_1.bin")
    val whisperTiny get() = File(dir, "ggml-tiny-q5_1.bin")
    val yamnet get() = File(dir, "yamnet.tflite")
    val llm get() = File(dir, "llm.task")

    /** El ancla de voz es biométrica: vive en almacenamiento interno, nunca en external. */
    val ownerAnchor get() = File(ctx.filesDir, "voice/owner_anchor.bin")

    fun status(): List<Pair<String, Boolean>> = listOf(
        "silero_vad.onnx (obligatorio)" to sileroVad.exists(),
        "speaker_embedding.onnx (obligatorio)" to speakerEmbedding.exists(),
        "ggml-base-q5_1.bin (STT gama media/alta)" to whisperBase.exists(),
        "ggml-tiny-q5_1.bin (STT gama baja)" to whisperTiny.exists(),
        "yamnet.tflite (anti-música, recomendado)" to yamnet.exists(),
        "llm.task (Gemma 1B int4, opcional)" to llm.exists(),
        "Enrolamiento de voz del dueño" to ownerAnchor.exists(),
    )

    /**
     * Importa un modelo elegido con el selector del sistema (descargado en el teléfono), sin PC ni adb.
     * El destino se deduce del nombre del archivo. Devuelve el nombre final o null si no se reconoce.
     */
    fun importFrom(uri: android.net.Uri): String? {
        val name = ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }?.lowercase() ?: return null
        val target = when {
            "silero" in name && name.endsWith(".onnx") -> sileroVad
            name.endsWith(".onnx") -> speakerEmbedding                  // campplus / wespeaker / ecapa
            name.startsWith("ggml-base") || ("base" in name && name.endsWith(".bin")) -> whisperBase
            name.startsWith("ggml-tiny") || ("tiny" in name && name.endsWith(".bin")) -> whisperTiny
            "yamnet" in name || name.endsWith(".tflite") -> yamnet
            name.endsWith(".task") -> llm
            else -> return null
        }
        val tmp = java.io.File(target.path + ".part")
        ctx.contentResolver.openInputStream(uri)?.use { inp -> tmp.outputStream().use { inp.copyTo(it, 1 shl 20) } } ?: return null
        if (tmp.length() < 100_000) { tmp.delete(); return null }   // archivo vacío o página de error descargada
        target.delete(); tmp.renameTo(target)
        return target.name
    }

    /**
     * Los modelos viajan dentro del APK (assets/models). En el primer arranque se copian una vez a la
     * carpeta de modelos, porque whisper.cpp y ONNX necesitan una ruta de archivo real. No se pisa un
     * archivo que ya exista (por ejemplo, uno importado a mano).
     */
    @Synchronized
    fun installBundled(): List<String> {
        val names = runCatching { ctx.assets.list("models")?.toList() }.getOrNull().orEmpty().filter { !it.endsWith(".source") }
        val copied = mutableListOf<String>()
        for (n in names) {
            val target = java.io.File(dir, n)
            if (target.exists() && target.length() > 0) continue
            val tmp = java.io.File(target.path + ".part")
            runCatching {
                ctx.assets.open("models/$n").use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                target.delete(); tmp.renameTo(target); copied += n
            }.onFailure { tmp.delete() }
        }
        return copied
    }

    fun missingForCapture(): List<String> = buildList {
        if (!sileroVad.exists()) add(sileroVad.name)
        if (!speakerEmbedding.exists()) add(speakerEmbedding.name)
        if (!ownerAnchor.exists()) add("enrolamiento de voz")
    }
}
