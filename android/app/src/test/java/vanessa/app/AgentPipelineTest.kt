package vanessa.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import vanessa.app.agent.AgentSettings
import vanessa.app.agent.FileDeviceSpecialist
import vanessa.app.agent.Specialist
import vanessa.app.agent.Supervisor

class AgentPipelineTest {

    private val configured = AgentSettings(
        pairedDeviceId = "11111111-2222-3333-4444-555555555555",
        pairedDeviceName = "Study PC",
        readRoot = "C:/Users/me/Documents",
        writeRoot = "C:/Users/me/Downloads",
    )

    @Test
    fun fileRequestRoutesToFileSpecialistWithProposal() {
        val decision = Supervisor.route("Find report.pdf please", configured)
        assertEquals(Specialist.FILE_DEVICE, decision.specialist)
        assertNotNull(decision.proposal)
        assertEquals("report.pdf", decision.proposal!!.searchPattern)
        assertEquals("C:/Users/me/Documents", decision.proposal.readRoot)
        assertNull(decision.clarification)
    }

    @Test
    fun fileRequestWithoutPairingAsksForSetupInsteadOfProposing() {
        val decision = Supervisor.route("Find report.pdf", AgentSettings())
        assertEquals(Specialist.FILE_DEVICE, decision.specialist)
        assertNull(decision.proposal)
        assertTrue(decision.clarification!!.contains("Pair", ignoreCase = true))
    }

    @Test
    fun fileIntentWithoutFilenameAsksWhichFile() {
        val decision = Supervisor.route("search for my file", configured)
        assertEquals(Specialist.FILE_DEVICE, decision.specialist)
        assertNull(decision.proposal)
        assertTrue(decision.clarification!!.contains("Which file"))
    }

    @Test
    fun generalRequestRoutesToGeneralAssistantWithoutProposal() {
        val decision = Supervisor.route("hello, what can you do?", configured)
        assertEquals(Specialist.GENERAL_ASSISTANT, decision.specialist)
        assertNull(decision.proposal)
    }

    @Test
    fun extractsQuotedFilename() {
        assertEquals("my report.pdf", FileDeviceSpecialist.extractFilename("find \"my report.pdf\""))
    }

    @Test
    fun supervisorNeverApprovesOrExecutesDirectly() {
        // The decision type has no approve/execute surface: proposal only.
        val decision = Supervisor.route("copy photo.png to downloads", configured)
        assertNotNull(decision.proposal)
        assertEquals("photo.png", decision.proposal!!.searchPattern)
    }
}
