package com.blindnav.app.domain.logging

/**
 * JSON mínimo y puro (sin org.json) para que la caja negra se pueda escribir en el
 * móvil y leer en pruebas de la JVM con exactamente el mismo código.
 *
 * Valores admitidos: String, Number, Boolean, null, List y Map<String, *>.
 * Al leer, todos los números llegan como Double.
 */
object JsonLine {

    fun encode(fields: Map<String, Any?>): String = StringBuilder().also { writeValue(it, fields) }.toString()

    @Suppress("UNCHECKED_CAST")
    fun parse(line: String): Map<String, Any?> {
        val parser = Parser(line)
        val value = parser.readValue()
        parser.skipSpaces()
        require(parser.atEnd()) { "Texto sobrante tras el objeto JSON" }
        return value as? Map<String, Any?> ?: throw IllegalArgumentException("La línea no es un objeto JSON")
    }

    private fun writeValue(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(out, value)
            is Boolean -> out.append(value)
            is Float -> if (value.isNaN() || value.isInfinite()) out.append("null") else out.append(value)
            is Double -> if (value.isNaN() || value.isInfinite()) out.append("null") else out.append(value)
            is Number -> out.append(value.toString())
            is FloatArray -> writeValue(out, value.toList())
            is DoubleArray -> writeValue(out, value.toList())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key.toString())
                    out.append(':')
                    writeValue(out, item)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    writeValue(out, item)
                }
                out.append(']')
            }
            else -> writeString(out, value.toString())
        }
    }

    private fun writeString(out: StringBuilder, text: String) {
        out.append('"')
        for (c in text) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') out.append(String.format("\\u%04x", c.code)) else out.append(c)
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd() = pos >= text.length

        fun skipSpaces() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun readValue(): Any? {
            skipSpaces()
            require(pos < text.length) { "JSON incompleto" }
            return when (val c = text[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) readNumber() else throw IllegalArgumentException("Carácter inesperado '$c' en $pos")
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            require(text.startsWith(word, pos)) { "Literal JSON no válido en $pos" }
            pos += word.length
            return value
        }

        private fun readNumber(): Double {
            val start = pos
            while (pos < text.length && (text[pos].isDigit() || text[pos] in "+-.eE")) pos++
            return text.substring(start, pos).toDouble()
        }

        private fun readString(): String {
            pos++ // comilla inicial
            val out = StringBuilder()
            while (true) {
                require(pos < text.length) { "Cadena JSON sin cerrar" }
                val c = text[pos++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        require(pos < text.length) { "Escape JSON incompleto" }
                        when (val e = text[pos++]) {
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'u' -> {
                                out.append(text.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> out.append(e)
                        }
                    }
                    else -> out.append(c)
                }
            }
        }

        private fun readArray(): List<Any?> {
            pos++
            val list = ArrayList<Any?>()
            skipSpaces()
            if (pos < text.length && text[pos] == ']') { pos++; return list }
            while (true) {
                list += readValue()
                skipSpaces()
                require(pos < text.length) { "Lista JSON sin cerrar" }
                when (text[pos++]) {
                    ',' -> continue
                    ']' -> return list
                    else -> throw IllegalArgumentException("Se esperaba ',' o ']' en ${pos - 1}")
                }
            }
        }

        private fun readObject(): Map<String, Any?> {
            pos++
            val map = LinkedHashMap<String, Any?>()
            skipSpaces()
            if (pos < text.length && text[pos] == '}') { pos++; return map }
            while (true) {
                skipSpaces()
                require(pos < text.length && text[pos] == '"') { "Se esperaba una clave en $pos" }
                val key = readString()
                skipSpaces()
                require(pos < text.length && text[pos] == ':') { "Se esperaba ':' en $pos" }
                pos++
                map[key] = readValue()
                skipSpaces()
                require(pos < text.length) { "Objeto JSON sin cerrar" }
                when (text[pos++]) {
                    ',' -> continue
                    '}' -> return map
                    else -> throw IllegalArgumentException("Se esperaba ',' o '}' en ${pos - 1}")
                }
            }
        }
    }
}

fun Map<String, Any?>.num(key: String): Double? = (this[key] as? Number)?.toDouble()
fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Number)?.toLong()
fun Map<String, Any?>.str(key: String): String? = this[key] as? String
fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean
