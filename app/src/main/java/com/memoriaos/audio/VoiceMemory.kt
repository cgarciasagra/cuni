package com.memoriaos.audio

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** De quién dijiste que era una voz. */
enum class VoiceKind { ME, TV, OTHER }

/** Una voz que le enseñaste a Cuni ([name] sólo si le pusiste nombre a esa persona). */
class LearnedVoice(val kind: VoiceKind, val name: String, val emb: FloatArray, val count: Int, val at: Long)

/**
 * Lo que Cuni aprende cuando le decís «Soy yo», «Era la tele» o «Era otra persona»: guarda cómo suena esa voz y la próxima
 * vez que la escucha ya sabe dónde va. Varias muestras por tipo (tu voz de cerca, de lejos, en la cocina…), no un promedio.
 * Todo queda en el teléfono.
 */
class VoiceMemory(private val file: File?) {
    @Volatile var voices: List<LearnedVoice> = load()
        private set

    /** Veredicto: de quién es, con qué parecido. */
    class Match(val kind: VoiceKind, val name: String, val sim: Float)

    fun best(kind: VoiceKind, emb: FloatArray): Float = voices.filter { it.kind == kind }.maxOfOrNull { SpeakerEmbedder.dot(it.emb, emb) } ?: 0f

    /**
     * ¿Es una voz aprendida? Sólo con parecido claro y sin empate: [ownerSim] es el parecido con la voz que grabaste, que
     * también compite. null = no la conoce (decide la cascada de siempre).
     */
    fun classify(emb: FloatArray?, ownerSim: Float = 0f): Match? {
        if (emb == null) return null
        val all = voices
        if (all.isEmpty()) return null
        val top = all.maxByOrNull { SpeakerEmbedder.dot(it.emb, emb) }!!
        val sim = SpeakerEmbedder.dot(top.emb, emb)
        if (sim < MATCH) return null
        val rival = maxOf(all.filter { it.kind != top.kind }.maxOfOrNull { SpeakerEmbedder.dot(it.emb, emb) } ?: 0f, if (top.kind == VoiceKind.ME) 0f else ownerSim)
        return if (sim >= rival + MARGIN) Match(top.kind, top.name, sim) else null
    }

    @Synchronized fun learn(kind: VoiceKind, name: String, emb: FloatArray, now: Long = System.currentTimeMillis()) {
        val e = SpeakerEmbedder.l2(emb.copyOf())
        // Lo último que dijiste vale más: si antes la misma voz tenía otro dueño, se olvida.
        val list = voices.filterNot { it.emb.size != e.size || ((it.kind != kind || it.name != name) && SpeakerEmbedder.dot(it.emb, e) >= MATCH) }.toMutableList()
        val same = list.filter { it.kind == kind && it.name == name }.maxByOrNull { SpeakerEmbedder.dot(it.emb, e) }
        if (same != null && SpeakerEmbedder.dot(same.emb, e) >= SAME) {
            val n = minOf(same.count, 5)
            list -= same
            list += LearnedVoice(kind, name, SpeakerEmbedder.l2(FloatArray(e.size) { (same.emb[it] * n + e[it]) / (n + 1) }), same.count + 1, now)
        } else list += LearnedVoice(kind, name, e, 1, now)
        while (list.count { it.kind == kind } > MAX_PER_KIND) list -= list.filter { it.kind == kind }.minByOrNull { it.at }!!
        voices = list; save()
    }

    @Synchronized fun forget(name: String) { voices = voices.filterNot { it.kind == VoiceKind.OTHER && it.name.equals(name, true) }; save() }
    @Synchronized fun forgetAll() { voices = emptyList(); save() }

    private fun save() {
        val f = file ?: return
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { o ->
            o.writeInt(MAGIC); o.writeInt(voices.size)
            for (v in voices) { o.writeInt(v.kind.ordinal); o.writeUTF(v.name); o.writeInt(v.count); o.writeLong(v.at); o.writeInt(v.emb.size); v.emb.forEach(o::writeFloat) }
        }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun load(): List<LearnedVoice> = file?.takeIf { it.exists() }?.runCatching {
        DataInputStream(inputStream().buffered()).use { i ->
            require(i.readInt() == MAGIC)
            List(i.readInt()) { val k = VoiceKind.entries[i.readInt()]; val n = i.readUTF(); val c = i.readInt(); val at = i.readLong(); LearnedVoice(k, n, FloatArray(i.readInt()) { i.readFloat() }, c, at) }
        }
    }?.getOrNull().orEmpty()

    companion object {
        private const val MAGIC = 0x43564D31
        /** Medido: voces distintas ≤0,49; la misma, de 0,50 para arriba. */
        const val MATCH = 0.52f
        const val MARGIN = 0.05f
        const val SAME = 0.60f
        const val MAX_PER_KIND = 24

        /** De varias frases (que pueden mezclar voces), la voz que más se repite. */
        fun dominant(embs: List<FloatArray>): FloatArray? {
            if (embs.isEmpty()) return null
            val center = embs.maxByOrNull { a -> embs.sumOf { SpeakerEmbedder.dot(a, it).toDouble() } }!!
            val group = embs.filter { SpeakerEmbedder.dot(center, it) >= 0.48f }.ifEmpty { listOf(center) }
            return SpeakerEmbedder.l2(FloatArray(center.size) { i -> group.sumOf { it[i].toDouble() }.toFloat() })
        }
    }
}

/**
 * Cómo sonaba cada frase guardada, para poder aprender cuando la corregís aunque el audio ya no esté. Un archivo por
 * charla, sólo en el teléfono; se borra con la charla o a los 14 días.
 */
class VoiceTraces(private val dir: File) {
    private class T(val start: Long, val end: Long, val emb: FloatArray)
    private fun file(id: Long) = File(dir, "$id.bin")

    @Synchronized fun add(id: Long, start: Long, end: Long, emb: FloatArray) {
        dir.mkdirs()
        DataOutputStream(java.io.FileOutputStream(file(id), true).buffered()).use { o -> o.writeLong(start); o.writeLong(end); o.writeInt(emb.size); emb.forEach(o::writeFloat) }
    }

    @Synchronized private fun read(id: Long): List<T> {
        val f = file(id)
        if (!f.exists()) return emptyList()
        val out = ArrayList<T>()
        runCatching { DataInputStream(f.inputStream().buffered()).use { i -> while (true) { val s = i.readLong(); val e = i.readLong(); out += T(s, e, FloatArray(i.readInt()) { i.readFloat() }) } } }
        return out
    }

    /** Las voces que sonaron entre [start] y [end]. */
    fun find(id: Long, start: Long, end: Long): List<FloatArray> = read(id).filter { (it.start + it.end) / 2 in start..end }.map { it.emb }
    fun move(from: Long, to: Long, start: Long, end: Long) { if (from != to) read(from).filter { (it.start + it.end) / 2 in start..end }.forEach { add(to, it.start, it.end, it.emb) } }
    fun delete(id: Long) { file(id).delete() }
    fun clean(alive: Set<Long>, now: Long = System.currentTimeMillis()) {
        dir.listFiles()?.forEach { f -> val id = f.name.removeSuffix(".bin").toLongOrNull(); if (id == null || id !in alive || now - f.lastModified() > 14 * 86_400_000L) f.delete() }
    }
}
