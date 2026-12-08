package com.blindnav.app.domain.navigation

import com.blindnav.app.data.db.entity.EventType
import com.blindnav.app.data.db.entity.MapEvent
import com.blindnav.app.data.db.entity.PathPoint
import com.blindnav.app.data.db.entity.Route
import com.blindnav.app.domain.logging.JsonLine
import com.blindnav.app.domain.logging.bool
import com.blindnav.app.domain.logging.long
import com.blindnav.app.domain.logging.num
import com.blindnav.app.domain.logging.str

/**
 * Formato para compartir una ruta grabada entre móviles: trazado, instrucciones con su
 * texto exacto, giros y pasos de cebra (con su dirección medida). Es la base para que en
 * el futuro otras personas puedan descargar rutas ya grabadas.
 */
object RouteExchange {
    const val FORMAT = "blindnav-route"
    const val VERSION = 1
    const val FILE_EXTENSION = ".blindnav.json"

    data class Imported(val route: Route, val points: List<PathPoint>, val events: List<MapEvent>)

    fun export(route: Route, points: List<PathPoint>, events: List<MapEvent>): String = JsonLine.encode(mapOf(
        "format" to FORMAT, "version" to VERSION,
        "name" to route.name, "description" to route.description, "createdAt" to route.createdAt,
        "points" to points.sortedBy { it.timestamp }.map { listOf(it.latitude, it.longitude, it.timestamp) },
        "events" to events.sortedBy { it.orderIndex }.map { e ->
            mapOf("type" to e.type.name, "lat" to e.latitude, "lon" to e.longitude, "text" to e.description,
                "bearing" to e.bearing, "acc" to e.gpsAccuracy, "order" to e.orderIndex, "createdAt" to e.createdAt,
                "targetBearing" to e.targetBearing, "turnDegrees" to e.turnDegrees, "explicitEnd" to e.hasExplicitEnd,
                "endLat" to e.endLatitude, "endLon" to e.endLongitude, "endedAt" to e.endedAt)
        }))

    /**
     * Lee una ruta compartida. Los ids y el routeId quedan a 0: los asigna la base de datos al
     * guardar. Lanza IllegalArgumentException si el archivo no es una ruta válida.
     */
    @Suppress("UNCHECKED_CAST")
    fun import(text: String): Imported {
        val root = try { JsonLine.parse(text.trim()) } catch (e: Exception) {
            throw IllegalArgumentException("El archivo no es una ruta de BlindNav")
        }
        require(root.str("format") == FORMAT) { "El archivo no es una ruta de BlindNav" }
        require((root.long("version") ?: 0) <= VERSION) { "La ruta es de una versión más nueva de la app" }
        val points = (root["points"] as? List<*>).orEmpty().mapNotNull { item ->
            val p = item as? List<*> ?: return@mapNotNull null
            val lat = (p.getOrNull(0) as? Number)?.toDouble() ?: return@mapNotNull null
            val lon = (p.getOrNull(1) as? Number)?.toDouble() ?: return@mapNotNull null
            val t = (p.getOrNull(2) as? Number)?.toLong() ?: return@mapNotNull null
            require(lat in -90.0..90.0 && lon in -180.0..180.0) { "Coordenadas no válidas" }
            PathPoint(routeId = 0, latitude = lat, longitude = lon, timestamp = t)
        }
        require(points.size >= 2) { "La ruta no tiene trazado" }
        val events = (root["events"] as? List<*>).orEmpty().mapNotNull { item ->
            val e = item as? Map<String, Any?> ?: return@mapNotNull null
            val type = runCatching { EventType.valueOf(e.str("type") ?: "") }.getOrNull() ?: return@mapNotNull null
            MapEvent(routeId = 0, type = type, latitude = e.num("lat") ?: return@mapNotNull null,
                longitude = e.num("lon") ?: return@mapNotNull null, description = e.str("text") ?: "",
                bearing = (e.num("bearing") ?: 0.0).toFloat(), gpsAccuracy = (e.num("acc") ?: 0.0).toFloat(),
                orderIndex = e.long("order")?.toInt() ?: 0, createdAt = e.long("createdAt") ?: 0L,
                targetBearing = e.num("targetBearing")?.toFloat(), turnDegrees = e.num("turnDegrees")?.toFloat(),
                hasExplicitEnd = e.bool("explicitEnd") ?: false, endLatitude = e.num("endLat"),
                endLongitude = e.num("endLon"), endedAt = e.long("endedAt"))
        }
        val route = Route(name = root.str("name")?.take(120) ?: "Ruta importada",
            description = root.str("description") ?: "Ruta grabada", createdAt = root.long("createdAt") ?: 0L)
        return Imported(route, points, events)
    }

    /** Nombre de archivo seguro a partir del nombre de la ruta. */
    fun fileName(routeName: String): String =
        routeName.replace(Regex("[^A-Za-z0-9áéíóúñÁÉÍÓÚÑ _-]"), "").trim().replace(' ', '_').take(40)
            .ifBlank { "ruta" } + FILE_EXTENSION
}
