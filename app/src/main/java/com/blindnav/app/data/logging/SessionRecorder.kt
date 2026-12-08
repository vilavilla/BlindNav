package com.blindnav.app.data.logging

import com.blindnav.app.domain.logging.JsonLine
import com.blindnav.app.domain.logging.SessionLogSink
import com.blindnav.app.domain.logging.SessionRecords
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Grabador de una sesión de la caja negra.
 *
 * Escribe un archivo `session.jsonl` (un registro JSON por línea) y, si el usuario
 * activó el vídeo, los fotogramas en `frames/`. Se escribe en texto sin comprimir para
 * que un cierre brusco pierda como mucho el último segundo; la compresión se hace al
 * exportar (zip).
 *
 * Solo usa java.io: se puede probar en la JVM. Nunca lanza: un fallo de disco no debe
 * interrumpir la guía.
 */
class SessionRecorder(
    val directory: File,
    private val clock: () -> Long = System::currentTimeMillis
) : SessionLogSink, Closeable {

    val logFile = File(directory, LOG_NAME)
    private val lock = Any()
    private var writer: BufferedWriter? = null
    private var lastFlushMs = 0L
    @Volatile var failed = false
        private set

    init {
        try {
            directory.mkdirs()
            writer = BufferedWriter(OutputStreamWriter(FileOutputStream(logFile, true), Charsets.UTF_8), 16 * 1024)
        } catch (e: Exception) {
            failed = true
        }
    }

    override fun log(record: Map<String, Any?>) = write(record, flush = record["t"] !in HIGH_RATE_TYPES)

    /** Escribe y vuelca a disco inmediatamente (errores graves, cierre). */
    fun logNow(record: Map<String, Any?>) = write(record, flush = true)

    private fun write(record: Map<String, Any?>, flush: Boolean) {
        synchronized(lock) {
            val out = writer ?: return
            try {
                out.write(JsonLine.encode(record))
                out.newLine()
                val now = clock()
                if (flush || now - lastFlushMs >= FLUSH_INTERVAL_MS) {
                    out.flush()
                    lastFlushMs = now
                }
            } catch (e: Exception) {
                failed = true
            }
        }
    }

    /** Guarda un fotograma JPEG y deja en el log su nombre y la orientación del móvil. */
    fun saveFrame(jpeg: ByteArray, ms: Long, rotationDegrees: Int, quaternion: FloatArray?) {
        try {
            val frames = File(directory, FRAMES_DIR)
            frames.mkdirs()
            val name = "$ms.jpg"
            File(frames, name).writeBytes(jpeg)
            log(SessionRecords.frame(ms, "$FRAMES_DIR/$name", rotationDegrees, quaternion))
        } catch (e: Exception) {
            failed = true
        }
    }

    override fun close() {
        synchronized(lock) {
            try { writer?.flush(); writer?.close() } catch (e: Exception) { failed = true }
            writer = null
        }
    }

    companion object {
        const val LOG_NAME = "session.jsonl"
        const val FRAMES_DIR = "frames"
        private const val FLUSH_INTERVAL_MS = 1_000L
        private val HIGH_RATE_TYPES = setOf("imu", "compass", "gps", "frame", "crossing", "nav")

        fun readLines(sessionDirectory: File): List<String> =
            File(sessionDirectory, LOG_NAME).takeIf { it.exists() }?.readLines(Charsets.UTF_8).orEmpty()

        /** Comprime una sesión completa (log y fotogramas) para compartirla. */
        fun zip(sessionDirectory: File, target: File): File {
            target.parentFile?.mkdirs()
            ZipOutputStream(FileOutputStream(target)).use { zip ->
                sessionDirectory.walkTopDown().filter { it.isFile }.forEach { file ->
                    val entry = sessionDirectory.name + "/" +
                        file.relativeTo(sessionDirectory).path.replace(File.separatorChar, '/')
                    zip.putNextEntry(ZipEntry(entry))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            return target
        }
    }
}
