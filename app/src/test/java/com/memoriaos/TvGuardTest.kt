package com.memoriaos

import com.memoriaos.audio.TvGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvGuardTest {
    private fun voz(i: Int) = FloatArray(8).also { it[i] = 1f }
    private fun TvGuard.tele(from: Long, sec: Int, i: Int): Long { var t = from; repeat(sec / 5) { foreign(t, t + 5_000, voz(i)); t += 5_500 }; return t }

    @Test fun teleDeFondoNoEntraEnLaCharla() {
        val g = TvGuard(); val t = g.tele(0, 60, 1)
        assertTrue(g.tvOn(t))
        val v = g.foreign(t, t + 3_000, voz(1))
        g.owner(t + 4_000, t + 6_000)
        assertFalse(g.allowBeforeOwner(t + 3_000, v, t + 4_000))
        assertFalse(g.allowAfterOwner(t + 7_000, t + 9_000, g.foreign(t + 7_000, t + 9_000, voz(1))))
        // Una voz nueva que aparece mucho después de que hablaste también es del programa; la que te contesta, no.
        assertFalse(g.allowAfterOwner(t + 20_000, t + 22_000, g.foreign(t + 20_000, t + 22_000, voz(2))))
        g.owner(t + 23_000, t + 25_000)
        assertTrue(g.allowAfterOwner(t + 26_000, t + 28_000, g.foreign(t + 26_000, t + 28_000, voz(3))))
    }

    @Test fun charlaNormalYRelatoLargo() {
        val g = TvGuard(); g.owner(0, 3_000)
        val t = g.tele(4_000, 25, 1)
        g.owner(t, t + 1_000)                                   // le contestás
        val end = g.tele(t + 2_000, 60, 1)                      // y te cuenta algo largo
        val v = g.foreign(end, end + 4_000, voz(1))
        assertFalse(g.isBackground(v)); assertFalse(g.tvOn(end)); assertTrue(g.allowAfterOwner(end, end + 4_000, v))
    }

    @Test fun conocidosYOlvido() {
        val g = TvGuard(); g.knownVoices = listOf(voz(1))
        val t = g.tele(0, 60, 1)
        assertFalse(g.tvOn(t)); assertFalse(g.isBackground(g.foreign(t, t + 2_000, voz(1))))
        val h = TvGuard(); val e = h.tele(0, 60, 2)
        assertFalse(h.tvOn(e + 200_000))
        assertFalse(h.isBackground(h.foreign(e + 400_000, e + 402_000, voz(2))))
        assertNull(h.foreign(e + 403_000, e + 403_500, null))
    }
}
