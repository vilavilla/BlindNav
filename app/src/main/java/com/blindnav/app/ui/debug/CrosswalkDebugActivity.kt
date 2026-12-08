package com.blindnav.app.ui.debug

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.blindnav.app.data.sensors.ImuSensorSource
import com.blindnav.app.domain.crossing.AlignerOutput
import com.blindnav.app.domain.crossing.CameraIntrinsics
import com.blindnav.app.domain.crossing.GroundProjector
import com.blindnav.app.domain.crossing.SegmentClass
import com.blindnav.app.domain.sensors.CameraPose
import com.blindnav.app.ui.audio.PriorityAudioManager
import com.blindnav.app.ui.crossing.CrossingAssistController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pantalla de depuración para el ACOMPAÑANTE VIDENTE (no para la persona ciega).
 *
 * Dibuja sobre la cámara la máscara de franjas, el eje calculado, el desplazamiento
 * y la confianza, y reproduce los mismos avisos que oiría la persona. Sirve para
 * comprobar en la calle qué está viendo el sistema.
 */
class CrosswalkDebugActivity : AppCompatActivity() {

    private lateinit var preview: PreviewView
    private lateinit var maskOverlay: DebugOverlayView
    private lateinit var info: TextView
    private var audio: PriorityAudioManager? = null
    private var imu: ImuSensorSource? = null
    private var controller: CrossingAssistController? = null

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startAnalysis() else { info.text = "Se necesita permiso de cámara"; }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        maskOverlay = DebugOverlayView(this)
        info = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            textSize = 14f
            setPadding(24, 24, 24, 24)
            text = "Iniciando cámara…"
        }
        setContentView(FrameLayout(this).apply {
            addView(preview, FrameLayout.LayoutParams(-1, -1))
            addView(maskOverlay, FrameLayout.LayoutParams(-1, -1))
            addView(info, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM))
        })
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startAnalysis()
        } else permission.launch(Manifest.permission.CAMERA)
    }

    private fun startAnalysis() {
        val speech = PriorityAudioManager(this).also { audio = it }
        val sensors = ImuSensorSource(this).also { imu = it; it.start() }
        val created = CrossingAssistController(this, speech, null, sensors, externalOwner = this, previewView = preview)
        controller = created
        created.onCompleted = {
            // En depuración se vuelve a buscar tras anunciar el final.
            lifecycleScope.launch { delay(3_000); created.startAlignment(null) }
        }
        created.startAlignment(null)
        lifecycleScope.launch {
            created.output.collect { output ->
                maskOverlay.show(output, created.lastPose, created.lastIntrinsics, created.cameraHeightM)
                info.text = describe(created, output)
            }
        }
    }

    private fun describe(controller: CrossingAssistController, output: AlignerOutput?): String = buildString {
        append("Detector: ${controller.detectorName}")
        if (controller.experimentalDetector) append("  ⚠ EXPERIMENTAL")
        append("\nLente: ${if (controller.intrinsicsFromDevice) "datos del móvil" else "valores típicos"}")
        append(" · altura ${"%.2f".format(controller.cameraHeightM)} m")
        controller.lastPose?.let {
            append("\nInclinación ${Math.toDegrees(it.pitchDownRad.toDouble()).toInt()}° · giro ${Math.toDegrees(it.rollRad.toDouble()).toInt()}°")
        } ?: append("\nSin datos de inclinación (IMU)")
        if (output == null) { append("\nEsperando imagen…"); return@buildString }
        val observation = output.observation
        append("\nEstado: ${output.state} · fuente: ${output.source}")
        append("\nÁngulo: ${output.fusedAngleDeg?.let { "%.1f°".format(it) } ?: "—"}")
        append(" (cámara ${observation?.takeIf { it.detected }?.let { "%.1f°".format(it.angleErrorDeg) } ?: "—"})")
        append("\nDesplazamiento: ${observation?.lateralOffsetM?.let { "%.2f m".format(it) } ?: "—"}")
        append(" · bordes izq ${observation?.leftEdgeM?.let { "%.1f".format(it) } ?: "—"} / der ${observation?.rightEdgeM?.let { "%.1f".format(it) } ?: "—"}")
        append("\nFranjas: ${observation?.stripeCount ?: 0} · confianza ${"%.2f".format(observation?.confidence ?: 0f)}")
        append(" · final ${observation?.distanceToEndM?.let { "%.1f m".format(it) } ?: "—"}")
        observation?.reason?.let { append("\nMotivo: $it") }
        output.segmentation?.qualityIssue?.let { append("\nIMAGEN ${it.uppercase()}") }
        controller.lastPerformance?.let {
            append("\n${"%.1f".format(it.analysesPerSecond)} análisis/s · retraso medio ${it.meanLatencyMs.toInt()} ms (máx ${it.maxLatencyMs})")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        controller?.release()
        imu?.stop()
        audio?.release()
    }
}

/** Dibuja la máscara de franjas y el eje del paso sobre la vista previa (ajustada, sin recortar). */
class DebugOverlayView(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)
    private var axis: FloatArray? = null
    private var imageWidth = 3
    private var imageHeight = 4
    private val maskPaint = Paint().apply { isFilterBitmap = false }
    private val axisPaint = Paint().apply { color = Color.YELLOW; strokeWidth = 8f; isAntiAlias = true }
    private val centrePaint = Paint().apply { color = Color.CYAN; strokeWidth = 4f; isAntiAlias = true }
    private val target = RectF()

    fun show(output: AlignerOutput?, pose: CameraPose?, intrinsics: CameraIntrinsics?, cameraHeightM: Float) {
        val segmentation = output?.segmentation
        if (segmentation == null) {
            bitmap = null; axis = null
            invalidate()
            return
        }
        imageWidth = segmentation.width
        imageHeight = segmentation.height
        if (pixels.size != imageWidth * imageHeight) {
            pixels = IntArray(imageWidth * imageHeight)
            bitmap = Bitmap.createBitmap(imageWidth, imageHeight, Bitmap.Config.ARGB_8888)
        }
        for (i in pixels.indices) {
            pixels[i] = when (segmentation.classes[i]) {
                SegmentClass.STRIPE -> 0x9000FF00.toInt()
                SegmentClass.CURB -> 0x90FF0000.toInt()
                SegmentClass.SIDEWALK -> 0x500000FF
                else -> 0
            }
        }
        (bitmap ?: Bitmap.createBitmap(imageWidth, imageHeight, Bitmap.Config.ARGB_8888).also { bitmap = it })
            .setPixels(pixels, 0, imageWidth, 0, 0, imageWidth, imageHeight)

        // Eje del paso: recta sobre el suelo por el centro de las franjas (si se conoce).
        axis = null
        val angle = output.fusedAngleDeg
        if (angle != null && pose != null && intrinsics != null && output.cameraInControl) {
            val projector = GroundProjector(intrinsics, pose, cameraHeightM, imageWidth, imageHeight)
            val alpha = Math.toRadians(angle.toDouble())
            val centre = -(output.observation?.lateralOffsetM ?: 0f)
            val cx = centre * cos(alpha).toFloat()
            val cy = -centre * sin(alpha).toFloat()
            val from = FloatArray(2)
            val to = FloatArray(2)
            projector.toImage(cx + 0.8f * sin(alpha).toFloat(), cy + 0.8f * cos(alpha).toFloat(), from)
            projector.toImage(cx + 5f * sin(alpha).toFloat(), cy + 5f * cos(alpha).toFloat(), to)
            axis = floatArrayOf(from[0], from[1], to[0], to[1])
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = minOf(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        val left = (width - imageWidth * scale) / 2f
        val top = (height - imageHeight * scale) / 2f
        target.set(left, top, left + imageWidth * scale, top + imageHeight * scale)
        bitmap?.let { canvas.drawBitmap(it, null, target, maskPaint) }
        // Línea central de la imagen: hacia dónde mira la persona.
        canvas.drawLine(width / 2f, target.top + target.height() * 0.4f, width / 2f, target.bottom, centrePaint)
        axis?.let {
            canvas.drawLine(left + it[0] * scale, top + it[1] * scale, left + it[2] * scale, top + it[3] * scale, axisPaint)
        }
    }
}
