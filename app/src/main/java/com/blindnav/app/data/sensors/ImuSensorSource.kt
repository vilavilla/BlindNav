package com.blindnav.app.data.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.blindnav.app.domain.logging.SessionLogSink
import com.blindnav.app.domain.logging.SessionRecords
import com.blindnav.app.domain.sensors.CameraPose
import com.blindnav.app.domain.sensors.DeviceOrientationMath
import com.blindnav.app.domain.sensors.SensorReliabilityEvaluator
import kotlin.math.sqrt

/**
 * IMU a ~50 Hz en un hilo propio: vector de rotación (cuaternión), acelerómetro,
 * giroscopio y módulo del campo magnético.
 *
 * - Alimenta la caja negra (registros "imu").
 * - Da la inclinación de la cámara (pitch/roll) para proyectar la imagen al suelo.
 * - Integra el giro alrededor de la vertical para el filtro del paso de cebra.
 * - Detecta interferencia magnética sostenida.
 *
 * Es independiente de LocationSensorManager para no alterar el filtro de la brújula.
 */
class ImuSensorSource(context: Context, private val log: SessionLogSink? = null) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var thread: HandlerThread? = null

    private val lock = Any()
    private val quaternion = FloatArray(4)
    private val accel = FloatArray(3)
    private val gyro = FloatArray(3)
    private var hasQuaternion = false
    private var lastQuaternionMs = 0L
    private var lastGyroNs = 0L
    private var yawAccumulatorDeg = 0f

    private val stepDetector = com.blindnav.app.domain.sensors.StepDetector()
    /** Pasos contados desde que se encendió el sensor. */
    @Volatile var stepCount: Int = 0
        private set

    @Volatile var fieldMicroTesla: Float? = null
        private set
    @Volatile var magnetometerAccuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE
        private set
    private var interferenceSinceMs = 0L

    val isRunning: Boolean get() = thread != null

    fun start() {
        if (thread != null) return
        val created = HandlerThread("blindnav-imu").also { it.start() }
        thread = created
        val handler = Handler(created.looper)
        for (type in intArrayOf(Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_MAGNETIC_FIELD)) {
            sensorManager.getDefaultSensor(type)?.let {
                sensorManager.registerListener(this, it, SAMPLE_PERIOD_US, handler)
            }
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        thread?.quitSafely()
        thread = null
        synchronized(lock) { hasQuaternion = false; lastGyroNs = 0L; yawAccumulatorDeg = 0f }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                val copy: FloatArray
                val a: FloatArray
                val g: FloatArray
                synchronized(lock) {
                    // Algunos móviles entregan 5 valores; el cuaternión son los 4 primeros.
                    val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
                    quaternion[0] = x; quaternion[1] = y; quaternion[2] = z
                    quaternion[3] = if (event.values.size >= 4) event.values[3]
                        else sqrt((1f - x * x - y * y - z * z).coerceAtLeast(0f))
                    hasQuaternion = true
                    lastQuaternionMs = now
                    copy = quaternion.clone(); a = accel.clone(); g = gyro.clone()
                }
                log?.log(SessionRecords.imu(now, copy, a, g))
            }
            Sensor.TYPE_ACCELEROMETER -> {
                synchronized(lock) { System.arraycopy(event.values, 0, accel, 0, 3) }
                if (stepDetector.onAccelerometer(event.values[0], event.values[1], event.values[2], now)) {
                    stepCount = stepDetector.steps
                }
            }
            Sensor.TYPE_GYROSCOPE -> synchronized(lock) {
                System.arraycopy(event.values, 0, gyro, 0, 3)
                if (lastGyroNs != 0L && hasQuaternion) {
                    val dt = ((event.timestamp - lastGyroNs) / 1e9f).coerceIn(0f, 0.2f)
                    val rate = DeviceOrientationMath.clockwiseYawRateDegPerSec(
                        DeviceOrientationMath.rotationMatrix(quaternion), gyro)
                    yawAccumulatorDeg += rate * dt
                }
                lastGyroNs = event.timestamp
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                val v = event.values
                val magnitude = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                // Media móvil: un coche que pasa no debe contar como interferencia.
                val smoothed = fieldMicroTesla?.let { it + 0.05f * (magnitude - it) } ?: magnitude
                fieldMicroTesla = smoothed
                magnetometerAccuracy = event.accuracy
                if (SensorReliabilityEvaluator.isMagneticInterference(smoothed)) {
                    if (interferenceSinceMs == 0L) interferenceSinceMs = now
                } else interferenceSinceMs = 0L
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_MAGNETIC_FIELD) magnetometerAccuracy = accuracy
    }

    /** Cuaternión (x, y, z, w) más reciente, o null si la IMU no ha dado datos en el último segundo. */
    fun currentQuaternion(): FloatArray? = synchronized(lock) {
        if (hasQuaternion && System.currentTimeMillis() - lastQuaternionMs <= 1_000L) quaternion.clone() else null
    }

    fun poseOf(quaternion: FloatArray?): CameraPose? =
        quaternion?.let { DeviceOrientationMath.cameraPose(DeviceOrientationMath.rotationMatrix(it)) }

    /** Grados girados a la derecha desde la última llamada. */
    fun consumeClockwiseYawDeg(): Float = synchronized(lock) {
        val value = yawAccumulatorDeg
        yawAccumulatorDeg = 0f
        value
    }

    /** Campo fuera de 25–65 µT durante más de dos segundos seguidos. */
    fun hasSustainedMagneticInterference(): Boolean {
        val since = interferenceSinceMs
        return since != 0L && System.currentTimeMillis() - since >= 2_000L
    }

    private companion object {
        const val SAMPLE_PERIOD_US = 20_000 // 50 Hz
    }
}
