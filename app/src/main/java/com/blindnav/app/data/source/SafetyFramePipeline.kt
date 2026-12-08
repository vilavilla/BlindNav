package com.blindnav.app.data.source

import android.content.Context
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import com.blindnav.app.domain.SafetyAnalyzer
import com.blindnav.app.domain.model.HazardLevel
import com.blindnav.app.domain.model.SafetyAnalysisResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Detección de obstáculos sobre la cámara única (LocalCameraSource).
 *
 * Sustituye a la antigua clase CameraSource, que duplicaba la configuración de CameraX:
 * ahora este componente solo consume fotogramas de un FrameProvider y se los pasa al
 * SafetyAnalyzer. Si el análisis va con retraso, los fotogramas se descartan.
 */
class SafetyFramePipeline(
    context: Context,
    private val safetyAnalyzer: SafetyAnalyzer,
    private val camera: LocalCameraSource = LocalCameraSource(context)
) {
    private val _analysisResultFlow = MutableSharedFlow<SafetyAnalysisResult>(
        replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val analysisResultFlow: SharedFlow<SafetyAnalysisResult> = _analysisResultFlow.asSharedFlow()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var collector: Job? = null
    @Volatile private var analyzing = false

    init {
        camera.onError = { message ->
            analyzing = false
            _analysisResultFlow.tryEmit(SafetyAnalysisResult(
                hazardLevel = HazardLevel.WARNING, isOperational = false, errorMessage = message))
        }
    }

    suspend fun startCamera(lifecycleOwner: LifecycleOwner, previewView: PreviewView? = null) =
        withContext(Dispatchers.Main) {
            camera.previewView = previewView
            camera.start(lifecycleOwner)
            analyzing = true
            if (collector == null) {
                // collect secuencial: mientras se analiza un fotograma, los nuevos se descartan.
                collector = scope.launch {
                    camera.frameFlow.collect { frame ->
                        if (!analyzing) return@collect
                        try {
                            _analysisResultFlow.emit(safetyAnalyzer.analyze(frame.image, frame.width, frame.height))
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                }
            }
        }

    /** Pausa el análisis de frames (mantiene la cámara activa). */
    fun pauseAnalysis() { analyzing = false }

    fun resumeAnalysis() { analyzing = true }

    fun stopCamera() {
        analyzing = false
        camera.stop()
    }

    /** Liberación definitiva; solo se llama al destruir la pantalla. */
    fun release() {
        stopCamera()
        scope.cancel()
        camera.release()
        safetyAnalyzer.close()
    }

    fun isAnalyzing(): Boolean = analyzing
}
