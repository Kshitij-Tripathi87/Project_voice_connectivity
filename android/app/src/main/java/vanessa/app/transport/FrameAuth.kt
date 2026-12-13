package vanessa.app.transport

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure frame authentication + deterministic JSON wire helpers.
 *
 * Byte-for-byte compatible with the Go server (`pc/agent-core/auth.go`):
 *
 *   MAC = HMAC-SHA256(token, "vanessa.auth.v1\n" + device_id + "\n" + seq +
 *         "\n" + nonce + "\n" + ts + "\n" + op + "\n" + hex(sha256(bodyRaw)))
 *
 * Golden vector: token hex 00112233…eeff, device phone-1, seq 7,
 * nonce nonce-abc, ts 1767225600, op search,
 * body {"task_id":"task-1","pattern":"report.pdf"} →
 * mac 43f581404429bc7b6a73d653783070b265d94cef8fad51c86411a294db45effd
 */
object FrameAuth {

    const val AUTH_VERSION = "vanessa.auth.v1"

    fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

    fun frameMac(
        tokenHex: String,
        deviceId: String,
        seq: Long,
        nonce: String,
        tsEpochSeconds: Long,
        op: String,
        bodyRaw: ByteArray,
    ): String {
        val key = SecretKeySpec(hexToBytes(tokenHex), "HmacSHA256")
        val canonical = listOf(
            AUTH_VERSION,
            deviceId,
            seq.toString(),
            nonce,
            tsEpochSeconds.toString(),
            op,
            sha256Hex(bodyRaw),
        ).joinToString("\n")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        return mac.doFinal(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(":", "").trim()
        require(clean.length % 2 == 0) { "hex length must be even" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /** Normalize a SHA-256 fingerprint (colon-separated or plain) to plain lowercase hex. */
    fun normalizeFingerprint(fingerprint: String): String =
        fingerprint.replace(":", "").trim().lowercase()
}

/**
 * Deterministic JSON writer (sorted object keys, compact) and a small
 * recursive-descent parser for transport frames. Pure JVM so the wire
 * format is unit-testable without Android stubs.
 */
object JsonWire {

    fun write(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(value.toString())
            is Number -> sb.append(numberString(value))
            is Map<*, *> -> {
                sb.append('{')
                val entries = value.entries.sortedBy { it.key.toString() }
                entries.forEachIndexed { index, entry ->
                    if (index > 0) sb.append(',')
                    writeString(sb, entry.key.toString())
                    sb.append(':')
                    writeValue(sb, entry.value)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) sb.append(',')
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            is Array<*> -> writeValue(sb, value.toList())
            else -> writeString(sb, value.toString())
        }
    }

    private fun numberString(value: Number): String = when (value) {
        is Double -> if (value.isFinite() && value % 1.0 == 0.0) value.toLong().toString() else value.toString()
        is Float -> if (value.isFinite() && value % 1.0f == 0.0f) value.toLong().toString() else value.toString()
        else -> value.toString()
    }

    fun quote(value: String): String = buildString { writeString(this, value) }

    private fun writeString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.value()
        parser.skipWhitespace()
        require(parser.atEnd()) { "trailing characters in JSON" }
        return value
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> = parse(text) as Map<String, Any?>

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun value(): Any? {
            skipWhitespace()
            require(pos < text.length) { "unexpected end of JSON" }
            return when (text[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun obj(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            pos++
            skipWhitespace()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return out
            }
            while (true) {
                skipWhitespace()
                val key = str()
                skipWhitespace()
                expect(':')
                out[key] = value()
                skipWhitespace()
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return out
                    }
                    else -> throw IllegalArgumentException("expected ',' or '}' in object")
                }
            }
        }

        private fun arr(): List<Any?> {
            val out = ArrayList<Any?>()
            pos++
            skipWhitespace()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(value())
                skipWhitespace()
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> throw IllegalArgumentException("expected ',' or ']' in array")
                }
            }
        }

        private fun str(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                require(pos < text.length) { "unterminated string" }
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < text.length) { "unterminated escape" }
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= text.length) { "bad unicode escape" }
                                sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("bad escape: $e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            require(text.startsWith(word, pos)) { "invalid literal" }
            pos += word.length
            return result
        }

        private fun number(): Any {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && (text[pos].isDigit() || text[pos] in ".eE+-")) pos++
            val raw = text.substring(start, pos)
            require(raw.isNotEmpty() && raw != "-") { "invalid number" }
            return raw.toLongOrNull() ?: raw.toDouble()
        }

        private fun expect(c: Char) {
            require(pos < text.length && text[pos] == c) { "expected '$c'" }
            pos++
        }
    }
}
