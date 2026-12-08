package com.blindnav.app.domain.crossing

import org.junit.Assert.*
import org.junit.Test

class CrosswalkAnchorTest {
    @Test fun `lines stay when the camera stops seeing the stripes`() {
        val anchor = CrosswalkAnchor()
        anchor.observe(0f, 1.5f, 1.5f, 0)
        anchor.propagate(null, 0f, 2_000)
        assertTrue(anchor.hasLines)
        assertEquals(1.5f, anchor.leftEdgeM!!, 0.001f)
        assertEquals(1.5f, anchor.rightEdgeM!!, 0.001f)
    }

    @Test fun `walking with the axis to the right drifts towards the left edge`() {
        val anchor = CrosswalkAnchor()
        anchor.observe(10f, 1.5f, 1.5f, 0)
        anchor.propagate(10f, 2f, 1_000) // 2 m andados con el eje 10° a la derecha
        assertEquals(1.5f - 0.347f, anchor.leftEdgeM!!, 0.01f)
        assertEquals(1.5f + 0.347f, anchor.rightEdgeM!!, 0.01f)
    }

    @Test fun `gyroscope angle rotates the anchored lines`() {
        val anchor = CrosswalkAnchor()
        anchor.observe(0f, 1f, 2f, 0)
        anchor.propagate(-15f, 0f, 500)
        assertEquals(-15f, anchor.angleDeg!!, 0.001f)
    }

    @Test fun `new measurements are smoothed and old lines expire`() {
        val anchor = CrosswalkAnchor()
        anchor.observe(0f, 1.0f, null, 0)
        anchor.observe(0f, 1.4f, null, 100)
        assertEquals(1.2f, anchor.leftEdgeM!!, 0.001f)
        assertNull(anchor.rightEdgeM)
        anchor.propagate(0f, 0f, 20_000)
        assertFalse(anchor.hasLines)
    }

    @Test fun `aligner keeps anchored lines after losing the stripes`() {
        val aligner = CrosswalkAligner(ClassicStripeSegmenter())
        val pose = SyntheticCrosswalk.pose()
        aligner.start(0)
        repeat(5) {
            aligner.process(AlignerInput(SyntheticCrosswalk.frame(SyntheticCrosswalk.Scene(offsetM = 0.3f), pose),
                pose, SyntheticCrosswalk.INTRINSICS, 0f, null, false, it * 100L))
        }
        val lost = aligner.process(AlignerInput(SyntheticCrosswalk.frame(null, pose), pose,
            SyntheticCrosswalk.INTRINSICS, 0f, null, false, 600, walkedMeters = 0.5f))
        assertNotNull(lost.anchorAngleDeg)
        assertEquals(1.8f, lost.anchorLeftEdgeM!!, 0.3f)  // 1,5 + 0,3
        assertEquals(1.2f, lost.anchorRightEdgeM!!, 0.3f)
    }
}
