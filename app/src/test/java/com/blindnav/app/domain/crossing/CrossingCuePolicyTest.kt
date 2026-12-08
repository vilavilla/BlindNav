package com.blindnav.app.domain.crossing

import org.junit.Assert.*
import org.junit.Test

class CrossingCuePolicyTest {
    private val policy = CrossingCuePolicy()

    @Test fun `turn and shift directions match the correction needed`() {
        assertEquals(CueType.TURN_RIGHT, policy.guidance(20f, 0f, null, null, 0)!!.type)
        policy.reset()
        val left = policy.guidance(-20f, 0f, null, null, 0)!!
        assertEquals("Gira un poco a la izquierda", left.speech)
        assertEquals(-1, left.pan)
        policy.reset()
        // Persona a la derecha del centro: debe desplazarse a la izquierda.
        assertEquals("Desplázate a la izquierda", policy.guidance(0f, 0.9f, 2.4f, 0.6f, 0)!!.speech)
        policy.reset()
        assertEquals("Desplázate a la derecha", policy.guidance(0f, -0.9f, 0.6f, 2.4f, 0)!!.speech)
        policy.reset()
        val aligned = policy.guidance(2f, 0.1f, 1.5f, 1.5f, 0)!!
        assertEquals("Vas recto", aligned.speech)
        assertEquals(0, aligned.pan)
    }

    @Test fun `same message is not repeated within two seconds but beeps continue`() {
        assertNotNull(policy.guidance(20f, null, null, null, 0)!!.speech)
        var spoken = 0
        var beeps = 0
        for (t in 100..2400 step 100) {
            val cue = policy.guidance(20f, null, null, null, t.toLong()) ?: continue
            if (cue.speech != null) spoken++
            if (cue.beep) beeps++
        }
        assertEquals(0, spoken)
        assertTrue(beeps in 2..4)
        assertEquals("Gira un poco a la derecha", policy.guidance(20f, null, null, null, 2600)!!.speech)
    }

    @Test fun `hysteresis prevents left right oscillation around the threshold`() {
        val spoken = ArrayList<CueType>()
        var t = 0L
        // El ángulo tiembla alrededor de 12°: entra una vez y no sale hasta bajar de 6°.
        for (angle in listOf(13f, 11f, 13f, 10f, 12.5f, 9f, 13f, 8f, 7f)) {
            policy.guidance(angle, null, null, null, t)?.let { if (it.speech != null) spoken += it.type }
            t += 300
        }
        assertEquals(listOf(CueType.TURN_RIGHT), spoken)
        assertEquals(CueType.ALIGNED, policy.guidance(5f, null, null, null, t + 1500)!!.type)
        // Un valor de -7° no dispara el lado contrario.
        assertEquals(CueType.ALIGNED, policy.guidance(-7f, null, null, null, t + 9000)!!.type)
    }

    @Test fun `being about to leave the stripes has priority over turning`() {
        val cue = policy.guidance(20f, null, 0.2f, null, 0)!!
        assertEquals(CueType.SHIFT_RIGHT, cue.type)
        // Sigue activo hasta alejarse 0,7 m del borde.
        assertEquals(CueType.SHIFT_RIGHT, policy.guidance(20f, null, 0.5f, null, 3000)!!.type)
        assertEquals(CueType.TURN_RIGHT, policy.guidance(20f, null, 0.9f, null, 6000)!!.type)
    }

    @Test fun `end is announced once and never says it is safe to cross`() {
        val cue = policy.end(0)!!
        assertEquals("Final del paso de cebra", cue.speech)
        assertNull(policy.end(5000))
        for (type in CueType.values()) {
            val text = type.speech.lowercase()
            assertFalse(text, Regex("\\bcruza\\b").containsMatchIn(text))
            assertFalse(text, text.contains("puedes cruzar"))
            assertFalse(text, text.contains("seguro"))
        }
    }

    @Test fun `lost and bad image are spoken and rate limited`() {
        assertEquals("No veo el paso de cebra, detente", policy.lost(0)!!.speech)
        assertNull(policy.lost(3000))
        assertNull(policy.lost(6500))
        assertNotNull(policy.lost(10500))
        assertTrue(policy.badImage("oscura", 11000)!!.speech!!.contains("oscura"))
        assertNull(policy.badImage("oscura", 25000))
        assertNotNull(policy.badImage("oscura", 31500))
    }

    @Test fun `no data means no direction`() {
        assertNull(policy.guidance(null, null, null, null, 0))
    }
}
