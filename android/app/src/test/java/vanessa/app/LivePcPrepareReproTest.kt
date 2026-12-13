package vanessa.app

import org.junit.Assume.assumeTrue
import org.junit.Test
import vanessa.app.transport.PcLinkConfig
import vanessa.app.transport.SeqStore
import vanessa.app.transport.TlsPcGateway
import vanessa.orchestration.InMemoryTaskRepository
import vanessa.orchestration.PhoneOrchestrator
import vanessa.orchestration.model.FileSearchPlan
import vanessa.orchestration.ports.Clock
import vanessa.orchestration.ports.GrantRootProvider
import vanessa.orchestration.ports.IdGenerator
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Optional live integration repro: requires a running vanessa-pc and env
 * VANESSA_PAIR_CODE / VANESSA_PC_FINGERPRINT. Skipped otherwise (CI-safe).
 */
class LivePcPrepareReproTest {

    @Test
    fun prepareAgainstLivePc() {
        val code = System.getenv("VANESSA_PAIR_CODE")
        val fingerprint = System.getenv("VANESSA_PC_FINGERPRINT")
        assumeTrue(!code.isNullOrBlank() && !fingerprint.isNullOrBlank())

        val seq = object : SeqStore {
            private val counter = AtomicLong(0)
            override fun nextSeq(): Long = counter.incrementAndGet()
            override fun resetSeq() { counter.set(0) }
        }
        var link: PcLinkConfig? = null
        val gateway = TlsPcGateway(configProvider = { link }, seqStore = seq)
        val deviceId = "repro-" + UUID.randomUUID().toString()
        val paired = gateway.pair("127.0.0.1", 9847, deviceId, "repro", code!!, fingerprint!!)
        link = PcLinkConfig("127.0.0.1", 9847, deviceId, paired.tokenHex, paired.fingerprintHex)

        val readRoot = "C:/Users/21330/Documents/Voice_and_agents/VanessaDemo/read"
        val writeRoot = "C:/Users/21330/Documents/Voice_and_agents/VanessaDemo/write"
        val orchestrator = PhoneOrchestrator(
            repository = InMemoryTaskRepository(),
            pc = gateway,
            issuerDeviceId = deviceId,
            grantedRootsProvider = GrantRootProvider {
                mapOf(
                    "filesystem.read" to listOf(readRoot),
                    "filesystem.write" to listOf(writeRoot),
                )
            },
            clock = Clock { System.currentTimeMillis() },
            idGenerator = IdGenerator { UUID.randomUUID().toString() },
        )
        val taskId = orchestrator.createFileTask(
            FileSearchPlan(
                searchPattern = "report.pdf",
                readRoot = readRoot,
                writeRoot = writeRoot,
                targetDeviceId = "66666666-7777-4888-8999-000000000000",
            ),
        )
        val candidates = orchestrator.runSearch(taskId)
        check(candidates.isNotEmpty()) { "expected live candidate" }
        val challenge = orchestrator.prepareTransfer(taskId, candidates[0].candidateId)
        println("PREPARED ${challenge.destination} digest=${challenge.transferDigest}")
    }
}
