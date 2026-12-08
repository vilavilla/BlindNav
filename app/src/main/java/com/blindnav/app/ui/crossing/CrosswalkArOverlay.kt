package com.blindnav.app.ui.crossing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.blindnav.app.domain.crossing.AlignerOutput
import com.blindnav.app.domain.crossing.CameraIntrinsics
import com.blindnav.app.domain.crossing.GroundProjector
import com.blindnav.app.domain.crossing.SegmentClass
import com.blindnav.app.domain.sensors.CameraPose
import kotlin.math.cos
import kotlin.math.sin

/**
 * Realidad aumentada del paso de cebra, para quien mira la pantalla (acompañante):
 * - Franjas detectadas en verde translúcido.
 * - Dos líneas a los lados del paso, ancladas al suelo: siguen ahí aunque la cámara
 *   deje de ver las franjas (el giroscopio las gira y lo andado las desplaza).
 * - Línea discontinua por el centro: por dónde caminar.
 * - Si la detección es de poca confianza, las líneas salen en naranja y no se usan para guiar.
 *
 * Se dibuja encima de una imagen ajustada sin recortar (FIT_CENTER) de proporción 3:4.
 */
class CrosswalkArOverlay @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private var output: AlignerOutput? = null
    private var pose: CameraPose? = null
    private var intrinsics: CameraIntrinsics? = null
    private var cameraHeightM = 1.3f
    private var maskBitmap: Bitmap? = null
    private var maskPixels = IntArray(0)
    private var imageW = 3
    private var imageH = 4

    private val dp = resources.displayMetrics.density
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt(); strokeWidth = 7 * dp; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val weakPaint = Paint(edgePaint).apply { color = 0xFFFFA000.toInt(); strokeWidth = 5 * dp }
    private val centrePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD60A.toInt(); strokeWidth = 4 * dp; style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(18 * dp, 12 * dp), 0f)
    }
    private val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt(); strokeWidth = 2 * dp; style = Paint.Style.STROKE
    }
    private val maskPaint = Paint().apply { isFilterBitmap = false }
    private val target = RectF()
    private val point = FloatArray(2)

    fun show(output: AlignerOutput?, pose: CameraPose?, intrinsics: CameraIntrinsics?, cameraHeightM: Float) {
        this.output = output
        this.pose = pose
        this.intrinsics = intrinsics
        this.cameraHeightM = cameraHeightM
        val segmentation = output?.segmentation
        if (segmentation != null) {
            imageW = segmentation.width
            imageH = segmentation.height
            if (maskPixels.size != imageW * imageH) {
                maskPixels = IntArray(imageW * imageH)
                maskBitmap = Bitmap.createBitmap(imageW, imageH, Bitmap.Config.ARGB_8888)
            }
            for (i in maskPixels.indices) {
                maskPixels[i] = when (segmentation.classes[i]) {
                    SegmentClass.STRIPE -> 0x6600E676
                    SegmentClass.CURB -> 0x88FF1744.toInt()
                    else -> 0
                }
            }
            maskBitmap?.setPixels(maskPixels, 0, imageW, 0, 0, imageW, imageH)
        }
        invalidate()
    }

    fun clear() = show(null, null, null, cameraHeightM)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = minOf(width.toFloat() / imageW, height.toFloat() / imageH)
        val left = (width - imageW * scale) / 2f
        val top = (height - imageH * scale) / 2f
        target.set(left, top, left + imageW * scale, top + imageH * scale)
        // Hacia dónde mira la persona.
        canvas.drawLine(width / 2f, target.top + target.height() * 0.45f, width / 2f, target.bottom, headingPaint)

        val result = output ?: return
        if (result.segmentation != null) maskBitmap?.let { canvas.drawBitmap(it, null, target, maskPaint) }
        val p = pose ?: return
        val k = intrinsics ?: return
        val projector = GroundProjector(k, p, cameraHeightM, imageW, imageH)

        // Líneas ancladas (fiables) o, si no hay, las de una detección débil.
        val anchored = result.anchorAngleDeg != null && (result.anchorLeftEdgeM != null || result.anchorRightEdgeM != null)
        val observation = result.observation
        val angle: Float
        val leftEdge: Float?
        val rightEdge: Float?
        val paint: Paint
        if (anchored) {
            angle = result.anchorAngleDeg!!; leftEdge = result.anchorLeftEdgeM; rightEdge = result.anchorRightEdgeM
            paint = edgePaint
        } else if (observation != null && observation.detected && observation.confidence >= 0.2f) {
            angle = observation.angleErrorDeg; leftEdge = observation.leftEdgeM; rightEdge = observation.rightEdgeM
            paint = weakPaint
        } else return

        val a = Math.toRadians(angle.toDouble())
        val dx = sin(a).toFloat(); val dy = cos(a).toFloat()      // eje del paso
        val rx = cos(a).toFloat(); val ry = (-sin(a)).toFloat()   // hacia la derecha del eje
        fun line(offset: Float, linePaint: Paint) {
            val path = Path()
            var started = false
            var s = 0.4f
            while (s <= 9f) {
                val gx = offset * rx + s * dx
                val gy = offset * ry + s * dy
                if (projector.toImageUnclipped(gx, gy, point)) {
                    val x = left + point[0] * scale
                    val y = top + point[1] * scale
                    if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
                } else started = false
                s += 0.2f
            }
            canvas.drawPath(path, linePaint)
        }
        leftEdge?.let { line(-it, paint) }
        rightEdge?.let { line(it, paint) }
        if (leftEdge != null && rightEdge != null) line((rightEdge - leftEdge) / 2f, centrePaint)
    }
}
