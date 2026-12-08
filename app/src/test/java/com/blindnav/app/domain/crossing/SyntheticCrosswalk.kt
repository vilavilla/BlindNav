package com.blindnav.app.domain.crossing

import com.blindnav.app.domain.sensors.CameraPose
import kotlin.math.cos
import kotlin.math.sin

/** Dibuja un paso de cebra conocido tal y como lo vería la cámara, para las pruebas. */
object SyntheticCrosswalk {
    const val WIDTH = 240
    const val HEIGHT = 320
    const val CAMERA_HEIGHT = 1.30f
    val INTRINSICS = CameraIntrinsics.DEFAULT_PORTRAIT

    data class Scene(
        /** Ángulo real del eje del paso respecto a la persona (positivo = a su derecha). */
        val angleDeg: Float = 0f,
        /** Posición real de la persona respecto al centro (positivo = a la derecha). */
        val offsetM: Float = 0f,
        val firstStripeM: Float = 1.0f,
        val stripes: Int = 6,
        val widthM: Float = 3f,
        val stripeM: Float = 0.5f,
        val gapM: Float = 0.5f
    ) {
        fun isPaint(x: Float, y: Float): Boolean {
            val a = Math.toRadians(angleDeg.toDouble())
            val s = (x * sin(a) + y * cos(a)).toFloat()
            val t = (x * cos(a) - y * sin(a)).toFloat()
            if (kotlin.math.abs(t + offsetM) > widthM / 2f) return false
            val along = s - firstStripeM
            if (along < 0f) return false
            val period = stripeM + gapM
            val index = (along / period).toInt()
            return index < stripes && along - index * period <= stripeM
        }
    }

    fun pose(pitchDownDeg: Float = 35f, rollDeg: Float = 0f) = CameraPose(
        Math.toRadians(pitchDownDeg.toDouble()).toFloat(), Math.toRadians(rollDeg.toDouble()).toFloat(), 0f)

    fun mask(scene: Scene, pose: CameraPose = pose(), quality: Float = 1f): Segmentation {
        val projector = GroundProjector(INTRINSICS, pose, CAMERA_HEIGHT, WIDTH, HEIGHT)
        val classes = ByteArray(WIDTH * HEIGHT)
        for (v in 0 until HEIGHT) for (u in 0 until WIDTH) {
            val ground = projector.toGround(u + 0.5f, v + 0.5f) ?: continue
            if (scene.isPaint(ground[0], ground[1])) classes[v * WIDTH + u] = SegmentClass.STRIPE
        }
        return Segmentation(WIDTH, HEIGHT, classes, quality)
    }

    /** Imagen en gris: pintura clara, asfalto oscuro y un poco de ruido determinista. */
    fun frame(scene: Scene?, pose: CameraPose = pose(), paint: Int = 210, asphalt: Int = 70, now: Long = 0L): CameraFrame {
        val projector = GroundProjector(INTRINSICS, pose, CAMERA_HEIGHT, WIDTH, HEIGHT)
        val luma = ByteArray(WIDTH * HEIGHT)
        var seed = 12345
        for (v in 0 until HEIGHT) for (u in 0 until WIDTH) {
            seed = seed * 1103515245 + 12345
            val noise = ((seed ushr 16) and 0xF) - 8
            val ground = projector.toGround(u + 0.5f, v + 0.5f)
            val base = if (ground != null && scene != null && scene.isPaint(ground[0], ground[1])) paint else asphalt
            luma[v * WIDTH + u] = (base + noise).coerceIn(0, 255).toByte()
        }
        return CameraFrame(WIDTH, HEIGHT, luma, now)
    }
}
