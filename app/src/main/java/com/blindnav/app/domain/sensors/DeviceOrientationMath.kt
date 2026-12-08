package com.blindnav.app.domain.sensors

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Orientación de la cámara trasera respecto al suelo.
 *
 * @property pitchDownRad inclinación hacia el suelo (0 = mira al horizonte, π/2 = mira al suelo)
 * @property rollRad giro de la imagen alrededor del eje óptico
 * @property headingDeg rumbo hacia el que mira la cámara (0..360, 0 = norte)
 */
data class CameraPose(val pitchDownRad: Float, val rollRad: Float, val headingDeg: Float)

/**
 * Matemática pura sobre el vector de rotación de Android (x, y, z, w).
 * La matriz R (3x3 por filas) lleva coordenadas del móvil a coordenadas del mundo
 * (X este, Y norte, Z arriba), igual que SensorManager.getRotationMatrixFromVector.
 */
object DeviceOrientationMath {

    fun rotationMatrix(q: FloatArray): FloatArray {
        val x = q[0]; val y = q[1]; val z = q[2]
        val w = if (q.size >= 4) q[3] else sqrt((1f - x * x - y * y - z * z).coerceAtLeast(0f))
        return floatArrayOf(
            1 - 2 * y * y - 2 * z * z, 2 * x * y - 2 * z * w, 2 * x * z + 2 * y * w,
            2 * x * y + 2 * z * w, 1 - 2 * x * x - 2 * z * z, 2 * y * z - 2 * x * w,
            2 * x * z - 2 * y * w, 2 * y * z + 2 * x * w, 1 - 2 * x * x - 2 * y * y)
    }

    /**
     * Rumbo "hacia delante" del móvil, válido tanto tumbado en la mano como vertical en
     * un arnés de pecho.
     *
     * Tumbado, "delante" es el borde superior del móvil (lo que da getOrientation).
     * Vertical, ese eje apunta al cielo y su rumbo no significa nada: entonces
     * "delante" es hacia donde mira la cámara trasera.
     */
    fun headingDegrees(r: FloatArray): Float {
        val topUp = r[7] // componente vertical del borde superior
        val radians = if (abs(topUp) < 0.7071f) atan2(r[1], r[4]) else atan2(-r[2], -r[5])
        return ((Math.toDegrees(radians.toDouble()) + 360.0) % 360.0).toFloat()
    }

    /** Postura de la cámara trasera con la imagen ya enderezada (arriba = borde superior del móvil). */
    fun cameraPose(r: FloatArray): CameraPose {
        // Eje óptico de la cámara trasera = -Z del móvil, en coordenadas del mundo.
        val fx = -r[2]; val fy = -r[5]; val fz = -r[8]
        val pitchDown = asin((-fz).coerceIn(-1f, 1f))
        val horizontal = sqrt(fx * fx + fy * fy)
        val heading = ((Math.toDegrees(atan2(fx, fy).toDouble()) + 360.0) % 360.0).toFloat()
        if (horizontal < 1e-3f) return CameraPose(pitchDown, 0f, heading)
        // Derecha ideal (horizontal) y abajo ideal de la imagen para esa dirección de mirada.
        val rx = fy / horizontal; val ry = -fx / horizontal // f × Z, normalizado
        val dx = fy * 0f - fz * ry; val dy = fz * rx - fx * 0f; val dz = fx * ry - fy * rx // f × r0
        // Derecha real de la imagen = +X del móvil.
        val ax = r[0]; val ay = r[3]; val az = r[6]
        val roll = atan2(ax * dx + ay * dy + az * dz, ax * rx + ay * ry)
        return CameraPose(pitchDown, roll, heading)
    }

    /**
     * Velocidad de giro alrededor de la vertical, en grados por segundo y positiva en
     * sentido horario visto desde arriba (hacia la derecha), a partir del giroscopio.
     */
    fun clockwiseYawRateDegPerSec(r: FloatArray, gyro: FloatArray): Float {
        // La fila 3 de R es la vertical del mundo expresada en ejes del móvil.
        val aboutUp = gyro[0] * r[6] + gyro[1] * r[7] + gyro[2] * r[8]
        return (-Math.toDegrees(aboutUp.toDouble())).toFloat()
    }
}
