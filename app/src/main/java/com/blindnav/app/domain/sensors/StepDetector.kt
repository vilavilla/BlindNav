package com.blindnav.app.domain.sensors

import kotlin.math.sqrt

/**
 * Contador de pasos a partir del acelerómetro (sin permisos especiales).
 *
 * Suaviza el módulo de la aceleración y cuenta un paso en cada pico claro por encima
 * de la media, con 0,3–1,5 s entre pasos (ritmo de una persona andando).
 */
class StepDetector(
    private val minIntervalMs: Long = 300L,
    private val maxIntervalMs: Long = 1_500L,
    private val threshold: Float = 1.0f
) {
    var steps = 0
        private set
    private var smooth = 9.81f
    private var mean = 9.81f
    private var rising = false
    private var peak = 0f
    private var lastStepMs = 0L
    private var armed = true

    /** @return true si esta muestra completa un paso */
    fun onAccelerometer(x: Float, y: Float, z: Float, timeMs: Long): Boolean =
        onMagnitude(sqrt(x * x + y * y + z * z), timeMs)

    fun onMagnitude(magnitude: Float, timeMs: Long): Boolean {
        smooth += 0.35f * (magnitude - smooth)
        mean += 0.02f * (magnitude - mean)
        val above = smooth - mean
        if (above < 0.2f) armed = true // ha pasado por un valle: listo para el siguiente paso
        var step = false
        if (above > peak) {
            peak = above
            rising = true
        } else if (rising && peak > threshold && peak - above > 0.3f) {
            val interval = timeMs - lastStepMs
            if (armed && interval >= minIntervalMs) {
                steps++
                step = true
                lastStepMs = timeMs
                armed = false
            }
            rising = false
            peak = above
        } else if (!rising) {
            peak = above
        }
        if (timeMs - lastStepMs > maxIntervalMs) armed = true
        return step
    }
}
