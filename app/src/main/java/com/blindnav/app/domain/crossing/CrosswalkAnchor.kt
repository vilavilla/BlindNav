package com.blindnav.app.domain.crossing

import kotlin.math.abs
import kotlin.math.sin

/**
 * Las dos líneas imaginarias del paso de cebra, ancladas al suelo como en realidad
 * aumentada: se actualizan cuando la cámara ve las franjas y se mantienen cuando no
 * (el giroscopio da el ángulo y lo andado mueve la posición lateral).
 *
 * Convenio: [angleDeg] > 0 si el eje queda a la derecha de la persona; [leftEdgeM] y
 * [rightEdgeM] son los metros hasta cada borde (negativo = ya fuera de las franjas).
 */
class CrosswalkAnchor(private val smoothing: Float = 0.5f, private val maxAgeMs: Long = 15_000L) {
    var angleDeg: Float? = null
        private set
    var leftEdgeM: Float? = null
        private set
    var rightEdgeM: Float? = null
        private set
    var lastSeenMs: Long = 0L
        private set

    val hasLines: Boolean get() = angleDeg != null && (leftEdgeM != null || rightEdgeM != null)

    fun reset() {
        angleDeg = null; leftEdgeM = null; rightEdgeM = null; lastSeenMs = 0L
    }

    /** Medida nueva de la cámara (solo con buena confianza). */
    fun observe(angle: Float, left: Float?, right: Float?, now: Long) {
        angleDeg = angle
        leftEdgeM = blend(leftEdgeM, left)
        rightEdgeM = blend(rightEdgeM, right)
        lastSeenMs = now
    }

    /**
     * Sin cámara: el ángulo viene del filtro (giroscopio) y, al andar [walkedMeters] con el
     * eje desviado, la persona se acerca a un borde y se aleja del otro.
     */
    fun propagate(fusedAngle: Float?, walkedMeters: Float, now: Long) {
        if (now - lastSeenMs > maxAgeMs) { reset(); return }
        val angle = fusedAngle ?: angleDeg ?: return
        angleDeg = angle
        if (walkedMeters <= 0f) return
        // Eje a la derecha (ángulo > 0) = la persona deriva hacia la izquierda.
        val drift = walkedMeters * sin(Math.toRadians(angle.toDouble())).toFloat()
        leftEdgeM = leftEdgeM?.minus(drift)
        rightEdgeM = rightEdgeM?.plus(drift)
    }

    private fun blend(old: Float?, new: Float?): Float? = when {
        new == null -> old
        old == null || abs(new - old) > 1.0f -> new
        else -> old + smoothing * (new - old)
    }
}
