package com.blindnav.app.domain.navigation

import com.blindnav.app.data.db.entity.EventType
import com.blindnav.app.data.db.entity.MapEvent
import com.blindnav.app.data.db.entity.PathPoint
import com.blindnav.app.data.db.entity.Route
import org.junit.Assert.*
import org.junit.Test

class RouteExchangeTest {
    private val route = Route(id = 17, name = "Casa → farmacia", description = "Ruta grabada", createdAt = 1_000)
    private val points = listOf(PathPoint(1, 17, 41.52, 0.337, 10), PathPoint(2, 17, 41.5203, 0.3371, 20))
    private val events = listOf(
        MapEvent(5, 17, EventType.CROSSING, 41.5201, 0.3370, "Paso de cebra. Comprueba si es seguro cruzar.",
            212.6f, 4f, 0, 15, targetBearing = 214.3f, hasExplicitEnd = true,
            endLatitude = 41.5202, endLongitude = 0.3369, endedAt = 18),
        MapEvent(6, 17, EventType.TURN, 41.5203, 0.3371, "Gira a la izquierda.", 257f, 3f, 1, 19,
            targetBearing = 212f, turnDegrees = -44.8f, hasExplicitEnd = true,
            endLatitude = 41.5203, endLongitude = 0.3371, endedAt = 21))

    @Test fun `a shared route arrives identical except for database ids`() {
        val imported = RouteExchange.import(RouteExchange.export(route, points, events))
        assertEquals("Casa → farmacia", imported.route.name)
        assertEquals(0L, imported.route.id)
        assertEquals(points.map { Triple(it.latitude, it.longitude, it.timestamp) },
            imported.points.map { Triple(it.latitude, it.longitude, it.timestamp) })
        assertEquals(events.map { it.copy(id = 0, routeId = 0) }, imported.events)
    }

    @Test fun `the imported route can be navigated`() {
        val imported = RouteExchange.import(RouteExchange.export(route, points, events))
        val navigation = SavedRouteBuilder.build(1, imported.points, imported.events)
        assertNotNull(navigation)
        // El texto grabado se conserva exactamente.
        assertTrue(navigation!!.recordedInstructions.values.any { it.text == "Paso de cebra. Comprueba si es seguro cruzar." })
    }

    @Test(expected = IllegalArgumentException::class)
    fun `other files are rejected`() {
        RouteExchange.import("{\"hola\":1}")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a route without track is rejected`() {
        RouteExchange.import(RouteExchange.export(route, points.take(1), events))
    }

    @Test fun `file name is safe`() {
        assertEquals("Casa__farmacia.blindnav.json", RouteExchange.fileName("Casa → farmacia"))
        assertEquals("ruta.blindnav.json", RouteExchange.fileName("///"))
    }
}
