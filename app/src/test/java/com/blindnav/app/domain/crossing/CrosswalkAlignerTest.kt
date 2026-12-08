package com.blindnav.app.domain.crossing

import com.blindnav.app.domain.crossing.CrossingAnalyzer.CrossingFeedback
import com.blindnav.app.domain.crossing.CrossingAnalyzer.CrossingState
import com.blindnav.app.domain.crossing.SyntheticCrosswalk.Scene
import org.junit.Assert.*
import org.junit.Test

class CrosswalkAlignerTest {
    private val pose = SyntheticCrosswalk.pose()
    private fun aligner() = CrosswalkAligner(ClassicStripeSegmenter())

    private fun input(scene: Scene?, now: Long, yaw: Float = 0f, compassError: Float? = null,
                      compassReliable: Boolean = false, paint: Int = 210, asphalt: Int = 70,
                      withPose: Boolean = true) = AlignerInput(
        SyntheticCrosswalk.frame(scene, pose, paint, asphalt, now), if (withPose) pose else null,
        SyntheticCrosswalk.INTRINSICS, yaw, compassError, compassReliable, now)

    private fun run(aligner: CrosswalkAligner, scene: Scene?, from: Long, frames: Int,
                    compassReliable: Boolean = false): List<AlignerOutput> =
        (0 until frames).map { aligner.process(input(scene, from + it * 100L, compassReliable = compassReliable,
            compassError = if (compassReliable) 0f else null)) }

    @Test fun `idle aligner says nothing`() {
        val out = aligner().process(input(Scene(), 0))
        assertEquals(CrossingState.IDLE, out.state)
        assertNull(out.cue)
        assertFalse(out.cameraInControl)
    }

    @Test fun `turned user is told to turn towards the axis and then that the heading is straight`() {
        val aligner = aligner()
        aligner.start(0)
        val turned = run(aligner, Scene(angleDeg = 22f), 0, 5)
        assertEquals(CrossingState.ACTIVE, turned.last().state)
        assertTrue(turned.last().cameraInControl)
        assertEquals("Gira un poco a la derecha", turned.mapNotNull { it.cue?.speech }.first())
        assertTrue(turned.last().feedback is CrossingFeedback.DeviatingLeft)
        // La persona gira 20° a la derecha: lo notan a la vez el giroscopio y la cámara.
        val straight = listOf(aligner.process(input(Scene(angleDeg = 2f), 2000, yaw = 20f))) +
            run(aligner, Scene(angleDeg = 2f), 2100, 4)
        assertEquals("Vas recto", straight.mapNotNull { it.cue?.speech }.first())
        assertEquals(CrossingFeedback.OnCenter, straight.last().feedback)
    }

    @Test fun `off centre user is told to shift`() {
        val aligner = aligner()
        aligner.start(0)
        val out = run(aligner, Scene(offsetM = -0.9f), 0, 4)
        assertEquals("Desplázate a la derecha", out.mapNotNull { it.cue?.speech }.first())
        assertTrue(out.last().feedback is CrossingFeedback.ShiftRight)
    }

    @Test fun `dark image is announced and gives no direction`() {
        val aligner = aligner()
        aligner.start(0)
        // Los primeros 2,5 s no se avisa (la cámara ajusta la exposición); después, una vez.
        val outs = (0 until 40).map { aligner.process(input(Scene(angleDeg = 25f), it * 100L, paint = 28, asphalt = 10)) }
        val spoken = outs.mapNotNull { it.cue?.speech }
        assertEquals(1, spoken.size)
        assertTrue(spoken[0].contains("oscura"))
        assertTrue(outs.all { it.feedback is CrossingFeedback.Unreliable && !it.cameraInControl })
        assertTrue(outs.none { it.cue?.pan != null && it.cue!!.pan != 0 })
    }

    @Test fun `no stripes and doubtful compass asks to stop after three seconds`() {
        val aligner = aligner()
        aligner.start(0)
        val early = run(aligner, null, 0, 20)
        assertTrue(early.all { it.cue == null })
        val late = run(aligner, null, 3000, 5)
        assertEquals("No veo el paso de cebra, detente", late.mapNotNull { it.cue?.speech }.single())
        assertEquals(CrossingState.SEARCHING, late.last().state)
    }

    @Test fun `no stripes with a reliable compass stays silent and hands over`() {
        val aligner = aligner()
        aligner.start(0)
        val outs = run(aligner, null, 0, 50, compassReliable = true)
        assertTrue(outs.all { it.cue == null && !it.cameraInControl })
    }

    @Test fun `stripes lost mid crossing are bridged by the gyroscope then reported`() {
        val aligner = aligner()
        aligner.start(0)
        run(aligner, Scene(angleDeg = 0f), 0, 10)
        // La cámara deja de ver franjas y la persona gira 20° a la izquierda en 1 s.
        val bridged = (0 until 10).map { aligner.process(input(null, 1000 + it * 100L, yaw = -2f)) }
        assertTrue(bridged.last().cameraInControl)
        assertEquals(20f, bridged.last().fusedAngleDeg!!, 2f)
        assertEquals("Gira un poco a la derecha", bridged.mapNotNull { it.cue?.speech }.first())
        val lost = (0 until 5).map { aligner.process(input(null, 4200 + it * 100L)) }
        assertEquals("No veo el paso de cebra, detente", lost.mapNotNull { it.cue?.speech }.first())
        assertFalse(lost.last().cameraInControl)
    }

    @Test fun `end of the stripes is announced once`() {
        val aligner = aligner()
        aligner.start(0)
        run(aligner, Scene(firstStripeM = 0.5f, stripes = 4), 0, 6)
        // La persona avanza: quedan dos franjas delante y el final a menos de dos metros.
        val closing = run(aligner, Scene(firstStripeM = -1.6f, stripes = 4), 1000, 5)
        assertTrue(closing.none { it.cue?.type == CueType.END })
        // Un paso más: ya solo se ve la última franja.
        val near = run(aligner, Scene(firstStripeM = -0.6f, stripes = 2), 1500, 10)
        val spoken = near.mapNotNull { it.cue?.speech }
        assertEquals(listOf("Final del paso de cebra"), spoken.filter { it.startsWith("Final") })
        assertEquals(CrossingState.COMPLETED, near.last().state)
        assertEquals(CrossingFeedback.EndOfCrossing, near.first { it.cue?.type == CueType.END }.feedback)
    }

    @Test fun `missing phone orientation is unreliable`() {
        val aligner = aligner()
        aligner.start(0)
        val out = aligner.process(input(Scene(angleDeg = 20f), 0, withPose = false))
        assertTrue(out.feedback is CrossingFeedback.Unreliable)
        assertFalse(out.cameraInControl)
    }

    @Test fun `a single wrong detection does not change the direction`() {
        val aligner = aligner()
        aligner.start(0)
        run(aligner, Scene(angleDeg = 5f), 0, 8)
        // Una detección falsa a -27° (pasó el 5/12 al avanzar sobre el paso).
        val glitch = aligner.process(input(Scene(angleDeg = -27f), 900))
        assertEquals(5f, glitch.fusedAngleDeg!!, 3f)
        // Si el móvil se ha girado de verdad, varias medidas seguidas lo confirman.
        val moved = (0 until 4).map { aligner.process(input(Scene(angleDeg = -27f), 1000L + it * 100)) }
        assertEquals(-27f, moved.last().fusedAngleDeg!!, 4f)
    }

    @Test fun `recorded crossing bearing rejects stripes pointing elsewhere`() {
        val aligner = aligner()
        aligner.start(0)
        // La ruta grabada dice que el paso está recto (error 0) y la brújula es fiable:
        // unas franjas a 40° (otro paso, una sombra) no se usan.
        val outs = (0 until 6).map { aligner.process(input(Scene(angleDeg = 40f), it * 100L,
            compassError = 0f, compassReliable = true)) }
        assertTrue(outs.none { it.cameraInControl })
        val good = (0 until 6).map { aligner.process(input(Scene(angleDeg = 8f), 1000L + it * 100L,
            compassError = 5f, compassReliable = true)) }
        assertTrue(good.last().cameraInControl)
        assertEquals(8f, good.last().fusedAngleDeg!!, 3f)
    }

    @Test fun `one noisy lateral measurement does not flip left and right`() {
        val aligner = aligner()
        aligner.start(0)
        val spoken = ArrayList<String>()
        fun step(offset: Float, t: Long) { aligner.process(input(Scene(offsetM = offset), t)).cue?.speech?.let { spoken += it } }
        for (i in 0 until 10) step(-0.9f, i * 100L)          // claramente a la izquierda
        step(0.9f, 1000)                                       // una medida suelta al otro lado
        for (i in 0 until 5) step(-0.9f, 1100L + i * 100)
        assertTrue(spoken.contains("Desplázate a la derecha"))
        assertFalse(spoken.contains("Desplázate a la izquierda"))
    }
}
