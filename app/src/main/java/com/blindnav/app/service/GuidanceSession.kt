package com.blindnav.app.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.blindnav.app.data.db.BlindNavDatabase
import com.blindnav.app.data.db.entity.PathPoint
import com.blindnav.app.data.logging.BlackBox
import com.blindnav.app.data.sensors.ImuSensorSource
import com.blindnav.app.data.sensors.LocationSensorManager
import com.blindnav.app.data.sensors.UserOrientation
import com.blindnav.app.domain.logging.SessionRecords
import com.blindnav.app.domain.navigation.GeoCoordinate
import com.blindnav.app.domain.navigation.GuidedNavigationManager
import com.blindnav.app.domain.navigation.GuidedNavigationState
import com.blindnav.app.domain.navigation.NavigationEvent
import com.blindnav.app.domain.navigation.RouteGeometry
import com.blindnav.app.ui.audio.PriorityAudioManager
import com.blindnav.app.ui.crossing.CrossingAssistController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Sesión de guía: todo lo que debe seguir funcionando con la pantalla apagada o si
 * Android destruye la pantalla de navegación.
 *
 * Vive lo mismo que el servicio en primer plano (GuidanceForegroundService), no lo
 * mismo que una pantalla: GPS y brújula, voz, reproductor de la ruta, IMU, caja negra,
 * cámara del paso de cebra y, al grabar, el trazado de la ruta.
 *
 * NavigationActivity solo es una vista: se engancha a la sesión en curso, dibuja su
 * estado y le envía las pulsaciones. Si se destruye y se vuelve a crear, se engancha de
 * nuevo sin reiniciar la guía.
 */
class GuidanceSession private constructor(context: Context, val mode: String) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    val audioManager = PriorityAudioManager(appContext)
    val locationSensorManager = LocationSensorManager(appContext)
    val imuSource = ImuSensorSource(appContext, BlackBox)
    val guidedNavigationManager = GuidedNavigationManager(appContext, locationSensorManager, audioManager)
    val crossingAssist = CrossingAssistController(appContext, audioManager, locationSensorManager, imuSource)

    // ---------- Lo que la pantalla necesita para volver a engancharse ----------
    var routeId: Long = -1
    var destinationName: String = ""
    var destinationLat: Double = 0.0
    var destinationLon: Double = 0.0
    /** Trazado de la ruta en curso, para redibujarlo sin recalcularla. */
    var routeGeometry: List<GeoCoordinate> = emptyList()
    var followingSavedPath = false

    // ---------- Grabación ----------
    /** Ruta que se está grabando (modo grabación), o -1. */
    @Volatile var recordingRouteId: Long = -1
    @Volatile var stoppingRecording = false
    /** Serializa todas las escrituras de la grabación (trazado y tramos). */
    val recordingMutex = Mutex()
    private var lastPathPointTime = 0L
    private var lastRecordedCoordinate: GeoCoordinate? = null

    // ---------- Paso de cebra ----------
    private var routeCrossingActive = false
    @Volatile private var manualCrossingActive = false
    private var cameraPermissionWarned = false
    val isAligning: Boolean get() = crossingAssist.isAligning

    // ---------- Avisos de fiabilidad ----------
    private var lastGpsFixTimestamp = 0L
    private var gpsSignalWarningSent = false
    private var magneticWarningActive = false

    /** La pantalla, si está enganchada, recalcula rutas de destino nuevo. */
    @Volatile var onRerouteRequested: (() -> Unit)? = null

    var started = false
        private set

    /** Arranca sensores, caja negra y vigilancia. Llamar con la app en pantalla y permisos concedidos. */
    fun start() {
        if (started) return
        started = true
        BlackBox.startSession(appContext, mode)
        imuSource.start()
        locationSensorManager.magneticInterference = { imuSource.hasSustainedMagneticInterference() }
        locationSensorManager.onLocation = { location ->
            BlackBox.log(SessionRecords.gps(System.currentTimeMillis(), location.time, location.latitude,
                location.longitude, location.accuracy, location.speed,
                if (location.hasBearing()) location.bearing else null, location.provider))
        }
        locationSensorManager.onCompass = { heading, accuracy ->
            BlackBox.log(SessionRecords.compass(System.currentTimeMillis(), heading, accuracy, imuSource.fieldMicroTesla))
        }
        guidedNavigationManager.sessionLog = BlackBox
        val settings = com.blindnav.app.data.logging.BlackBoxSettings(appContext)
        guidedNavigationManager.stepCount = { imuSource.stepCount }
        guidedNavigationManager.strideMeters = settings.strideMeters
        guidedNavigationManager.onStrideCalibrated = { settings.strideMeters = it }
        guidedNavigationManager.externalCrossingGuidance = { crossingAssist.cameraInControl }
        crossingAssist.onCompleted = { manualCrossingActive = false }
        if (hasCameraPermission()) crossingAssist.setVideoLogging(true)
        locationSensorManager.startTracking()

        scope.launch { guidedNavigationManager.state.collect { syncCrossingCamera(it) } }
        scope.launch {
            guidedNavigationManager.events.collect { event ->
                when (event) {
                    is NavigationEvent.RerouteRequested -> handleOffRoute(event)
                }
            }
        }
        scope.launch {
            locationSensorManager.orientationFlow.collect { orientation ->
                lastGpsFixTimestamp = orientation.timestamp
                if (System.currentTimeMillis() - orientation.timestamp < 10_000L) gpsSignalWarningSent = false
                if (mode == MODE_RECORDING && recordingRouteId > 0) savePathPoint(orientation)
            }
        }
        scope.launch {
            while (isActive) {
                checkGpsSignal()
                checkMagneticInterference()
                delay(2_000L)
            }
        }
    }

    private fun release() {
        scope.cancel()
        crossingAssist.release()
        imuSource.stop()
        guidedNavigationManager.release()
        locationSensorManager.stopTracking()
        audioManager.release()
        BlackBox.endSession()
    }

    // ============================================
    // GRABACIÓN: el trazado se guarda aunque no haya pantalla
    // ============================================

    private fun savePathPoint(orientation: UserOrientation) {
        if (stoppingRecording) return
        val now = System.currentTimeMillis()
        if (now - orientation.timestamp !in 0..5_000L || orientation.accuracy !in 0f..10f) return
        val coordinate = GeoCoordinate(orientation.latitude, orientation.longitude)
        val moved = lastRecordedCoordinate?.let { RouteGeometry.distanceMeters(it, coordinate) } ?: Double.MAX_VALUE
        if (moved < 2.0 || now - lastPathPointTime <= 1_000L) return
        lastPathPointTime = now
        lastRecordedCoordinate = coordinate
        val routeId = recordingRouteId
        scope.launch {
            try {
                recordingMutex.withLock {
                    BlindNavDatabase.getInstance(appContext).pathPointDao().insert(PathPoint(
                        routeId = routeId, latitude = orientation.latitude,
                        longitude = orientation.longitude, timestamp = now))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error guardando trazado", e)
                BlackBox.event("error", "trazado_no_guardado: ${e.message}")
            }
        }
    }

    // ============================================
    // AVISOS DE FIABILIDAD
    // ============================================

    private fun handleOffRoute(event: NavigationEvent.RerouteRequested) {
        BlackBox.event("off_route", "dist=${event.distanceMeters.toInt()} dir=${event.direction}")
        if (followingSavedPath) {
            // Una ruta grabada a pie no se recalcula: se indica hacia dónde queda.
            val where = event.direction?.let { ", $it" } ?: ""
            audioManager.speakNavigation("Te has alejado de la ruta grabada. " +
                "La ruta está a unos ${event.distanceMeters.toInt()} metros$where. Detente y oriéntate hacia ella.")
            return
        }
        val reroute = onRerouteRequested
        if (reroute != null) reroute()
        else audioManager.speakNavigation("Te has alejado de la ruta. Detente y abre BlindNav para recalcularla.")
    }

    private fun checkGpsSignal() {
        val withoutSignal = System.currentTimeMillis() - lastGpsFixTimestamp
        if (lastGpsFixTimestamp > 0 && withoutSignal > 10_000L && !gpsSignalWarningSent) {
            gpsSignalWarningSent = true
            audioManager.speakSystem("Buscando señal GPS...")
            BlackBox.event("unreliable", "gps_sin_senal")
        }
    }

    /** Brújula dudosa por interferencia magnética → decirlo y pedir el gesto del ocho. */
    private fun checkMagneticInterference() {
        val interference = imuSource.hasSustainedMagneticInterference()
        if (interference && !magneticWarningActive) {
            magneticWarningActive = true
            BlackBox.event("unreliable", "interferencia_magnetica uT=${imuSource.fieldMicroTesla}")
            audioManager.speakNavigation("Interferencia magnética: la brújula no es fiable. " +
                "Aléjate de objetos metálicos y mueve el móvil dibujando un ocho en el aire.")
        } else if (!interference && magneticWarningActive) {
            magneticWarningActive = false
            audioManager.speakSystem("Brújula recuperada.")
        }
    }

    // ============================================
    // PASO DE CEBRA
    // ============================================

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun canUseCrossingCamera(): Boolean {
        if (hasCameraPermission()) return true
        if (!cameraPermissionWarned) {
            cameraPermissionWarned = true
            audioManager.confirm("Sin permiso de cámara: en el paso de cebra solo te guío con la brújula.")
        }
        return false
    }

    /**
     * La cámara se enciende sola al entrar en un tramo de paso de cebra de la ruta y se
     * apaga al salir, para ahorrar batería.
     */
    private fun syncCrossingCamera(navState: GuidedNavigationState) {
        if (mode != MODE_NAVIGATION) return
        val inCrossing = navState.isActive && navState.isInCrossingMode
        if (inCrossing && !routeCrossingActive) {
            routeCrossingActive = true
            if (canUseCrossingCamera()) crossingAssist.startAlignment(navState.crossingTargetBearing)
        } else if (!inCrossing && routeCrossingActive) {
            routeCrossingActive = false
            if (!manualCrossingActive) crossingAssist.stopAlignment()
        }
    }

    /**
     * Al grabar un paso de cebra: enciende la cámara unos segundos y mide hacia dónde van
     * las franjas (rumbo del eje del paso). Así la ruta guarda la dirección exacta del paso y
     * no solo la de la brújula. [onResult] recibe el rumbo, o null si no se vieron franjas.
     */
    fun measureCrossingAxis(onResult: (Float?) -> Unit) {
        if (!hasCameraPermission()) { onResult(null); return }
        scope.launch {
            crossingAssist.silent = true
            crossingAssist.startAlignment(null)
            val samples = ArrayList<Float>()
            val until = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < until && samples.size < 12) {
                delay(150L)
                val output = crossingAssist.output.value ?: continue
                val angle = output.fusedAngleDeg ?: continue
                val confidence = output.observation?.confidence ?: 0f
                if (!output.cameraInControl || confidence < 0.5f || output.observation?.detected != true) continue
                samples += ((locationSensorManager.getLastKnownBearing() + angle) % 360f + 360f) % 360f
            }
            crossingAssist.stopAlignment()
            crossingAssist.silent = false
            onResult(if (samples.size >= 5) circularMedian(samples) else null)
        }
    }

    private fun circularMedian(values: List<Float>): Float {
        val reference = values.first()
        val unwrapped = values.map { reference + RouteGeometry.signedHeadingError(reference, it) }.sorted()
        return ((unwrapped[unwrapped.size / 2] % 360f) + 360f) % 360f
    }

    /** Alineación activada a mano, fuera de un tramo de paso de cebra grabado. */
    fun toggleManualCrossing() {
        if (crossingAssist.isAligning) {
            manualCrossingActive = false
            if (!routeCrossingActive) crossingAssist.stopAlignment()
            audioManager.confirm("Cámara del paso de cebra apagada.")
        } else if (canUseCrossingCamera()) {
            manualCrossingActive = true
            crossingAssist.startAlignment(guidedNavigationManager.state.value.crossingTargetBearing)
            audioManager.confirm("Cámara del paso de cebra encendida. Busco las franjas. Apunta la cámara hacia delante y algo hacia el suelo." +
                if (crossingAssist.experimentalDetector) " Detector experimental." else "")
        }
    }

    companion object {
        private const val TAG = "GuidanceSession"
        const val MODE_NAVIGATION = "navigation"
        const val MODE_RECORDING = "recording"

        /** Sesión en curso, o null si no hay guía activa. */
        @Volatile var current: GuidanceSession? = null
            private set

        /** Crea la sesión (sin arrancar sensores todavía). Termina cualquier sesión anterior. */
        @Synchronized
        fun begin(context: Context, mode: String): GuidanceSession {
            end()
            return GuidanceSession(context, mode).also { current = it }
        }

        /**
         * Termina la guía y libera todo. Seguro aunque no haya sesión.
         * @param only si se indica, solo termina esa sesión (no una más nueva)
         */
        @Synchronized
        fun end(only: GuidanceSession? = null) {
            val session = current ?: return
            if (only != null && only !== session) return
            current = null
            try { session.release() } catch (e: Exception) { Log.e(TAG, "Error cerrando la sesión", e) }
        }
    }
}
