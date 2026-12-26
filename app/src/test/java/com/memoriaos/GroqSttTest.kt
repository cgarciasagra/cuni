package com.memoriaos

import com.memoriaos.stt.BatchStt
import com.memoriaos.stt.CloudStep
import com.memoriaos.stt.CloudflareStt.CloudSttException
import com.memoriaos.stt.GroqStt
import com.memoriaos.stt.HybridStt
import com.memoriaos.stt.SpeechToText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class GroqSttTest {
    private fun sec(s: Int) = FloatArray(s * 16_000)
    private class Fake(override val name: String, val failAfter: Int = Int.MAX_VALUE) : SpeechToText {
        var calls = 0
        override suspend fun transcribe(pcm16k: FloatArray): String {
            if (calls >= failAfter) throw CloudSttException("$name sin cupo", quota = true)
            return "$name${calls++}"
        }
        override fun close() {}
    }
    private class FakeBatch(val failAfter: Int = Int.MAX_VALUE) : BatchStt {
        override val name = "g"; override val maxBlockSamples = 90 * 16_000
        val sizes = mutableListOf<Int>()
        override suspend fun transcribe(pcm16k: FloatArray) = transcribeBatch(listOf(pcm16k)).first()
        override suspend fun transcribeBatch(items: List<FloatArray>): List<String> {
            if (sizes.size >= failAfter) throw CloudSttException("429", quota = true, retryAfterSec = 3_600)
            sizes += items.size; return items.map { "g" }
        }
        override fun billedSeconds(items: List<FloatArray>) = items.sumOf { it.size } / 16_000.0
        override fun close() {}
    }

    @Test fun cadenaCompleta() = runBlocking {
        val errors = mutableListOf<String>(); val used = HashMap<String, Double>()
        val groq = FakeBatch(failAfter = 1); val cf = Fake("c", failAfter = 2); val tel = Fake("t")
        val h = HybridStt(listOf(CloudStep("groq", "Groq", groq), CloudStep("cloudflare", "Cloudflare", cf)), { tel },
            { e, x -> errors += "$e:${x.quota}" }, { e, s -> used.merge(e, s, Double::plus) })
        assertEquals("Groq", h.name)
        // 3 × 40 s: dos entran en el primer bloque de Groq; después Groq queda sin cupo y sigue Cloudflare.
        assertEquals(listOf("g", "g", "c0"), h.transcribeMany(List(3) { sec(40) }))
        assertEquals("cloudflare", h.lastEngine)
        assertEquals(listOf("c1", "t0", "t1"), h.transcribeMany(List(3) { sec(5) }))
        assertEquals("local", h.lastEngine); assertEquals("el teléfono", h.name)
        assertEquals("t2", h.transcribe(sec(1)))
        assertEquals(listOf("groq:true", "cloudflare:true"), errors)
        assertEquals(listOf(2), groq.sizes)
        assertEquals(80.0, used["groq"]!!, 0.01); assertEquals(45.0, used["cloudflare"]!!, 0.01)
        assertTrue(h.transcribeMany(emptyList()).isEmpty())
    }

    @Test fun sinNubeUsaElTelefono() = runBlocking {
        val h = HybridStt(emptyList(), { Fake("t") })
        assertEquals("local", h.lastEngine); assertEquals(28 * 16_000, h.blockSamples)
        assertEquals(listOf("t0", "t1"), h.transcribeMany(listOf(sec(2), sec(40))))
    }

    @Test fun pedidoYReparto() = runBlocking {
        var type = ""; var body = ByteArray(0); var quota = 0 to 0
        // Un solo segmento abarca las dos frases (3 s + 0,5 s de silencio + 2 s): las palabras lo separan.
        val json = """{"text":" Hola, Juan. ¿Cómo andás?","segments":[{"start":0.0,"end":5.4,"text":" Hola, Juan. ¿Cómo andás?","no_speech_prob":0.01,"avg_logprob":-0.2}],
            "words":[{"word":"Hola","start":0.3,"end":0.7},{"word":"Juan","start":0.8,"end":1.2},{"word":"Cómo","start":3.7,"end":4.0},{"word":"andás","start":4.1,"end":4.6}]}"""
        val g = GroqStt("k", onQuota = { a, b -> quota = a to b }, http = { t, b -> type = t; body = b
            GroqStt.Reply(200, json, mapOf("X-RateLimit-Remaining-Requests" to "93", "x-ratelimit-limit-requests" to "100")) })
        assertEquals(listOf("Hola, Juan.", "¿Cómo andás?"), g.transcribeBatch(listOf(sec(3), sec(2))))
        assertEquals(93 to 100, quota)
        val raw = String(body, Charsets.ISO_8859_1)
        val b = type.substringAfter("boundary=")
        assertTrue(raw.startsWith("--$b\r\n") && raw.endsWith("\r\n--$b--\r\n"))
        assertTrue(raw.contains("name=\"model\"\r\n\r\nwhisper-large-v3\r\n") && raw.contains("name=\"language\"\r\n\r\nes\r\n"))
        val at = raw.indexOf("audio/wav\r\n\r\n") + 13
        assertEquals("RIFF", raw.substring(at, at + 4))
        assertEquals(44 + (5 * 16_000 + GroqStt.GAP) * 2, raw.indexOf("\r\n--$b--") - at)
        assertEquals(10.0, g.billedSeconds(listOf(sec(3), sec(2))), 0.01)
        assertEquals(60.5, g.billedSeconds(listOf(sec(30), sec(30))), 0.01)
    }

    @Test fun respuestasRaras() {
        assertNull(GroqStt.split("<html>", intArrayOf(0), intArrayOf(9)))
        assertNull(GroqStt.split("""{"error":{}}""", intArrayOf(0), intArrayOf(9)))
        assertEquals(listOf("", ""), GroqStt.split("""{"text":""}""", intArrayOf(0, 10), intArrayOf(5, 15)))
        assertEquals(listOf("hola"), GroqStt.split("""{"text":" hola "}""", intArrayOf(0), intArrayOf(9)))
        // Silencio con texto inventado: se descarta.
        assertEquals(listOf(""), GroqStt.split("""{"text":"Gracias.","segments":[{"start":0,"end":1,"text":"Gracias.","no_speech_prob":0.9,"avg_logprob":-1.4}]}""", intArrayOf(0), intArrayOf(16_000)))
    }

    private fun failure(http: (String, ByteArray) -> GroqStt.Reply): CloudSttException = runBlocking {
        try { GroqStt("k", http = http).transcribe(sec(1)); fail("tenía que fallar"); throw IllegalStateException() } catch (e: CloudSttException) { e }
    }

    @Test fun erroresDeGroq() {
        assertTrue(failure { _, _ -> GroqStt.Reply(401, "") }.authError)
        val q = failure { _, _ -> GroqStt.Reply(429, "", mapOf("Retry-After" to "3599.2")) }
        assertTrue(q.quota); assertEquals(3600, q.retryAfterSec)
        assertTrue(failure { _, _ -> GroqStt.Reply(429, "") }.quota)
        assertTrue(failure { _, _ -> throw IOException() }.message!!.contains("Sin conexión"))
        var n = 0
        val text = runBlocking { GroqStt("k", http = { _, _ -> if (n++ == 0) GroqStt.Reply(429, "", mapOf("retry-after" to "1")) else GroqStt.Reply(200, """{"text":"listo"}""") }).transcribe(sec(1)) }
        assertEquals("listo", text); assertEquals(2, n)
        assertArrayEquals(intArrayOf(0, 24_000), GroqStt.join(listOf(sec(1), sec(1))).starts)
    }
}
