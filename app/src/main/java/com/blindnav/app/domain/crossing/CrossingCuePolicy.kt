package com.blindnav.app.domain.crossing

enum class CueType(val speech: String) {
    ALIGNED("Vas recto"),
    TURN_LEFT("Gira un poco a la izquierda"),
    TURN_RIGHT("Gira un poco a la derecha"),
    SHIFT_LEFT("Desplázate a la izquierda"),
    SHIFT_RIGHT("Desplázate a la derecha"),
    // Nunca se dice que el cruce sea seguro ni que se pueda cruzar: solo dónde acaba la pintura.
    END("Final del paso de cebra"),
    LOST("No veo el paso de cebra, detente"),
    BAD_IMAGE("La imagen de la cámara no es fiable. No doy indicaciones de dirección");

    /** Avisos de alineación (opcionales); el resto son avisos de fiabilidad y se dicen siempre. */
    val isGuidance: Boolean get() = this == ALIGNED || this == TURN_LEFT || this == TURN_RIGHT ||
        this == SHIFT_LEFT || this == SHIFT_RIGHT
}

/**
 * Un aviso para la persona.
 *
 * @property speech frase corta a decir, o null si ahora solo toca pitido / vibración
 * @property pan lado hacia el que hay que corregir: -1 izquierda, +1 derecha, 0 ninguno
 * @property beep true si toca pitido y vibración en este instante
 */
data class CrossingCue(val type: CueType, val speech: String?, val pan: Int, val beep: Boolean)

data class CueConfig(
    val turnEnterDeg: Float = 12f,
    val turnExitDeg: Float = 6f,
    val shiftEnterM: Float = 0.6f,
    val shiftExitM: Float = 0.3f,
    val edgeEnterM: Float = 0.35f,
    val edgeExitM: Float = 0.7f,
    /** El mismo mensaje no se repite antes de este tiempo. */
    val repeatMs: Long = 2_500L,
    val alignedRepeatMs: Long = 6_000L,
    /** Separación mínima entre dos frases distintas. */
    val minSpeechGapMs: Long = 1_000L,
    val beepMs: Long = 700L,
    val lostRepeatMs: Long = 10_000L,
    /** "Imagen oscura" no se repite en bucle: tapaba el resto de mensajes. */
    val badImageRepeatMs: Long = 20_000L
)

/**
 * Decide qué aviso toca, con histéresis para no oscilar entre izquierda y derecha y
 * sin repetir el mismo mensaje más de una vez cada ~2 s. Pura y determinista.
 */
class CrossingCuePolicy(private val config: CueConfig = CueConfig()) {
    private var turnDirection = 0   // +1 girar a la derecha, -1 a la izquierda
    private var shiftDirection = 0  // +1 desplazarse a la derecha, -1 a la izquierda
    private var edgeUrgent = false
    private var lastType: CueType? = null
    private var lastSpeechMs = Long.MIN_VALUE / 2
    private var lastBeepMs = Long.MIN_VALUE / 2
    private var endAnnounced = false

    fun reset() {
        turnDirection = 0; shiftDirection = 0; edgeUrgent = false
        lastType = null; endAnnounced = false
        lastSpeechMs = Long.MIN_VALUE / 2; lastBeepMs = Long.MIN_VALUE / 2
    }

    /**
     * Aviso de alineación. Llamar solo con datos fiables.
     * @param angleDeg > 0 si el eje queda a la derecha de la persona
     * @param lateralOffsetM > 0 si la persona está a la derecha del centro
     */
    fun guidance(angleDeg: Float?, lateralOffsetM: Float?, leftEdgeM: Float?, rightEdgeM: Float?,
                 now: Long): CrossingCue? {
        updateTurn(angleDeg)
        updateShift(lateralOffsetM, leftEdgeM, rightEdgeM)
        val type = when {
            // A punto de salirse de las franjas: es lo primero que hay que corregir.
            edgeUrgent && shiftDirection > 0 -> CueType.SHIFT_RIGHT
            edgeUrgent && shiftDirection < 0 -> CueType.SHIFT_LEFT
            turnDirection > 0 -> CueType.TURN_RIGHT
            turnDirection < 0 -> CueType.TURN_LEFT
            shiftDirection > 0 -> CueType.SHIFT_RIGHT
            shiftDirection < 0 -> CueType.SHIFT_LEFT
            angleDeg != null -> CueType.ALIGNED
            else -> return null
        }
        val pan = when (type) {
            CueType.TURN_RIGHT, CueType.SHIFT_RIGHT -> 1
            CueType.TURN_LEFT, CueType.SHIFT_LEFT -> -1
            else -> 0
        }
        val sinceSpeech = now - lastSpeechMs
        val speak = if (type != lastType) sinceSpeech >= config.minSpeechGapMs
            else sinceSpeech >= (if (type == CueType.ALIGNED) config.alignedRepeatMs else config.repeatMs)
        val beep = pan != 0 && now - lastBeepMs >= config.beepMs
        if (!speak && !beep) return null
        if (speak) { lastSpeechMs = now; lastType = type }
        if (beep) lastBeepMs = now
        return CrossingCue(type, if (speak) type.speech else null, pan, beep)
    }

    /** "Final del paso de cebra": una sola vez por paso. */
    fun end(now: Long): CrossingCue? {
        if (endAnnounced) return null
        endAnnounced = true
        return announce(CueType.END, now)
    }

    fun lost(now: Long): CrossingCue? =
        if (lastType == CueType.LOST && now - lastSpeechMs < config.lostRepeatMs) null else announce(CueType.LOST, now)

    fun badImage(issue: String?, now: Long): CrossingCue? {
        if (lastType == CueType.BAD_IMAGE && now - lastSpeechMs < config.badImageRepeatMs) return null
        val cue = announce(CueType.BAD_IMAGE, now)
        return if (issue == null) cue
            else cue.copy(speech = "La imagen de la cámara está $issue. No doy indicaciones de dirección")
    }

    private fun announce(type: CueType, now: Long): CrossingCue {
        turnDirection = 0; shiftDirection = 0; edgeUrgent = false
        lastType = type
        lastSpeechMs = now
        return CrossingCue(type, type.speech, 0, beep = false)
    }

    private fun updateTurn(angle: Float?) {
        if (angle == null) { turnDirection = 0; return }
        if (turnDirection > 0 && angle < config.turnExitDeg) turnDirection = 0
        if (turnDirection < 0 && angle > -config.turnExitDeg) turnDirection = 0
        if (turnDirection == 0) {
            if (angle > config.turnEnterDeg) turnDirection = 1
            else if (angle < -config.turnEnterDeg) turnDirection = -1
        }
    }

    private fun updateShift(offset: Float?, leftEdge: Float?, rightEdge: Float?) {
        val nearLeft = leftEdge != null && leftEdge < config.edgeEnterM
        val nearRight = rightEdge != null && rightEdge < config.edgeEnterM
        if (nearLeft != nearRight) {
            edgeUrgent = true
            shiftDirection = if (nearLeft) 1 else -1
            return
        }
        if (edgeUrgent) {
            val clear = (leftEdge == null || leftEdge > config.edgeExitM) &&
                (rightEdge == null || rightEdge > config.edgeExitM)
            if (!clear) return
            edgeUrgent = false
            shiftDirection = 0
        }
        if (offset == null) { shiftDirection = 0; return }
        if (shiftDirection < 0 && offset < config.shiftExitM) shiftDirection = 0
        if (shiftDirection > 0 && offset > -config.shiftExitM) shiftDirection = 0
        if (shiftDirection == 0) {
            if (offset > config.shiftEnterM) shiftDirection = -1
            else if (offset < -config.shiftEnterM) shiftDirection = 1
        }
    }
}
