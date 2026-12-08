package com.blindnav.app.domain.source

import androidx.lifecycle.LifecycleOwner
import com.blindnav.app.domain.crossing.CameraIntrinsics
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.flow.Flow

/**
 * FrameProvider - Abstracción de fuente de frames
 *
 * Desacopla el origen de las imágenes (cámara del móvil hoy, gafas mañana) de todo lo
 * que las analiza: obstáculos, paso de cebra y caja negra.
 *
 * IMPLEMENTACIONES:
 * - LocalCameraSource: cámara trasera del dispositivo vía CameraX (la única cámara de la app)
 * - (Futuro) ExternalGlassesSource: gafas Bluetooth/WiFi
 */
interface FrameProvider {

    /** Flujo de frames para análisis. Si el consumidor va con retraso, se descartan. */
    val frameFlow: Flow<FrameData>

    /**
     * Inicia la captura de frames.
     * @param lifecycleOwner Owner del ciclo de vida para vinculación automática
     */
    fun start(lifecycleOwner: LifecycleOwner)

    /** Detiene la captura. Se puede volver a iniciar. */
    fun stop()

    /** Indica si la fuente está emitiendo frames. */
    fun isRunning(): Boolean
}

/**
 * Datos de un frame capturado.
 *
 * @property image Imagen en formato ML Kit InputImage (detector de obstáculos)
 * @property width Ancho de la imagen ya enderezada, en píxeles
 * @property height Alto de la imagen ya enderezada, en píxeles
 * @property timestamp Momento de captura (milisegundos de reloj)
 * @property nv21 Píxeles en NV21 tal como salen del sensor (sin girar): [sensorWidth] × [sensorHeight]
 * @property rotationDegrees Giro horario necesario para enderezar la imagen (0, 90, 180, 270)
 * @property deviceQuaternion Orientación del móvil (x, y, z, w) en el momento de la captura, o null sin IMU
 * @property intrinsics Parámetros de la cámara para la imagen enderezada
 */
class FrameData(
    val image: InputImage,
    val width: Int,
    val height: Int,
    val timestamp: Long = System.currentTimeMillis(),
    val nv21: ByteArray? = null,
    val sensorWidth: Int = width,
    val sensorHeight: Int = height,
    val rotationDegrees: Int = 0,
    val deviceQuaternion: FloatArray? = null,
    val intrinsics: CameraIntrinsics? = null
)
