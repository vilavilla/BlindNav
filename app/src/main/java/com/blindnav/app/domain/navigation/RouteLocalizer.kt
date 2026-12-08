package com.blindnav.app.domain.navigation

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Sabe en qué punto de una ruta grabada está la persona, como un robot aspirador que
 * conoce su mapa:
 *
 * - Cada paso (acelerómetro) la hace avanzar sobre la ruta lo que mide un paso,
 *   proyectado según hacia dónde camina respecto al trazado.
 * - Cada posición GPS buena corrige el avance (filtro de Kalman de un estado), sin
 *   dejar que un salto del GPS la lleve a otra parte de la ruta.
 * - Sin GPS un rato (soportales, edificios altos) sigue avanzando con los pasos.
 *
 * El trazado grabado ES el mapa: no hace falta que el mapa de calles sea bueno.
 */
class RouteLocalizer(
    private val route: List<GeoCoordinate>,
    strideMeters: Float = DEFAULT_STRIDE_M
) {
    val lengthMeters = RouteGeometry.totalDistanceMeters(route)
    var progressMeters = 0.0
        private set
    /** Incertidumbre del avance (1 sigma, metros). */
    var sigmaMeters = 50.0
        private set
    /** Distancia del último GPS bueno a la ruta, o null si no hay. */
    var distanceToRouteMeters: Double? = null
        private set
    var strideMeters = strideMeters.toDouble()
        private set
    private var initialized = false
    private var lastGpsMs = 0L
    private var stepsSinceGps = 0
    private var progressAtLastGoodGps: Double? = null

    /** Está localizada con suficiente seguridad para dar instrucciones por distancia. */
    val isReliable: Boolean get() = initialized && sigmaMeters <= MAX_RELIABLE_SIGMA

    /**
     * Pasos nuevos. [headingDeg] = hacia dónde camina; si la brújula no es fiable se supone
     * que avanza en el sentido de la ruta.
     */
    fun onSteps(count: Int, headingDeg: Float?, headingReliable: Boolean) {
        if (count <= 0 || !initialized) return
        val routeBearing = RouteGeometry.bearingAtProgress(route, progressMeters)
        val along = if (headingReliable && headingDeg != null && routeBearing != null) {
            // Si camina en otra dirección, avanza menos sobre la ruta (nunca hacia atrás por un paso).
            cos(Math.toRadians(RouteGeometry.signedHeadingError(headingDeg, routeBearing).toDouble()))
                .coerceIn(0.0, 1.0)
        } else 1.0
        val ds = count * strideMeters * along
        progressMeters = (progressMeters + ds).coerceIn(0.0, lengthMeters)
        // El error del largo del paso se acumula (no se compensa): ~10 % de lo andado.
        sigmaMeters += 0.1 * count * strideMeters
        stepsSinceGps += count
    }

    /**
     * Posición GPS. Solo se usa si es fresca y precisa; se busca su punto de la ruta cerca de
     * donde ya se cree que está, para que en una ruta que pasa dos veces por el mismo sitio no
     * salte al otro tramo.
     */
    fun onGps(position: GeoCoordinate, accuracyMeters: Float, timestampMs: Long) {
        if (accuracyMeters !in 0f..MAX_GPS_ACCURACY || timestampMs == lastGpsMs) return
        lastGpsMs = timestampMs
        val window = if (!initialized) Double.MAX_VALUE else max(15.0, 3 * sigmaMeters)
        val projection = RouteGeometry.project(position, route,
            (progressMeters - window).coerceAtLeast(0.0),
            if (window == Double.MAX_VALUE) Double.MAX_VALUE else progressMeters + window) ?: return
        distanceToRouteMeters = projection.distanceToRouteMeters
        if (projection.distanceToRouteMeters > MAX_LATERAL_FOR_UPDATE) return // fuera de la ruta: no corrige
        val r = max(accuracyMeters.toDouble(), 3.0)
        if (!initialized) {
            progressMeters = projection.progressMeters
            sigmaMeters = r
            initialized = true
        } else {
            val innovation = projection.progressMeters - progressMeters
            // Un salto de muchas sigmas es un fallo del GPS, no un movimiento.
            if (abs(innovation) > 4 * sqrt(sigmaMeters * sigmaMeters + r * r) && sigmaMeters < 15.0) return
            val gain = sigmaMeters * sigmaMeters / (sigmaMeters * sigmaMeters + r * r)
            progressMeters = (progressMeters + gain * innovation).coerceIn(0.0, lengthMeters)
            sigmaMeters = sqrt((1 - gain) * sigmaMeters * sigmaMeters)
        }
        calibrateStride(accuracyMeters)
    }

    /** Ajusta lo que mide un paso comparando el avance del GPS con los pasos contados. */
    private fun calibrateStride(accuracyMeters: Float) {
        val before = progressAtLastGoodGps
        if (accuracyMeters <= 5f) {
            if (before != null && stepsSinceGps >= 15) {
                val measured = (progressMeters - before) / stepsSinceGps
                if (measured in 0.45..0.95) strideMeters += 0.2 * (measured - strideMeters)
                progressAtLastGoodGps = progressMeters
                stepsSinceGps = 0
            } else if (before == null) {
                progressAtLastGoodGps = progressMeters
                stepsSinceGps = 0
            }
        }
    }

    fun remainingMeters(): Double = lengthMeters - progressMeters

    companion object {
        const val DEFAULT_STRIDE_M = 0.7f
        const val MAX_GPS_ACCURACY = 15f
        const val MAX_LATERAL_FOR_UPDATE = 20.0
        const val MAX_RELIABLE_SIGMA = 8.0
    }
}
