package com.blindnav.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.blindnav.app.data.logging.BlackBox
import com.blindnav.app.ui.navigation.NavigationActivity

/**
 * Servicio en primer plano dueño de la guía (GuidanceSession): GPS, brújula, voz,
 * reproductor de la ruta, cámara del paso de cebra y caja negra siguen funcionando con
 * la pantalla apagada, con la app en segundo plano o si Android destruye la pantalla.
 *
 * Tipo `location` siempre, y `camera` cuando hay permiso de cámara (la cámara solo se
 * enciende en los pasos de cebra, pero Android exige declararlo al arrancar el
 * servicio, mientras la app aún está en pantalla).
 *
 * La notificación es permanente, accesible con TalkBack, y tiene el botón "Detener guía".
 */
class GuidanceForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    /** Sesión de la que este servicio es dueño; al destruirse el servicio, termina con él. */
    private var ownedSession: GuidanceSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            BlackBox.event("button", "notificacion_detener_guia")
            val listener = onStopRequested
            if (listener != null) listener() else {
                // No hay pantalla enganchada: el servicio termina la guía por sí mismo.
                GuidanceSession.end()
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Guía activa"
        try {
            val notification = buildNotification(text)
            val withCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            try {
                startForegroundWith(notification, withCamera)
            } catch (e: Exception) {
                // Si Android rechaza el tipo cámara, la guía por GPS debe seguir igualmente.
                if (!withCamera) throw e
                Log.w(TAG, "Sin tipo cámara en el servicio: ${e.message}")
                BlackBox.event("service", "camera_type_rejected: ${e.message}")
                startForegroundWith(notification, false)
            }
            acquireWakeLock()
            running = true
            ownedSession = GuidanceSession.current
            BlackBox.event("service", "foreground_started")
        } catch (e: Exception) {
            // Sin servicio la guía sigue funcionando con la pantalla encendida.
            Log.e(TAG, "No se pudo iniciar el servicio en primer plano", e)
            BlackBox.event("service", "foreground_failed: ${e.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWith(notification: Notification, withCamera: Boolean) {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (withCamera) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) types else 0)
    }

    /** Si el usuario cierra la app desde recientes, la guía termina: no debe quedar una notificación huérfana. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        BlackBox.event("service", "task_removed")
        GuidanceSession.end()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Guía en curso",
                NotificationManager.IMPORTANCE_LOW).apply {
                description = "Mantiene la guía de BlindNav con la pantalla apagada"
                setSound(null, null) // no debe tapar la voz de la guía
            })
        }
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, NavigationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT), immutable)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, GuidanceForegroundService::class.java).setAction(ACTION_STOP), immutable)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("BlindNav")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(open)
            .addAction(0, "Detener guía", stop)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BlindNav::GuidanceService")
            .apply { acquire(4 * 60 * 60 * 1000L) } // máximo 4 horas
    }

    override fun onDestroy() {
        running = false
        // La guía vive lo mismo que el servicio. (Si el servicio no llegó a arrancar en
        // primer plano, la guía sigue con la pantalla encendida y la cierra la pantalla.)
        // Solo la suya: si ya ha empezado una guía nueva, no se toca.
        ownedSession?.let { GuidanceSession.end(only = it) }
        ownedSession = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GuidanceService"
        private const val CHANNEL_ID = "guidance"
        private const val NOTIFICATION_ID = 41
        private const val ACTION_STOP = "com.blindnav.app.action.STOP_GUIDANCE"
        private const val EXTRA_TEXT = "text"

        @Volatile var running = false
            private set

        /** Lo fija la pantalla de navegación: qué hacer al pulsar "Detener guía". */
        @Volatile var onStopRequested: (() -> Unit)? = null

        fun start(context: Context, text: String) {
            try {
                ContextCompat.startForegroundService(context,
                    Intent(context, GuidanceForegroundService::class.java).putExtra(EXTRA_TEXT, text))
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo arrancar el servicio", e)
            }
        }

        fun stop(context: Context) {
            onStopRequested = null
            context.stopService(Intent(context, GuidanceForegroundService::class.java))
        }
    }
}
