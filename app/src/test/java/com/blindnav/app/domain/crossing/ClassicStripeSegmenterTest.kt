package com.blindnav.app.domain.crossing

import com.blindnav.app.domain.crossing.SyntheticCrosswalk.Scene
import org.junit.Assert.*
import org.junit.Test

class ClassicStripeSegmenterTest {
    private val segmenter = ClassicStripeSegmenter()

    @Test fun `painted stripes are separated from asphalt`() {
        val scene = Scene(angleDeg = 8f)
        val truth = SyntheticCrosswalk.mask(scene)
        val result = segmenter.segment(SyntheticCrosswalk.frame(scene))
        assertNull(result.qualityIssue)
        var agree = 0
        for (i in truth.classes.indices) if (truth.classes[i] == result.classes[i]) agree++
        assertTrue("coincidencia ${agree.toFloat() / truth.classes.size}", agree >= 0.95f * truth.classes.size)
    }

    @Test fun `classic detector feeds the geometry within tolerance`() {
        val scene = Scene(angleDeg = -6f, offsetM = 0.4f, widthM = 2f)
        val pose = SyntheticCrosswalk.pose()
        val observation = CrosswalkGeometry().analyze(segmenter.segment(SyntheticCrosswalk.frame(scene, pose)),
            SyntheticCrosswalk.INTRINSICS, pose)
        assertTrue(observation.detected)
        assertEquals(-6f, observation.angleErrorDeg, 3f)
        assertEquals(0.4f, observation.lateralOffsetM!!, 0.3f)
    }

    @Test fun `dark image is rejected`() {
        val result = segmenter.segment(SyntheticCrosswalk.frame(Scene(), paint = 30, asphalt = 12))
        assertEquals("oscura", result.qualityIssue)
        assertTrue(result.classes.all { it == SegmentClass.BACKGROUND })
    }

    @Test fun `flat image without detail is rejected as blurred`() {
        val flat = CameraFrame(240, 320, ByteArray(240 * 320) { 120 })
        assertEquals("borrosa", segmenter.segment(flat).qualityIssue)
    }

    @Test fun `plain asphalt produces no stripes`() {
        val result = segmenter.segment(SyntheticCrosswalk.frame(null))
        val marked = result.classes.count { it == SegmentClass.STRIPE }
        assertTrue("píxeles marcados: $marked", marked < 0.01f * result.classes.size)
    }
}
