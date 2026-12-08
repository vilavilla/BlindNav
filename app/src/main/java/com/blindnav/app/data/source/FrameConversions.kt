package com.blindnav.app.data.source

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import com.blindnav.app.domain.crossing.CameraFrame
import com.blindnav.app.domain.source.FrameData
import java.io.ByteArrayOutputStream

/** Conversión de los píxeles del sensor (NV21 sin girar) a lo que necesita cada consumidor. */
object FrameConversions {

    /** Coordenadas del sensor que corresponden al píxel (x, y) de la imagen enderezada. */
    private inline fun <T> sensorPoint(x: Int, y: Int, w: Int, h: Int, rotation: Int, block: (Int, Int) -> T): T =
        when (rotation) {
            90 -> block(y, h - 1 - x)
            180 -> block(w - 1 - x, h - 1 - y)
            270 -> block(w - 1 - y, x)
            else -> block(x, y)
        }

    /**
     * Imagen de brillo enderezada y reducida para el análisis del paso de cebra.
     * @param factor reducción entera (2 → 640×480 pasa a 240×320 en vertical)
     */
    fun toCameraFrame(frame: FrameData, factor: Int = 2): CameraFrame? {
        val nv21 = frame.nv21 ?: return null
        val w = frame.sensorWidth
        val h = frame.sensorHeight
        val rotation = ((frame.rotationDegrees % 360) + 360) % 360
        val quarter = rotation == 90 || rotation == 270
        val outW = (if (quarter) h else w) / factor
        val outH = (if (quarter) w else h) / factor
        val luma = ByteArray(outW * outH)
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                luma[y * outW + x] = sensorPoint(x * factor, y * factor, w, h, rotation) { sx, sy -> nv21[sy * w + sx] }
            }
        }
        return CameraFrame(outW, outH, luma, frame.timestamp) { rgbW, rgbH -> sampleRgb(nv21, w, h, rotation, rgbW, rgbH) }
    }

    /** Color (0xRRGGBB) de la imagen enderezada remuestreada a [outW] × [outH]. */
    fun sampleRgb(nv21: ByteArray, w: Int, h: Int, rotation: Int, outW: Int, outH: Int): IntArray {
        val quarter = rotation == 90 || rotation == 270
        val uprightW = if (quarter) h else w
        val uprightH = if (quarter) w else h
        val out = IntArray(outW * outH)
        val chroma = w * h
        for (y in 0 until outH) {
            val uy = y * uprightH / outH
            for (x in 0 until outW) {
                val ux = x * uprightW / outW
                out[y * outW + x] = sensorPoint(ux, uy, w, h, rotation) { sx, sy ->
                    val luma = nv21[sy * w + sx].toInt() and 0xFF
                    val index = chroma + (sy / 2) * w + (sx / 2) * 2
                    val v = (nv21[index].toInt() and 0xFF) - 128
                    val u = (nv21[index + 1].toInt() and 0xFF) - 128
                    val r = (luma + 1.402f * v).toInt().coerceIn(0, 255)
                    val g = (luma - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
                    val b = (luma + 1.772f * u).toInt().coerceIn(0, 255)
                    (r shl 16) or (g shl 8) or b
                }
            }
        }
        return out
    }

    /** JPEG del fotograma tal como sale del sensor (el giro se guarda aparte en la caja negra). */
    fun toJpeg(frame: FrameData, quality: Int = 65): ByteArray? {
        val nv21 = frame.nv21 ?: return null
        return try {
            val out = ByteArrayOutputStream(48 * 1024)
            YuvImage(nv21, ImageFormat.NV21, frame.sensorWidth, frame.sensorHeight, null)
                .compressToJpeg(Rect(0, 0, frame.sensorWidth, frame.sensorHeight), quality, out)
            out.toByteArray()
        } catch (e: Exception) {
            null
        }
    }
}
