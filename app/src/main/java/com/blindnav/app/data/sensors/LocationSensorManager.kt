package com.blindnav.app.data.sensors

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * UserOrientation - Estado de orientación del usuario
 * 
 * @property latitude Latitud GPS
 * @property longitude Longitud GPS
 * @property bearing Azimut/heading en grados (0-360, donde 0=Norte)
 * @property accuracy Precisión del GPS en metros
 * @property speed Velocidad en m/s (para optimización de GPS bearing en Pocket Mode)
 * @property timestamp Timestamp de la medición
 */
data class UserOrientation(
    val latitude: Double,
    val longitude: Double,
    val bearing: Float,
    val accuracy: Float,
    val speed: Float = 0f,
    val timestamp: Long = System.currentTimeMillis()
) {
    /**
     * Convierte a Location de Android para cálculos de distancia/bearing.
     */
    fun toLocation(): Location {
        return Location("UserOrientation").apply {
            latitude = this@UserOrientation.latitude
            longitude = this@UserOrientation.longitude
            bearing = this@UserOrientation.bearing
            accuracy = this@UserOrientation.accuracy
            speed = this@UserOrientation.speed
        }
    }
}

/**
 * LocationSensorManager - Gestor de sensores de ubicación y orientación
 * 
 * Combina:
 * - GPS (FusedLocationProviderClient) para posición precisa
 * - Brújula (Magnetómetro + Acelerómetro) para orientación (heading)
 * 
 * Emite un Flow<UserOrientation> con la posición y hacia dónde mira el usuario.
 */
class LocationSensorManager(
    private val context: Context
) : SensorEventListener {
    
    companion object {
        private const val TAG = "LocationSensorManager"
        
        // Intervalo de actualización GPS (milisegundos)
        private const val GPS_UPDATE_INTERVAL = 2000L
        private const val GPS_FASTEST_INTERVAL = 1000L
        
        // ✓ MEJORADO: Filtro low-pass MUY agresivo para eliminar jitter
        // smoothAzimuth = (azimuth * 0.05) + (lastAzimuth * 0.95)
        private const val COMPASS_ALPHA = 0.05f // Era 0.15f - Ahora MUCHO más estable
    }
    
    // ============================================
    // FLUJOS DE DATOS
    // ============================================
    
    private val _orientationFlow = MutableSharedFlow<UserOrientation>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val orientationFlow: Flow<UserOrientation> = _orientationFlow.asSharedFlow()
    
    private val _isTracking = MutableStateFlow(false)
    val isTracking: StateFlow<Boolean> = _isTracking.asStateFlow()
    
    // ============================================
    // COMPONENTES DE SENSORES
    // ============================================
    
    // GPS
    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context)
    
    private var locationCallback: LocationCallback? = null
    
    // ✓ BRÚJULA MEJORADA: Rotation Vector (fusión de sensores por hardware)
    // ABANDONA: Magnetometer + Accelerometer (antiguos, inestables)
    // USA: TYPE_ROTATION_VECTOR (fusión por hardware de acelerómetro + giróscopos + magnetómetro)
    private val sensorManager: SensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    
    private val rotationVectorSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    
    // Fallback si el dispositivo no tiene Rotation Vector
    private val accelerometer: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    
    private val magnetometer: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    
    // Últimas lecturas de sensores
    private var lastAccelerometer = FloatArray(3)
    private var lastMagnetometer = FloatArray(3)
    private var hasAccelerometer = false
    private var hasMagnetometer = false
    
    // ✓ Rotation Vector (modo prioritario)
    private var usingRotationVector = false
    private var lastRotationVector = FloatArray(4)
    
    // Matrices de rotación
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    
    // Estado actual
    private var currentLocation: Location? = null
    private var currentBearing: Float = 0f
    private var smoothedBearing: Float = 0f
    private var lastHeadingTime = 0L
    private var headingAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE

    private var lastCompassNotifyMs = 0L

    /** Caja negra: cada posición GPS nueva. */
    var onLocation: ((Location) -> Unit)? = null

    /** Caja negra: rumbo suavizado y precisión del sensor (0..3), unas 5 veces por segundo. */
    var onCompass: ((heading: Float, accuracy: Int) -> Unit)? = null

    /** Interferencia magnética sostenida, medida por la IMU. */
    var magneticInterference: () -> Boolean = { false }

    fun isHeadingReliable(): Boolean =
        System.currentTimeMillis() - lastHeadingTime in 0..3_000L &&
            headingAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM &&
            !magneticInterference()

    /** Precisión declarada por el sensor de rumbo (SensorManager.SENSOR_STATUS_*). */
    fun headingSensorAccuracy(): Int = headingAccuracy

    /** Milisegundos desde la última lectura de rumbo, o null si no hay ninguna. */
    fun headingAgeMs(): Long? =
        if (lastHeadingTime == 0L) null else System.currentTimeMillis() - lastHeadingTime
    
    // ============================================
    // CONTROL DE CICLO DE VIDA
    // ============================================
    
    /**
     * Inicia el tracking de ubicación y orientación.
     */
    fun startTracking() {
        if (_isTracking.value) return
        
        startLocationUpdates()
        startCompassUpdates()
        _isTracking.value = true
    }
    
    /**
     * Detiene el tracking y libera recursos.
     */
    fun stopTracking() {
        stopLocationUpdates()
        stopCompassUpdates()
        _isTracking.value = false
    }
    
    /**
     * Libera todos los recursos.
     */
    fun release() {
        stopTracking()
    }
    
    // ============================================
    // GPS (FusedLocationProviderClient)
    // ============================================
    
    private fun startLocationUpdates() {
        if (!hasLocationPermission()) return
        
        val locationRequest = LocationRequest.Builder(
            Priority.PRIORITY_HIGH_ACCURACY,
            GPS_UPDATE_INTERVAL
        ).apply {
            setMinUpdateIntervalMillis(GPS_FASTEST_INTERVAL)
            setWaitForAccurateLocation(false)
        }.build()
        
        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.lastLocation?.let { location ->
                    currentLocation = location
                    onLocation?.invoke(location)
                    emitOrientation()
                }
            }
        }
        
        try {
            fusedLocationClient.requestLocationUpdates(
                locationRequest,
                locationCallback!!,
                Looper.getMainLooper()
            )
        } catch (e: SecurityException) {
            e.printStackTrace()
        }
    }
    
    private fun stopLocationUpdates() {
        locationCallback?.let {
            fusedLocationClient.removeLocationUpdates(it)
        }
        locationCallback = null
    }
    
    private fun hasLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }
    
    // ============================================
    // BRÚJULA (Rotation Vector o Fallback)
    // ============================================
    
    private fun startCompassUpdates() {
        // ✓ PRIORIDAD 1: Rotation Vector (MUCHO más estable)
        if (rotationVectorSensor != null) {
            sensorManager.registerListener(
                this,
                rotationVectorSensor,
                SensorManager.SENSOR_DELAY_UI
            )
            usingRotationVector = true
            Log.d(TAG, "✓ BRÚJULA: Usando Rotation Vector (fusión hardware)")
        } 
        // Fallback: Método antiguo (menos estable)
        else {
            accelerometer?.let {
                sensorManager.registerListener(
                    this,
                    it,
                    SensorManager.SENSOR_DELAY_UI
                )
            }
            
            magnetometer?.let {
                sensorManager.registerListener(
                    this,
                    it,
                    SensorManager.SENSOR_DELAY_UI
                )
            }
            usingRotationVector = false
            Log.d(TAG, "⚠️ BRÚJULA: Fallback a Magnetometer+Accelerometer (menos preciso)")
        }
    }
    
    private fun stopCompassUpdates() {
        lastHeadingTime = 0L
        sensorManager.unregisterListener(this)
        hasAccelerometer = false
        hasMagnetometer = false
    }
    
    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR || event.sensor.type == Sensor.TYPE_MAGNETIC_FIELD) {
            headingAccuracy = event.accuracy
        }
        when (event.sensor.type) {
            // ✓ PRIORIDAD: Rotation Vector (hardware fusion)
            Sensor.TYPE_ROTATION_VECTOR -> {
                // 🛡️ FIX CRÍTICO: Samsung devuelve 5 valores (último = precisión de heading)
                // Rotation Vector necesita SOLO 4 valores (x, y, z, cos(θ/2))
                // Copiamos ÚNICAMENTE los primeros 4 valores de forma segura
                val copyLength = minOf(event.values.size, lastRotationVector.size)
                System.arraycopy(event.values, 0, lastRotationVector, 0, copyLength)
                updateCompassFromRotationVector()
            }
            
            // Fallback: Método antiguo
            Sensor.TYPE_ACCELEROMETER -> {
                if (!usingRotationVector) {
                    lowPassFilter(event.values, lastAccelerometer)
                    hasAccelerometer = true
                }
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                if (!usingRotationVector) {
                    lowPassFilter(event.values, lastMagnetometer)
                    hasMagnetometer = true
                }
            }
        }
        
        // Solo usar método antiguo si no hay Rotation Vector
        if (!usingRotationVector && hasAccelerometer && hasMagnetometer) {
            updateCompassBearingLegacy()
        }
    }
    
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR || sensor?.type == Sensor.TYPE_MAGNETIC_FIELD) {
            headingAccuracy = accuracy
            onCompass?.invoke(currentBearing, accuracy)
        }
        // Avisos de calibración si accuracy es bajo
        if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
            Log.w(TAG, "⚠️ Sensor ${sensor?.name} poco preciso - Requiere calibración")
        }
    }
    
    /**
     * ✓ NUEVO: Calcular azimut desde Rotation Vector (MÉTODO PREFERIDO)
     * 
     * Rotation Vector es la fusión de:
     * - Acelerómetro (gravedad)
     * - Giróscopos (rotación angular)
     * - Magnetómetro (campo magnético)
     * 
     * Resultado: MUCHO más estable que combinar sensores manualmente
     */
    private fun updateCompassFromRotationVector() {
        // Convertir rotation vector a matriz de rotación
        SensorManager.getRotationMatrixFromVector(rotationMatrix, lastRotationVector)
        
        // Rumbo "hacia delante": con el móvil tumbado es su borde superior (igual que
        // getOrientation); con el móvil vertical en un arnés de pecho ese eje apunta al
        // cielo y su azimut no significa nada, así que se usa la dirección de la cámara.
        val azimuthDegrees = com.blindnav.app.domain.sensors.DeviceOrientationMath.headingDegrees(rotationMatrix)
        
        // ✓ Suavizar con filtro AGRESIVO (alpha=0.05)
        smoothedBearing = smoothBearing(smoothedBearing, azimuthDegrees)
        currentBearing = smoothedBearing
        lastHeadingTime = System.currentTimeMillis()
        if (lastHeadingTime - lastCompassNotifyMs >= 200L) {
            lastCompassNotifyMs = lastHeadingTime
            onCompass?.invoke(currentBearing, headingAccuracy)
        }
        
        emitOrientation()
    }
    
    /**
     * [LEGACY] Calcular azimut usando método antiguo (Magnetometer + Accelerometer)
     * Solo se usa si el dispositivo no tiene Rotation Vector
     */
    private fun updateCompassBearingLegacy() {
        val success = SensorManager.getRotationMatrix(
            rotationMatrix,
            null,
            lastAccelerometer,
            lastMagnetometer
        )
        
        if (success) {
            SensorManager.getOrientation(rotationMatrix, orientationAngles)
            
            // orientationAngles[0] = azimut en radianes (-π a π)
            var azimuthDegrees = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
            
            // Normalizar a 0-360
            if (azimuthDegrees < 0) {
                azimuthDegrees += 360f
            }
            
            // Suavizar con exponential moving average
            smoothedBearing = smoothBearing(smoothedBearing, azimuthDegrees)
            currentBearing = smoothedBearing
            lastHeadingTime = System.currentTimeMillis()
            
            emitOrientation()
        }
    }
    
    /**
     * Suaviza el bearing para evitar saltos bruscos.
     * ✓ Usa alpha=0.05 para eliminar jitter (muy agresivo)
     * Formula: smoothed = current + 0.05 * (target - current)
     * 
     * Tiene en cuenta el cruce del 0/360.
     */
    private fun smoothBearing(current: Float, target: Float): Float {
        var delta = target - current
        
        // Ajustar para el cruce 0/360
        if (delta > 180) delta -= 360
        if (delta < -180) delta += 360
        
        var result = current + COMPASS_ALPHA * delta
        
        // Normalizar
        if (result < 0) result += 360
        if (result >= 360) result -= 360
        
        return result
    }
    
    /**
     * Filtro low-pass para suavizar lecturas de sensores.
     */
    private fun lowPassFilter(input: FloatArray, output: FloatArray) {
        for (i in input.indices) {
            output[i] = output[i] + COMPASS_ALPHA * (input[i] - output[i])
        }
    }
    
    // ============================================
    // EMISIÓN DE ORIENTACIÓN
    // ============================================
    
    private fun emitOrientation() {
        val location = currentLocation ?: return
        
        // 🎯 POCKET MODE: Preferir GPS bearing cuando el usuario camina (> 3 km/h)
        // La brújula magnética falla dentro del bolsillo, pero el GPS bearing es fiable
        val speedKmh = (location.speed * 3.6f) // Convertir m/s a km/h
        
        val effectiveBearing = if (speedKmh > 3f && location.hasBearing()) {
            // Usuario en movimiento: usar GPS bearing (dirección del movimiento)
            Log.d(TAG, "✓ POCKET MODE: Usando GPS bearing (${speedKmh.toInt()} km/h)")
            location.bearing
        } else {
            // Usuario estático o GPS sin bearing: usar brújula magnética
            currentBearing
        }
        
        val orientation = UserOrientation(
            latitude = location.latitude,
            longitude = location.longitude,
            bearing = effectiveBearing,
            accuracy = location.accuracy,
            speed = location.speed,
            // No renovar artificialmente la edad del GPS en cada evento de brújula.
            timestamp = location.time
        )
        
        _orientationFlow.tryEmit(orientation)
    }
    
    /**
     * Obtiene la última ubicación conocida de forma síncrona.
     */
    fun getLastKnownLocation(): Location? = currentLocation

    /** Evita arrancar una ruta con una posición antigua o demasiado imprecisa. */
    fun getFreshLocation(
        maxAgeMs: Long = 15_000L,
        maxAccuracyMeters: Float = 35f
    ): Location? {
        val location = currentLocation ?: return null
        val ageMs = System.currentTimeMillis() - location.time
        return location.takeIf {
            ageMs in 0..maxAgeMs && it.hasAccuracy() && it.accuracy <= maxAccuracyMeters
        }
    }
    
    /**
     * Obtiene el último bearing conocido.
     */
    fun getLastKnownBearing(): Float = currentBearing
    
    /**
     * Obtiene la orientación actual de forma síncrona.
     */
    fun getCurrentOrientation(): UserOrientation {
        val location = currentLocation
        return UserOrientation(
            latitude = location?.latitude ?: 0.0,
            longitude = location?.longitude ?: 0.0,
            bearing = currentBearing,
            accuracy = location?.accuracy ?: 0f,
            speed = location?.speed ?: 0f,
            timestamp = location?.time ?: 0L
        )
    }
}
