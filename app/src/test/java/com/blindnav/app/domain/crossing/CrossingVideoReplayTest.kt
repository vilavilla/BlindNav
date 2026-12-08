package com.blindnav.app.domain.crossing

import com.blindnav.app.domain.crossing.SyntheticCrosswalk.Scene
import com.blindnav.app.domain.logging.JsonLine
import com.blindnav.app.domain.logging.SessionRecords
import com.blindnav.app.domain.logging.long
import com.blindnav.app.domain.logging.num
import com.blindnav.app.domain.logging.str
import com.blindnav.app.domain.sensors.DeviceOrientationMath
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.cos
import kotlin.math.sin

/**
 * Reproduce en el ordenador el VÍDEO de una sesión de la caja negra (fotogramas +
 * orientación del móvil) por el mismo alineador que usa la app, y devuelve los avisos
 * que habría dado.
 *
 * Para probar con un paso de cebra real: copiar la carpeta de la sesión exportada
 * (con `session.jsonl` y `frames/`) a `app/src/test/resources/sessions/paso_real/` y
 * ejecutar las pruebas. Ver ml/README.md.
 */
/**
 * JPEG en la JVM de pruebas. Las pruebas de Android se compilan contra android.jar, que
 * no trae javax.imageio, así que se llama por reflexión (el JDK sí lo tiene al ejecutar).
 */
class DecodedImage(val width: Int, val height: Int, val rgb: IntArray) {
    fun getRGB(x: Int, y: Int): Int = rgb[y * width + x]
}

object Jpeg {
    private val imageIO = Class.forName("javax.imageio.ImageIO")
    private val bufferedImage = Class.forName("java.awt.image.BufferedImage")
    private val int = Int::class.javaPrimitiveType!!

    fun read(file: File): DecodedImage? {
        val image = imageIO.getMethod("read", File::class.java).invoke(null, file) ?: return null
        val w = bufferedImage.getMethod("getWidth").invoke(image) as Int
        val h = bufferedImage.getMethod("getHeight").invoke(image) as Int
        val rgb = bufferedImage.getMethod("getRGB", int, int, int, int, IntArray::class.java, int, int)
            .invoke(image, 0, 0, w, h, null, 0, w) as IntArray
        return DecodedImage(w, h, rgb)
    }

    fun write(width: Int, height: Int, rgb: IntArray, file: File) {
        val image = bufferedImage.getConstructor(int, int, int).newInstance(width, height, 1) // TYPE_INT_RGB
        bufferedImage.getMethod("setRGB", int, int, int, int, IntArray::class.java, int, int)
            .invoke(image, 0, 0, width, height, rgb, 0, width)
        imageIO.getMethod("write", Class.forName("java.awt.image.RenderedImage"), String::class.java, File::class.java)
            .invoke(null, image, "jpg", file)
    }
}

object CrossingVideoReplayer {
    data class Spoken(val ms: Long, val text: String)
    data class Result(val frames: Int, val spoken: List<Spoken>, val outputs: List<AlignerOutput>)

    fun replay(sessionDirectory: File, aligner: CrosswalkAligner = CrosswalkAligner(ClassicStripeSegmenter()),
               intrinsics: CameraIntrinsics = CameraIntrinsics.DEFAULT_PORTRAIT, analysisWidth: Int = 240): Result {
        val spoken = ArrayList<Spoken>()
        val outputs = ArrayList<AlignerOutput>()
        var previousHeading: Float? = null
        var started = false
        File(sessionDirectory, "session.jsonl").forEachLine { line ->
            val record = try { JsonLine.parse(line) } catch (e: Exception) { return@forEachLine }
            if (record.str("t") != "frame") return@forEachLine
            val ms = record.long("ms") ?: return@forEachLine
            val image = Jpeg.read(File(sessionDirectory, record.str("file") ?: return@forEachLine)) ?: return@forEachLine
            val quaternion = (record["q"] as? List<*>)?.map { (it as Number).toFloat() }?.toFloatArray()
            val pose = quaternion?.let { DeviceOrientationMath.cameraPose(DeviceOrientationMath.rotationMatrix(it)) }
            // Giro entre fotogramas a partir del rumbo de la cámara (equivale al giroscopio integrado).
            val yaw = if (pose != null && previousHeading != null) {
                var delta = pose.headingDeg - previousHeading!!
                while (delta > 180f) delta -= 360f
                while (delta < -180f) delta += 360f
                delta
            } else 0f
            previousHeading = pose?.headingDeg
            if (!started) { aligner.start(ms); started = true }
            val output = aligner.process(AlignerInput(toFrame(image, (record.num("rot") ?: 0.0).toInt(), analysisWidth, ms),
                pose, intrinsics, yaw, null, false, ms))
            outputs += output
            output.cue?.speech?.let { spoken += Spoken(ms, it) }
        }
        return Result(outputs.size, spoken, outputs)
    }

    /** JPEG tal como salió del sensor → brillo enderezado y reducido. */
    private fun toFrame(image: DecodedImage, rotation: Int, analysisWidth: Int, ms: Long): CameraFrame {
        val w = image.width
        val h = image.height
        val quarter = rotation == 90 || rotation == 270
        val uprightW = if (quarter) h else w
        val uprightH = if (quarter) w else h
        val factor = maxOf(1, uprightW / analysisWidth)
        val outW = uprightW / factor
        val outH = uprightH / factor
        val luma = ByteArray(outW * outH)
        for (y in 0 until outH) for (x in 0 until outW) {
            val ux = x * factor
            val uy = y * factor
            val rgb = when (rotation) {
                90 -> image.getRGB(uy, h - 1 - ux)
                180 -> image.getRGB(w - 1 - ux, h - 1 - uy)
                270 -> image.getRGB(w - 1 - uy, ux)
                else -> image.getRGB(ux, uy)
            }
            val gray = (299 * ((rgb shr 16) and 0xFF) + 587 * ((rgb shr 8) and 0xFF) + 114 * (rgb and 0xFF)) / 1000
            luma[y * outW + x] = gray.toByte()
        }
        return CameraFrame(outW, outH, luma, ms)
    }
}

class CrossingVideoReplayTest {
    @get:Rule val folder = TemporaryFolder()

    /** Escribe una sesión con vídeo sintético en el mismo formato que la caja negra. */
    private fun writeSession(scenes: List<Scene?>): File {
        val directory = folder.newFolder("sesion_video")
        File(directory, "frames").mkdirs()
        // Móvil vertical inclinado 35° hacia el suelo, mirando al norte.
        val half = Math.toRadians(55.0 / 2)
        val quaternion = floatArrayOf(sin(half).toFloat(), 0f, 0f, cos(half).toFloat())
        val pose = DeviceOrientationMath.cameraPose(DeviceOrientationMath.rotationMatrix(quaternion))
        val lines = ArrayList<String>()
        scenes.forEachIndexed { index, scene ->
            val ms = 1_000L + index * 100L
            val frame = SyntheticCrosswalk.frame(scene, pose)
            val rgb = IntArray(frame.width * frame.height) {
                val v = frame.luma[it].toInt() and 0xFF
                (v shl 16) or (v shl 8) or v
            }
            Jpeg.write(frame.width, frame.height, rgb, File(directory, "frames/$ms.jpg"))
            lines += JsonLine.encode(SessionRecords.frame(ms, "frames/$ms.jpg", 0, quaternion))
        }
        File(directory, "session.jsonl").writeText(lines.joinToString("\n"))
        return directory
    }

    @Test fun `recorded video of a crossing replays to the right cues`() {
        val scenes = List(8) { Scene(angleDeg = 20f) } +          // llega torcida
            List(25) { Scene(angleDeg = 1f, offsetM = 0f) } +      // se endereza
            List(8) { Scene(firstStripeM = -1.6f, stripes = 4) } + // últimas franjas
            List(10) { null as Scene? }                            // ya no hay franjas
        val result = CrossingVideoReplayer.replay(writeSession(scenes),
            intrinsics = SyntheticCrosswalk.INTRINSICS)
        assertEquals(scenes.size, result.frames)
        val texts = result.spoken.map { it.text }
        assertEquals("Gira un poco a la derecha", texts.first())
        assertTrue(texts.contains("Vas recto"))
        assertEquals("Final del paso de cebra", texts.last())
        assertTrue(texts.none { it.contains("cruza", ignoreCase = true) && !it.contains("paso de cebra") })
    }

    @Test fun `video without stripes never gives a direction`() {
        val result = CrossingVideoReplayer.replay(writeSession(List(40) { null }),
            intrinsics = SyntheticCrosswalk.INTRINSICS)
        assertTrue(result.outputs.none { it.cue?.pan != null && it.cue!!.pan != 0 })
        assertEquals(listOf("No veo el paso de cebra, detente"), result.spoken.map { it.text })
    }

    /** Se ejecuta solo si se ha copiado una sesión real a src/test/resources/sessions/paso_real/. */
    @Test fun `real crossing recording replays without giving directions on bad frames`() {
        val real = File("src/test/resources/sessions/paso_real")
        assumeTrue("No hay grabación real todavía", File(real, "session.jsonl").exists())
        val result = CrossingVideoReplayer.replay(real)
        assertTrue(result.frames > 0)
        println("Avisos en la grabación real:")
        result.spoken.forEach { println("  ${it.ms}  ${it.text}") }
        // Con imagen no fiable nunca hay indicación de lado.
        result.outputs.filter { it.segmentation?.qualityIssue != null }
            .forEach { assertTrue(it.cue == null || it.cue!!.pan == 0) }
    }
}
