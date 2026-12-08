package com.blindnav.app.domain.navigation

import org.junit.Assert.*
import org.junit.Test

/** Reproducción de una ruta grabada con la posición sobre la ruta del localizador (pasos + GPS). */
class RecordedRouteLocalizedTest {
    private val a = GeoCoordinate(41.52, 0.337)
    private val b = GeoCoordinate(41.5209, 0.337)   // ~100 m al norte
    private val c = GeoCoordinate(41.5209, 0.3382)  // ~100 m al este
    private val geometry = listOf(a, b, c)
    private val crossingText = "Paso de cebra. Comprueba si es seguro cruzar."

    private fun player() = RecordedRoutePlayer(listOf(a, b, c), mapOf(
        1 to RecordedInstruction(crossingText, 0f, isCrossing = true, progressMeters = 60.0)), geometry)

    private fun step(p: RecordedRoutePlayer, progress: Double, t: Long, heading: Float = 0f, accuracy: Float = 4f) =
        p.update(a, heading, accuracy, t, t, routeProgress = progress)

    @Test fun `recorded sentence is spoken when the route position reaches it`() {
        val p = player()
        step(p, 0.0, 1_000); step(p, 0.5, 2_000) // inicio
        assertNull(step(p, 50.0, 3_000).message?.takeIf { it == crossingText })
        step(p, 58.5, 4_000)
        assertEquals(crossingText, step(p, 59.0, 5_000).message)
        assertEquals(2, p.index)
    }

    @Test fun `upcoming crossing is announced once before reaching it`() {
        val p = player()
        step(p, 0.0, 1_000); step(p, 0.5, 2_000)
        val notice = step(p, 48.0, 3_000).message
        assertEquals("Atención: paso de cebra en 12 metros.", notice)
        assertFalse(step(p, 50.0, 4_000).message?.startsWith("Atención") == true)
    }

    @Test fun `bad GPS does not pause guidance while the steps keep the position`() {
        val p = player()
        step(p, 0.0, 1_000); step(p, 0.5, 2_000)
        val result = step(p, 30.0, 3_000, accuracy = 30f)
        assertTrue(result.reliable)
    }

    @Test fun `long straight sections are not silent`() {
        val p = RecordedRoutePlayer(listOf(a, a, c), mapOf(
            1 to RecordedInstruction("Ahora recto", 0f, progressMeters = 0.0)), geometry)
        step(p, 0.0, 1_000); step(p, 0.0, 2_000); step(p, 0.0, 3_000); step(p, 0.0, 4_000)
        assertNull(step(p, 20.0, 20_000).message)
        val beat = step(p, 40.0, 40_000).message
        assertTrue(beat!!, beat.startsWith("Vas bien."))
        assertTrue(beat, beat.contains("Final de la ruta"))
    }
}
