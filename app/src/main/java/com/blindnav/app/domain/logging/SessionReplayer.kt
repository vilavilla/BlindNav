package com.blindnav.app.domain.logging

import com.blindnav.app.domain.navigation.GeoCoordinate
import com.blindnav.app.domain.navigation.RecordedInstruction
import com.blindnav.app.domain.navigation.RecordedRoutePlayer

/**
 * Reproduce en el ordenador una sesión de la caja negra: alimenta un
 * RecordedRoutePlayer nuevo con los mismos datos y tiempos que vio el móvil y
 * compara la instrucción que da ahora con la que dio en la calle.
 */
object SessionReplayer {

    data class Step(
        val now: Long,
        val loggedIndex: Int,
        val loggedMessage: String?,
        val replayedIndex: Int,
        val replayedMessage: String?
    ) {
        val matches: Boolean get() = loggedIndex == replayedIndex && loggedMessage == replayedMessage
    }

    data class Result(
        val steps: List<Step>,
        /** Momentos en que el acompañante pulsó "marcar problema". */
        val problemMarks: List<Long>,
        /** Avisos de dato no fiable registrados en la calle. */
        val unreliableEvents: List<Long>,
        val skippedLines: Int
    ) {
        val replayedMessages: List<String> get() = steps.mapNotNull { it.replayedMessage }
        val loggedMessages: List<String> get() = steps.mapNotNull { it.loggedMessage }
        val mismatches: List<Step> get() = steps.filterNot { it.matches }
        val matches: Boolean get() = mismatches.isEmpty()
    }

    fun replay(lines: Sequence<String>): Result {
        var player: RecordedRoutePlayer? = null
        val steps = ArrayList<Step>()
        val marks = ArrayList<Long>()
        val unreliable = ArrayList<Long>()
        var skipped = 0
        for (line in lines) {
            if (line.isBlank()) continue
            // Una línea cortada por un cierre brusco no invalida el resto de la sesión.
            val record = try { JsonLine.parse(line) } catch (e: Exception) { skipped++; continue }
            when (record.str("t")) {
                "route" -> player = buildPlayer(record)
                "nav" -> {
                    val current = player ?: continue
                    val now = record.long("ms") ?: continue
                    val result = current.update(
                        position = GeoCoordinate(record.num("lat") ?: continue, record.num("lon") ?: continue),
                        heading = (record.num("hdg") ?: 0.0).toFloat(),
                        accuracy = (record.num("acc") ?: Double.MAX_VALUE).toFloat(),
                        timestamp = record.long("fix") ?: 0L,
                        now = now,
                        headingReliable = record.bool("hok") ?: true,
                        voiceBusy = record.bool("busy") ?: false,
                        externalCrossingGuidance = record.bool("ext") ?: false,
                        routeProgress = record.num("prog"))
                    steps += Step(now, record.long("idx")?.toInt() ?: -1, record.str("msg"),
                        result.index, result.message)
                }
                "event" -> when (record.str("name")) {
                    "mark" -> record.long("ms")?.let { marks += it }
                    "unreliable" -> record.long("ms")?.let { unreliable += it }
                }
            }
        }
        return Result(steps, marks, unreliable, skipped)
    }

    private fun coordinates(value: Any?): List<GeoCoordinate> = (value as? List<*>).orEmpty().mapNotNull { pair ->
        val list = pair as? List<*> ?: return@mapNotNull null
        val lat = (list.getOrNull(0) as? Number)?.toDouble() ?: return@mapNotNull null
        val lon = (list.getOrNull(1) as? Number)?.toDouble() ?: return@mapNotNull null
        GeoCoordinate(lat, lon)
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildPlayer(record: Map<String, Any?>): RecordedRoutePlayer {
        val instructions = HashMap<Int, RecordedInstruction>()
        for (item in (record["instructions"] as? List<*>).orEmpty()) {
            val cue = item as? Map<String, Any?> ?: continue
            val index = cue.long("i")?.toInt() ?: continue
            instructions[index] = RecordedInstruction(
                text = cue.str("text") ?: "",
                targetBearing = cue.num("brg")?.toFloat(),
                isTurn = cue.bool("turn") ?: false,
                isCrossing = cue.bool("cross") ?: false,
                progressMeters = cue.num("prog"),
                arrivalRadiusMeters = cue.num("rad")?.toFloat(),
                endsSection = cue.bool("end") ?: false)
        }
        return RecordedRoutePlayer(coordinates(record["locations"]), instructions, coordinates(record["geometry"]))
    }
}
