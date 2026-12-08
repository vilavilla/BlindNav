package com.blindnav.app.domain.logging

import com.blindnav.app.domain.navigation.GeoCoordinate
import com.blindnav.app.domain.navigation.RecordedInstruction
import com.blindnav.app.domain.navigation.RecordedRoutePlayer

/**
 * Recorrido sintético: salida, giro a la derecha, paso de cebra con final marcado y
 * llegada. Incluye una pérdida de GPS y una marca de problema del acompañante.
 * Genera las mismas líneas que escribiría la caja negra en el móvil.
 */
object SyntheticSession {
    const val TURN = "Ahora gira a la derecha, dejando el banco a tu izquierda."
    const val CROSSING = "Paso de cebra. Comprueba si es seguro cruzar. Mantén el rumbo grabado hasta el final marcado."
    const val CROSSING_END = "Fin del paso de cebra grabado."

    private val start = GeoCoordinate(41.4, 2.17)
    private val corner = GeoCoordinate(41.4003, 2.17)
    private val crossingStart = GeoCoordinate(41.4003, 2.1702)
    private val crossingEnd = GeoCoordinate(41.4003, 2.17028)
    private val end = GeoCoordinate(41.4003, 2.1705)

    val locations = listOf(start, corner, crossingStart, crossingEnd, end)
    val instructions = mapOf(
        1 to RecordedInstruction(TURN, 90f, isTurn = true),
        2 to RecordedInstruction(CROSSING, 90f, isCrossing = true),
        3 to RecordedInstruction(CROSSING_END, arrivalRadiusMeters = 2.2f, endsSection = true))

    private fun between(a: GeoCoordinate, b: GeoCoordinate, steps: Int) = (1..steps).map {
        GeoCoordinate(a.latitude + (b.latitude - a.latitude) * it / steps,
            a.longitude + (b.longitude - a.longitude) * it / steps)
    }

    fun lines(): List<String> {
        val out = ArrayList<String>()
        val player = RecordedRoutePlayer(locations, instructions, locations)
        var now = 1_700_000_000_000L
        out += JsonLine.encode(SessionRecords.session(now, "navigation", "sintetico", "1.0"))
        out += JsonLine.encode(SessionRecords.route(now, locations, instructions, locations))
        fun fix(position: GeoCoordinate, heading: Float, accuracy: Float = 5f, headingOk: Boolean = true) {
            now += 1000
            out += JsonLine.encode(SessionRecords.gps(now, now, position.latitude, position.longitude, accuracy, 1.3f, heading, "fused"))
            val result = player.update(position, heading, accuracy, now, now, headingOk)
            out += JsonLine.encode(SessionRecords.nav(now, position, heading, accuracy, now, headingOk, false, false, result))
            result.message?.let { out += JsonLine.encode(SessionRecords.say(now, it, "NAVIGATION")) }
            if (!result.reliable && result.message != null) out += JsonLine.encode(SessionRecords.event(now, "unreliable", "gps"))
        }
        repeat(3) { fix(start, 0f) }
        between(start, corner, 24).forEach { fix(it, 0f) }
        repeat(3) { fix(corner, 0f) }
        listOf(30f, 60f, 88f, 90f, 91f, 90f).forEach { fix(corner, it) }
        between(corner, crossingStart, 12).forEach { fix(it, 90f) }
        repeat(3) { fix(crossingStart, 90f) }
        // El GPS empeora junto a los edificios y el acompañante marca un problema.
        repeat(3) { fix(crossingStart, 90f, accuracy = 30f) }
        out += JsonLine.encode(SessionRecords.event(now, "mark", "acompañante"))
        between(crossingStart, crossingEnd, 5).forEach { fix(it, 100f) }
        repeat(3) { fix(crossingEnd, 90f) }
        between(crossingEnd, end, 13).forEach { fix(it, 90f) }
        repeat(3) { fix(end, 90f) }
        return out
    }
}
