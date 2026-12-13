package vanessa.policy

import java.io.StringWriter

/**
 * Canonical JSON encoding that reproduces the Python reference byte-for-byte.
 *
 * Python uses `json.dumps(value, sort_keys=True, separators=(",", ":"))` with
 * `ensure_ascii=True` (policy digest) or `ensure_ascii=False` (model canonical JSON).
 *
 * Key behaviours:
 * - object keys sorted lexicographically at every nesting level;
 * - arrays keep their order (sort_keys never reorders lists);
 * - `null` → `"null"`, booleans lower-case;
 * - with [asciiOnly]: non-ASCII escaped as lowercase `\uxxxx`, control chars escaped;
 * - without it: non-ASCII emitted literally (UTF-8).
 *
 * Iteration is over UTF-16 chars, which matches Python's per-code-unit escaping
 * of astral characters (surrogate pair → two `\udXXX` escapes).
 */
object CanonicalJson {

    private const val FF = 0x0C

    fun serialize(value: Any?, asciiOnly: Boolean = true): String {
        val sw = StringWriter()
        writeValue(value, asciiOnly, sw)
        return sw.toString()
    }

    private fun writeValue(value: Any?, asciiOnly: Boolean, sw: StringWriter) {
        when (value) {
            null -> sw.write("null")
            is String -> writeString(value, asciiOnly, sw)
            is Boolean -> sw.write(if (value) "true" else "false")
            is Number -> writeNumber(value, sw)
            is Map<*, *> -> writeObject(value, asciiOnly, sw)
            is List<*> -> writeArray(value, asciiOnly, sw)
            is Array<*> -> writeArray(value.toList(), asciiOnly, sw)
            else -> throw IllegalArgumentException(
                "cannot canonical-serialize ${value.javaClass.name}",
            )
        }
    }

    private fun writeObject(map: Map<*, *>, asciiOnly: Boolean, sw: StringWriter) {
        val entries = map.entries.map { entry ->
            val key = entry.key
            require(key is String) { "canonical JSON object keys must be strings" }
            key to entry.value // values may legitimately be null
        }.sortedBy { it.first }

        sw.write("{")
        entries.forEachIndexed { i, (k, v) ->
            if (i > 0) sw.write(",")
            writeString(k, asciiOnly, sw)
            sw.write(":")
            writeValue(v, asciiOnly, sw)
        }
        sw.write("}")
    }

    private fun writeArray(items: List<*>, asciiOnly: Boolean, sw: StringWriter) {
        sw.write("[")
        items.forEachIndexed { i, v ->
            if (i > 0) sw.write(",")
            writeValue(v, asciiOnly, sw)
        }
        sw.write("]")
    }

    private fun writeString(s: String, asciiOnly: Boolean, sw: StringWriter) {
        sw.write("\"")
        for (c in s) {
            when {
                c == '"' -> sw.write("\\\"")
                c == '\\' -> sw.write("\\\\")
                c == '\n' -> sw.write("\\n")
                c == '\r' -> sw.write("\\r")
                c == '\t' -> sw.write("\\t")
                c == '\b' -> sw.write("\\b")
                c.code == FF -> sw.write("\\f")
                c.code < ' '.code -> sw.write("\\u%04x".format(c.code))
                c.code <= 0x7E || !asciiOnly -> sw.write(c.toString())
                else -> sw.write("\\u%04x".format(c.code))
            }
        }
        sw.write("\"")
    }

    private fun writeNumber(n: Number, sw: StringWriter) {
        sw.write(
            when (n) {
                is Double -> doubleToJson(n)
                is Float -> doubleToJson(n.toDouble())
                else -> n.toString()
            },
        )
    }

    /**
     * Python `json` renders floats via `float.__repr__`; Java's
     * `Double.toString` agrees for typical finite values (e.g. "1.0",
     * "123.456"). Exponent edge cases (|x| >= 1e16 or < 1e-4) format
     * differently ("1.0E16" vs "1e+16") but no such value appears in
     * policy-digest inputs; documented as a known limitation.
     */
    private fun doubleToJson(d: Double): String = when {
        d.isNaN() -> "NaN"
        d.isInfinite() -> if (d > 0) "Infinity" else "-Infinity"
        d == 0.0 -> if (1.0 / d < 0) "-0.0" else "0.0"
        else -> d.toString()
    }
}
