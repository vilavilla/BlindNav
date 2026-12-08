package com.blindnav.app.domain.navigation

import kotlin.math.abs
import kotlin.math.roundToInt

/** Text stays separate from sensor guidance so the recorded sentence is never rewritten. */
data class RecordedInstruction(
    val text: String,
    val targetBearing: Float? = null,
    val isTurn: Boolean = false,
    val isCrossing: Boolean = false,
    val progressMeters: Double? = null,
    val arrivalRadiusMeters: Float? = null,
    val endsSection: Boolean = false
)

data class RecordedPlaybackUpdate(
    val index: Int,
    val message: String? = null,
    val headingError: Float? = null,
    val arrived: Boolean = false,
    val reliable: Boolean = true,
    /** True from a recorded crossing's entrance until its marked end. */
    val inCrossing: Boolean = false,
    /** Compass bearing recorded for the active crossing, if any. */
    val crossingBearing: Float? = null
)

/** Sequential playback: no skipped instructions, no automatic reversal, no guessed turn angle. */
class RecordedRoutePlayer(
    private val locations: List<GeoCoordinate>,
    private val instructions: Map<Int, RecordedInstruction>,
    private val geometry: List<GeoCoordinate> = emptyList()
) {
    var index = 0
        private set
    private var nearFixes = 0
    private var lastFixTimestamp = -1L
    private var activeHeading: Float? = null
    private var turning = false
    private var alignedSince: Long? = null
    private var lastVoiceTime = 0L
    private var warningSent = false
    private var lastText = "Acércate al inicio de la ruta grabada."
    private var progress = 0.0
    var inCrossing = false
        private set
    private var crossingHasMarkedEnd = false
    private var crossingEntry: GeoCoordinate? = null
    private var crossingEnteredAt = 0L
    /** Punto de la ruta según el localizador (pasos + GPS), si se usa. */
    private var localizedProgress: Double? = null
    private var lastProgressStepMs = -1L
    private var upcomingAnnounced = -1
    private val routeLength = if (geometry.size >= 2) RouteGeometry.totalDistanceMeters(geometry) else 0.0

    fun repeat(): String = lastText

    /**
     * @param externalCrossingGuidance the camera is aligning the user on the crossing: the
     * recorded sentence is still spoken verbatim, but compass corrections stay silent and a
     * doubtful compass no longer pauses the crossing.
     */
    /**
     * @param routeProgress metros recorridos sobre la ruta según [RouteLocalizer]; con él, cada
     * instrucción se da al llegar a su punto de la ruta (no por cercanía a una coordenada), se
     * avisa de lo que viene y el GPS puede fallar un rato sin pausar la guía.
     */
    fun update(position: GeoCoordinate, heading: Float, accuracy: Float, timestamp: Long, now: Long,
               headingReliable: Boolean = true, voiceBusy: Boolean = false,
               externalCrossingGuidance: Boolean = false, routeProgress: Double? = null): RecordedPlaybackUpdate {
        localizedProgress = routeProgress
        val cameraLeads = externalCrossingGuidance && inCrossing
        val result = step(position, heading, accuracy, timestamp, now, headingReliable || cameraLeads,
            voiceBusy, cameraLeads)
        // A dictated crossing has no marked end: stop treating it as one after leaving it behind.
        val entry = crossingEntry
        if (inCrossing && !crossingHasMarkedEnd && entry != null &&
            (RouteGeometry.distanceMeters(entry, position) > 30.0 || now - crossingEnteredAt > 90_000L)) {
            inCrossing = false
        }
        if (index >= locations.size) inCrossing = false
        return result.copy(inCrossing = inCrossing, crossingBearing = if (inCrossing) activeHeading else null)
    }

    private fun step(position: GeoCoordinate, heading: Float, accuracy: Float, timestamp: Long, now: Long,
                     headingReliable: Boolean, voiceBusy: Boolean, cameraLeads: Boolean): RecordedPlaybackUpdate {
        if (index >= locations.size) return RecordedPlaybackUpdate(index, arrived = true)
        val localized = localizedProgress
        // Con el localizador fiable, un GPS malo un rato no pausa la guía: los pasos mantienen la posición.
        val locationOk = localized != null ||
            NavigationProgressPolicy.isLocationReliable(timestamp, accuracy, now, maxAccuracyMeters = 12f)
        if (!locationOk || !headingReliable) {
            nearFixes = 0
            alignedSince = null
            val message = if (!warningSent) {
                warningSent = true
                "Guía en pausa. Espera una ubicación y brújula fiables."
            } else null
            return RecordedPlaybackUpdate(index, message, reliable = false)
        }
        warningSent = false
        val distance = RouteGeometry.distanceMeters(position, locations[index])
        val radius = minOf(accuracy.coerceIn(4f, 8f), instructions[index]?.arrivalRadiusMeters ?: 8f)
        if (localized != null) {
            progress = localized
            if (now - lastProgressStepMs >= 800L) {
                lastProgressStepMs = now
                val expected = expectedProgressAt(index)
                // Se da la instrucción al llegar a su punto de la ruta (2 m antes).
                val reached = if (expected != null) localized >= expected - CUE_LEAD_METERS
                    else distance <= radius
                nearFixes = if (reached) nearFixes + 1 else 0
            }
        } else if (timestamp != lastFixTimestamp) {
            val elapsed = if (lastFixTimestamp < 0) 0.0 else ((timestamp - lastFixTimestamp) / 1000.0).coerceIn(0.0, 5.0)
            if (index > 0 && geometry.isNotEmpty()) {
                val projection = RouteGeometry.project(position, geometry,
                    (progress - 8.0).coerceAtLeast(0.0), progress + elapsed * 2.5 + 8.0)
                if (projection != null && projection.distanceToRouteMeters <= 12.0) {
                    progress = maxOf(progress, projection.progressMeters)
                }
            }
            lastFixTimestamp = timestamp
            val expectedProgress = instructions[index]?.progressMeters
                ?: if (index == locations.lastIndex && geometry.isNotEmpty()) RouteGeometry.totalDistanceMeters(geometry) else null
            val onThisVisit = expectedProgress == null || abs(expectedProgress - progress) <= radius + 4.0
            nearFixes = if (distance <= radius && onThisVisit) nearFixes + 1 else 0
        }

        if (voiceBusy) return RecordedPlaybackUpdate(index,
            headingError = activeHeading?.let { RouteGeometry.signedHeadingError(heading, it) })

        if (turning) {
            val error = RouteGeometry.signedHeadingError(heading, activeHeading!!)
            if (abs(error) <= 15f) {
                if (alignedSince == null) alignedSince = now
                if (now - alignedSince!! >= 1500L) {
                    turning = false
                    index++
                    nearFixes = 0
                    return say("Giro completado. Mantén este rumbo.", now, error)
                }
            } else alignedSince = null
            return correction(error, now, turn = true)
        }

        if (nearFixes >= 2) {
            val cue = instructions[index]
            nearFixes = 0
            // A new instruction ends the previous heading lock, including notes and obstacles.
            activeHeading = cue?.targetBearing
            if (cue?.isTurn == true && activeHeading != null) {
                turning = true
                alignedSince = null
            } else index++
            inCrossing = cue?.isCrossing == true
            if (inCrossing) {
                crossingHasMarkedEnd = instructions[index]?.endsSection == true
                crossingEntry = position
                crossingEnteredAt = now
            }
            val text = cue?.text ?: if (index >= locations.size) "Has llegado al final de la ruta grabada."
                else "Inicio de la ruta grabada."
            return say(text, now).copy(arrived = index >= locations.size)
        }

        upcomingNotice(now)?.let { return it }

        val target = activeHeading
        if (target != null) {
            // The camera is in control of this crossing: report the error, say nothing.
            if (cameraLeads) return RecordedPlaybackUpdate(index,
                headingError = RouteGeometry.signedHeadingError(heading, target))
            val remaining = distanceToNext(distance)
            if (instructions[index]?.endsSection == true &&
                abs(RouteGeometry.signedHeadingError(heading, target)) <= 15f && now - lastVoiceTime >= 12_000L) {
                return say("Mantén el rumbo. Final marcado a unos ${remaining.roundToInt()} metros.", now,
                    RouteGeometry.signedHeadingError(heading, target))
            }
            // En tramos largos, cada 30 s se confirma que va bien: antes había minutos de silencio.
            if (abs(RouteGeometry.signedHeadingError(heading, target)) <= 15f && now - lastVoiceTime >= 30_000L) {
                return say("Vas bien. ${describeNext()} a unos ${remaining.roundToInt()} metros.", now,
                    RouteGeometry.signedHeadingError(heading, target))
            }
            return correction(RouteGeometry.signedHeadingError(heading, target), now)
        }
        if (now - lastVoiceTime >= 12_000L) {
            // Describe where the marker is, without telling the user to turn there yet.
            return say("${if (index == 0) "Inicio de ruta" else describeNext()} a unos ${distanceToNext(distance).roundToInt()} metros.", now)
        }
        return RecordedPlaybackUpdate(index)
    }

    private fun expectedProgressAt(i: Int): Double? = instructions[i]?.progressMeters
        ?: if (i == locations.lastIndex && routeLength > 0.0) routeLength else null

    /** Metros hasta la siguiente instrucción: sobre la ruta si está localizada, en línea recta si no. */
    private fun distanceToNext(straightLine: Double): Double {
        val localized = localizedProgress ?: return straightLine
        val expected = expectedProgressAt(index) ?: return straightLine
        return (expected - localized).coerceAtLeast(0.0)
    }

    private fun describeNext(): String {
        val cue = instructions[index]
        return when {
            index >= locations.lastIndex && cue == null -> "Final de la ruta"
            cue == null -> "Siguiente punto"
            cue.isCrossing -> "Paso de cebra"
            cue.isTurn -> "Giro"
            cue.endsSection -> "Final del tramo"
            else -> "Siguiente instrucción"
        }
    }

    /** "Atención: paso de cebra en 12 metros", una vez, antes de cada giro o paso de cebra. */
    private fun upcomingNotice(now: Long): RecordedPlaybackUpdate? {
        val localized = localizedProgress ?: return null
        if (upcomingAnnounced == index) return null
        val cue = instructions[index] ?: return null
        if (!cue.isCrossing && !cue.isTurn) return null
        val expected = cue.progressMeters ?: return null
        val ahead = expected - localized
        if (ahead > UPCOMING_METERS || ahead <= CUE_LEAD_METERS + 1.0) return null
        upcomingAnnounced = index
        return say("Atención: ${if (cue.isCrossing) "paso de cebra" else "giro"} en ${ahead.roundToInt()} metros.", now)
    }

    private fun correction(error: Float, now: Long, turn: Boolean = false): RecordedPlaybackUpdate {
        if (abs(error) > 15f && now - lastVoiceTime >= 5_000L) {
            val side = if (error > 0) "derecha" else "izquierda"
            val text = if (turn) "Gira a la $side unos ${abs(error).roundToInt()} grados más."
                else "Corrige a la $side unos ${abs(error).roundToInt()} grados para recuperar el rumbo grabado."
            return say(text, now, error)
        }
        return RecordedPlaybackUpdate(index, headingError = error)
    }

    private companion object {
        const val CUE_LEAD_METERS = 2.0
        const val UPCOMING_METERS = 15.0
    }

    private fun say(text: String, now: Long, error: Float? = null): RecordedPlaybackUpdate {
        lastVoiceTime = now
        lastText = text
        return RecordedPlaybackUpdate(index, text, error)
    }
}
