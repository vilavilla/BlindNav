package com.blindnav.app.domain.crossing

/**
 * Filtro de Kalman de un estado: el ángulo entre hacia dónde mira la persona y el eje
 * del paso (positivo = el eje queda a su derecha).
 *
 * - El giroscopio mantiene el ángulo entre fotogramas y cuando la cámara pierde las
 *   franjas (por ejemplo, a mitad del paso).
 * - La cámara lo corrige cuando ve franjas con buena confianza.
 * - La brújula lo corrige con poco peso, solo si es fiable y hay un rumbo grabado.
 */
class CrossingHeadingFilter(
    private val gyroDriftDegPerSec: Float = 1.5f,
    private val cameraNoiseDeg: Float = 3f,
    private val compassNoiseDeg: Float = 15f,
    private val minCameraConfidence: Float = 0.5f,
    private val cameraTimeoutMs: Long = 3_000L
) {
    enum class Source { NONE, CAMERA, GYRO, COMPASS, LOST }

    var angleDeg: Float? = null
        private set
    private var variance = 0f
    private var lastCameraMs = Long.MIN_VALUE
    private var lastUpdateMs = Long.MIN_VALUE

    fun reset() {
        angleDeg = null
        variance = 0f
        lastCameraMs = Long.MIN_VALUE
        lastUpdateMs = Long.MIN_VALUE
    }

    /** @param clockwiseYawDeg cuánto ha girado la persona a la derecha desde la última llamada */
    fun predict(clockwiseYawDeg: Float, now: Long) {
        val current = angleDeg
        if (current != null && lastUpdateMs != Long.MIN_VALUE) {
            val dt = ((now - lastUpdateMs) / 1000f).coerceIn(0f, 5f)
            // Si la persona gira a la derecha, el eje le queda más a la izquierda.
            angleDeg = wrap(current - clockwiseYawDeg)
            // Paseo aleatorio: la incertidumbre del giroscopio crece con el tiempo.
            variance += gyroDriftDegPerSec * gyroDriftDegPerSec * dt
        }
        lastUpdateMs = now
    }

    /** @return true si la medida se ha usado */
    fun updateCamera(measuredDeg: Float, confidence: Float, now: Long): Boolean {
        if (confidence < minCameraConfidence) return false
        // El eje se mide salvo 180°: se elige el equivalente más cercano al estado.
        var measured = measuredDeg
        angleDeg?.let { current ->
            while (measured - current > 90f) measured -= 180f
            while (measured - current < -90f) measured += 180f
        }
        val noise = cameraNoiseDeg / confidence
        correct(measured, noise * noise)
        lastCameraMs = now
        return true
    }

    /** @param errorDeg rumbo grabado menos rumbo actual (positivo = girar a la derecha) */
    fun updateCompass(errorDeg: Float) = correct(errorDeg, compassNoiseDeg * compassNoiseDeg)

    private fun correct(measured: Float, noiseVariance: Float) {
        val current = angleDeg
        if (current == null) {
            angleDeg = wrap(measured)
            variance = noiseVariance
            return
        }
        val gain = variance / (variance + noiseVariance)
        angleDeg = wrap(current + gain * wrap(measured - current))
        variance *= (1f - gain)
    }

    fun millisSinceCamera(now: Long): Long =
        if (lastCameraMs == Long.MIN_VALUE) Long.MAX_VALUE else now - lastCameraMs

    /** De dónde sale ahora mismo el ángulo; LOST = no hay nada fiable que decir. */
    fun source(now: Long, compassReliable: Boolean): Source {
        val sinceCamera = millisSinceCamera(now)
        return when {
            sinceCamera <= 400L -> Source.CAMERA
            sinceCamera <= cameraTimeoutMs && angleDeg != null -> Source.GYRO
            compassReliable && angleDeg != null -> Source.COMPASS
            lastCameraMs == Long.MIN_VALUE && compassReliable -> Source.NONE
            else -> Source.LOST
        }
    }

    private fun wrap(value: Float): Float {
        var v = value
        while (v > 180f) v -= 360f
        while (v < -180f) v += 360f
        return v
    }
}
