package com.blindnav.app.domain.crossing

import kotlin.math.tan

/**
 * Parámetros de la cámara normalizados por el tamaño de la imagen ENDEREZADA
 * (fx = focal / ancho, fy = focal / alto, centro en 0..1), para que sirvan a cualquier
 * resolución de análisis.
 */
data class CameraIntrinsics(
    val fxNorm: Float,
    val fyNorm: Float,
    val cxNorm: Float = 0.5f,
    val cyNorm: Float = 0.5f
) {
    companion object {
        fun fromFieldOfView(horizontalDeg: Float, verticalDeg: Float) = CameraIntrinsics(
            fxNorm = (0.5 / tan(Math.toRadians(horizontalDeg / 2.0))).toFloat(),
            fyNorm = (0.5 / tan(Math.toRadians(verticalDeg / 2.0))).toFloat())

        /** Cámara principal típica de un móvil en vertical cuando no se puede leer la real. */
        val DEFAULT_PORTRAIT = fromFieldOfView(horizontalDeg = 52f, verticalDeg = 66f)
    }
}

/**
 * Fotograma enderezado listo para analizar.
 *
 * @property luma brillo (0..255) por filas, ancho × alto
 * @property rgb muestreador opcional de color (0xRRGGBB) para modelos que lo necesiten;
 * recibe el tamaño de salida deseado
 */
class CameraFrame(
    val width: Int,
    val height: Int,
    val luma: ByteArray,
    val timestampMs: Long = 0L,
    val rgb: ((outWidth: Int, outHeight: Int) -> IntArray)? = null
) {
    init {
        require(luma.size >= width * height) { "Plano de brillo demasiado pequeño" }
    }
}

/** Clases que puede devolver un detector. El clásico solo distingue FRANJA de FONDO. */
object SegmentClass {
    const val BACKGROUND: Byte = 0
    const val STRIPE: Byte = 1       // franja_paso_cebra
    const val ROAD: Byte = 2         // calzada
    const val SIDEWALK: Byte = 3     // acera
    const val CURB: Byte = 4         // bordillo
    const val PEDESTRIAN_LIGHT: Byte = 5
    const val VEHICLE: Byte = 6
    val NAMES = listOf("fondo", "franja_paso_cebra", "calzada", "acera", "bordillo", "semaforo_peatones", "vehiculo")
}

/**
 * Resultado de un detector: una clase por píxel más la calidad de la imagen.
 *
 * @property imageQuality 0..1; por debajo de 0,5 no se deben dar indicaciones
 * @property qualityIssue "oscura", "borrosa"... o null si la imagen sirve
 */
class Segmentation(
    val width: Int,
    val height: Int,
    val classes: ByteArray,
    val imageQuality: Float,
    val qualityIssue: String? = null
) {
    fun isStripe(x: Int, y: Int): Boolean = classes[y * width + x] == SegmentClass.STRIPE
    fun classAt(x: Int, y: Int): Byte = classes[y * width + x]
}

/**
 * Detector de franjas intercambiable: el modelo de IA y el detector clásico de
 * respaldo cumplen la misma interfaz, así que se puede cambiar uno por otro sin tocar
 * la geometría ni los avisos.
 */
interface CrosswalkSegmenter {
    val name: String
    /** True si es un detector provisional sin validar en la calle. */
    val experimental: Boolean
    fun segment(frame: CameraFrame): Segmentation
    fun close() {}
}
