package com.blindnav.app.crash

import android.content.Context
import android.content.Intent
import android.util.Log
import com.blindnav.app.data.logging.BlackBox
import com.blindnav.app.data.logging.BlackBoxSettings
import com.blindnav.app.ui.home.HomeActivity
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 🚨 GlobalExceptionHandler - Cierres inesperados accesibles
 *
 * Una persona ciega no puede leer una traza en pantalla. Cuando la app falla:
 * 1. La traza se guarda en la caja negra (carpeta `crashes/` y sesión abierta).
 * 2. Se deja una marca para que la pantalla principal lo diga en voz alta:
 *    "La aplicación ha tenido un problema y se ha reiniciado. Tu ruta está guardada".
 * 3. La app vuelve a la pantalla principal.
 *
 * Las rutas se guardan punto a punto en la base de datos mientras se graban, así que
 * un cierre no pierde lo ya grabado.
 */
class GlobalExceptionHandler(
    private val applicationContext: Context,
    private val defaultHandler: Thread.UncaughtExceptionHandler?
) : Thread.UncaughtExceptionHandler {

    companion object {
        private const val TAG = "GlobalExceptionHandler"
        private const val RESTART_LOOP_GUARD_MS = 15_000L
        const val CRASH_MESSAGE = "La aplicación ha tenido un problema y se ha reiniciado. Tu ruta está guardada."

        fun install(context: Context) {
            val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler(
                GlobalExceptionHandler(context.applicationContext, defaultHandler))
            Log.d(TAG, "GlobalExceptionHandler instalado")
        }

        /** Devuelve true (una sola vez) si hay un cierre inesperado pendiente de anunciar. */
        fun consumePendingCrash(context: Context): Boolean {
            val settings = BlackBoxSettings(context)
            if (settings.crashPendingAt == 0L) return false
            settings.crashPendingAt = 0L
            return true
        }
    }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        try {
            Log.e(TAG, "Cierre inesperado en el hilo ${thread.name}", throwable)
            val now = System.currentTimeMillis()
            BlackBox.recordCrash(applicationContext, thread.name, stackTraceOf(throwable))

            val settings = BlackBoxSettings(applicationContext)
            settings.crashPendingAt = now
            // Si falla nada más reiniciarse, no entrar en un bucle de reinicios.
            if (now - settings.lastCrashRestartAt < RESTART_LOOP_GUARD_MS) {
                defaultHandler?.uncaughtException(thread, throwable)
                return
            }
            settings.lastCrashRestartAt = now

            applicationContext.startActivity(Intent(applicationContext, HomeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            })
            android.os.Process.killProcess(android.os.Process.myPid())
            System.exit(10)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo reiniciar; se delega en el sistema", e)
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun stackTraceOf(throwable: Throwable): String {
        val writer = StringWriter()
        throwable.printStackTrace(PrintWriter(writer))
        return writer.toString()
    }
}
