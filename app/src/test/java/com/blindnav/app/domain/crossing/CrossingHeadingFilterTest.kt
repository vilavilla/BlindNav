package com.blindnav.app.domain.crossing

import com.blindnav.app.domain.crossing.CrossingHeadingFilter.Source
import org.junit.Assert.*
import org.junit.Test

class CrossingHeadingFilterTest {
    @Test fun `camera measurement initialises and low confidence is ignored`() {
        val filter = CrossingHeadingFilter()
        filter.predict(0f, 0)
        assertFalse(filter.updateCamera(20f, 0.3f, 0))
        assertNull(filter.angleDeg)
        assertTrue(filter.updateCamera(20f, 0.9f, 0))
        assertEquals(20f, filter.angleDeg!!, 0.01f)
        assertEquals(Source.CAMERA, filter.source(100, compassReliable = false))
    }

    @Test fun `gyroscope keeps the angle when the camera loses the stripes`() {
        val filter = CrossingHeadingFilter()
        filter.predict(0f, 0)
        filter.updateCamera(15f, 1f, 0)
        // La persona gira 10° a la derecha sin que la cámara vea franjas.
        for (step in 1..10) filter.predict(1f, step * 100L)
        assertEquals(5f, filter.angleDeg!!, 0.01f)
        assertEquals(Source.GYRO, filter.source(1000, compassReliable = false))
        assertEquals(Source.GYRO, filter.source(2900, compassReliable = false))
    }

    @Test fun `after three seconds without stripes the compass decides`() {
        val filter = CrossingHeadingFilter()
        filter.predict(0f, 0)
        filter.updateCamera(15f, 1f, 0)
        assertEquals(Source.COMPASS, filter.source(3500, compassReliable = true))
        assertEquals(Source.LOST, filter.source(3500, compassReliable = false))
    }

    @Test fun `camera corrects accumulated gyro drift`() {
        val filter = CrossingHeadingFilter()
        filter.predict(0f, 0)
        filter.updateCamera(0f, 1f, 0)
        for (step in 1..20) filter.predict(0.4f, step * 100L) // deriva: cree que ha girado 8°
        assertEquals(-8f, filter.angleDeg!!, 0.01f)
        repeat(8) { filter.predict(0f, 2100L + it * 100); filter.updateCamera(0f, 1f, 2100L + it * 100) }
        assertEquals(0f, filter.angleDeg!!, 1f)
    }

    @Test fun `compass only nudges and never jumps`() {
        val filter = CrossingHeadingFilter()
        filter.predict(0f, 0)
        filter.updateCamera(0f, 1f, 0)
        filter.predict(0f, 100)
        filter.updateCompass(30f)
        assertTrue(filter.angleDeg!! in 0f..3f)
    }

    @Test fun `axis ambiguity of 180 degrees keeps continuity`() {
        val filter = CrossingHeadingFilter()
        filter.predict(0f, 0)
        filter.updateCamera(85f, 1f, 0)
        filter.predict(0f, 100)
        filter.updateCamera(-88f, 1f, 100) // el mismo eje, 7° más allá
        assertTrue("ángulo ${filter.angleDeg}", filter.angleDeg!! in 85f..92f)
    }

    @Test fun `never seen and compass reliable is not an alarm`() {
        val filter = CrossingHeadingFilter()
        assertEquals(Source.NONE, filter.source(5000, compassReliable = true))
        assertEquals(Source.LOST, filter.source(5000, compassReliable = false))
    }
}
