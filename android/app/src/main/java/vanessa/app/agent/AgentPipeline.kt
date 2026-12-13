package vanessa.app.agent

import vanessa.orchestration.model.FileSearchPlan

/**
 * Day-1 bounded supervisor + specialists.
 *
 * The supervisor routes every request (typed or spoken — one pipeline) to a
 * specialist, owns what is shown to the user, and turns a specialist proposal
 * into a [FileSearchPlan] for the deterministic orchestrator/policy engine.
 * Specialists propose; they never approve, mint grants, or execute.
 *
 * The Day-3 LLM provider plugs in behind [Supervisor] without changing this
 * contract: routing output still ends at a validated proposal or a
 * clarification, never at a tool call.
 */
enum class Specialist(val label: String) {
    GENERAL_ASSISTANT("General Assistant"),
    FILE_DEVICE("File & Device Specialist"),
}

/** User-owned setup the specialists may read but never invent. */
data class AgentSettings(
    val pairedDeviceId: String? = null,
    val pairedDeviceName: String? = null,
    val readRoot: String = "",
    val writeRoot: String = "",
)

data class SupervisorDecision(
    val specialist: Specialist,
    val userRequest: String,
    val understood: String,
    val intendedAction: String,
    val clarification: String? = null,
    val proposal: FileSearchPlan? = null,
    val spokenResponse: String,
)

object FileDeviceSpecialist {

    private val INTENT_WORDS = listOf(
        "find", "search", "locate", "copy", "transfer", "download", "fetch", "send", "get",
        "dhoondho", "dhundho", "nikalo", "bhejo",
    )
    // One token with an extension. Quoted names (which may contain spaces)
    // are handled by QUOTED_REGEX above; an unanchored [\w ]+ would swallow
    // the verb ("Find report.pdf" -> "Find report.pdf").
    private val FILENAME_REGEX = Regex("""[A-Za-z0-9_][\w\-]*\.[A-Za-z0-9]{1,8}\b""")
    private val QUOTED_REGEX = Regex("\"([^\"]+)\"")

    fun extractFilename(request: String): String? {
        QUOTED_REGEX.find(request)?.let { return it.groupValues[1].trim().removePrefix("*") }
        val matches = FILENAME_REGEX.findAll(request).map { it.value.trim() }.toList()
        return matches.lastOrNull()?.removePrefix("*")
    }

    fun isFileIntent(request: String): Boolean {
        val lower = request.lowercase()
        if (extractFilename(request) != null) return true
        return INTENT_WORDS.any { word -> Regex("""\b$word\b""").containsMatchIn(lower) }
    }

    /** Build a bounded proposal, or null with a user-facing clarification. */
    fun propose(filename: String, settings: AgentSettings): Pair<FileSearchPlan?, String?> {
        val deviceId = settings.pairedDeviceId
            ?: return null to "No paired Windows PC yet. Open Devices, generate a pairing code, " +
                "and pair this phone before I can search a PC."
        if (settings.readRoot.isBlank() || settings.writeRoot.isBlank()) {
            return null to "I need your trusted folders first: set the read and write roots on " +
                "your PC in Settings. I cannot invent filesystem access."
        }
        return try {
            val plan = FileSearchPlan(
                searchPattern = filename,
                readRoot = settings.readRoot.trim(),
                writeRoot = settings.writeRoot.trim(),
                targetDeviceId = deviceId,
            )
            plan to null
        } catch (e: IllegalArgumentException) {
            null to "I could not build a safe file plan from \"${settings.readRoot}\": ${e.message}"
        }
    }
}

object GeneralAssistant {
    fun respond(request: String): String =
        "I understood: \"$request\". In this pilot build I act on your paired Windows PC: " +
            "I can search for a named file, show you the exact transfer, and copy it only " +
            "after your approval. Try: \"Find report.pdf\", or tap the mic and say the same."
}

object Supervisor {

    fun route(rawRequest: String, settings: AgentSettings): SupervisorDecision {
        val request = rawRequest.trim()
        require(request.isNotEmpty()) { "empty request" }

        if (!FileDeviceSpecialist.isFileIntent(request)) {
            val response = GeneralAssistant.respond(request)
            return SupervisorDecision(
                specialist = Specialist.GENERAL_ASSISTANT,
                userRequest = request,
                understood = "A general request with no file/device action identified.",
                intendedAction = "Explain what Vanessa can do; no PC action proposed.",
                spokenResponse = response,
            )
        }

        val filename = FileDeviceSpecialist.extractFilename(request)
        if (filename == null) {
            return SupervisorDecision(
                specialist = Specialist.FILE_DEVICE,
                userRequest = request,
                understood = "You want a file/device action, but no filename was named.",
                intendedAction = "Ask which file to search for; nothing will run yet.",
                clarification = "Which file should I search for on your PC? For example: report.pdf",
                spokenResponse = "Which file should I search for on your PC?",
            )
        }

        val (proposal, clarification) = FileDeviceSpecialist.propose(filename, settings)
        val deviceLabel = settings.pairedDeviceName ?: settings.pairedDeviceId ?: "paired PC"
        return if (proposal != null) {
            SupervisorDecision(
                specialist = Specialist.FILE_DEVICE,
                userRequest = request,
                understood = "Find \"$filename\" on $deviceLabel and prepare it for your approval.",
                intendedAction = "Create a bounded search task (policy-checked), show candidates, " +
                    "then ask your exact approval before any transfer.",
                proposal = proposal,
                spokenResponse = "I will search for $filename on $deviceLabel. " +
                    "Nothing will be copied until you approve the exact transfer.",
            )
        } else {
            SupervisorDecision(
                specialist = Specialist.FILE_DEVICE,
                userRequest = request,
                understood = "Find \"$filename\" on your paired PC.",
                intendedAction = "Blocked until setup is complete; nothing will run.",
                clarification = clarification,
                spokenResponse = clarification ?: "I need one more setup step before I can do that.",
            )
        }
    }
}
