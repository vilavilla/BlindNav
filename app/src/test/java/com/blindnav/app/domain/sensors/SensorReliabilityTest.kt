package com.blindnav.app.domain.sensors

import org.junit.Assert.*
import org.junit.Test

class SensorReliabilityTest {
    private val eval = SensorReliabilityEvaluator

    @Test fun `gps levels follow age and accuracy`() {
        assertEquals(ReliabilityLevel.GOOD, eval.gps(1_000, 6f).level)
        assertEquals(ReliabilityLevel.DOUBTFUL, eval.gps(1_000, 18f).level)
        assertEquals(ReliabilityLevel.DOUBTFUL, eval.gps(8_000, 6f).level)
        assertEquals(ReliabilityLevel.BAD, eval.gps(1_000, 40f).level)
        assertEquals(ReliabilityLevel.BAD, eval.gps(20_000, 6f).level)
        assertEquals(ReliabilityLevel.BAD, eval.gps(null, null).level)
    }

    @Test fun `magnetic interference marks the compass as doubtful`() {
        assertEquals(ReliabilityLevel.GOOD, eval.compass(100, 3, 45f).level)
        assertEquals(ReliabilityLevel.GOOD, eval.compass(100, 2, null).level)
        for (field in listOf(12f, 24.9f, 65.1f, 140f)) {
            val status = eval.compass(100, 3, field)
            assertEquals("campo $field", ReliabilityLevel.DOUBTFUL, status.level)
            assertTrue(status.reason.contains("Interferencia magnética"))
        }
        assertFalse(eval.isMagneticInterference(25f))
        assertFalse(eval.isMagneticInterference(65f))
    }

    @Test fun `low sensor accuracy and stale data degrade the compass`() {
        assertEquals(ReliabilityLevel.DOUBTFUL, eval.compass(100, 1, 45f).level)
        assertEquals(ReliabilityLevel.BAD, eval.compass(100, 0, 45f).level)
        assertEquals(ReliabilityLevel.BAD, eval.compass(5_000, 3, 45f).level)
        assertEquals(ReliabilityLevel.BAD, eval.compass(null, 3, 45f).level)
    }

    @Test fun `camera status explains itself`() {
        assertEquals(ReliabilityLevel.GOOD, eval.camera(true, 100, 0.9f, null).level)
        assertEquals(ReliabilityLevel.BAD, eval.camera(true, 100, 0.2f, "oscura").level)
        assertEquals("Imagen oscura", eval.camera(true, 100, 0.2f, "oscura").reason)
        assertEquals(ReliabilityLevel.BAD, eval.camera(true, 5_000, 0.9f, null).level)
        assertEquals(ReliabilityLevel.DOUBTFUL, eval.camera(false, null, null, null).level)
    }

    @Test fun `spoken summary names every sensor and asks for the figure of eight`() {
        val doubtful = SensorReliability(eval.gps(1_000, 6f), eval.compass(100, 3, 120f), eval.camera(false, null, null, null))
        assertFalse(doubtful.canGuideByCompass)
        val text = doubtful.spokenSummary()
        assertTrue(text.contains("GPS: buena"))
        assertTrue(text.contains("Brújula: dudosa"))
        assertTrue(text.contains("Cámara: dudosa"))
        assertTrue(text.contains("ocho"))
        val good = SensorReliability(eval.gps(1_000, 6f), eval.compass(100, 3, 45f), eval.camera(true, 50, 1f, null))
        assertTrue(good.canGuideByCompass)
        assertFalse(good.spokenSummary().contains("ocho"))
        // Sin datos no se pide calibrar: no serviría de nada.
        val silent = SensorReliability(eval.gps(1_000, 6f), eval.compass(null, 3, null), eval.camera(false, null, null, null))
        assertFalse(silent.spokenSummary().contains("ocho"))
    }
}
