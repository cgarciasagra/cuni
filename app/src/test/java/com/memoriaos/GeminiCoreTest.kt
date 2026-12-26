package com.memoriaos

import com.memoriaos.query.GeminiCore
import com.memoriaos.query.GeminiCore.Res
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiCoreTest {
    private val m = GeminiCore.MODELS

    @Test fun siUnModeloFallaSigueElProximo() {
        val c = GeminiCore(); val seen = mutableListOf<String>()
        assertEquals("hola", c.ask { model, _ -> seen += model; when (model) { m[0] -> Res(-1, null); m[1] -> Res(404, null); else -> Res(200, "hola") } })
        assertEquals(m, seen); assertNull(c.lastError)
        seen.clear(); c.ask { model, _ -> seen += model; Res(200, "x") }
        assertEquals(listOf(m[0]), seen)
    }

    @Test fun opcionRechazadaSeRepiteSinElla() {
        val c = GeminiCore()
        assertEquals("ok", c.ask { _, light -> if (light) Res(400, null, "Request contains an invalid argument.") else Res(200, "ok") })
        assertTrue(GeminiCore.requestBody(m[0], "s", listOf("user" to "h"), 20, true).contains("\"thinkingLevel\":\"minimal\""))
        assertTrue(GeminiCore.requestBody(m[2], "s", listOf("user" to "h"), 20, true).contains("\"thinkingBudget\":0"))
        assertFalse(GeminiCore.requestBody(m[0], "s", listOf("user" to "h"), 20, false).contains("thinking"))
    }

    @Test fun motivosReales() {
        val c = GeminiCore(); var n = 0
        assertNull(c.ask { _, _ -> n++; Res(401, null) })
        assertEquals(1, n); assertTrue(c.lastError!!.contains("no reconoce"))
        // El aviso de una clave no se repite con otra que falla por otro motivo.
        c.ask { _, _ -> Res(403, null, "Your project has been denied access.") }
        assertTrue(c.lastError!!.contains("La clave está bien"))
        c.ask { _, _ -> Res(403, null, "The Gemini API free tier is not available for this project.") }
        assertTrue(c.lastError!!.contains("plan gratis"))
        c.ask { _, _ -> Res(403, null, "Your API key was reported as leaked.") }
        assertTrue(c.lastError!!.contains("Creá una nueva"))
        c.ask { _, _ -> Res(-1, null) }
        assertTrue(c.lastError!!.contains("no contestó"))
        c.ask { model, _ -> if (model == m[0]) Res(503, null) else Res(404, null) }
        assertTrue(c.lastError!!.contains("saturado"))
        c.reset(); assertNull(c.lastError)
    }

    @Test fun cupoYTiempo() {
        var t = 0L; val c = GeminiCore { t }
        c.ask { _, _ -> Res(429, null, "PerDay") }
        assertTrue(c.outOfQuota()); assertTrue(c.lastError!!.contains("por hoy"))
        assertNull(c.ask { _, _ -> error("en pausa") })
        c.reset(); assertFalse(c.outOfQuota())
        var n = 0; c.ask { _, _ -> n++; t += 12_000; Res(-1, null) }
        assertEquals(2, n)
        assertEquals("AQ.ab_c-1", GeminiCore.cleanKey(" AQ.ab\u200B_c-1\n"))
    }
}
