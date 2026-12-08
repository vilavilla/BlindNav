package com.blindnav.app.domain.crossing

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * ⚠️ EXPERIMENTAL — detector clásico de respaldo, sin IA.
 *
 * Marca como franja los píxeles claramente más brillantes que su entorno (umbral de
 * brillo adaptativo). No distingue pintura blanca de otras superficies claras: la
 * comprobación de que son franjas paralelas y regulares la hace después
 * CrosswalkGeometry sobre el plano del suelo, y si no lo son la confianza cae a cero.
 *
 * Existe para poder probar el resto del sistema mientras no haya un modelo entrenado.
 * No está validado en la calle.
 */
class ClassicStripeSegmenter(
    private val minMeanLuma: Float = 40f,
    private val minSharpness: Float = 2.2f
) : CrosswalkSegmenter {

    override val name = "clasico-umbral-adaptativo"
    override val experimental = true

    /** Calidad de imagen (0..1) y motivo si no sirve; la reutilizan otros detectores. */
    fun assessQuality(frame: CameraFrame): Pair<Float, String?> {
        val w = frame.width
        val h = frame.height
        var total = 0L
        var gradient = 0L
        for (y in 0 until h) for (x in 0 until w) {
            val v = frame.luma[y * w + x].toInt() and 0xFF
            total += v
            if (x > 0) gradient += abs(v - (frame.luma[y * w + x - 1].toInt() and 0xFF))
            if (y > 0) gradient += abs(v - (frame.luma[(y - 1) * w + x].toInt() and 0xFF))
        }
        val meanLuma = total / (w * h).toFloat()
        val sharpness = gradient / (2f * w * h)
        val issue = when {
            meanLuma < minMeanLuma -> "oscura"
            sharpness < minSharpness -> "borrosa"
            else -> null
        }
        return min(((meanLuma - minMeanLuma * 0.5f) / minMeanLuma).coerceIn(0f, 1f),
            ((sharpness - minSharpness * 0.5f) / minSharpness).coerceIn(0f, 1f)) to issue
    }

    override fun segment(frame: CameraFrame): Segmentation {
        val w = frame.width
        val h = frame.height
        val luma = frame.luma

        // Imagen integral para medias locales en tiempo constante.
        val integral = LongArray((w + 1) * (h + 1))
        var total = 0L
        var gradient = 0L
        for (y in 0 until h) {
            var rowSum = 0L
            for (x in 0 until w) {
                val v = luma[y * w + x].toInt() and 0xFF
                rowSum += v
                integral[(y + 1) * (w + 1) + x + 1] = integral[y * (w + 1) + x + 1] + rowSum
                if (x > 0) gradient += abs(v - (luma[y * w + x - 1].toInt() and 0xFF))
                if (y > 0) gradient += abs(v - (luma[(y - 1) * w + x].toInt() and 0xFF))
            }
            total += rowSum
        }
        val pixels = (w * h).toFloat()
        val meanLuma = total / pixels
        val sharpness = gradient / (2f * pixels)

        val issue = when {
            meanLuma < minMeanLuma -> "oscura"
            sharpness < minSharpness -> "borrosa"
            else -> null
        }
        val quality = min(
            ((meanLuma - minMeanLuma * 0.5f) / minMeanLuma).coerceIn(0f, 1f),
            ((sharpness - minSharpness * 0.5f) / minSharpness).coerceIn(0f, 1f))

        val classes = ByteArray(w * h)
        if (issue == null) {
            // La ventana debe abarcar al menos una franja y un hueco para que la media
            // local quede entre el blanco de la pintura y el gris del asfalto.
            // Las franjas cercanas ocupan mucha imagen por la perspectiva: ventana grande.
            val halfX = max(8, w / 2)
            val halfY = max(8, h / 3)
            for (y in 0 until h) {
                val y0 = max(0, y - halfY)
                val y1 = min(h, y + halfY + 1)
                for (x in 0 until w) {
                    val x0 = max(0, x - halfX)
                    val x1 = min(w, x + halfX + 1)
                    val sum = integral[y1 * (w + 1) + x1] - integral[y0 * (w + 1) + x1] -
                        integral[y1 * (w + 1) + x0] + integral[y0 * (w + 1) + x0]
                    val localMean = sum.toFloat() / ((y1 - y0) * (x1 - x0))
                    val v = luma[y * w + x].toInt() and 0xFF
                    if (v > localMean + max(14f, 0.15f * localMean)) classes[y * w + x] = SegmentClass.STRIPE
                }
            }
        }
        return Segmentation(w, h, classes, quality, issue)
    }
}
