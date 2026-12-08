package com.blindnav.app.domain.crossing

import com.blindnav.app.domain.crossing.SyntheticCrosswalk.Scene
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class CrosswalkGeometryTest {
    private val geometry = CrosswalkGeometry()

    private fun analyze(scene: Scene, pitch: Float = 35f, roll: Float = 0f): CrosswalkObservation {
        val pose = SyntheticCrosswalk.pose(pitch, roll)
        return geometry.analyze(SyntheticCrosswalk.mask(scene, pose), SyntheticCrosswalk.INTRINSICS, pose)
    }

    @Test fun `the centre of the image lands where trigonometry says`() {
        val pose = SyntheticCrosswalk.pose(pitchDownDeg = 45f)
        val projector = GroundProjector(SyntheticCrosswalk.INTRINSICS, pose, 1.3f, 240, 320)
        val ground = projector.toGround(120f, 160f)!!
        assertEquals(0f, ground[0], 0.01f)
        assertEquals(1.3f, ground[1], 0.01f) // 45° hacia abajo desde 1,30 m
        val pixel = FloatArray(2)
        assertTrue(projector.toImage(0.7f, 3f, pixel))
        val back = projector.toGround(pixel[0], pixel[1])!!
        assertEquals(0.7f, back[0], 0.01f)
        assertEquals(3f, back[1], 0.01f)
        // Con la cámara casi horizontal, la parte alta de la imagen queda sobre el horizonte.
        val level = GroundProjector(SyntheticCrosswalk.INTRINSICS, SyntheticCrosswalk.pose(10f), 1.3f, 240, 320)
        assertNull(level.toGround(120f, 0f))
    }

    @Test fun `straight and centred crossing gives no correction`() {
        val result = analyze(Scene())
        assertTrue(result.detected)
        assertEquals(0f, result.angleErrorDeg, 3f)
        assertEquals(0f, result.lateralOffsetM!!, 0.3f)
        assertTrue(result.stripeCount >= 4)
        assertTrue("confianza ${result.confidence}", result.confidence >= 0.7f)
    }

    @Test fun `rotated crossings are measured within three degrees`() {
        for (angle in listOf(-30f, -18f, -7f, 4f, 12f, 25f, 35f)) {
            val result = analyze(Scene(angleDeg = angle))
            assertTrue("no detectado a $angle°", result.detected)
            assertEquals("ángulo real $angle°", angle, result.angleErrorDeg, 3f)
        }
    }

    @Test fun `lateral offset is measured within thirty centimetres`() {
        // Ambos bordes deben caber en el campo de visión (52°) para medir el centro.
        val cases = listOf(-1.0f to 0f, -0.5f to 0f, 0.4f to 0f, 1.0f to 0f,
            -0.4f to -6f, 0.4f to -6f, -0.4f to 6f, 0.4f to 6f)
        for ((offset, angle) in cases) {
            run {
                val result = analyze(Scene(angleDeg = angle, offsetM = offset, widthM = if (angle == 0f) 3f else 2f))
                assertTrue(result.detected)
                assertEquals("ángulo $angle° con desplazamiento $offset", angle, result.angleErrorDeg, 3f)
                assertNotNull("sin desplazamiento para $offset m, $angle°", result.lateralOffsetM)
                assertEquals("desplazamiento real $offset m, $angle°", offset, result.lateralOffsetM!!, 0.3f)
            }
        }
    }

    @Test fun `camera pitch and roll do not change the measurement`() {
        for ((pitch, roll) in listOf(25f to 0f, 45f to 0f, 35f to 6f, 30f to -5f)) {
            val result = analyze(Scene(angleDeg = 10f, offsetM = 0.5f), pitch, roll)
            assertTrue(result.detected)
            assertEquals("pitch $pitch roll $roll", 10f, result.angleErrorDeg, 3f)
            assertEquals("pitch $pitch roll $roll", 0.5f, result.lateralOffsetM!!, 0.3f)
        }
    }

    @Test fun `on a wide crossing only the visible edge is reported`() {
        // Paso de 4 m; la persona está 1,2 m a la derecha del centro: el borde derecho queda a 0,8 m.
        val result = analyze(Scene(offsetM = 1.2f, widthM = 4f))
        assertTrue(result.detected)
        assertEquals(0.8f, result.rightEdgeM!!, 0.3f)
        // El borde izquierdo (a 3,2 m) cae fuera del campo de visión: no se inventa.
        assertNull(result.leftEdgeM)
        assertNull(result.lateralOffsetM)
    }

    @Test fun `end of the stripes is located when bare ground is visible beyond`() {
        val result = analyze(Scene(firstStripeM = 0.6f, stripes = 3))
        assertTrue(result.detected)
        assertEquals(3.1f, result.distanceToEndM!!, 0.25f) // 0,6 + 2 periodos + 0,5
        // Con franjas hasta el límite de visión no se puede afirmar dónde acaban.
        assertNull(analyze(Scene(stripes = 12)).distanceToEndM)
    }

    @Test fun `empty road and a single line are not a crossing`() {
        val pose = SyntheticCrosswalk.pose()
        val empty = Segmentation(240, 320, ByteArray(240 * 320), 1f)
        assertFalse(geometry.analyze(empty, SyntheticCrosswalk.INTRINSICS, pose).detected)
        assertFalse(analyze(Scene(stripes = 1)).detected)
    }

    @Test fun `bad image quality is reported and never measured`() {
        val pose = SyntheticCrosswalk.pose()
        val dark = Segmentation(240, 320, SyntheticCrosswalk.mask(Scene(), pose).classes, 0.1f, "oscura")
        val result = geometry.analyze(dark, SyntheticCrosswalk.INTRINSICS, pose)
        assertFalse(result.detected)
        assertEquals("imagen oscura", result.reason)
    }

    @Test fun `irregular bright patches get low confidence`() {
        val pose = SyntheticCrosswalk.pose()
        val projector = GroundProjector(SyntheticCrosswalk.INTRINSICS, pose, 1.3f, 240, 320)
        val classes = ByteArray(240 * 320)
        for (v in 0 until 320) for (u in 0 until 240) {
            val g = projector.toGround(u + 0.5f, v + 0.5f) ?: continue
            // Dos manchas grandes sin forma de franja.
            val blob1 = abs(g[0] + 0.6f) < 0.7f && abs(g[1] - 2.2f) < 0.9f
            val blob2 = abs(g[0] - 0.9f) < 0.5f && abs(g[1] - 4.5f) < 1.1f
            if (blob1 || blob2) classes[v * 240 + u] = SegmentClass.STRIPE
        }
        val result = geometry.analyze(Segmentation(240, 320, classes, 1f), SyntheticCrosswalk.INTRINSICS, pose)
        assertTrue("confianza ${result.confidence}", !result.detected || result.confidence < 0.5f)
    }
}
