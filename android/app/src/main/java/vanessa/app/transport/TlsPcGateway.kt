package vanessa.app.transport

import vanessa.app.provider.ChatRequest
import vanessa.app.provider.ChatResponse
import vanessa.app.provider.PcInferenceLink
import vanessa.app.provider.PcInferenceTarget
import vanessa.app.provider.PcInferenceWire
import vanessa.orchestration.ports.PcWorkerGateway
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Persistent link configuration for the paired PC. */
data class PcLinkConfig(
    val host: String,
    val port: Int,
    val deviceId: String,
    val tokenHex: String,
    val fingerprintHex: String,
)

/** Monotonic per-device frame sequence, persisted by the caller (never reused). */
interface SeqStore {
    fun nextSeq(): Long
    fun resetSeq()
}

/** Result of a successful pairing exchange. */
data class PairingResult(val tokenHex: String, val fingerprintHex: String)

/**
 * Real phone→PC transport: TLS with certificate-fingerprint pinning,
 * HMAC-authenticated frames, monotonic sequence numbers (replay protection),
 * and strict timeouts.
 *
 * Lost responses surface as [IOException] — during transfer dispatch the
 * orchestrator maps that to OUTCOME_UNKNOWN and never replays. This gateway
 * never fabricates a result.
 */
class TlsPcGateway(
    private val configProvider: () -> PcLinkConfig?,
    private val seqStore: SeqStore,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) : PcWorkerGateway, PcInferenceLink {

    private val lock = Any()
    private var socket: SSLSocket? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null
    private var connectedFingerprint: String? = null

    /** Pair with a PC using its one-time code. Verifies the pinned fingerprint. */
    fun pair(
        host: String,
        port: Int,
        deviceId: String,
        deviceName: String,
        code: String,
        expectedFingerprint: String,
    ): PairingResult {
        val expected = FrameAuth.normalizeFingerprint(expectedFingerprint)
        require(expected.length == 64) { "fingerprint must be a SHA-256 hex string" }
        synchronized(lock) {
            closeLocked()
            val (sock, r, w, fingerprint) = connectLocked(host, port, expected)
            socket = sock
            reader = r
            writer = w
            connectedFingerprint = fingerprint
            try {
                val body = JsonWire.write(
                    mapOf("device_id" to deviceId, "name" to deviceName, "code" to code),
                )
                val ts = clockSeconds()
                val frame = frameString(deviceId, 0L, UUID.randomUUID().toString(), ts, "pair", body, mac = "")
                val response = exchangeLocked(frame, PAIR_TIMEOUT_SECONDS * 1000)
                val bodyObj = response["body"] as? Map<*, *>
                    ?: throw IOException("pairing response missing body")
                val token = bodyObj["token_hex"] as? String ?: bodyObj["device_token"] as? String
                    ?: throw IOException("pairing response missing token")
                val fp = FrameAuth.normalizeFingerprint(
                    bodyObj["fingerprint"] as? String ?: fingerprint,
                )
                if (fp != expected) {
                    closeLocked()
                    throw IOException("PC fingerprint mismatch; refusing to trust this PC")
                }
                seqStore.resetSeq()
                return PairingResult(tokenHex = token, fingerprintHex = fp)
            } catch (e: Exception) {
                closeLocked()
                throw e
            }
        }
    }

    override fun accept(envelope: Map<String, Any?>): Map<String, Any?> {
        val body = JsonWire.write(mapOf("envelope" to envelope))
        return call("accept", body, timeoutSeconds = ACCEPT_TIMEOUT_SECONDS)["body"] as Map<*, *> as Map<String, Any?>
    }

    override fun search(taskId: String, pattern: String): List<Map<String, Any?>> {
        val body = JsonWire.write(mapOf("task_id" to taskId, "pattern" to pattern))
        val responseBody = call("search", body, timeoutSeconds = SEARCH_TIMEOUT_SECONDS)["body"] as Map<*, *>
        val candidates = responseBody["candidates"] as? List<*> ?: emptyList<Any?>()
        @Suppress("UNCHECKED_CAST")
        return candidates.filterIsInstance<Map<String, Any?>>()
    }

    override fun transfer(request: Map<String, Any?>): Map<String, Any?> {
        val body = JsonWire.write(
            mapOf("task_id" to request["task_id"], "transfer" to request),
        )
        val responseBody = call("transfer", body, timeoutSeconds = TRANSFER_TIMEOUT_SECONDS)["body"] as Map<*, *>
        @Suppress("UNCHECKED_CAST")
        return (responseBody["result"] as? Map<String, Any?>)
            ?: throw IOException("transfer response missing result envelope")
    }

    /**
     * PC inference gateway (P4). The request is bounded and carries no
     * credential or URL; the PC enforces consent, budget and quota. A lost
     * response is an [IOException] and is never retried as if it succeeded.
     */
    override fun chat(request: ChatRequest, target: PcInferenceTarget): ChatResponse {
        val body = JsonWire.write(PcInferenceWire.requestBody(request, target, clockMillis()))
        val timeoutMs = (request.deadlineEpochMillis - clockMillis() + GATEWAY_GRACE_MS)
            .coerceIn(1_000L, PcInferenceWire.MAX_DEADLINE_MS + GATEWAY_GRACE_MS)
        val responseBody = call(
            PcInferenceWire.OP, body,
            timeoutSeconds = ((timeoutMs + 999) / 1000).toInt(),
            retryable = false,
        )["body"] as? Map<*, *> ?: throw IOException("chat response missing body")
        return PcInferenceWire.parseResponse(responseBody)
    }

    fun close() {
        synchronized(lock) { closeLocked() }
    }

    /**
     * One authenticated exchange. Idempotent reads retry once on a dropped
     * idle connection; transfer and chat never do ([retryable] = false) because
     * a lost response must surface as OUTCOME_UNKNOWN / failure, not replay.
     */
    private fun call(op: String, body: String, timeoutSeconds: Int, retryable: Boolean = op != "transfer"): Map<String, Any?> {
        val config = configProvider() ?: throw IOException("PC is not paired")
        synchronized(lock) {
            val attempts = if (retryable) 2 else 1
            var lastError: IOException? = null
            repeat(attempts) {
                try {
                    ensureConnectedLocked(config)
                    val seq = seqStore.nextSeq()
                    val nonce = UUID.randomUUID().toString()
                    val ts = clockSeconds()
                    val mac = FrameAuth.frameMac(
                        config.tokenHex, config.deviceId, seq, nonce, ts, op,
                        body.toByteArray(Charsets.UTF_8),
                    )
                    val frame = frameString(config.deviceId, seq, nonce, ts, op, body, mac)
                    return exchangeLocked(frame, timeoutSeconds * 1000)
                } catch (e: IOException) {
                    lastError = e
                    closeLocked()
                }
            }
            throw lastError ?: IOException("PC call failed")
        }
    }

    private fun ensureConnectedLocked(config: PcLinkConfig) {
        val expected = FrameAuth.normalizeFingerprint(config.fingerprintHex)
        if (socket != null && !socket!!.isClosed && connectedFingerprint == expected) return
        closeLocked()
        val (sock, r, w, fingerprint) = connectLocked(config.host, config.port, expected)
        socket = sock
        reader = r
        writer = w
        connectedFingerprint = fingerprint
    }

    private fun connectLocked(host: String, port: Int, expectedFingerprintHex: String): Connected {
        val factory = pinnedSocketFactory(expectedFingerprintHex)
        val sock = factory.createSocket() as SSLSocket
        try {
            sock.connect(java.net.InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            sock.soTimeout = 30_000
            sock.startHandshake()
            val cert = (sock.session.peerCertificates.firstOrNull() as? X509Certificate)
                ?: throw IOException("PC presented no certificate")
            val actual = FrameAuth.sha256Hex(cert.encoded)
            if (actual != expectedFingerprintHex) {
                throw IOException("PC certificate fingerprint mismatch")
            }
            return Connected(
                sock,
                BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8)),
                BufferedWriter(OutputStreamWriter(sock.outputStream, Charsets.UTF_8)),
                actual,
            )
        } catch (e: Exception) {
            try { sock.close() } catch (_: Exception) {}
            throw if (e is IOException) e else IOException("TLS connect failed: ${e.message}", e)
        }
    }

    private data class Connected(
        val socket: SSLSocket,
        val reader: BufferedReader,
        val writer: BufferedWriter,
        val fingerprint: String,
    )

    private fun exchangeLocked(frame: String, timeoutMs: Int): Map<String, Any?> {
        val sock = socket ?: throw IOException("not connected")
        val r = reader ?: throw IOException("not connected")
        val w = writer ?: throw IOException("not connected")
        sock.soTimeout = timeoutMs
        w.write(frame)
        w.write("\n")
        w.flush()
        val line = r.readLine() ?: throw IOException("PC closed the connection")
        val response = JsonWire.parseObject(line)
        if (response["ok"] != true) {
            throw IOException("PC rejected frame: ${response["error"] ?: "unknown error"}")
        }
        return response
    }

    private fun closeLocked() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        reader = null
        writer = null
        connectedFingerprint = null
    }

    private fun frameString(
        deviceId: String,
        seq: Long,
        nonce: String,
        ts: Long,
        op: String,
        bodyRaw: String,
        mac: String,
    ): String = buildString {
        append("{\"v\":1,\"device_id\":")
        append(JsonWire.quote(deviceId))
        append(",\"seq\":").append(seq)
        append(",\"nonce\":").append(JsonWire.quote(nonce))
        append(",\"ts\":").append(ts)
        append(",\"op\":").append(JsonWire.quote(op))
        append(",\"body\":").append(bodyRaw)
        append(",\"mac\":").append(JsonWire.quote(mac))
        append('}')
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val PAIR_TIMEOUT_SECONDS = 30
        private const val ACCEPT_TIMEOUT_SECONDS = 30
        private const val SEARCH_TIMEOUT_SECONDS = 60
        private const val TRANSFER_TIMEOUT_SECONDS = 300
        private const val GATEWAY_GRACE_MS = 2_000L

        private fun pinnedSocketFactory(expectedFingerprintHex: String): SSLSocketFactory {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull()
                        ?: throw java.security.cert.CertificateException("no server certificate")
                    val actual = FrameAuth.sha256Hex(leaf.encoded)
                    if (actual != expectedFingerprintHex) {
                        throw java.security.cert.CertificateException("pinned fingerprint mismatch")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf<TrustManager>(trustManager), java.security.SecureRandom())
            return context.socketFactory
        }
    }
}
