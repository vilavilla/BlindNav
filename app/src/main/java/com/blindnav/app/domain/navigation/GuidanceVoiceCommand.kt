package com.blindnav.app.domain.navigation

import java.text.Normalizer

/** Comandos de voz disponibles durante un recorrido. */
enum class GuidanceVoiceCommand {
    MARK_PROBLEM, SENSOR_STATUS, REPEAT, STOP, ALIGN_CROSSING, UNKNOWN
}

object GuidanceVoiceCommandParser {

    fun parse(spoken: String): GuidanceVoiceCommand {
        val text = Normalizer.normalize(spoken.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return when {
            text.contains("problema") || text.contains("marcar") || text.contains("fallo") ->
                GuidanceVoiceCommand.MARK_PROBLEM
            text.contains("sensor") || text.contains("brujula") || text.contains("como esta el gps") ->
                GuidanceVoiceCommand.SENSOR_STATUS
            text.contains("paso de cebra") || text.contains("alinea") || text.contains("franjas") ->
                GuidanceVoiceCommand.ALIGN_CROSSING
            text.contains("repite") || text.contains("repetir") || text.contains("otra vez") ->
                GuidanceVoiceCommand.REPEAT
            // "para" a secas es una orden; dentro de una frase suele ser la preposición.
            text == "para" || text == "termina" ||
                Regex("\\b(parar|deten|detener|terminar)\\b").containsMatchIn(text) ->
                GuidanceVoiceCommand.STOP
            else -> GuidanceVoiceCommand.UNKNOWN
        }
    }
}
