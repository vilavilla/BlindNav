package com.blindnav.app.domain.crossing

import com.blindnav.app.domain.sensors.CameraPose
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lo que se sabe del paso de cebra en un fotograma, medido sobre el plano del suelo.
 *
 * Convenio de signos (siempre desde el punto de vista de la persona):
 * - angleErrorDeg > 0: el eje del paso queda a su derecha → debe girar a la derecha.
 * - lateralOffsetM > 0: la persona está a la derecha del centro → debe desplazarse a la izquierda.
 * - leftEdgeM / rightEdgeM: metros hasta cada borde de las franjas (negativo = ya fuera).
 */
data class CrosswalkObservation(
    val detected: Boolean,
    val angleErrorDeg: Float = 0f,
    val lateralOffsetM: Float? = null,
    val leftEdgeM: Float? = null,
    val rightEdgeM: Float? = null,
    val stripeCount: Int = 0,
    /** Distancia al final de la última franja, solo si se ve suelo sin franjas más allá. */
    val distanceToEndM: Float? = null,
    val nearestStripeM: Float? = null,
    /** Distancia a un bordillo delante (solo con modelos que detectan bordillos). */
    val curbAheadM: Float? = null,
    val confidence: Float = 0f,
    val reason: String? = null
)

/**
 * Proyección entre la imagen enderezada y el suelo, suponiendo suelo plano y cámara a
 * altura conocida. Suelo: X a la derecha de la persona, Y hacia delante, en metros,
 * con el origen justo debajo de la cámara.
 */
class GroundProjector(
    intrinsics: CameraIntrinsics,
    pose: CameraPose,
    private val cameraHeightM: Float,
    private val imageWidth: Int,
    private val imageHeight: Int
) {
    private val fx = intrinsics.fxNorm * imageWidth
    private val fy = intrinsics.fyNorm * imageHeight
    private val cx = intrinsics.cxNorm * imageWidth
    private val cy = intrinsics.cyNorm * imageHeight
    private val sinP = sin(pose.pitchDownRad)
    private val cosP = cos(pose.pitchDownRad)
    private val sinR = sin(pose.rollRad)
    private val cosR = cos(pose.rollRad)

    /** Escribe (u, v) en [out]; false si el punto queda detrás de la cámara o fuera de la imagen. */
    fun toImage(groundX: Float, groundY: Float, out: FloatArray): Boolean {
        val depth = groundY * cosP + cameraHeightM * sinP
        if (depth < 0.05f) return false
        val down = -groundY * sinP + cameraHeightM * cosP
        val xa = groundX * cosR + down * sinR
        val ya = -groundX * sinR + down * cosR
        out[0] = cx + fx * xa / depth
        out[1] = cy + fy * ya / depth
        return out[0] >= 0f && out[0] < imageWidth && out[1] >= 0f && out[1] < imageHeight
    }

    /** Como [toImage] pero sin recortar a la imagen: false solo si el punto queda detrás de la cámara. */
    fun toImageUnclipped(groundX: Float, groundY: Float, out: FloatArray): Boolean {
        toImage(groundX, groundY, out)
        return groundY * cosP + cameraHeightM * sinP >= 0.05f
    }

    /** Punto del suelo que se ve en el píxel (u, v), o null si mira por encima del horizonte. */
    fun toGround(u: Float, v: Float): FloatArray? {
        val xa = (u - cx) / fx
        val ya = (v - cy) / fy
        val x0 = xa * cosR - ya * sinR
        val y0 = xa * sinR + ya * cosR
        val denominator = y0 * cosP + sinP
        if (denominator < 1e-3f) return null
        val scale = cameraHeightM / denominator
        return floatArrayOf(x0 * scale, (-y0 * sinP + cosP) * scale)
    }
}

/**
 * Geometría pura: de la máscara de franjas a ángulo, desplazamiento lateral y confianza.
 *
 * 1. Vista de pájaro: cada celda de 5 cm del suelo se mira en la máscara (homografía).
 * 2. Dirección de las franjas con el tensor de estructura, afinada buscando el ángulo
 *    en el que el perfil de blancos a lo largo del eje queda más nítido.
 * 3. En el sistema del paso (s a lo largo del eje, t de lado): franjas, bordes y final.
 */
class CrosswalkGeometry(
    private val cameraHeightM: Float = DEFAULT_CAMERA_HEIGHT_M,
    private val cellM: Float = 0.05f,
    private val halfWidthM: Float = 4f,
    private val minForwardM: Float = 0.3f,
    private val maxForwardM: Float = 6.5f
) {
    companion object {
        const val DEFAULT_CAMERA_HEIGHT_M = 1.30f
        private const val INVALID: Byte = -1
        private const val MIN_WHITE_CELLS = 160 // 0,4 m² de pintura
    }

    private val cols = (2 * halfWidthM / cellM).toInt()
    private val rows = ((maxForwardM - minForwardM) / cellM).toInt()
    private val reach = hypot(halfWidthM, maxForwardM)
    private val bins = (2 * reach / cellM).toInt() + 2

    private fun cellX(c: Int) = -halfWidthM + (c + 0.5f) * cellM
    private fun cellY(r: Int) = minForwardM + (r + 0.5f) * cellM

    fun analyze(segmentation: Segmentation, intrinsics: CameraIntrinsics, pose: CameraPose): CrosswalkObservation {
        if (segmentation.qualityIssue != null) {
            return CrosswalkObservation(false, reason = "imagen ${segmentation.qualityIssue}")
        }
        val projector = GroundProjector(intrinsics, pose, cameraHeightM, segmentation.width, segmentation.height)

        // ---------- 1. Vista de pájaro ----------
        val bev = ByteArray(rows * cols)
        val uv = FloatArray(2)
        var whiteCount = 0
        for (r in 0 until rows) {
            val y = cellY(r)
            for (c in 0 until cols) {
                bev[r * cols + c] = if (projector.toImage(cellX(c), y, uv)) {
                    val cls = segmentation.classAt(uv[0].toInt(), uv[1].toInt())
                    if (cls == SegmentClass.STRIPE) whiteCount++
                    cls
                } else INVALID
            }
        }
        if (whiteCount < MIN_WHITE_CELLS) return CrosswalkObservation(false, reason = "no se ven franjas")

        // ---------- 2. Dirección de las franjas ----------
        var jxx = 0.0; var jyy = 0.0; var jxy = 0.0
        fun white(r: Int, c: Int) = if (bev[r * cols + c] == SegmentClass.STRIPE) 1 else 0
        for (r in 1 until rows - 1) {
            for (c in 1 until cols - 1) {
                var valid = true
                loop@ for (dr in -1..1) for (dc in -1..1) {
                    if (bev[(r + dr) * cols + c + dc] == INVALID) { valid = false; break@loop }
                }
                if (!valid) continue
                val gx = (white(r - 1, c + 1) + 2 * white(r, c + 1) + white(r + 1, c + 1)) -
                    (white(r - 1, c - 1) + 2 * white(r, c - 1) + white(r + 1, c - 1))
                val gy = (white(r + 1, c - 1) + 2 * white(r + 1, c) + white(r + 1, c + 1)) -
                    (white(r - 1, c - 1) + 2 * white(r - 1, c) + white(r - 1, c + 1))
                jxx += gx * gx; jyy += gy * gy; jxy += gx * gy
            }
        }
        val energy = jxx + jyy
        if (energy < 1.0) return CrosswalkObservation(false, reason = "no se ven franjas")
        val coherence = (sqrt((jxx - jyy) * (jxx - jyy) + 4 * jxy * jxy) / energy).toFloat()
        // El gradiente dominante es perpendicular a los bordes largos: es el eje del paso.
        val phi = 0.5 * atan2(2 * jxy, jxx - jyy)
        var axisX = cos(phi); var axisY = sin(phi)
        if (axisY < 0) { axisX = -axisX; axisY = -axisY }
        val coarse = atan2(axisX, axisY)

        val whiteX = FloatArray(whiteCount)
        val whiteY = FloatArray(whiteCount)
        var n = 0
        for (r in 0 until rows) for (c in 0 until cols) {
            if (bev[r * cols + c] == SegmentClass.STRIPE) { whiteX[n] = cellX(c); whiteY[n] = cellY(r); n++ }
        }
        val alpha = refineAngle(coarse, whiteX, whiteY)
        val ax = sin(alpha).toFloat(); val ay = cos(alpha).toFloat()   // eje del paso
        val lx = cos(alpha).toFloat(); val ly = -sin(alpha).toFloat()  // hacia la derecha del eje

        // ---------- 3. Franjas en el sistema del paso ----------
        fun bin(value: Float) = floor((value + reach) / cellM).toInt().coerceIn(0, bins - 1)
        val tHistogram = IntArray(bins)
        for (i in 0 until whiteCount) tHistogram[bin(whiteX[i] * lx + whiteY[i] * ly)]++
        val tLow = percentileBin(tHistogram, whiteCount, 0.03f)
        val tHigh = percentileBin(tHistogram, whiteCount, 0.97f)

        val validPerS = IntArray(bins)
        val whitePerS = IntArray(bins)
        for (r in 0 until rows) for (c in 0 until cols) {
            val cls = bev[r * cols + c]
            if (cls == INVALID) continue
            val x = cellX(c); val y = cellY(r)
            val tb = bin(x * lx + y * ly)
            if (tb < tLow || tb > tHigh) continue
            val sb = bin(x * ax + y * ay)
            validPerS[sb]++
            if (cls == SegmentClass.STRIPE) whitePerS[sb]++
        }
        val isStripeRow = BooleanArray(bins) { validPerS[it] >= 6 && whitePerS[it] >= 0.5f * validPerS[it] }

        // Tramos consecutivos de filas blancas = franjas (se tolera un hueco de una celda).
        val runStart = ArrayList<Int>()
        val runEnd = ArrayList<Int>()
        var i = 0
        while (i < bins) {
            if (!isStripeRow[i]) { i++; continue }
            var end = i
            var j = i + 1
            while (j < bins && (isStripeRow[j] || (j + 1 < bins && isStripeRow[j + 1]))) {
                if (isStripeRow[j]) end = j
                j++
            }
            runStart += i; runEnd += end
            i = end + 1
        }
        val stripeIndexes = runStart.indices.filter {
            val width = (runEnd[it] - runStart[it] + 1) * cellM
            width in 0.2f..1.0f
        }
        val blobs = runStart.size - stripeIndexes.size
        val stripeCount = stripeIndexes.size
        if (stripeCount < 2) {
            return CrosswalkObservation(false, angleErrorDeg = Math.toDegrees(alpha).toFloat(),
                stripeCount = stripeCount, reason = "no se ven suficientes franjas")
        }
        fun binToMeters(b: Int) = b * cellM - reach

        // Bordes laterales, franja a franja, solo donde se ve suelo sin pintura más allá.
        val runOfBin = IntArray(bins) { -1 }
        for (k in stripeIndexes) for (b in runStart[k]..runEnd[k]) runOfBin[b] = k
        val tPerRun = HashMap<Int, IntArray>()
        val countPerRun = HashMap<Int, Int>()
        for (p in 0 until whiteCount) {
            val run = runOfBin[bin(whiteX[p] * ax + whiteY[p] * ay)]
            if (run < 0) continue
            tPerRun.getOrPut(run) { IntArray(bins) }[bin(whiteX[p] * lx + whiteY[p] * ly)]++
            countPerRun[run] = (countPerRun[run] ?: 0) + 1
        }
        fun cellAt(s: Float, t: Float): Byte {
            val x = s * ax + t * lx
            val y = s * ay + t * ly
            val c = floor((x + halfWidthM) / cellM).toInt()
            val r = floor((y - minForwardM) / cellM).toInt()
            return if (r in 0 until rows && c in 0 until cols) bev[r * cols + c] else INVALID
        }
        fun isBareGround(s: Float, t: Float): Boolean {
            val cls = cellAt(s, t)
            return cls != INVALID && cls != SegmentClass.STRIPE
        }
        val leftEdges = ArrayList<Float>()
        val rightEdges = ArrayList<Float>()
        var lastCenterT = 0f
        for (k in stripeIndexes) {
            val histogram = tPerRun[k] ?: continue
            val count = countPerRun[k] ?: continue
            val left = binToMeters(percentileBin(histogram, count, 0.01f))
            val right = binToMeters(percentileBin(histogram, count, 0.99f)) + cellM
            val center = (binToMeters(runStart[k]) + binToMeters(runEnd[k]) + cellM) / 2f
            if (isBareGround(center, left - 0.3f)) leftEdges += left
            if (isBareGround(center, right + 0.3f)) rightEdges += right
            lastCenterT = (left + right) / 2f
        }
        val leftT = median(leftEdges)
        val rightT = median(rightEdges)

        val first = stripeIndexes.first()
        val last = stripeIndexes.last()
        val endS = binToMeters(runEnd[last]) + cellM
        val endVisible = isBareGround(endS + 0.4f, lastCenterT) && isBareGround(endS + 0.8f, lastCenterT)

        // Bordillo delante (solo si el detector entrega esa clase).
        val curbPerS = IntArray(bins)
        for (r in 0 until rows) for (c in 0 until cols) {
            if (bev[r * cols + c] != SegmentClass.CURB) continue
            val x = cellX(c); val y = cellY(r)
            if (abs(x * lx + y * ly) < 1f) curbPerS[bin(x * ax + y * ay)]++
        }
        val curbBin = (bin(0f) until bins).firstOrNull { curbPerS[it] >= 8 }

        // ---------- 4. Confianza ----------
        val centers = stripeIndexes.map { (runStart[it] + runEnd[it]) / 2f * cellM }
        val gaps = centers.zipWithNext { a, b -> b - a }
        val regularity = if (gaps.size >= 2) {
            val mean = gaps.average().toFloat()
            val deviation = sqrt(gaps.map { (it - mean) * (it - mean) }.average()).toFloat()
            (1f - (deviation / mean) / 0.5f).coerceIn(0f, 1f)
        } else 0.7f
        val countScore = when (stripeCount) { 2 -> 0.7f; 3 -> 0.85f; else -> 1f }
        val coherenceScore = ((coherence - 0.3f) / 0.4f).coerceIn(0f, 1f)
        var confidence = countScore * (0.5f + 0.5f * coherenceScore) * (0.5f + 0.5f * regularity) *
            segmentation.imageQuality.coerceIn(0f, 1f)
        if (blobs > stripeCount) confidence *= 0.5f               // más manchas que franjas
        if (abs(Math.toDegrees(alpha)) > 60.0) confidence *= 0.5f // casi de lado: eje ambiguo

        return CrosswalkObservation(
            detected = true,
            angleErrorDeg = Math.toDegrees(alpha).toFloat(),
            lateralOffsetM = if (leftT != null && rightT != null) -(leftT + rightT) / 2f else null,
            leftEdgeM = leftT?.let { -it },
            rightEdgeM = rightT,
            stripeCount = stripeCount,
            distanceToEndM = if (endVisible) endS else null,
            nearestStripeM = binToMeters(runStart[first]),
            curbAheadM = curbBin?.let { binToMeters(it) },
            confidence = confidence)
    }

    /** Busca alrededor del ángulo aproximado el que deja el perfil de franjas más nítido. */
    private fun refineAngle(coarse: Double, xs: FloatArray, ys: FloatArray): Double {
        val stepRad = Math.toRadians(0.5)
        val span = 12
        val scores = DoubleArray(2 * span + 1)
        val profile = FloatArray(bins + 1)
        for (k in -span..span) {
            val angle = coarse + k * stepRad
            val ax = sin(angle).toFloat(); val ay = cos(angle).toFloat()
            java.util.Arrays.fill(profile, 0f)
            for (p in xs.indices) {
                val position = ((xs[p] * ax + ys[p] * ay) + reach) / cellM
                val base = floor(position).toInt().coerceIn(0, bins - 1)
                val fraction = position - base
                profile[base] += 1f - fraction
                profile[base + 1] += fraction
            }
            var score = 0.0
            for (value in profile) score += value.toDouble() * value
            scores[k + span] = score
        }
        var best = 0
        for (k in scores.indices) if (scores[k] > scores[best]) best = k
        var offset = 0.0
        if (best in 1 until scores.lastIndex) {
            val a = scores[best - 1]; val b = scores[best]; val c = scores[best + 1]
            val curvature = a - 2 * b + c
            if (curvature < 0) offset = 0.5 * (a - c) / curvature
        }
        return coarse + (best - span + offset) * stepRad
    }

    private fun percentileBin(histogram: IntArray, total: Int, fraction: Float): Int {
        val target = total * fraction
        var cumulative = 0
        for (b in histogram.indices) {
            cumulative += histogram[b]
            if (cumulative >= target && cumulative > 0) return b
        }
        return histogram.lastIndex
    }

    private fun median(values: List<Float>): Float? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        return if (sorted.size % 2 == 1) sorted[sorted.size / 2]
            else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2f
    }
}
