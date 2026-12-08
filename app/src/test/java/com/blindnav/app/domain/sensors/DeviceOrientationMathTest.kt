package com.blindnav.app.domain.sensors

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class DeviceOrientationMathTest {
    /** Cuaternión de una rotación de [deg] grados alrededor de un eje unitario. */
    private fun axisAngle(x: Float, y: Float, z: Float, deg: Float): FloatArray {
        val half = Math.toRadians(deg / 2.0)
        val s = sin(half).toFloat()
        return floatArrayOf(x * s, y * s, z * s, cos(half).toFloat())
    }

    /** Producto de cuaterniones (x, y, z, w): primero se aplica b y luego a. */
    private fun mul(a: FloatArray, b: FloatArray) = floatArrayOf(
        a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
        a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
        a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
        a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2])

    private fun headingOf(q: FloatArray) = DeviceOrientationMath.headingDegrees(DeviceOrientationMath.rotationMatrix(q))
    private fun poseOf(q: FloatArray) = DeviceOrientationMath.cameraPose(DeviceOrientationMath.rotationMatrix(q))

    /** Rumbo [heading] (horario desde el norte) = giro de -heading alrededor de la vertical. */
    private fun yaw(heading: Float) = axisAngle(0f, 0f, 1f, -heading)
    /** Levantar el borde superior del móvil [deg] grados (0 tumbado, 90 vertical). */
    private fun tiltUp(deg: Float) = axisAngle(1f, 0f, 0f, deg)

    @Test fun `flat phone heading is where its top edge points`() {
        assertEquals(0f, headingOf(floatArrayOf(0f, 0f, 0f, 1f)), 0.1f)
        assertEquals(90f, headingOf(yaw(90f)), 0.1f)
        assertEquals(250f, headingOf(mul(yaw(250f), tiltUp(20f))), 0.1f)
    }

    @Test fun `upright phone on a chest harness uses the camera direction`() {
        // Vertical, pantalla hacia la persona: la cámara trasera mira hacia delante.
        assertEquals(0f, headingOf(tiltUp(90f)) % 360f, 0.5f)
        assertEquals(135f, headingOf(mul(yaw(135f), tiltUp(90f))), 0.5f)
        // Inclinado hacia el suelo 30° como en un arnés: el rumbo no cambia.
        assertEquals(135f, headingOf(mul(yaw(135f), tiltUp(60f))), 0.5f)
        assertEquals(135f, headingOf(mul(yaw(135f), tiltUp(100f))), 0.5f)
    }

    @Test fun `heading is continuous across the flat to upright switch`() {
        val before = headingOf(mul(yaw(70f), tiltUp(44f)))
        val after = headingOf(mul(yaw(70f), tiltUp(46f)))
        assertEquals(before, after, 0.5f)
    }

    @Test fun `camera pitch and roll come from the phone attitude`() {
        val upright = poseOf(mul(yaw(200f), tiltUp(90f)))
        assertEquals(0.0, Math.toDegrees(upright.pitchDownRad.toDouble()), 0.5)
        assertEquals(0.0, Math.toDegrees(upright.rollRad.toDouble()), 0.5)
        assertEquals(200f, upright.headingDeg, 0.5f)
        val harness = poseOf(mul(yaw(200f), tiltUp(55f)))
        assertEquals(35.0, Math.toDegrees(harness.pitchDownRad.toDouble()), 0.5)
        assertEquals(0.0, Math.toDegrees(harness.rollRad.toDouble()), 0.5)
        // Móvil torcido 8° alrededor del eje de la cámara.
        val rolled = poseOf(mul(mul(yaw(200f), tiltUp(55f)), axisAngle(0f, 0f, 1f, 8f)))
        assertEquals(35.0, Math.toDegrees(rolled.pitchDownRad.toDouble()), 0.5)
        assertEquals(8.0, kotlin.math.abs(Math.toDegrees(rolled.rollRad.toDouble())), 0.5)
    }

    @Test fun `turning right is a positive clockwise yaw rate in any attitude`() {
        // Girar a la derecha = rotación negativa alrededor de la vertical del mundo.
        val rate = Math.toRadians(-30.0).toFloat()
        val flat = DeviceOrientationMath.rotationMatrix(yaw(40f))
        assertEquals(30f, DeviceOrientationMath.clockwiseYawRateDegPerSec(flat, floatArrayOf(0f, 0f, rate)), 0.1f)
        // Vertical: la vertical del mundo es el eje Y del móvil.
        val upright = DeviceOrientationMath.rotationMatrix(mul(yaw(40f), tiltUp(90f)))
        assertEquals(30f, DeviceOrientationMath.clockwiseYawRateDegPerSec(upright, floatArrayOf(0f, rate, 0f)), 0.1f)
    }
}
