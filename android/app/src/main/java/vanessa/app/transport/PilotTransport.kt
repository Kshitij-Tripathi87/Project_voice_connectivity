package vanessa.app.transport

import vanessa.app.provider.ChatRequest
import vanessa.app.provider.ChatResponse
import vanessa.app.provider.PcInferenceLink
import vanessa.app.provider.PcInferenceTarget
import vanessa.orchestration.ports.PcWorkerGateway
import java.io.IOException

/**
 * Fallback transport used only while the phone is unpaired: every call fails
 * closed with a transport error — the orchestrator maps search failures to a
 * safe retryable state and never fabricates candidates or success. Paired
 * operation goes through [TlsPcGateway].
 */
object UnavailablePcGateway : PcWorkerGateway, PcInferenceLink {

    private fun unavailable(): Nothing =
        throw IOException("PC is not paired yet. Open Devices to pair your Windows PC.")

    override fun accept(envelope: Map<String, Any?>): Map<String, Any?> = unavailable()

    override fun search(taskId: String, pattern: String): List<Map<String, Any?>> = unavailable()

    override fun transfer(request: Map<String, Any?>): Map<String, Any?> = unavailable()

    override fun chat(request: ChatRequest, target: PcInferenceTarget): ChatResponse = unavailable()
}
