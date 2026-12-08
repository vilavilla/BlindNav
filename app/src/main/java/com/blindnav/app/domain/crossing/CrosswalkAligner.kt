package com.blindnav.app.domain.crossing

import com.blindnav.app.domain.crossing.CrossingAnalyzer.CrossingFeedback
import com.blindnav.app.domain.crossing.CrossingAnalyzer.CrossingState
import com.blindnav.app.domain.sensors.CameraPose
import kotlin.math.abs

/** Todo lo que el alineador necesita de un instante: imagen, postura y sensores. */
class AlignerInput(
    val frame: CameraFrame,
    /** Postura de la cámara según la IMU en el momento de la captura; null si no hay IMU. */
    val pose: CameraPose?,
    val intrinsics: CameraIntrinsics,
    /** Giro a la derecha acumulado por el giroscopio desde la llamada anterior, en grados. */
    val clockwiseYawDeg: Float,
    /** Rumbo grabado del paso menos rumbo actual, o null si no hay rumbo grabado. */
    val compassErrorDeg: Float?,
    val compassReliable: Boolean,
    val now: Long,
    /** Metros andados desde la llamada anterior (para mover las líneas ancladas). */
    val walkedMeters: Float = 0f
)

class AlignerOutput(
    val state: CrossingState,
    val feedback: CrossingFeedback,
    val cue: CrossingCue?,
    /** True mientras la cámara (o el giroscopio, pocos segundos) guía la alineación. */
    val cameraInControl: Boolean,
    val fusedAngleDeg: Float?,
    val source: CrossingHeadingFilter.Source,
    val observation: CrosswalkObservation?,
    val segmentation: Segmentation?,
    /** Líneas del paso ancladas al suelo (se mantienen aunque la cámara deje de verlas). */
    val anchorAngleDeg: Float? = null,
    val anchorLeftEdgeM: Float? = null,
    val anchorRightEdgeM: Float? = null
)

/**
 * Alineación en el paso de cebra, pura y comprobable sin móvil:
 * detector de franjas → geometría del suelo → fusión con giroscopio y brújula → aviso.
 *
 * Nunca dice que se pueda cruzar. Si la imagen no sirve o se pierden las franjas y la
 * brújula es dudosa, lo dice y deja de dar indicaciones de dirección.
 */
class CrosswalkAligner(
    private val segmenter: CrosswalkSegmenter,
    private val geometry: CrosswalkGeometry = CrosswalkGeometry(),
    private val filter: CrossingHeadingFilter = CrossingHeadingFilter(),
    private val policy: CrossingCuePolicy = CrossingCuePolicy(),
    private val searchTimeoutMs: Long = 3_000L,
    private val endAnnounceM: Float = 1.5f
) {
    var state: CrossingState = CrossingState.IDLE
        private set
    val segmenterName: String get() = segmenter.name
    val experimentalDetector: Boolean get() = segmenter.experimental

    private var startedAt = 0L
    private var trackedFrames = 0
    private var lastEndDistanceM: Float? = null
    private var lastEndSeenMs = 0L
    private val anchor = CrosswalkAnchor()
    /** Medidas que contradicen la dirección conocida: solo se aceptan si varias seguidas coinciden. */
    private val jumpCandidates = ArrayList<Float>()
    private val recentLateral = ArrayDeque<Pair<Long, Float>>()
    private val recentLeft = ArrayDeque<Pair<Long, Float>>()
    private val recentRight = ArrayDeque<Pair<Long, Float>>()

    fun start(now: Long) {
        filter.reset()
        policy.reset()
        startedAt = now
        trackedFrames = 0
        lastEndDistanceM = null
        anchor.reset()
        jumpCandidates.clear()
        recentLateral.clear(); recentLeft.clear(); recentRight.clear()
        state = CrossingState.SEARCHING
    }

    fun stop() {
        state = CrossingState.IDLE
    }

    fun process(input: AlignerInput): AlignerOutput {
        val now = input.now
        if (state == CrossingState.IDLE || state == CrossingState.COMPLETED) {
            return output(CrossingFeedback.NoCrossingDetected, null, false, null, null, now, input)
        }
        filter.predict(input.clockwiseYawDeg, now)

        val pose = input.pose
            ?: return unreliable("sin orientación del móvil", policy.badImage(null, now), null, null, now, input)

        val segmentation = segmenter.segment(input.frame)
        if (segmentation.qualityIssue != null) {
            // Los primeros segundos la cámara aún ajusta la exposición: no se avisa todavía.
            val cue = if (now - startedAt >= 2_500L) policy.badImage(segmentation.qualityIssue, now) else null
            return unreliable("imagen ${segmentation.qualityIssue}", cue, null, segmentation, now, input)
        }
        val observation = geometry.analyze(segmentation, input.intrinsics, pose)

        val fresh = observation.detected && plausible(observation, input) &&
            filter.updateCamera(observation.angleErrorDeg, observation.confidence, now)
        if (fresh) {
            remember(recentLateral, observation.lateralOffsetM, now)
            remember(recentLeft, observation.leftEdgeM, now)
            remember(recentRight, observation.rightEdgeM, now)
        }
        if (fresh) {
            anchor.observe(filter.angleDeg ?: observation.angleErrorDeg,
                observation.leftEdgeM, observation.rightEdgeM, now)
        } else {
            anchor.propagate(filter.angleDeg, input.walkedMeters, now)
        }
        if (fresh) {
            trackedFrames++
            observation.distanceToEndM?.let { lastEndDistanceM = it; lastEndSeenMs = now }
        } else if (input.compassReliable && input.compassErrorDeg != null) {
            filter.updateCompass(input.compassErrorDeg)
        }

        // ---------- Final del paso ----------
        if (trackedFrames >= 5) {
            val endAhead = fresh && (observation.distanceToEndM?.let { it <= endAnnounceM } == true ||
                observation.curbAheadM?.let { it <= endAnnounceM } == true)
            val vanishedAfterEnd = !fresh && filter.millisSinceCamera(now) > 600L &&
                lastEndDistanceM?.let { it <= END_VANISH_M } == true && now - lastEndSeenMs <= 2_500L
            if (endAhead || vanishedAfterEnd) {
                val cue = policy.end(now)
                state = CrossingState.COMPLETED
                return output(CrossingFeedback.EndOfCrossing, cue, false, observation, segmentation, now, input)
            }
        }

        return when (filter.source(now, input.compassReliable)) {
            CrossingHeadingFilter.Source.CAMERA, CrossingHeadingFilter.Source.GYRO -> {
                state = CrossingState.ACTIVE
                val angle = filter.angleDeg
                // El desplazamiento lateral solo vale si se acaba de medir.
                // Desplazamiento lateral: mediana de lo medido en el último segundo y medio, para no
                // oscilar entre izquierda y derecha por una medida suelta (pasó el 5/12).
                // Con una sola medida del lateral aún no se sabe si está centrado: no se dice "vas recto".
                val settling = fresh && observation.lateralOffsetM != null && median(recentLateral, now) == null
                val cue = if (settling) null else policy.guidance(angle,
                    if (fresh) median(recentLateral, now) else null,
                    if (fresh) median(recentLeft, now) else null,
                    if (fresh) median(recentRight, now) else null, now)
                output(feedbackFor(angle, if (fresh) observation else null), cue, true, observation, segmentation, now, input)
            }
            CrossingHeadingFilter.Source.COMPASS, CrossingHeadingFilter.Source.NONE -> {
                // La cámara no ve franjas pero la brújula es fiable: guía la ruta grabada.
                state = CrossingState.SEARCHING
                output(CrossingFeedback.NoCrossingDetected, null, false, observation, segmentation, now, input)
            }
            CrossingHeadingFilter.Source.LOST -> {
                state = CrossingState.SEARCHING
                val waited = trackedFrames > 0 || now - startedAt >= searchTimeoutMs
                unreliable(observation.reason ?: "no se ven franjas", if (waited) policy.lost(now) else null,
                    observation, segmentation, now, input)
            }
        }
    }

    /**
     * Descarta medidas imposibles:
     * 1. Si hay rumbo grabado y brújula fiable, el eje medido no puede alejarse más de 25° del
     *    esperado (rumbo grabado del paso menos rumbo actual).
     * 2. Con la dirección ya fijada, un salto de más de 20° solo se acepta si 3 medidas seguidas
     *    coinciden entre sí (se ha recolocado el móvil); si no, es una detección falsa.
     */
    private fun plausible(observation: CrosswalkObservation, input: AlignerInput): Boolean {
        val measured = observation.angleErrorDeg
        val expected = input.compassErrorDeg
        if (input.compassReliable && expected != null && abs(wrap(measured - expected)) > PRIOR_GATE_DEG) return false
        val current = filter.angleDeg
        if (current == null || trackedFrames < 3 || abs(wrap(measured - current)) <= JUMP_GATE_DEG) {
            jumpCandidates.clear()
            return true
        }
        if (jumpCandidates.isNotEmpty() && abs(wrap(measured - jumpCandidates.last())) > JUMP_GATE_DEG / 2) {
            jumpCandidates.clear()
        }
        jumpCandidates += measured
        if (jumpCandidates.size >= 3) {
            jumpCandidates.clear()
            filter.reset()
            trackedFrames = 0
            return true
        }
        return false
    }

    private fun remember(buffer: ArrayDeque<Pair<Long, Float>>, value: Float?, now: Long) {
        if (value != null) buffer.addLast(now to value)
        while (buffer.isNotEmpty() && now - buffer.first().first > LATERAL_WINDOW_MS) buffer.removeFirst()
    }

    private fun median(buffer: ArrayDeque<Pair<Long, Float>>, now: Long): Float? {
        val values = buffer.filter { now - it.first <= LATERAL_WINDOW_MS }.map { it.second }.sorted()
        if (values.size < 2) return null
        return values[values.size / 2]
    }

    private fun wrap(value: Float): Float {
        var v = value
        while (v > 180f) v -= 360f
        while (v < -180f) v += 360f
        return v
    }

    private fun feedbackFor(angle: Float?, observation: CrosswalkObservation?): CrossingFeedback {
        if (angle != null && abs(angle) > 12f) {
            return if (angle > 0) CrossingFeedback.DeviatingLeft(angle) else CrossingFeedback.DeviatingRight(-angle)
        }
        val offset = observation?.lateralOffsetM
        if (offset != null && abs(offset) > 0.6f) {
            return if (offset > 0) CrossingFeedback.ShiftLeft(offset) else CrossingFeedback.ShiftRight(-offset)
        }
        return if (angle != null) CrossingFeedback.OnCenter else CrossingFeedback.NoCrossingDetected
    }

    private fun unreliable(reason: String, cue: CrossingCue?, observation: CrosswalkObservation?,
                           segmentation: Segmentation?, now: Long, input: AlignerInput): AlignerOutput {
        if (state == CrossingState.ACTIVE) state = CrossingState.SEARCHING
        return output(CrossingFeedback.Unreliable(reason), cue, false, observation, segmentation, now, input)
    }

    private fun output(feedback: CrossingFeedback, cue: CrossingCue?, cameraInControl: Boolean,
                       observation: CrosswalkObservation?, segmentation: Segmentation?, now: Long,
                       input: AlignerInput) = AlignerOutput(state, feedback, cue, cameraInControl,
        filter.angleDeg, filter.source(now, input.compassReliable), observation, segmentation,
        anchor.angleDeg, anchor.leftEdgeM, anchor.rightEdgeM)

    fun close() = segmenter.close()

    private companion object {
        // Hacen falta dos franjas para medir: la última medida fiable del final llega a
        // unos dos metros. Si después dejan de verse franjas, el final está justo delante.
        const val END_VANISH_M = 2.3f
        const val PRIOR_GATE_DEG = 25f
        const val JUMP_GATE_DEG = 20f
        const val LATERAL_WINDOW_MS = 1_500L
    }
}
