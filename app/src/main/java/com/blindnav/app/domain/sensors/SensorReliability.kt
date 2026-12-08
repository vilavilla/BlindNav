package com.blindnav.app.domain.sensors

enum class ReliabilityLevel(val spoken: String) {
    GOOD("buena"), DOUBTFUL("dudosa"), BAD("mala")
}

data class SensorStatus(val level: ReliabilityLevel, val reason: String) {
    val isGood: Boolean get() = level == ReliabilityLevel.GOOD
}

/**
 * Estado único de fiabilidad de los sensores. Lo leen la guía (para decidir si puede
 * dar indicaciones) y la caja negra (para dejar constancia).
 */
data class SensorReliability(
    val gps: SensorStatus,
    val compass: SensorStatus,
    val camera: SensorStatus
) {
    /** La guía por GPS y brújula solo puede dar indicaciones con ambos en buen estado. */
    val canGuideByCompass: Boolean get() = gps.isGood && compass.isGood

    val needsCompassCalibration: Boolean
        get() = !compass.isGood && compass.reason != SensorReliabilityEvaluator.COMPASS_NO_DATA

    /** Frase para el comando "¿Cómo están los sensores?". */
    fun spokenSummary(): String = buildString {
        append("GPS: ${gps.level.spoken}. ${gps.reason}. ")
        append("Brújula: ${compass.level.spoken}. ${compass.reason}. ")
        append("Cámara: ${camera.level.spoken}. ${camera.reason}.")
        if (needsCompassCalibration) append(" Mueve el móvil dibujando un ocho en el aire para calibrar la brújula.")
    }

    fun logDetail(): String =
        "gps=${gps.level}:${gps.reason}|compass=${compass.level}:${compass.reason}|camera=${camera.level}:${camera.reason}"
}

/** Reglas puras: de las lecturas crudas al estado bueno / dudoso / malo con su motivo. */
object SensorReliabilityEvaluator {
    const val COMPASS_NO_DATA = "Sin datos de la brújula"

    /** El campo magnético terrestre mide entre 25 y 65 microteslas en toda la Tierra. */
    const val EARTH_FIELD_MIN_UT = 25f
    const val EARTH_FIELD_MAX_UT = 65f

    // Valores de SensorManager.SENSOR_STATUS_*
    const val ACCURACY_UNRELIABLE = 0
    const val ACCURACY_LOW = 1
    const val ACCURACY_MEDIUM = 2

    fun gps(ageMs: Long?, accuracyMeters: Float?): SensorStatus = when {
        ageMs == null || accuracyMeters == null -> SensorStatus(ReliabilityLevel.BAD, "Sin posición todavía")
        ageMs < 0 || ageMs > 15_000L -> SensorStatus(ReliabilityLevel.BAD, "Sin señal desde hace ${ageMs / 1000} segundos")
        accuracyMeters < 0f || accuracyMeters > 25f ->
            SensorStatus(ReliabilityLevel.BAD, "Error de unos ${accuracyMeters.toInt()} metros")
        ageMs > 5_000L -> SensorStatus(ReliabilityLevel.DOUBTFUL, "Posición de hace ${ageMs / 1000} segundos")
        accuracyMeters > 12f -> SensorStatus(ReliabilityLevel.DOUBTFUL, "Error de unos ${accuracyMeters.toInt()} metros")
        else -> SensorStatus(ReliabilityLevel.GOOD, "Error de unos ${accuracyMeters.toInt()} metros")
    }

    /**
     * @param sensorAccuracy precisión declarada por el sensor (0..3)
     * @param fieldMicroTesla módulo del campo magnético medido, o null si no hay magnetómetro
     */
    fun compass(ageMs: Long?, sensorAccuracy: Int, fieldMicroTesla: Float?): SensorStatus = when {
        ageMs == null || ageMs < 0 || ageMs > 3_000L -> SensorStatus(ReliabilityLevel.BAD, COMPASS_NO_DATA)
        sensorAccuracy <= ACCURACY_UNRELIABLE -> SensorStatus(ReliabilityLevel.BAD, "El sensor indica que no es fiable")
        isMagneticInterference(fieldMicroTesla) -> SensorStatus(ReliabilityLevel.DOUBTFUL,
            "Interferencia magnética: campo de ${fieldMicroTesla!!.toInt()} microteslas")
        sensorAccuracy < ACCURACY_MEDIUM -> SensorStatus(ReliabilityLevel.DOUBTFUL, "Precisión baja")
        else -> SensorStatus(ReliabilityLevel.GOOD, "Calibrada")
    }

    fun isMagneticInterference(fieldMicroTesla: Float?): Boolean =
        fieldMicroTesla != null && (fieldMicroTesla < EARTH_FIELD_MIN_UT || fieldMicroTesla > EARTH_FIELD_MAX_UT)

    /**
     * @param imageQuality 0..1 calculada por el detector (brillo y nitidez)
     * @param issue motivo de mala calidad ("oscura", "borrosa"), si lo hay
     */
    fun camera(active: Boolean, lastFrameAgeMs: Long?, imageQuality: Float?, issue: String?): SensorStatus = when {
        !active -> SensorStatus(ReliabilityLevel.DOUBTFUL, "Apagada. Solo se enciende en los pasos de cebra")
        lastFrameAgeMs == null || lastFrameAgeMs > 2_000L -> SensorStatus(ReliabilityLevel.BAD, "No llegan imágenes")
        issue != null -> SensorStatus(ReliabilityLevel.BAD, "Imagen $issue")
        imageQuality != null && imageQuality < 0.6f -> SensorStatus(ReliabilityLevel.DOUBTFUL, "Imagen de poca calidad")
        else -> SensorStatus(ReliabilityLevel.GOOD, "Imagen nítida")
    }
}
