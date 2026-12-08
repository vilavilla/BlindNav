package com.blindnav.app.domain.navigation

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Solo se calcula una ruta con una posición fresca y precisa. Con un GPS de 20 m la
 * ruta puede empezar en la otra acera o en otra calle (pasó en la prueba del 23/11).
 */
object PreciseFixPolicy {
    const val MAX_ACCURACY_METERS = 10f
    const val MAX_AGE_MS = 5_000L

    fun isPrecise(timestamp: Long, accuracyMeters: Float, now: Long): Boolean =
        now - timestamp in 0..MAX_AGE_MS && accuracyMeters in 0f..MAX_ACCURACY_METERS

    fun waitingMessage(accuracyMeters: Float?): String =
        if (accuracyMeters == null || accuracyMeters <= 0f) "Esperando la ubicación GPS. Quédate quieto en un sitio abierto."
        else "Esperando una ubicación precisa. Ahora el error es de unos ${accuracyMeters.roundToInt()} metros. " +
            "Quédate quieto en un sitio abierto."
}

/** Lado y distancia de algo respecto a hacia dónde mira la persona. */
object Relative {
    /** "delante", "a tu derecha", "detrás a tu izquierda"... según el error de rumbo (positivo = derecha). */
    fun side(errorDeg: Float): String {
        val e = abs(errorDeg)
        val lado = if (errorDeg > 0) "derecha" else "izquierda"
        return when {
            e <= 20f -> "delante"
            e <= 60f -> "delante a tu $lado"
            e <= 120f -> "a tu $lado"
            e <= 160f -> "detrás a tu $lado"
            else -> "detrás"
        }
    }
}

/**
 * Decide si la persona se ha salido de la ruta: más de [thresholdMeters] de la línea
 * durante [holdMs] seguidos, y solo con un GPS fiable (con un GPS malo no se afirma nada).
 */
class OffRouteDetector(
    private val minThresholdMeters: Double = 15.0,
    private val holdMs: Long = 6_000L,
    private val maxUsableAccuracy: Float = 12f
) {
    private var offSince: Long? = null
    var isOffRoute = false
        private set

    fun threshold(accuracyMeters: Float): Double = max(minThresholdMeters, accuracyMeters * 1.5 + 5.0)

    /** @return true solo en el instante en que se confirma la salida de la ruta */
    fun update(distanceToRouteMeters: Double?, accuracyMeters: Float, now: Long): Boolean {
        if (distanceToRouteMeters == null || accuracyMeters !in 0f..maxUsableAccuracy) {
            offSince = null
            return false
        }
        if (distanceToRouteMeters <= threshold(accuracyMeters) * 0.7) {
            offSince = null
            isOffRoute = false
            return false
        }
        if (distanceToRouteMeters <= threshold(accuracyMeters)) return false // zona de histéresis
        val since = offSince ?: now.also { offSince = it }
        if (!isOffRoute && now - since >= holdMs) {
            isOffRoute = true
            return true
        }
        return false
    }

    fun reset() {
        offSince = null
        isOffRoute = false
    }
}

/** Qué hay que decir en un giro, si algo. */
data class TurnUpdate(val message: String? = null, val completed: Boolean = false, val headingError: Float? = null)

/**
 * Control estricto de un giro de la ruta:
 * 1. Antes de llegar: aviso previo una vez.
 * 2. En el punto de giro: "Gira a la derecha ahora".
 * 3. Después vigila la brújula: corrige si falta girar o si se gira al lado contrario, y solo da el
 *    giro por hecho cuando el rumbo está a menos de [alignedDeg] del tramo de salida durante
 *    [holdMs]. Así un giro a medias no cuenta como hecho.
 */
class TurnMonitor(
    /** Rumbo del tramo que empieza después del giro. */
    private val exitBearing: Float,
    /** -1 izquierda, +1 derecha, null si el texto no lo dice (se deduce del rumbo). */
    private val side: Int?,
    private val alignedDeg: Float = 20f,
    private val holdMs: Long = 1_500L,
    private val repeatMs: Long = 4_000L,
    private val preWarnMeters: Float = 25f
) {
    enum class Phase { APPROACHING, TURNING, DONE }

    var phase = Phase.APPROACHING
        private set
    private var preWarned = false
    private var alignedSince: Long? = null
    private var lastSpokenMs = Long.MIN_VALUE / 2
    private var startError: Float? = null
    private var startHeading: Float? = null

    private fun sideWord(error: Float): String {
        val s = side ?: if (error >= 0) 1 else -1
        return if (s > 0) "derecha" else "izquierda"
    }

    /**
     * @param distanceMeters distancia al punto de giro
     * @param arriveMeters radio de llegada (depende de la precisión del GPS)
     * @param headingReliable si la brújula es fiable; si no, no se dan grados
     */
    fun update(distanceMeters: Float, arriveMeters: Float, heading: Float, headingReliable: Boolean,
               now: Long): TurnUpdate {
        val error = RouteGeometry.signedHeadingError(heading, exitBearing)
        when (phase) {
            Phase.DONE -> return TurnUpdate(completed = true, headingError = error)
            Phase.APPROACHING -> {
                if (distanceMeters <= arriveMeters) {
                    phase = Phase.TURNING
                    startError = error
                    startHeading = heading
                    lastSpokenMs = now
                    return TurnUpdate("Gira a la ${sideWord(error)} ahora.", headingError = error)
                }
                if (!preWarned && distanceMeters <= preWarnMeters) {
                    preWarned = true
                    return TurnUpdate("En ${distanceMeters.roundToInt()} metros, gira a la ${sideWord(error)}.",
                        headingError = error)
                }
                return TurnUpdate(headingError = error)
            }
            Phase.TURNING -> {
                if (!headingReliable) {
                    alignedSince = null
                    if (now - lastSpokenMs >= 8_000L) {
                        lastSpokenMs = now
                        return TurnUpdate("Brújula no fiable. Detente para completar el giro.")
                    }
                    return TurnUpdate()
                }
                if (abs(error) <= alignedDeg) {
                    val since = alignedSince ?: now.also { alignedSince = it }
                    if (now - since >= holdMs) {
                        phase = Phase.DONE
                        return TurnUpdate("Giro completado. Sigue recto.", completed = true, headingError = error)
                    }
                    return TurnUpdate(headingError = error)
                }
                alignedSince = null
                if (now - lastSpokenMs < repeatMs) return TurnUpdate(headingError = error)
                lastSpokenMs = now
                val expected = side ?: startError?.let { if (it >= 0) 1 else -1 }
                // Cuánto ha girado desde el punto de giro (positivo = a la derecha).
                val turned = startHeading?.let { RouteGeometry.signedHeadingError(it, heading) } ?: 0f
                val turnedWrongWay = expected != null && turned * expected < -30f
                val text = if (turnedWrongWay) "Te has girado hacia el lado contrario. Gira a la ${sideWord(error)} unos ${abs(error).roundToInt()} grados."
                    else "Sigue girando a la ${if (error > 0) "derecha" else "izquierda"}, unos ${abs(error).roundToInt()} grados más."
                return TurnUpdate(text, headingError = error)
            }
        }
    }
}

/**
 * Traducción a español de las instrucciones de OSRM, cambiando solo palabras completas.
 * (Antes se sustituía "in" por "en" dentro de las palabras: "Inicio" salía "enicio" y
 * "Continúa", "Contenúa".)
 */
object InstructionText {
    private val replacements = listOf(
        "You have reached your destination" to "Has llegado a tu destino",
        "You have reached" to "Has llegado",
        "You have arrived" to "Has llegado a tu destino",
        "Arrive at your destination" to "Has llegado a tu destino",
        "Arrive at" to "Has llegado a",
        "Head northeast" to "Dirígete hacia el noreste",
        "Head northwest" to "Dirígete hacia el noroeste",
        "Head southeast" to "Dirígete hacia el sureste",
        "Head southwest" to "Dirígete hacia el suroeste",
        "Head north" to "Dirígete hacia el norte",
        "Head south" to "Dirígete hacia el sur",
        "Head east" to "Dirígete hacia el este",
        "Head west" to "Dirígete hacia el oeste",
        "Turn sharp left" to "Gira bruscamente a la izquierda",
        "Turn sharp right" to "Gira bruscamente a la derecha",
        "Turn slight left" to "Gira levemente a la izquierda",
        "Turn slight right" to "Gira levemente a la derecha",
        "Turn left" to "Gira a la izquierda",
        "Turn right" to "Gira a la derecha",
        "Keep left" to "Mantén la izquierda",
        "Keep right" to "Mantén la derecha",
        "Continue straight" to "Continúa recto",
        "Go straight" to "Continúa recto",
        "Continue" to "Continúa",
        "Take the exit" to "Toma la salida",
        "Roundabout" to "Rotonda",
        "U-turn" to "Media vuelta",
        "Uturn" to "Media vuelta",
        "Depart" to "Sal",
        "Waypoint" to "Punto intermedio",
        "Destination" to "Destino",
        "via" to "por",
        "onto" to "por",
        "in" to "en",
        "meters" to "metros",
        "Svolta a sinistra" to "Gira a la izquierda",
        "Svolta a destra" to "Gira a la derecha",
        "Prosegui dritto" to "Continúa recto",
        "Tournez à gauche" to "Gira a la izquierda",
        "Tournez à droite" to "Gira a la derecha",
        "Continuez tout droit" to "Continúa recto"
    // Sin la opción (?U): Android (ICU) no la admite y cerraba la app. \p{L} ya cubre las tildes.
    ).map { (from, to) ->
        Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(from) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE) to to
    }

    fun translate(text: String): String {
        var out = text
        for ((regex, to) in replacements) out = regex.replace(out, Regex.escapeReplacement(to))
        return out.replace(Regex("\\s+"), " ").trim()
    }

    /** Quita la parte "por Calle X;Carrer X" duplicada que da OSRM con nombres bilingües. */
    fun simplifyStreet(text: String): String =
        text.replace(Regex(";[^,.;]*"), "").replace(Regex(" / [^,.;]*"), "")
}
