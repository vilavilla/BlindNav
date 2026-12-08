package com.blindnav.app.domain.logging

import com.blindnav.app.domain.navigation.GeoCoordinate
import com.blindnav.app.domain.navigation.RecordedInstruction
import com.blindnav.app.domain.navigation.RecordedPlaybackUpdate

/** Destino de los registros de la caja negra. Las implementaciones nunca deben lanzar. */
interface SessionLogSink {
    fun log(record: Map<String, Any?>)
}

/**
 * Formato de la caja negra: un objeto JSON por línea ("JSON Lines").
 * Todos los registros llevan "t" (tipo) y "ms" (reloj del móvil en milisegundos).
 *
 * Tipos: session, gps, compass, imu, route, nav, say, event, frame, crossing, perf.
 * El registro "nav" guarda las ENTRADAS exactas de RecordedRoutePlayer.update y su
 * salida, de modo que una sesión se puede volver a ejecutar en el ordenador.
 */
object SessionRecords {
    const val VERSION = 1

    fun session(ms: Long, mode: String, device: String, app: String) = mapOf(
        "t" to "session", "ms" to ms, "v" to VERSION, "mode" to mode, "device" to device, "app" to app)

    fun gps(ms: Long, fixMs: Long, lat: Double, lon: Double, accuracy: Float, speed: Float,
            bearing: Float?, provider: String?) = mapOf(
        "t" to "gps", "ms" to ms, "fix" to fixMs, "lat" to lat, "lon" to lon, "acc" to accuracy,
        "spd" to speed, "brg" to bearing, "prov" to provider)

    /** accuracy: 0 no fiable, 1 baja, 2 media, 3 alta (valores de SensorManager). */
    fun compass(ms: Long, heading: Float, accuracy: Int, fieldMicroTesla: Float?) = mapOf(
        "t" to "compass", "ms" to ms, "hdg" to heading, "acc" to accuracy, "uT" to fieldMicroTesla)

    fun imu(ms: Long, quaternion: FloatArray, accel: FloatArray, gyro: FloatArray) = mapOf(
        "t" to "imu", "ms" to ms, "q" to quaternion, "a" to accel, "g" to gyro)

    fun route(ms: Long, locations: List<GeoCoordinate>, instructions: Map<Int, RecordedInstruction>,
              geometry: List<GeoCoordinate>) = mapOf(
        "t" to "route", "ms" to ms,
        "locations" to locations.map { listOf(it.latitude, it.longitude) },
        "geometry" to geometry.map { listOf(it.latitude, it.longitude) },
        "instructions" to instructions.toSortedMap().map { (index, cue) ->
            mapOf("i" to index, "text" to cue.text, "brg" to cue.targetBearing, "turn" to cue.isTurn,
                "cross" to cue.isCrossing, "prog" to cue.progressMeters, "rad" to cue.arrivalRadiusMeters,
                "end" to cue.endsSection)
        })

    fun nav(now: Long, position: GeoCoordinate, heading: Float, accuracy: Float, fixMs: Long,
            headingReliable: Boolean, voiceBusy: Boolean, externalCrossingGuidance: Boolean,
            result: RecordedPlaybackUpdate, routeProgress: Double? = null, progressSigma: Double? = null,
            steps: Int? = null) = mapOf(
        "t" to "nav", "ms" to now, "lat" to position.latitude, "lon" to position.longitude,
        "hdg" to heading, "acc" to accuracy, "fix" to fixMs, "hok" to headingReliable,
        "busy" to voiceBusy, "ext" to externalCrossingGuidance,
        "prog" to routeProgress, "sig" to progressSigma, "steps" to steps,
        "idx" to result.index, "msg" to result.message, "rel" to result.reliable, "arr" to result.arrived)

    fun say(ms: Long, text: String, priority: String) = mapOf(
        "t" to "say", "ms" to ms, "text" to text, "prio" to priority)

    /** name: button, mark, unreliable, crash, sensors, service... */
    fun event(ms: Long, name: String, detail: String? = null) = mapOf(
        "t" to "event", "ms" to ms, "name" to name, "detail" to detail)

    fun frame(ms: Long, file: String, rotationDegrees: Int, quaternion: FloatArray?) = mapOf(
        "t" to "frame", "ms" to ms, "file" to file, "rot" to rotationDegrees, "q" to quaternion)

    fun crossing(ms: Long, state: String, angleDeg: Float?, lateralM: Float?, confidence: Float,
                 stripes: Int, cue: String?, processingMs: Long) = mapOf(
        "t" to "crossing", "ms" to ms, "state" to state, "ang" to angleDeg, "lat" to lateralM,
        "conf" to confidence, "stripes" to stripes, "cue" to cue, "procMs" to processingMs)

    fun perf(ms: Long, analysesPerSecond: Float, meanLatencyMs: Float, maxLatencyMs: Long, dropped: Int) = mapOf(
        "t" to "perf", "ms" to ms, "fps" to analysesPerSecond, "latMs" to meanLatencyMs,
        "maxLatMs" to maxLatencyMs, "dropped" to dropped)
}
