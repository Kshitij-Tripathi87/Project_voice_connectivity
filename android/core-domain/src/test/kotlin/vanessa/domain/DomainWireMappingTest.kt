package vanessa.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Wire mappings are explicit and must match the shared JSON Schemas
 * (`shared/schemas/tool_manifest.schema.json`). Never rely on enum `.name`.
 */
class DomainWireMappingTest {

    @Test
    fun riskClassWireValues() {
        assertEquals(listOf("R0", "R1", "R2", "R3"), RiskClass.entries.map { it.wireName })
        for (r in RiskClass.entries) assertEquals(r, RiskClass.fromWire(r.wireName))
        assertFailsWith<IllegalArgumentException> { RiskClass.fromWire("R4") }
    }

    @Test
    fun publisherWireValues() {
        assertEquals(
            listOf("first-party", "verified-third-party", "community"),
            Publisher.entries.map { it.wireName },
        )
        for (p in Publisher.entries) assertEquals(p, Publisher.fromWire(p.wireName))
        assertFailsWith<IllegalArgumentException> { Publisher.fromWire("FIRST_PARTY") }
    }

    @Test
    fun platformWireValues() {
        assertEquals(listOf("android", "windows", "linux"), Platform.entries.map { it.wireName })
        for (p in Platform.entries) assertEquals(p, Platform.fromWire(p.wireName))
        assertFailsWith<IllegalArgumentException> { Platform.fromWire("ANDROID") }
    }

    @Test
    fun idempotencyWireValues() {
        assertEquals(listOf("true", "false", "conditional"), Idempotency.entries.map { it.wireName })
        for (i in Idempotency.entries) assertEquals(i, Idempotency.fromWire(i.wireName))
        assertFailsWith<IllegalArgumentException> { Idempotency.fromWire("TRUE") }
    }

    @Test
    fun riskLevelsAreOrdered() {
        assertEquals(listOf(0, 1, 2, 3), RiskClass.entries.map { it.level })
    }
}
