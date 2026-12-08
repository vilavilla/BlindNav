package com.blindnav.app.data.logging

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import com.blindnav.app.domain.logging.SessionLogSink
import com.blindnav.app.domain.logging.SessionRecords
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Caja negra de sensores.
 *
 * Una sesión = una carpeta en el almacenamiento privado de la app
 * (`files/blackbox/sesion_AAAAMMDD_HHMMSS/`) con `session.jsonl` y, si el usuario
 * activó el vídeo, `frames/`. Nada sale del móvil si el usuario no lo comparte.
 *
 * Es un único punto de acceso para toda la app: quien quiera registrar algo llama a
 * BlackBox.log / event / say; si no hay sesión abierta, no hace nada.
 */
object BlackBox : SessionLogSink {
    private const val TAG = "BlackBox"
    private const val MAX_SESSIONS = 30

    @Volatile private var recorder: SessionRecorder? = null
    @Volatile private var appContext: Context? = null

    val isRecording: Boolean get() = recorder != null
    val currentSessionDirectory: File? get() = recorder?.directory

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun rootDirectory(context: Context): File = File(context.applicationContext.filesDir, "blackbox")

    /** Abre una sesión si el usuario tiene activado guardar datos. */
    @Synchronized
    fun startSession(context: Context, mode: String): Boolean {
        init(context)
        if (recorder != null) return true
        if (!BlackBoxSettings(context).logEnabled) return false
        return try {
            val name = "sesion_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val created = SessionRecorder(File(rootDirectory(context), name))
            created.logNow(SessionRecords.session(System.currentTimeMillis(), mode,
                "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})", appVersion(context)))
            recorder = created
            pruneOldSessions(context)
            true
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo abrir la sesión", e)
            false
        }
    }

    @Synchronized
    fun endSession() {
        recorder?.let {
            it.logNow(SessionRecords.event(System.currentTimeMillis(), "session_end"))
            it.close()
        }
        recorder = null
    }

    override fun log(record: Map<String, Any?>) {
        recorder?.log(record)
    }

    fun event(name: String, detail: String? = null) {
        recorder?.log(SessionRecords.event(System.currentTimeMillis(), name, detail))
    }

    fun say(text: String, priority: String) {
        recorder?.log(SessionRecords.say(System.currentTimeMillis(), text, priority))
    }

    fun saveFrame(jpeg: ByteArray, ms: Long, rotationDegrees: Int, quaternion: FloatArray?) {
        recorder?.saveFrame(jpeg, ms, rotationDegrees, quaternion)
    }

    /**
     * Guarda la traza de un cierre inesperado: siempre en `crashes/` y, si hay una sesión
     * abierta, también dentro de ella. Síncrono: el proceso muere justo después.
     */
    fun recordCrash(context: Context, threadName: String, stackTrace: String) {
        val now = System.currentTimeMillis()
        try {
            val crashes = File(rootDirectory(context), "crashes")
            crashes.mkdirs()
            File(crashes, "crash_$now.txt").writeText("thread: $threadName\n$stackTrace")
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo guardar la traza", e)
        }
        recorder?.let {
            it.logNow(SessionRecords.event(now, "crash", "thread: $threadName\n$stackTrace"))
            it.close()
        }
        recorder = null
    }

    /** Sesiones guardadas, de la más reciente a la más antigua. */
    fun sessions(context: Context): List<File> = rootDirectory(context)
        .listFiles { file -> file.isDirectory && file.name.startsWith("sesion_") }
        ?.sortedByDescending { it.name }.orEmpty()

    fun deleteAllSessions(context: Context): Int {
        val current = recorder?.directory
        val removable = sessions(context).filter { it != current }
        removable.forEach { it.deleteRecursively() }
        return removable.size
    }

    fun sizeBytes(directory: File): Long = directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Comprime la sesión y devuelve el Intent del menú de compartir de Android. */
    fun shareIntent(context: Context, session: File): Intent {
        val exports = File(context.cacheDir, "exports")
        exports.listFiles()?.forEach { it.delete() }
        val zip = SessionRecorder.zip(session, File(exports, session.name + ".zip"))
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", zip)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Recorrido BlindNav ${session.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Compartir recorrido")
    }

    private fun pruneOldSessions(context: Context) {
        // Caja negra rotatoria: se conservan las últimas sesiones para no llenar el móvil.
        sessions(context).drop(MAX_SESSIONS).forEach { it.deleteRecursively() }
    }

    private fun appVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (e: Exception) { "?" }
}
