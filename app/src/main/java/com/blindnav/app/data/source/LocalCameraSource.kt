package com.blindnav.app.data.source

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.blindnav.app.domain.crossing.CameraIntrinsics
import com.blindnav.app.domain.source.FrameData
import com.blindnav.app.domain.source.FrameProvider
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * LocalCameraSource - la única cámara de la app, detrás de FrameProvider.
 *
 * Captura la cámara trasera con CameraX (640×480, se queda solo con el fotograma más
 * reciente) y emite FrameData con los píxeles, el giro y la orientación del móvil en
 * el momento de la captura. La usan el detector de obstáculos, la alineación en el
 * paso de cebra, la pantalla de depuración y la caja negra.
 *
 * @param quaternionProvider orientación del móvil (IMU) para sellar cada fotograma
 */
class LocalCameraSource(
    private val context: Context,
    private val quaternionProvider: (() -> FloatArray?)? = null
) : FrameProvider {

    private val _frameFlow = MutableSharedFlow<FrameData>(
        replay = 0, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val frameFlow: Flow<FrameData> = _frameFlow.asSharedFlow()

    /** Vista opcional para enseñar la imagen (protección de obstáculos, depuración). */
    var previewView: PreviewView? = null

    /** Tiempo mínimo entre fotogramas emitidos: no se convierten imágenes que nadie va a usar. */
    @Volatile var minFrameIntervalMs = 0L

    /** Parámetros reales de la lente si el móvil los declara; si no, los típicos. */
    @Volatile var intrinsics: CameraIntrinsics = CameraIntrinsics.DEFAULT_PORTRAIT
        private set
    @Volatile var intrinsicsFromDevice = false
        private set

    /** Aviso si la cámara no se puede abrir. Se llama en el hilo principal. */
    var onError: ((String) -> Unit)? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundUseCases: List<UseCase> = emptyList()
    private var camera: Camera? = null
    @Volatile private var active = false
    private var wanted = false
    private var boundOwner: LifecycleOwner? = null
    private var lastEmitMs = 0L
    private var analysisExecutor: ExecutorService? = null

    override fun start(lifecycleOwner: LifecycleOwner) {
        wanted = true
        boundOwner = lifecycleOwner
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                cameraProvider = future.get()
                if (wanted) bind(lifecycleOwner)
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo obtener la cámara", e)
                onError?.invoke(e.message ?: "No se pudo abrir la cámara")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    override fun stop() {
        wanted = false
        active = false
        try {
            if (boundUseCases.isNotEmpty()) cameraProvider?.unbind(*boundUseCases.toTypedArray())
        } catch (e: Exception) {
            Log.w(TAG, "Error al soltar la cámara", e)
        }
        boundUseCases = emptyList()
        camera = null
    }

    /**
     * Muestra (o deja de mostrar) la imagen en una vista sin parar el análisis. Llamar en
     * el hilo principal.
     */
    fun updatePreview(view: PreviewView?) {
        if (previewView === view) return
        previewView = view
        val owner = boundOwner
        if (active && owner != null) bind(owner)
    }

    /** Liberación definitiva. */
    fun release() {
        stop()
        analysisExecutor?.shutdown()
        analysisExecutor = null
    }

    override fun isRunning(): Boolean = active

    @SuppressLint("UnsafeOptInUsageError")
    private fun bind(lifecycleOwner: LifecycleOwner) {
        val provider = cameraProvider ?: return
        if (boundUseCases.isNotEmpty()) provider.unbind(*boundUseCases.toTypedArray())
        val executor = analysisExecutor ?: Executors.newSingleThreadExecutor().also { analysisExecutor = it }

        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(Size(640, 480))
            // Si el análisis va con retraso se descartan fotogramas: nunca se hace cola.
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
            .also { it.setAnalyzer(executor, ::onImage) }
        val useCases = ArrayList<UseCase>()
        previewView?.let { view ->
            useCases += Preview.Builder().setTargetResolution(Size(640, 480)).build()
                .also { it.setSurfaceProvider(view.surfaceProvider) }
        }
        useCases += analysis

        try {
            val bound = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA,
                *useCases.toTypedArray())
            camera = bound
            boundUseCases = useCases
            active = true
            readIntrinsics(bound)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo abrir la cámara", e)
            active = false
            boundUseCases = emptyList()
            onError?.invoke(e.message ?: "No se pudo abrir la cámara")
        }
    }

    /** Focal y tamaño del sensor (Camera2) → campo de visión de la imagen enderezada. */
    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    private fun readIntrinsics(camera: Camera) {
        try {
            val info = Camera2CameraInfo.from(camera.cameraInfo)
            val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull() ?: return
            val sensor = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return
            if (focal <= 0f || sensor.width <= 0f || sensor.height <= 0f) return
            // El análisis es 4:3. Si el sensor tiene otra proporción, se recorta un lado.
            val streamAspect = 4f / 3f
            val sensorAspect = sensor.width / sensor.height
            val usedLong = if (sensorAspect > streamAspect) sensor.height * streamAspect else sensor.width
            val usedShort = if (sensorAspect > streamAspect) sensor.height else sensor.width / streamAspect
            // Imagen enderezada en vertical: el ancho es el lado corto del sensor.
            intrinsics = CameraIntrinsics(fxNorm = focal / usedShort, fyNorm = focal / usedLong)
            intrinsicsFromDevice = true
        } catch (e: Exception) {
            Log.w(TAG, "Sin parámetros de la lente; se usan los típicos", e)
        }
    }

    private fun onImage(imageProxy: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            if (!active || now - lastEmitMs < minFrameIntervalMs || imageProxy.format != ImageFormat.YUV_420_888) return
            lastEmitMs = now
            // La orientación se lee antes de copiar la imagen para que corresponda a la captura.
            val quaternion = quaternionProvider?.invoke()
            val rotation = imageProxy.imageInfo.rotationDegrees
            val width = imageProxy.width
            val height = imageProxy.height
            // Se copian los planos antes de cerrar el ImageProxy: su memoria se reutiliza.
            val bytes = toNv21(imageProxy)
            val quarter = rotation % 180 != 0
            val upright = intrinsics.let { if (quarter) it else CameraIntrinsics(it.fyNorm, it.fxNorm, it.cyNorm, it.cxNorm) }
            _frameFlow.tryEmit(FrameData(
                image = InputImage.fromByteArray(bytes, width, height, rotation, InputImage.IMAGE_FORMAT_NV21),
                width = if (quarter) height else width,
                height = if (quarter) width else height,
                timestamp = now,
                nv21 = bytes,
                sensorWidth = width,
                sensorHeight = height,
                rotationDegrees = rotation,
                deviceQuaternion = quaternion,
                intrinsics = upright))
        } catch (e: Exception) {
            Log.e(TAG, "Fotograma descartado", e)
        } finally {
            // CRÍTICO: siempre cerrar el proxy o la cámara se detiene.
            imageProxy.close()
        }
    }

    private fun toNv21(image: ImageProxy): ByteArray {
        val width = image.width
        val height = image.height
        val output = ByteArray(width * height * 3 / 2)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer.duplicate()
        if (yPlane.pixelStride == 1) {
            for (row in 0 until height) {
                yBuffer.position(row * yPlane.rowStride)
                yBuffer.get(output, row * width, width)
            }
        } else {
            for (row in 0 until height) for (column in 0 until width) {
                output[row * width + column] = yBuffer.get(row * yPlane.rowStride + column * yPlane.pixelStride)
            }
        }

        val uBuffer = uPlane.buffer.duplicate()
        val vBuffer = vPlane.buffer.duplicate()
        var offset = width * height
        for (row in 0 until height / 2) {
            for (column in 0 until width / 2) {
                output[offset++] = vBuffer.get(row * vPlane.rowStride + column * vPlane.pixelStride)
                output[offset++] = uBuffer.get(row * uPlane.rowStride + column * uPlane.pixelStride)
            }
        }
        return output
    }

    private companion object {
        const val TAG = "LocalCameraSource"
    }
}

/**
 * Ciclo de vida propio para la cámara de un recorrido: sigue activo aunque la pantalla
 * se apague o la actividad pase a segundo plano (lo mantiene vivo el servicio en primer plano).
 */
class SessionLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    fun start() { registry.currentState = Lifecycle.State.RESUMED }
    fun stop() { if (registry.currentState != Lifecycle.State.INITIALIZED) registry.currentState = Lifecycle.State.CREATED }
    fun destroy() { if (registry.currentState != Lifecycle.State.INITIALIZED) registry.currentState = Lifecycle.State.DESTROYED }
}
