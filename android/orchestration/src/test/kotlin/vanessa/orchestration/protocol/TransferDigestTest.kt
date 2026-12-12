package vanessa.orchestration.protocol

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * M5.0 parity gate: the Kotlin transfer digest must equal the Python reference
 * (and therefore the Go worker's `TransferDigest`) for shared golden vectors.
 *
 * Expected values are produced by `scripts/generate_vectors.py` from Python,
 * never by the Kotlin implementation under test.
 */
class TransferDigestTest {

    private fun loadVectors(): List<Map<String, Any?>> {
        val file = File("src/test/resources/vectors/transfer-digest.json")
        require(file.exists()) { "golden vectors missing: ${file.absolutePath}" }
        @Suppress("UNCHECKED_CAST")
        return MiniJson.parse(file.readText()) as List<Map<String, Any?>>
    }

    @Test
    fun kotlinTransferDigestMatchesPythonAndGo() {
        val cases = loadVectors()
        require(cases.size == 3) { "expected 3 transfer vectors, found ${cases.size}" }
        for ((i, case) in cases.withIndex()) {
            val actual = TransferDigest.compute(
                source = case["source"] as String,
                destination = case["destination"] as String,
                size = case["size"] as Long,
                sha256Hex = case["sha256"] as String,
                expiresAt = case["expires_at"] as String,
            )
            assertEquals(case["expected_digest"] as String, actual, "transfer vector #$i")
        }
    }

    @Test
    fun everyFieldAffectsTheDigest() {
        val base = TransferDigest.compute("/a/f.txt", "/b/f.txt", 10, "a".repeat(64), "2025-01-01T00:00:00Z")
        val variants = listOf(
            TransferDigest.compute("/a/g.txt", "/b/f.txt", 10, "a".repeat(64), "2025-01-01T00:00:00Z"),
            TransferDigest.compute("/a/f.txt", "/c/f.txt", 10, "a".repeat(64), "2025-01-01T00:00:00Z"),
            TransferDigest.compute("/a/f.txt", "/b/f.txt", 11, "a".repeat(64), "2025-01-01T00:00:00Z"),
            TransferDigest.compute("/a/f.txt", "/b/f.txt", 10, "b".repeat(64), "2025-01-01T00:00:00Z"),
            TransferDigest.compute("/a/f.txt", "/b/f.txt", 10, "a".repeat(64), "2025-01-01T00:00:01Z"),
        )
        for ((i, v) in variants.withIndex()) {
            assertNotEquals(base, v, "variant #$i must change the digest")
        }
    }
}

/**
 * Minimal strict JSON reader for flat test-vector files (objects, arrays,
 * strings, integers). Kept local to the orchestration tests so the module has
 * no runtime JSON dependency.
 */
internal object MiniJson {

    fun parse(text: String): Any? {
        val p = P(text)
        val v = p.value()
        p.ws()
        require(p.done()) { "trailing JSON content" }
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun done() = i >= s.length
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            require(!done()) { "unexpected end of JSON" }
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                else -> num()
            }
        }
        fun obj(): Map<String, Any?> {
            i++; val out = LinkedHashMap<String, Any?>(); ws()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                ws(); val k = str(); ws()
                require(s[i] == ':') { "expected ':' at $i" }; i++
                out[k] = value(); ws()
                if (i < s.length && s[i] == ',') { i++; continue }
                require(i < s.length && s[i] == '}') { "expected '}' at $i" }; i++
                return out
            }
        }
        fun arr(): List<Any?> {
            i++; val out = mutableListOf<Any?>(); ws()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                out += value(); ws()
                if (i < s.length && s[i] == ',') { i++; continue }
                require(i < s.length && s[i] == ']') { "expected ']' at $i" }; i++
                return out
            }
        }
        fun str(): String {
            require(s[i] == '"') { "expected string at $i" }; i++
            val sb = StringBuilder()
            while (true) {
                require(i < s.length) { "unterminated string" }
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        val e = s[i++]
                        when (e) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            'r' -> sb.append('\r')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun num(): Number {
            val start = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            var floating = false
            while (i < s.length) {
                val c = s[i]
                if (c in '0'..'9') i++
                else if (c == '.' || c == 'e' || c == 'E') { floating = true; i++ }
                else break
            }
            require(i > start) { "invalid number at $start" }
            val raw = s.substring(start, i)
            return if (floating) raw.toDouble() else raw.toLong()
        }
    }
}
