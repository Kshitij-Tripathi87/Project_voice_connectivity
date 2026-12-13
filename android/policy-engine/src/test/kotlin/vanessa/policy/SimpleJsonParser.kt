package vanessa.policy

/**
 * Minimal strict JSON parser used only by parity tests to load golden vectors.
 *
 * Strictness matches the fail-closed contract: trailing content, unescaped
 * control characters, and malformed escapes are rejected. Object members are
 * returned as [LinkedHashMap] (insertion order preserved); consumers map wire
 * keys explicitly, never by reflection over Kotlin enum names.
 *
 * Numbers with a fraction/exponent parse to [Double]; integers parse to [Long].
 */
object SimpleJsonParser {

    fun parse(text: String): Any? {
        val p = Parser(text)
        val v = p.parseValue()
        p.skipWs()
        require(p.atEnd()) { "trailing content after JSON value at index ${p.index}" }
        return v
    }

    private class Parser(private val s: String) {
        var index = 0

        fun atEnd(): Boolean = index >= s.length

        fun skipWs() {
            while (index < s.length && s[index].isWhitespace()) index++
        }

        fun parseValue(): Any? {
            skipWs()
            require(!atEnd()) { "unexpected end of JSON" }
            return when (val c = s[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseLiteral(if (c == 't') "true" else "false", c == 't')
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(): LinkedHashMap<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek('}')) { index++; return out }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                expect(':')
                out[key] = parseValue()
                skipWs()
                if (peek(',')) { index++; continue }
                expect('}')
                return out
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val out = mutableListOf<Any?>()
            skipWs()
            if (peek(']')) { index++; return out }
            while (true) {
                out += parseValue()
                skipWs()
                if (peek(',')) { index++; continue }
                expect(']')
                return out
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                require(index < s.length) { "unterminated string" }
                val c = s[index++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> sb.append(parseEscape())
                    c.code < ' '.code -> throw IllegalArgumentException("unescaped control character in string")
                    else -> sb.append(c)
                }
            }
        }

        private fun parseEscape(): Char {
            require(index < s.length) { "unterminated escape" }
            return when (val e = s[index++]) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    require(index + 4 <= s.length) { "truncated \\u escape" }
                    val hex = s.substring(index, index + 4)
                    index += 4
                    hex.toInt(16).toChar()
                }
                else -> throw IllegalArgumentException("invalid escape: \\$e")
            }
        }

        private fun parseLiteral(word: String, value: Boolean?): Any? {
            require(s.regionMatches(index, word, 0, word.length)) { "expected '$word' at $index" }
            index += word.length
            return value
        }

        private fun parseNumber(): Number {
            val start = index
            if (index < s.length && s[index] == '-') index++
            var floating = false
            while (index < s.length) {
                val c = s[index]
                if (c in '0'..'9') index++
                else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') { floating = true; index++ }
                else break
            }
            require(index > start) { "invalid number at index $start" }
            val raw = s.substring(start, index)
            return if (floating) raw.toDouble() else raw.toLong()
        }

        private fun peek(c: Char): Boolean = index < s.length && s[index] == c

        private fun expect(c: Char) {
            require(index < s.length && s[index] == c) { "expected '$c' at index $index" }
            index++
        }
    }
}
