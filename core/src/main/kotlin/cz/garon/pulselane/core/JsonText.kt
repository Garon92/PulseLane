package cz.garon.pulselane.core

/** A JSON number kept as its exact token, so callers convert it to Int or Double without loss. */
class JsonNumber(val text: String) {
    fun toDouble(): Double = text.toDouble()

    fun toInt(): Int = requireNotNull(text.takeIf { INTEGER.matches(it) }?.toIntOrNull()) {
        "Expected an integer, got $text"
    }

    override fun equals(other: Any?) = other is JsonNumber && other.text == text
    override fun hashCode() = text.hashCode()
    override fun toString() = text

    private companion object {
        val INTEGER = Regex("-?(0|[1-9][0-9]*)")
    }
}

/**
 * Strict, dependency-free JSON reader for files PulseLane writes itself.
 * Objects become maps in file order, arrays lists, numbers [JsonNumber], and null is null.
 * Duplicate keys, trailing content and anything outside RFC 8259 throw IllegalArgumentException.
 */
object JsonText {
    private const val MAX_DEPTH = 64

    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value(0)
        reader.skipSpace()
        require(reader.index == text.length) { "Unexpected content after the JSON value at ${reader.index}" }
        return value
    }

    private class Reader(private val text: String) {
        var index = 0

        fun skipSpace() {
            while (index < text.length && text[index].let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) index++
        }

        fun value(depth: Int): Any? {
            require(depth <= MAX_DEPTH) { "JSON is nested too deeply" }
            skipSpace()
            return when (peek()) {
                '{' -> objectValue(depth)
                '[' -> arrayValue(depth)
                '"' -> stringValue()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> numberValue()
            }
        }

        private fun objectValue(depth: Int): Map<String, Any?> {
            expect('{')
            val result = LinkedHashMap<String, Any?>()
            skipSpace()
            if (peek() == '}') { index++; return result }
            while (true) {
                skipSpace()
                val key = stringValue()
                require(key !in result) { "Duplicate JSON key $key" }
                skipSpace()
                expect(':')
                result[key] = value(depth + 1)
                skipSpace()
                when (next()) {
                    ',' -> continue
                    '}' -> return result
                    else -> throw IllegalArgumentException("Expected , or } at ${index - 1}")
                }
            }
        }

        private fun arrayValue(depth: Int): List<Any?> {
            expect('[')
            val result = ArrayList<Any?>()
            skipSpace()
            if (peek() == ']') { index++; return result }
            while (true) {
                result.add(value(depth + 1))
                skipSpace()
                when (next()) {
                    ',' -> continue
                    ']' -> return result
                    else -> throw IllegalArgumentException("Expected , or ] at ${index - 1}")
                }
            }
        }

        private fun stringValue(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                val c = next()
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> when (val escape = next()) {
                        '"', '\\', '/' -> out.append(escape)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            require(index + 4 <= text.length) { "Short unicode escape at $index" }
                            val hex = text.substring(index, index + 4)
                            require(hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "Invalid unicode escape $hex" }
                            out.append(hex.toInt(16).toChar())
                            index += 4
                        }
                        else -> throw IllegalArgumentException("Invalid escape \\$escape")
                    }
                    c < ' ' -> throw IllegalArgumentException("Control character in a JSON string")
                    else -> out.append(c)
                }
            }
        }

        private fun numberValue(): JsonNumber {
            val start = index
            if (peek() == '-') index++
            when (peek()) {
                '0' -> index++
                in '1'..'9' -> while (peek() in '0'..'9') index++
                else -> throw IllegalArgumentException("Invalid JSON value at $start")
            }
            if (peek() == '.') {
                index++
                require(peek() in '0'..'9') { "Invalid JSON number at $start" }
                while (peek() in '0'..'9') index++
            }
            if (peek() == 'e' || peek() == 'E') {
                index++
                if (peek() == '+' || peek() == '-') index++
                require(peek() in '0'..'9') { "Invalid JSON number at $start" }
                while (peek() in '0'..'9') index++
            }
            return JsonNumber(text.substring(start, index))
        }

        private fun literal(word: String, value: Any?): Any? {
            require(text.startsWith(word, index)) { "Invalid JSON value at $index" }
            index += word.length
            return value
        }

        private fun peek(): Char = if (index < text.length) text[index] else '\u0000'

        private fun next(): Char {
            require(index < text.length) { "Unexpected end of JSON" }
            return text[index++]
        }

        private fun expect(c: Char) {
            require(next() == c) { "Expected $c at ${index - 1}" }
        }
    }
}

/** Typed access to parsed [JsonText] values; every mismatch throws IllegalArgumentException naming the field. */
object JsonValues {
    @Suppress("UNCHECKED_CAST")
    fun obj(value: Any?, name: String): Map<String, Any?> {
        require(value is Map<*, *>) { "$name must be an object" }
        return value as Map<String, Any?>
    }

    fun array(value: Any?, name: String, min: Int = 0, max: Int = Int.MAX_VALUE): List<*> {
        require(value is List<*> && value.size in min..max) { "$name must be an array of $min to $max items" }
        return value
    }

    fun string(value: Any?, name: String): String {
        require(value is String) { "$name must be a string" }
        return value
    }

    fun boolean(value: Any?, name: String): Boolean {
        require(value is Boolean) { "$name must be true or false" }
        return value
    }

    fun int(value: Any?, name: String): Int {
        require(value is JsonNumber) { "$name must be an integer" }
        return value.toInt()
    }

    /** A JSON number, or one of the strings "NaN", "Infinity" and "-Infinity". */
    fun double(value: Any?, name: String): Double = when (value) {
        is JsonNumber -> value.toDouble()
        "NaN" -> Double.NaN
        "Infinity" -> Double.POSITIVE_INFINITY
        "-Infinity" -> Double.NEGATIVE_INFINITY
        else -> throw IllegalArgumentException("$name must be a number")
    }
}
