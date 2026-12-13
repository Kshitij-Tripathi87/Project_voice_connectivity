package vanessa.app

import org.junit.Assert.assertEquals
import org.junit.Test
import vanessa.app.transport.FrameAuth
import vanessa.app.transport.JsonWire

class FrameAuthTest {

    @Test
    fun goldenMacMatchesGoAndPython() {
        val body = """{"task_id":"task-1","pattern":"report.pdf"}""".toByteArray(Charsets.UTF_8)
        assertEquals(
            "6f1600a2c7ffbf62f4d043334d2376ee927f638106b693e67d811b4c98ec683d",
            FrameAuth.sha256Hex(body),
        )
        val mac = FrameAuth.frameMac(
            tokenHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff",
            deviceId = "phone-1",
            seq = 7,
            nonce = "nonce-abc",
            tsEpochSeconds = 1767225600,
            op = "search",
            bodyRaw = body,
        )
        assertEquals(
            "43f581404429bc7b6a73d653783070b265d94cef8fad51c86411a294db45effd",
            mac,
        )
    }

    @Test
    fun jsonWireWritesSortedCompactAndParsesRoundTrip() {
        val value = mapOf(
            "b" to listOf(1L, 2.5, true, null, "x\"y"),
            "a" to mapOf("nested" to "C:/grant/report.pdf"),
        )
        val written = JsonWire.write(value)
        assertEquals(
            """{"a":{"nested":"C:/grant/report.pdf"},"b":[1,2.5,true,null,"x\"y"]}""",
            written,
        )
        val parsed = JsonWire.parseObject(written)
        @Suppress("UNCHECKED_CAST")
        val nested = (parsed["a"] as Map<String, Any?>)["nested"]
        assertEquals("C:/grant/report.pdf", nested)
    }

    @Test
    fun fingerprintNormalizationStripsColonsAndCase() {
        assertEquals(
            "ab12cd",
            FrameAuth.normalizeFingerprint("AB:12:CD"),
        )
    }
}
