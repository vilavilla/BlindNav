package com.blindnav.app.domain.navigation

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos

class RouteLocalizerTest {
    // Ruta en L: 100 m al norte y 60 m al este.
    private val origin = GeoCoordinate(41.52, 0.337)
    private fun at(north: Double, east: Double) = GeoCoordinate(
        origin.latitude + north / 111_195.0,
        origin.longitude + east / (111_195.0 * cos(Math.toRadians(origin.latitude))))
    private val route = listOf(at(0.0, 0.0), at(100.0, 0.0), at(100.0, 60.0))

    /** Simula andar [meters] por la ruta con GPS ruidoso (±[noise] m) cada segundo. */
    private fun walk(loc: RouteLocalizer, from: Double, meters: Double, noise: Double, t0: Long,
                     gpsEverySeconds: Int = 1): Long {
        var seed = 3
        var t = t0
        var s = from
        val stride = 0.75
        while (s < from + meters) {
            s += stride
            val heading = if (s < 100) 0f else 90f
            loc.onSteps(1, heading, true)
            t += 550
            if ((t / 1000) % gpsEverySeconds == 0L) {
                seed = seed * 1103515245 + 12345
                val e1 = (((seed ushr 16) and 0xFF) - 128) / 128.0 * noise
                seed = seed * 1103515245 + 12345
                val e2 = (((seed ushr 16) and 0xFF) - 128) / 128.0 * noise
                val pos = if (s < 100) at(s + e1, e2) else at(100.0 + e1, s - 100 + e2)
                loc.onGps(pos, 4f, t)
            }
        }
        return t
    }

    @Test fun `follows the route within a few metres with normal GPS`() {
        val loc = RouteLocalizer(route)
        loc.onGps(at(0.0, 0.0), 4f, 1)
        walk(loc, 0.0, 130.0, 4.0, 1_000)
        assertTrue(loc.isReliable)
        assertEquals(130.0, loc.progressMeters, 3.0)
    }

    @Test fun `keeps counting steps when GPS is lost under buildings`() {
        val loc = RouteLocalizer(route)
        loc.onGps(at(0.0, 0.0), 4f, 1)
        walk(loc, 0.0, 40.0, 3.0, 1_000)
        // 30 m sin GPS: solo pasos.
        repeat(40) { loc.onSteps(1, 0f, true) }
        assertEquals(70.0, loc.progressMeters, 5.0)
        assertTrue(loc.sigmaMeters > 3.0) // la incertidumbre crece sin GPS
    }

    @Test fun `a GPS jump to the other end of the route is ignored`() {
        val loc = RouteLocalizer(route)
        loc.onGps(at(0.0, 0.0), 4f, 1)
        walk(loc, 0.0, 50.0, 2.0, 1_000)
        loc.onGps(at(100.0, 50.0), 5f, 999_999) // salto falso de ~100 m
        assertEquals(50.0, loc.progressMeters, 4.0)
    }

    @Test fun `walking away from the route does not advance along it`() {
        val loc = RouteLocalizer(route)
        loc.onGps(at(0.0, 0.0), 4f, 1)
        walk(loc, 0.0, 20.0, 2.0, 1_000)
        val before = loc.progressMeters
        repeat(20) { loc.onSteps(1, 90f, true) } // camina hacia el este, perpendicular al tramo
        assertEquals(before, loc.progressMeters, 0.5)
    }

    @Test fun `stride is calibrated from good GPS`() {
        val loc = RouteLocalizer(route, strideMeters = 0.6f)
        loc.onGps(at(0.0, 0.0), 4f, 1)
        walk(loc, 0.0, 120.0, 1.0, 1_000)
        assertTrue("paso ${loc.strideMeters}", loc.strideMeters > 0.65)
    }

    @Test fun `nothing is reliable before a precise GPS fix`() {
        val loc = RouteLocalizer(route)
        loc.onSteps(10, 0f, true)
        assertFalse(loc.isReliable)
        loc.onGps(at(5.0, 0.0), 30f, 1)
        assertFalse(loc.isReliable)
    }
}
