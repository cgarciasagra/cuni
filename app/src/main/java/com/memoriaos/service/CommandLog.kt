package com.memoriaos.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * "Lo que escuché": las últimas frases que el detector de órdenes transcribió, con qué entendió, qué hizo
 * y cuánto tardó. Sólo en memoria (se borra al cerrar la app y a los 30 minutos): sirve para ver por qué
 * una orden no anduvo, sin guardar nada en disco.
 */
object CommandLog {
    data class Entry(
        val id: Long,
        val at: Long,
        val audioMs: Long,
        val sim: Float,
        val trusted: Boolean,
        val text: String,
        val outcome: String,
        /** Desde que terminaste de hablar hasta tener el texto. */
        val sttMs: Long,
        val answer: String? = null,
        /** Desde que terminaste de hablar hasta la respuesta. */
        val totalMs: Long? = null,
        val endedAtWall: Long = 0L,
        /** Espera para saber que terminaste de hablar. */
        val waitMs: Long = 0L,
        /** Quién contestó: el teléfono, Wikipedia, Gemini o Cloudflare. */
        val source: String? = null,
    )

    private const val KEEP_MS = 30 * 60_000L
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries
    private var nextId = 1L

    @Synchronized fun add(e: Entry): Long {
        val id = nextId++
        val cut = System.currentTimeMillis() - KEEP_MS
        _entries.value = (listOf(e.copy(id = id)) + _entries.value).filter { it.at >= cut }.take(20)
        return id
    }

    /** La respuesta a la última pregunta (de los últimos 2 minutos). */
    @Synchronized fun answered(text: String, source: String? = null) {
        val now = System.currentTimeMillis()
        val list = _entries.value
        val i = list.indexOfFirst { it.answer == null && it.outcome.startsWith("Pregunta") && now - it.at < 120_000 }
        if (i < 0) return
        val e = list[i]
        _entries.value = list.toMutableList().also { it[i] = e.copy(answer = text, totalMs = now - e.endedAtWall, source = source) }
    }

    @Synchronized fun clear() { _entries.value = emptyList() }
}
