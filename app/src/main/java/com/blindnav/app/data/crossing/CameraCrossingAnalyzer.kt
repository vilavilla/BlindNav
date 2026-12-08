package com.blindnav.app.data.crossing

import com.blindnav.app.data.source.FrameConversions
import com.blindnav.app.domain.crossing.AlignerInput
import com.blindnav.app.domain.crossing.AlignerOutput
import com.blindnav.app.domain.crossing.CameraIntrinsics
import com.blindnav.app.domain.crossing.CrossingAnalyzer
import com.blindnav.app.domain.crossing.CrossingAnalyzer.CrossingFeedback
import com.blindnav.app.domain.crossing.CrosswalkAligner
import com.blindnav.app.domain.sensors.DeviceOrientationMath
import com.blindnav.app.domain.source.FrameData

/**
 * CrossingAnalyzer con cámara: adapta un fotograma de cualquier FrameProvider (móvil
 * hoy, gafas mañana) al alineador puro CrosswalkAligner.
 *
 * @param clockwiseYawDeg giro a la derecha desde la llamada anterior (giroscopio)
 * @param compass rumbo grabado menos rumbo actual (o null) y si la brújula es fiable
 */
class CameraCrossingAnalyzer(
    private val aligner: CrosswalkAligner,
    private val clockwiseYawDeg: () -> Float = { 0f },
    private val compass: () -> Pair<Float?, Boolean> = { null to false },
    /** Metros andados desde la llamada anterior (velocidad del GPS × tiempo). */
    private val walkedMeters: () -> Float = { 0f }
) : CrossingAnalyzer {

    /** Resultado completo del último fotograma (ángulo, confianza, máscara...). */
    @Volatile var lastOutput: AlignerOutput? = null
        private set

    val state: CrossingAnalyzer.CrossingState get() = aligner.state
    val detectorName: String get() = aligner.segmenterName
    val experimentalDetector: Boolean get() = aligner.experimentalDetector

    override fun analyzeCrossing(frame: FrameData): CrossingFeedback? {
        val image = FrameConversions.toCameraFrame(frame)
            ?: return CrossingFeedback.Unreliable("sin imagen")
        val pose = frame.deviceQuaternion?.let {
            DeviceOrientationMath.cameraPose(DeviceOrientationMath.rotationMatrix(it))
        }
        val (compassError, compassReliable) = compass()
        val output = aligner.process(AlignerInput(image, pose,
            frame.intrinsics ?: CameraIntrinsics.DEFAULT_PORTRAIT,
            clockwiseYawDeg(), compassError, compassReliable, frame.timestamp, walkedMeters()))
        lastOutput = output
        return output.feedback
    }

    override fun startCrossingAssist() {
        lastOutput = null
        aligner.start(System.currentTimeMillis())
    }

    override fun stopCrossingAssist() {
        aligner.stop()
        lastOutput = null
    }

    override fun isActive(): Boolean = aligner.state == CrossingAnalyzer.CrossingState.SEARCHING ||
        aligner.state == CrossingAnalyzer.CrossingState.ACTIVE

    fun close() = aligner.close()
}
