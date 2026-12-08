package com.blindnav.app.data.crossing

import android.content.Context
import android.util.Log
import com.blindnav.app.domain.crossing.CameraFrame
import com.blindnav.app.domain.crossing.ClassicStripeSegmenter
import com.blindnav.app.domain.crossing.CrosswalkSegmenter
import com.blindnav.app.domain.crossing.Segmentation
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Detector de franjas con un modelo de segmentación en LiteRT / TensorFlow Lite.
 *
 * Contrato del modelo (ver ml/README.md):
 * - Entrada:  [1, H, W, 3] float32, RGB en 0..1.
 * - Salida:   [1, h, w, C] float32 con una puntuación por clase, o [1, h, w] con el
 *             índice de clase. Clases: 0 fondo, 1 franja_paso_cebra, 2 calzada, 3 acera,
 *             4 bordillo, (5 semaforo_peatones, 6 vehiculo).
 *
 * Aceleración: GPU si el delegado está disponible, si no NNAPI, si no CPU.
 */
class TfliteCrosswalkSegmenter private constructor(
    private val interpreter: Interpreter,
    private val delegate: Delegate?,
    private val accelerator: String
) : CrosswalkSegmenter {

    override val name: String get() = "tflite-$MODEL_ASSET ($accelerator)"
    override val experimental = false

    private val inputShape = interpreter.getInputTensor(0).shape()   // [1, H, W, 3]
    private val inputH = inputShape[1]
    private val inputW = inputShape[2]
    private val outputTensor = interpreter.getOutputTensor(0)
    private val outputShape = outputTensor.shape()
    private val outH = outputShape[1]
    private val outW = outputShape[2]
    private val classCount = if (outputShape.size >= 4) outputShape[3] else 0
    private val input = ByteBuffer.allocateDirect(inputH * inputW * 3 * 4).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(outputTensor.numBytes()).order(ByteOrder.nativeOrder())
    private val quality = ClassicStripeSegmenter()

    override fun segment(frame: CameraFrame): Segmentation {
        val (score, issue) = quality.assessQuality(frame)
        if (issue != null) return Segmentation(outW, outH, ByteArray(outW * outH), score, issue)

        val rgb = frame.rgb?.invoke(inputW, inputH)
        input.rewind()
        if (rgb != null) {
            for (pixel in rgb) {
                input.putFloat(((pixel shr 16) and 0xFF) / 255f)
                input.putFloat(((pixel shr 8) and 0xFF) / 255f)
                input.putFloat((pixel and 0xFF) / 255f)
            }
        } else {
            // Sin color: se repite el brillo en los tres canales.
            for (y in 0 until inputH) for (x in 0 until inputW) {
                val v = (frame.luma[(y * frame.height / inputH) * frame.width + x * frame.width / inputW].toInt() and 0xFF) / 255f
                input.putFloat(v); input.putFloat(v); input.putFloat(v)
            }
        }
        input.rewind()
        output.rewind()
        interpreter.run(input, output)
        output.rewind()

        val classes = ByteArray(outW * outH)
        when {
            classCount > 0 && outputTensor.dataType() == DataType.FLOAT32 -> for (i in classes.indices) {
                var best = 0
                var bestScore = Float.NEGATIVE_INFINITY
                for (c in 0 until classCount) {
                    val value = output.float
                    if (value > bestScore) { bestScore = value; best = c }
                }
                classes[i] = best.toByte()
            }
            outputTensor.dataType() == DataType.FLOAT32 -> for (i in classes.indices) classes[i] = output.float.toInt().toByte()
            outputTensor.dataType() == DataType.INT32 -> for (i in classes.indices) classes[i] = output.int.toByte()
            outputTensor.dataType() == DataType.INT64 -> for (i in classes.indices) classes[i] = output.long.toByte()
            else -> output.get(classes, 0, minOf(classes.size, output.remaining()))
        }
        return Segmentation(outW, outH, classes, score, null)
    }

    override fun close() {
        try { interpreter.close() } catch (e: Exception) { /* ya cerrado */ }
        try { (delegate as? java.io.Closeable)?.close() } catch (e: Exception) { /* ya cerrado */ }
    }

    companion object {
        private const val TAG = "TfliteSegmenter"
        const val MODEL_ASSET = "crosswalk_seg.tflite"

        fun hasModel(context: Context): Boolean = try {
            context.assets.list("")?.contains(MODEL_ASSET) == true
        } catch (e: Exception) { false }

        /** Carga el modelo de assets; null si no hay modelo o no se puede ejecutar. */
        fun createOrNull(context: Context): TfliteCrosswalkSegmenter? {
            if (!hasModel(context)) return null
            val model = try {
                val bytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
                ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply { put(bytes); rewind() }
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo leer el modelo", e)
                return null
            }
            // 1) GPU, si la librería del delegado está en el APK.
            try {
                val gpu = Class.forName("org.tensorflow.lite.gpu.GpuDelegate").getDeclaredConstructor().newInstance() as Delegate
                try {
                    return checked(Interpreter(model, Interpreter.Options().addDelegate(gpu)), gpu, "GPU")
                } catch (e: Throwable) {
                    (gpu as? java.io.Closeable)?.close()
                    Log.w(TAG, "GPU no disponible: ${e.message}")
                }
            } catch (e: Throwable) {
                Log.i(TAG, "Sin delegado de GPU")
            }
            // 2) NNAPI.
            try {
                model.rewind()
                return checked(Interpreter(model, Interpreter.Options().setUseNNAPI(true)), null, "NNAPI")
            } catch (e: Throwable) {
                Log.w(TAG, "NNAPI no disponible: ${e.message}")
            }
            // 3) CPU.
            return try {
                model.rewind()
                checked(Interpreter(model, Interpreter.Options().setNumThreads(4)), null, "CPU")
            } catch (e: Throwable) {
                Log.e(TAG, "El modelo no se puede ejecutar", e)
                null
            }
        }

        private fun checked(interpreter: Interpreter, delegate: Delegate?, accelerator: String): TfliteCrosswalkSegmenter {
            val shape = interpreter.getInputTensor(0).shape()
            require(shape.size == 4 && shape[3] == 3 && interpreter.getInputTensor(0).dataType() == DataType.FLOAT32) {
                "Entrada del modelo no admitida: ${shape.joinToString()}"
            }
            require(interpreter.getOutputTensor(0).shape().size >= 3) { "Salida del modelo no admitida" }
            return TfliteCrosswalkSegmenter(interpreter, delegate, accelerator)
        }
    }
}

/** Elige el detector: el modelo de IA si está en el APK; si no, el clásico experimental. */
object CrosswalkSegmenterFactory {
    fun create(context: Context): CrosswalkSegmenter =
        TfliteCrosswalkSegmenter.createOrNull(context.applicationContext) ?: ClassicStripeSegmenter()
}
