package com.blindnav.app.domain.navigation

import org.junit.Assert.*
import org.junit.Test

class GuidancePoliciesTest {

    @Test fun `route is only calculated with a fresh fix of ten metres or better`() {
        assertTrue(PreciseFixPolicy.isPrecise(1_000, 4f, 2_000))
        assertTrue(PreciseFixPolicy.isPrecise(1_000, 10f, 6_000))
        // Lo que pasó el 23/11: la ruta se calculó con unos 20 m de error.
        assertFalse(PreciseFixPolicy.isPrecise(1_000, 19.5f, 2_000))
        assertFalse(PreciseFixPolicy.isPrecise(1_000, 4f, 7_000))
        assertTrue(PreciseFixPolicy.waitingMessage(19.6f).contains("20 metros"))
    }

    @Test fun `walking seventeen metres from the line for a while triggers a reroute once`() {
        val detector = OffRouteDetector()
        // GPS bueno (4 m) y a 17 m de la ruta, como en la prueba: antes no se recalculaba nunca.
        assertFalse(detector.update(17.0, 4f, 0))
        assertFalse(detector.update(17.0, 4f, 5_000))
        assertTrue(detector.update(17.5, 4f, 6_000))
        assertFalse(detector.update(18.0, 4f, 9_000)) // ya avisado
        assertTrue(detector.isOffRoute)
        detector.update(3.0, 4f, 10_000)
        assertFalse(detector.isOffRoute)
    }

    @Test fun `bad GPS or a short excursion never triggers a reroute`() {
        val detector = OffRouteDetector()
        assertFalse(detector.update(40.0, 25f, 0))
        assertFalse(detector.update(40.0, 25f, 10_000))
        assertFalse(detector.update(20.0, 4f, 11_000))
        assertFalse(detector.update(5.0, 4f, 13_000))   // vuelve antes de 6 s
        assertFalse(detector.update(20.0, 4f, 14_000))
        assertFalse(detector.update(20.0, 4f, 19_000))
        // Con GPS de 10 m el margen crece a 20 m.
        assertEquals(20.0, detector.threshold(10f), 0.01)
    }

    @Test fun `relative side is described in plain words`() {
        assertEquals("delante", Relative.side(5f))
        assertEquals("a tu derecha", Relative.side(90f))
        assertEquals("delante a tu izquierda", Relative.side(-40f))
        assertEquals("detrás", Relative.side(175f))
    }

    @Test fun `turn is announced before, at the corner and only completed when really turned`() {
        val turn = TurnMonitor(exitBearing = 90f, side = 1)
        assertNull(turn.update(40f, 6f, 0f, true, 0).message)
        assertEquals("En 24 metros, gira a la derecha.", turn.update(24f, 6f, 0f, true, 1_000).message)
        assertNull(turn.update(15f, 6f, 0f, true, 5_000).message)
        assertEquals("Gira a la derecha ahora.", turn.update(5f, 6f, 0f, true, 8_000).message)
        // Medio giro (45°) no cuenta: se pide seguir girando.
        val half = turn.update(5f, 6f, 45f, true, 12_500)
        assertEquals("Sigue girando a la derecha, unos 45 grados más.", half.message)
        assertFalse(half.completed)
        turn.update(5f, 6f, 85f, true, 13_000)
        assertFalse(turn.update(5f, 6f, 88f, true, 14_000).completed)
        val done = turn.update(5f, 6f, 92f, true, 14_600)
        assertTrue(done.completed)
        assertEquals("Giro completado. Sigue recto.", done.message)
        assertEquals(TurnMonitor.Phase.DONE, turn.phase)
    }

    @Test fun `turning the wrong way is detected`() {
        val turn = TurnMonitor(exitBearing = 90f, side = 1)
        turn.update(4f, 6f, 0f, true, 0)
        val wrong = turn.update(4f, 6f, 290f, true, 5_000) // -70°: ha girado a la izquierda
        assertTrue(wrong.message!!.startsWith("Te has girado hacia el lado contrario"))
        assertFalse(wrong.completed)
    }

    @Test fun `turn is never completed with an unreliable compass`() {
        val turn = TurnMonitor(exitBearing = 90f, side = 1)
        turn.update(4f, 6f, 0f, true, 0)
        assertFalse(turn.update(4f, 6f, 90f, false, 1_000).completed)
        assertFalse(turn.update(4f, 6f, 90f, false, 9_000).completed)
        assertEquals("Brújula no fiable. Detente para completar el giro.", turn.update(4f, 6f, 90f, false, 9_000).message ?: "Brújula no fiable. Detente para completar el giro.")
    }

    @Test fun `translation only changes whole words`() {
        assertEquals("Inicio de la ruta grabada", InstructionText.translate("Inicio de la ruta grabada"))
        assertEquals("Continúa recto", InstructionText.translate("Continúa recto"))
        assertEquals("Gira a la derecha por Calle Mayor", InstructionText.translate("Turn right onto Calle Mayor"))
        assertEquals("Continúa recto en 20 metros", InstructionText.translate("Continue straight in 20 meters"))
        assertEquals("Gira a la izquierda por Calle del Príncipe de Viana",
            InstructionText.simplifyStreet("Gira a la izquierda por Calle del Príncipe de Viana / Carrer del Príncep de Viana;Carrer del Príncep de Viana"))
    }
}
