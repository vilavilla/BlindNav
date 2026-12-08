package com.blindnav.app.ui.crossing

import android.content.Context
import android.util.Log
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import com.blindnav.app.data.crossing.CameraCrossingAnalyzer
import com.blindnav.app.data.crossing.CrosswalkSegmenterFactory
import com.blindnav.app.data.logging.BlackBox
import com.blindnav.app.data.logging.BlackBoxSettings
import com.blindnav.app.data.sensors.ImuSensorSource
import com.blindnav.app.data.sensors.LocationSensorManager
import com.blindnav.app.data.source.FrameConversions
import com.blindnav.app.data.source.LocalCameraSource
import com.blindnav.app.data.source.SessionLifecycleOwner
import com.blindnav.app.domain.crossing.AlignerOutput
import com.blindnav.app.domain.crossing.CrossingAnalyzer.CrossingState
import com.blindnav.app.domain.crossing.CrosswalkAligner
import com.blindnav.app.domain.crossing.CrosswalkGeometry
import com.blindnav.app.domain.logging.SessionRecords
import com.blindnav.app.domain.navigation.RouteGeometry
import com.blindnav.app.domain.sensors.SensorReliabilityEvaluator
import com.blindnav.app.domain.sensors.SensorStatus
import com.blindnav.app.domain.source.FrameData
import com.blindnav.app.ui.audio.CrossingCuePlayer
import com.blindnav.app.ui.audio.PriorityAudioManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Cámara de un recorrido: alineación en el paso de cebra y, si el usuario lo activó,
 * vídeo para la caja negra.
 *
 * La cámara solo está encendida mientras hace falta (tramo de paso de cebra o vídeo
 * activado) para ahorrar batería, y usa un ciclo de vida propio para seguir
 * funcionando con la pantalla apagada.
 *
 * @param externalOwner ciclo de vida de una pantalla con vista previa (depuración);
 * null para un recorrido normal
 */
class CrossingAssistController(
    context: Context,
    private val audioManager: PriorityAudioManager?,
    private val locationSensorManager: LocationSensorManager?,
    private val imu: ImuSensorSource,
    private val externalOwner: LifecycleOwner? = null,
    previewView: PreviewView? = null
) {
    private val appContext = context.applicationContext
    private val settings = BlackBoxSettings(appContext)
    private val camera = LocalCameraSource(appContext) { imu.currentQuaternion() }.apply {
        this.previewView = previewView
        minFrameIntervalMs = 66L // como mucho 15 análisis por segundo
        onError = { message ->
            Log.e(TAG, "Cámara: $message")
            if (aligning) audioManager?.speakCrossing("La cámara no está disponible. No doy indicaciones de cámara.")
            BlackBox.event("camera_error", message)
        }
    }
    private val sessionOwner = SessionLifecycleOwner()
    private val analyzer = CameraCrossingAnalyzer(
        CrosswalkAligner(CrosswalkSegmenterFactory.create(appContext),
            CrosswalkGeometry(cameraHeightM = settings.cameraHeightM)),
        clockwiseYawDeg = { imu.consumeClockwiseYawDeg() },
        compass = {
            val manager = locationSensorManager
            val target = targetBearing
            if (manager == null) null to false
            else (target?.let { RouteGeometry.signedHeadingError(manager.getLastKnownBearing(), it) }) to
                manager.isHeadingReliable()
        },
        walkedMeters = {
            val now = System.currentTimeMillis()
            val dt = if (lastWalkMs == 0L) 0f else ((now - lastWalkMs) / 1000f).coerceIn(0f, 1f)
            lastWalkMs = now
            val speed = locationSensorManager?.getLastKnownLocation()?.takeIf { it.hasSpeed() }?.speed ?: 0f
            if (speed in 0.3f..2.5f) speed * dt else 0f
        })
    @Volatile private var lastWalkMs = 0L
    private val cuePlayer = audioManager?.let { CrossingCuePlayer(appContext, it) }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var collector: Job? = null

    @Volatile private var aligning = false
    @Volatile private var videoLogging = false
    @Volatile private var targetBearing: Float? = null
    @Volatile private var lastOutputMs = 0L
    @Volatile private var lastFrameMs = 0L
    @Volatile private var lastQuality: Float? = null
    @Volatile private var lastIssue: String? = null
    private var lastSavedFrameMs = 0L

    /** Postura y lente del último fotograma analizado (para dibujar en depuración). */
    @Volatile var lastPose: com.blindnav.app.domain.sensors.CameraPose? = null
        private set
    @Volatile var lastIntrinsics: com.blindnav.app.domain.crossing.CameraIntrinsics? = null
        private set
    val cameraHeightM: Float get() = settings.cameraHeightM

    // Rendimiento (se guarda en la caja negra cada 5 s).
    private var perfWindowStart = 0L
    private var perfCount = 0
    private var perfLatencySum = 0L
    private var perfLatencyMax = 0L
    private var perfReceivedAtStart = 0

    private val _output = MutableStateFlow<AlignerOutput?>(null)
    /** Último análisis, para la pantalla de depuración del acompañante. */
    val output: StateFlow<AlignerOutput?> = _output.asStateFlow()

    /** Sin avisos de voz ni pitidos (al medir el paso durante la grabación). */
    @Volatile var silent = false

    /** Se llama (hilo de análisis) cuando el alineador anuncia el final del paso. */
    var onCompleted: (() -> Unit)? = null

    val isAligning: Boolean get() = aligning
    val detectorName: String get() = analyzer.detectorName
    val experimentalDetector: Boolean get() = analyzer.experimentalDetector
    val intrinsicsFromDevice: Boolean get() = camera.intrinsicsFromDevice

    /** True mientras la cámara guía la alineación (franjas vistas hace menos de ~3 s). */
    val cameraInControl: Boolean
        get() = aligning && System.currentTimeMillis() - lastOutputMs < 1_000L &&
            _output.value?.cameraInControl == true

    fun cameraStatus(): SensorStatus = SensorReliabilityEvaluator.camera(
        active = camera.isRunning(),
        lastFrameAgeMs = if (lastFrameMs == 0L) null else System.currentTimeMillis() - lastFrameMs,
        imageQuality = lastQuality, issue = lastIssue)

    /** Enciende la cámara (si hace falta) y empieza a alinear. */
    fun startAlignment(recordedBearing: Float?) {
        targetBearing = recordedBearing
        if (aligning) return
        imu.consumeClockwiseYawDeg()
        analyzer.startCrossingAssist()
        aligning = true
        BlackBox.event("crossing_start", "detector=${analyzer.detectorName}")
        updateCamera()
    }

    fun stopAlignment() {
        if (!aligning) return
        aligning = false
        analyzer.stopCrossingAssist()
        _output.value = null
        BlackBox.event("crossing_stop")
        updateCamera()
    }

    /** Enseña la imagen de la cámara en [view] (o deja de enseñarla con null). Hilo principal. */
    fun attachPreview(view: PreviewView?) = camera.updatePreview(view)

    data class Snapshot(val bitmap: android.graphics.Bitmap, val output: AlignerOutput,
                        val pose: com.blindnav.app.domain.sensors.CameraPose?,
                        val intrinsics: com.blindnav.app.domain.crossing.CameraIntrinsics?)

    @Volatile private var snapshotRequest: ((Snapshot?) -> Unit)? = null

    /**
     * Analiza el siguiente fotograma como una foto fija: devuelve la imagen enderezada y lo
     * que se ha detectado en ella, y la guarda en la caja negra (la pide el usuario).
     * [onResult] se llama en el hilo de análisis; null si no se pudo hacer.
     */
    fun requestSnapshot(onResult: (Snapshot?) -> Unit) {
        if (!aligning) { onResult(null); return }
        snapshotRequest = onResult
    }

    /** Vídeo para la caja negra: solo si el usuario lo activó expresamente en Ajustes. */
    fun setVideoLogging(enabled: Boolean) {
        videoLogging = enabled && settings.videoEnabled && BlackBox.isRecording
        updateCamera()
    }

    /** Solo se toca en el hilo principal: si la cámara está pedida (aunque aún se esté abriendo). */
    private var cameraRequested = false

    private fun updateCamera() {
        scope.launch(Dispatchers.Main) {
            // Se decide aquí, no al llamar: así dos órdenes seguidas (encender y apagar antes
            // de que la cámara termine de abrirse) no la dejan encendida por error.
            val needed = aligning || videoLogging
            if (needed && !cameraRequested) {
                cameraRequested = true
                imu.start()
                lastFrameMs = 0L
                camera.start(externalOwner ?: sessionOwner.also { it.start() })
                startCollector()
            } else if (!needed && cameraRequested) {
                cameraRequested = false
                camera.stop()
                if (externalOwner == null) sessionOwner.stop()
            }
        }
    }

    private fun startCollector() {
        if (collector != null) return
        // collect secuencial + búfer de un solo fotograma: si el análisis va con retraso
        // se descartan fotogramas, nunca se hace cola.
        collector = scope.launch {
            camera.frameFlow.collect { frame ->
                try { onFrame(frame) } catch (e: Exception) { Log.e(TAG, "Fotograma no analizado", e) }
            }
        }
    }

    private fun onFrame(frame: FrameData) {
        lastFrameMs = frame.timestamp
        if (videoLogging && frame.timestamp - lastSavedFrameMs >= VIDEO_FRAME_INTERVAL_MS) {
            lastSavedFrameMs = frame.timestamp
            FrameConversions.toJpeg(frame)?.let {
                BlackBox.saveFrame(it, frame.timestamp, frame.rotationDegrees, frame.deviceQuaternion)
            }
        }
        if (!aligning) return

        lastPose = imu.poseOf(frame.deviceQuaternion)
        lastIntrinsics = frame.intrinsics
        analyzer.analyzeCrossing(frame)
        val result = analyzer.lastOutput ?: return
        val now = System.currentTimeMillis()
        lastOutputMs = now
        lastQuality = result.segmentation?.imageQuality
        lastIssue = result.segmentation?.qualityIssue
        _output.value = result
        snapshotRequest?.let { callback ->
            snapshotRequest = null
            callback(makeSnapshot(frame, result))
        }

        result.cue?.takeIf { !silent }?.let { cue ->
            // Una instrucción grabada por el usuario nunca se corta: mientras suena solo hay pitidos.
            val spoken = if (audioManager?.isNavigationSpeechPending() == true && cue.type.isGuidance) cue.copy(speech = null) else cue
            cuePlayer?.play(spoken)
        }

        val latency = now - frame.timestamp
        BlackBox.log(SessionRecords.crossing(now, result.state.name, result.fusedAngleDeg,
            result.observation?.lateralOffsetM, result.observation?.confidence ?: 0f,
            result.observation?.stripeCount ?: 0, result.cue?.type?.name, latency))
        trackPerformance(now, latency)

        if (result.state == CrossingState.COMPLETED) {
            aligning = false
            analyzer.stopCrossingAssist()
            BlackBox.event("crossing_end_announced")
            updateCamera()
            onCompleted?.invoke()
        }
    }

    private fun makeSnapshot(frame: FrameData, result: AlignerOutput): Snapshot? = try {
        val jpeg = FrameConversions.toJpeg(frame, quality = 85) ?: throw IllegalStateException("sin imagen")
        BlackBox.saveFrame(jpeg, frame.timestamp, frame.rotationDegrees, frame.deviceQuaternion)
        BlackBox.event("snapshot", "detected=${result.observation?.detected} conf=${result.observation?.confidence} " +
            "stripes=${result.observation?.stripeCount} angle=${result.observation?.angleErrorDeg} " +
            "issue=${result.segmentation?.qualityIssue}")
        val raw = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        val upright = if (frame.rotationDegrees % 360 == 0) raw else android.graphics.Bitmap.createBitmap(
            raw, 0, 0, raw.width, raw.height,
            android.graphics.Matrix().apply { postRotate(frame.rotationDegrees.toFloat()) }, true)
        Snapshot(upright, result, lastPose, lastIntrinsics)
    } catch (e: Exception) {
        Log.e(TAG, "No se pudo hacer la foto", e)
        null
    }

    private fun trackPerformance(now: Long, latency: Long) {
        if (perfWindowStart == 0L) { perfWindowStart = now; perfReceivedAtStart = 0 }
        perfCount++
        perfLatencySum += latency
        if (latency > perfLatencyMax) perfLatencyMax = latency
        val elapsed = now - perfWindowStart
        if (elapsed >= PERF_WINDOW_MS) {
            val fps = perfCount * 1000f / elapsed
            // Fotogramas que la cámara habría entregado a 15 por segundo y no se analizaron.
            val dropped = (elapsed * 15 / 1000 - perfCount).toInt().coerceAtLeast(0)
            BlackBox.log(SessionRecords.perf(now, fps, perfLatencySum.toFloat() / perfCount, perfLatencyMax, dropped))
            lastPerformance = Performance(fps, perfLatencySum.toFloat() / perfCount, perfLatencyMax)
            perfWindowStart = now; perfCount = 0; perfLatencySum = 0; perfLatencyMax = 0
        }
    }

    data class Performance(val analysesPerSecond: Float, val meanLatencyMs: Float, val maxLatencyMs: Long)

    @Volatile var lastPerformance: Performance? = null
        private set

    fun release() {
        aligning = false
        videoLogging = false
        collector?.cancel()
        scope.cancel()
        camera.release()
        if (externalOwner == null) sessionOwner.destroy()
        analyzer.close()
        cuePlayer?.release()
    }

    private companion object {
        const val TAG = "CrossingAssist"
        const val VIDEO_FRAME_INTERVAL_MS = 100L // 10 fotogramas por segundo
        const val PERF_WINDOW_MS = 5_000L
    }
}
