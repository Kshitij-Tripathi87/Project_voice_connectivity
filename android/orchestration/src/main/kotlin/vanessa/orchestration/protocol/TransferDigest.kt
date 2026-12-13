package vanessa.orchestration.protocol

import java.security.MessageDigest

/**
 * Wire-level transfer digest shared with the Go PC worker (`pc/agent-core/canonical.go`)
 * and the Python reference (`shared/python/vanessa/orchestration/canonical.py`).
 *
 * Protocol: SHA-256 over the UTF-8 encoding of eight fields joined by the
 * ASCII unit-separator byte (0x1F), in this exact order:
 *
 *   1. [TRANSFER_CANONICAL_VERSION]
 *   2. [TRANSFER_TOOL_ID]
 *   3. [TRANSFER_TOOL_VERSION]
 *   4. source
 *   5. destination
 *   6. size (base-10, no padding)
 *   7. sha256 hex (lowercase)
 *   8. expires_at (ISO-8601 UTC "Z" form)
 *
 * Field order and the separator are protocol. Never normalize any field here:
 * callers must pass the exact values shown in the approval UI. The Go worker
 * recomputes this digest and rejects any mismatch, so a change in any field
 * voids the approval.
 */
object TransferDigest {

    const val TRANSFER_CANONICAL_VERSION = "vanessa.transfer.v1"
    const val TRANSFER_TOOL_ID = "file.transfer"
    const val TRANSFER_TOOL_VERSION = "1.0.0"

    private const val UNIT_SEPARATOR = '\u001F'

    fun compute(
        source: String,
        destination: String,
        size: Long,
        sha256Hex: String,
        expiresAt: String,
    ): String {
        val canonical = listOf(
            TRANSFER_CANONICAL_VERSION,
            TRANSFER_TOOL_ID,
            TRANSFER_TOOL_VERSION,
            source,
            destination,
            size.toString(),
            sha256Hex,
            expiresAt,
        ).joinToString(UNIT_SEPARATOR.toString())

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
