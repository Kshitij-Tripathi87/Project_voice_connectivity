package vanessa.policy

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M5.0 parity gate for filesystem containment. Expected values come from the
 * Python reference (`PolicyEngine._path_within`) via `scripts/generate_vectors.py`.
 */
class PathWithinTest {

    private fun loadVectors(): List<Map<String, Any?>> {
        val file = File("src/test/resources/vectors/path-within.json")
        require(file.exists()) { "golden vectors missing: ${file.absolutePath}" }
        @Suppress("UNCHECKED_CAST")
        return SimpleJsonParser.parse(file.readText()) as List<Map<String, Any?>>
    }

    @Test
    fun pathWithinMatchesPythonReference() {
        for (case in loadVectors()) {
            val path = case["path"] as String
            val root = case["root"] as String
            val expected = case["expected"] as Boolean
            assertEquals(expected, PolicyEngine.pathWithin(path, root), "pathWithin($path, $root)")
        }
    }

    /** Containment must survive normalization tricks and sibling-prefix attacks. */
    @Test
    fun containmentCannotBeBypassed() {
        // duplicate separators and dot components normalize, still inside
        assertTrue(PolicyEngine.pathWithin("/approved//folder/./doc.txt", "/approved/folder"))
        // sibling prefix is outside
        assertFalse(PolicyEngine.pathWithin("/approved/folder-malicious/x", "/approved/folder"))
        assertFalse(PolicyEngine.pathWithin("C:/Users/name2/file", "C:/Users/name"))
        // traversal anywhere disqualifies
        assertFalse(PolicyEngine.pathWithin("/approved/folder/../secrets", "/approved/folder"))
        assertFalse(PolicyEngine.pathWithin("/approved/../approved/folder", "/approved"))
        // backslash and case normalization
        assertTrue(PolicyEngine.pathWithin("C:\\Users\\Name\\File.txt", "c:/users/name"))
        // root itself is contained in itself
        assertTrue(PolicyEngine.pathWithin("/", "/"))
    }

    @Test
    fun emptyRootOnlyMatchesEmptyPath() {
        assertTrue(PolicyEngine.pathWithin("", ""))
        assertFalse(PolicyEngine.pathWithin("/etc", ""))
    }
}
