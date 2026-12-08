package com.blindnav.app.domain.sensors

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class StepDetectorTest {
    /** Aceleración de una persona andando: 9,81 m/s² más una oscilación por paso y algo de ruido. */
    private fun walk(detector: StepDetector, seconds: Double, stepsPerSecond: Double, amplitude: Double,
                     startMs: Long = 0L): Long {
        var seed = 7
        var t = startMs
        val end = startMs + (seconds * 1000).toLong()
        while (t < end) {
            seed = seed * 1103515245 + 12345
            val noise = (((seed ushr 16) and 0xFF) - 128) / 128.0 * 0.3
            val value = 9.81 + amplitude * sin(2 * PI * stepsPerSecond * t / 1000.0) + noise
            detector.onMagnitude(value.toFloat(), t)
            t += 20 // 50 Hz
        }
        return t
    }

    @Test fun `counts steps of a normal walk`() {
        val detector = StepDetector()
        walk(detector, 30.0, 1.8, 2.5)
        assertEquals(54.0, detector.steps.toDouble(), 4.0)
    }

    @Test fun `standing still or a phone on a table counts nothing`() {
        val detector = StepDetector()
        walk(detector, 20.0, 1.8, 0.1)
        assertTrue(detector.steps <= 1)
    }

    @Test fun `slow walk is still counted`() {
        val detector = StepDetector()
        walk(detector, 30.0, 1.2, 1.8)
        assertEquals(36.0, detector.steps.toDouble(), 4.0)
    }
}
