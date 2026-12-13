package vanessa.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import vanessa.app.agent.AgentSettings
import vanessa.app.agent.Supervisor
import vanessa.app.data.HistoryEntry
import vanessa.app.data.VanessaPrefs
import vanessa.app.transport.SecureUiApprovalVerifier
import vanessa.app.transport.UnavailablePcGateway
import vanessa.app.voice.VoiceController
import vanessa.orchestration.InMemoryTaskRepository
import vanessa.orchestration.OrchestrationError
import vanessa.orchestration.OrchestrationState
import vanessa.orchestration.PhoneOrchestrator
import vanessa.orchestration.model.ApprovalChallenge
import vanessa.orchestration.model.ApprovalMethod
import vanessa.orchestration.model.ApprovalProof
import vanessa.orchestration.model.FileCandidate
import vanessa.orchestration.ports.Clock
import vanessa.orchestration.ports.GrantRootProvider
import vanessa.orchestration.ports.IdGenerator
import java.util.UUID

private enum class Screen(val label: String) {
    HOME("Home"),
    VOICE("Voice"),
    TASK("Task"),
    APPROVAL("Approval"),
    HISTORY("History"),
    DEVICES("Devices"),
    SETTINGS("Settings"),
}

private data class ChatMessage(val speaker: String, val text: String)

private class VanessaUiState(
    val prefs: VanessaPrefs,
    val voice: VoiceController,
) {
    var screen by mutableStateOf(Screen.HOME)
    var messages by mutableStateOf(
        listOf(ChatMessage("Vanessa", "Hi, I'm Vanessa. Type or speak a request like \"Find report.pdf\".")),
    )
    var input by mutableStateOf("")
    var history by mutableStateOf(prefs.loadHistory())
    var currentTaskId by mutableStateOf<String?>(null)
    var taskState by mutableStateOf<String?>(null)
    var taskError by mutableStateOf<String?>(null)
    var candidates by mutableStateOf<List<FileCandidate>>(emptyList())
    var selectedCandidateId by mutableStateOf<String?>(null)
    var destinationName by mutableStateOf("")
    var challenge by mutableStateOf<ApprovalChallenge?>(null)
    var listening by mutableStateOf(false)
    var partialTranscript by mutableStateOf("")
    var banner by mutableStateOf<String?>(null)

    var deviceNameInput by mutableStateOf(prefs.pairedDeviceName ?: "")
    var readRootInput by mutableStateOf(prefs.readRoot)
    var writeRootInput by mutableStateOf(prefs.writeRoot)
    var voiceLocale by mutableStateOf(prefs.voiceLocale)
    var ttsEnabled by mutableStateOf(prefs.ttsEnabled)
    var pairingCode by mutableStateOf(prefs.pairingCode ?: "")

    private val repository = InMemoryTaskRepository()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val orchestrator = PhoneOrchestrator(
        repository = repository,
        pc = UnavailablePcGateway,
        issuerDeviceId = UUID.randomUUID().toString(),
        approvalVerifier = SecureUiApprovalVerifier,
        grantedRootsProvider = GrantRootProvider {
            mapOf(
                "filesystem.read" to listOf(prefs.readRoot).filter { it.isNotBlank() },
                "filesystem.write" to listOf(prefs.writeRoot).filter { it.isNotBlank() },
            )
        },
        clock = Clock { System.currentTimeMillis() },
        idGenerator = IdGenerator { UUID.randomUUID().toString() },
    )

    fun agentSettings(): AgentSettings = AgentSettings(
        pairedDeviceId = prefs.pairedDeviceId,
        pairedDeviceName = prefs.pairedDeviceName,
        readRoot = prefs.readRoot,
        writeRoot = prefs.writeRoot,
    )

    val isConfigured: Boolean
        get() = prefs.pairedDeviceId != null && prefs.readRoot.isNotBlank() && prefs.writeRoot.isNotBlank()

    /** One pipeline for typed and spoken requests. Voice never approves. */
    fun submitRequest(raw: String, source: String) {
        val request = raw.trim()
        if (request.isEmpty()) return
        appendMessage("You ($source)", request)
        val decision = try {
            Supervisor.route(request, agentSettings())
        } catch (e: IllegalArgumentException) {
            appendMessage("Vanessa", "I could not understand that safely: ${e.message}")
            return
        }
        val summary = buildString {
            append("Understood: ${decision.understood}\n")
            append("I intend to: ${decision.intendedAction}\n")
            append("Routed to: ${decision.specialist.label}")
            decision.clarification?.let { append("\n${it}") }
        }
        appendMessage("Vanessa", summary)
        if (ttsEnabled) voice.speak(decision.spokenResponse)

        val proposal = decision.proposal ?: return
        val taskId = try {
            orchestrator.createFileTask(proposal)
        } catch (e: OrchestrationError) {
            appendMessage("Vanessa", "The task was blocked before anything ran: ${e.message}")
            refreshTaskHistory()
            return
        } catch (e: IllegalArgumentException) {
            appendMessage("Vanessa", "The proposed plan is invalid: ${e.message}")
            return
        }
        currentTaskId = taskId
        refreshFromRepository()
        screen = Screen.TASK
        Thread {
            val outcome = try {
                val found = orchestrator.runSearch(taskId)
                "Search finished with ${found.size} candidate(s)."
            } catch (e: Exception) {
                "Search did not complete: ${e.message}"
            }
            mainHandler.post {
                refreshFromRepository()
                appendMessage("Vanessa", outcome)
            }
        }.start()
    }

    fun prepareApproval(candidateId: String) {
        val taskId = currentTaskId ?: return
        try {
            val minted = orchestrator.prepareTransfer(
                taskId,
                candidateId,
                destinationName.trim().ifBlank { null },
            )
            challenge = minted
            refreshFromRepository()
            screen = Screen.APPROVAL
        } catch (e: Exception) {
            appendMessage("Vanessa", "Approval could not be prepared: ${e.message}")
            refreshFromRepository()
        }
    }

    /** Minted ONLY here, from the Approval screen tap. Never from voice/model output. */
    fun approveDisplayedChallenge() {
        val taskId = currentTaskId ?: return
        val shown = challenge ?: return
        val proof = ApprovalProof(
            ApprovalMethod.SECURE_UI,
            "secure-ui-" + UUID.randomUUID().toString(),
        )
        try {
            orchestrator.approveTransfer(taskId, shown.challengeId, shown.transferDigest, proof)
        } catch (e: Exception) {
            appendMessage("Vanessa", "Approval rejected: ${e.message}")
            refreshFromRepository()
            return
        }
        appendMessage("You (approval screen)", "Approved the exact displayed transfer.")
        Thread {
            val outcome = try {
                orchestrator.dispatchTransfer(taskId)
                "Transfer verified. The PC reported success with matching evidence."
            } catch (e: Exception) {
                "Transfer did not verify: ${e.message}"
            }
            mainHandler.post {
                refreshFromRepository()
                appendMessage("Vanessa", outcome)
            }
        }.start()
    }

    fun rejectDisplayedChallenge() {
        val taskId = currentTaskId ?: return
        try {
            orchestrator.rejectTransfer(taskId)
            appendMessage("You (approval screen)", "Rejected the displayed transfer. Nothing was sent.")
        } catch (e: Exception) {
            appendMessage("Vanessa", "Rejection failed: ${e.message}")
        }
        refreshFromRepository()
    }

    fun selectEndedTask(entry: HistoryEntry) {
        currentTaskId = entry.taskId
        taskState = entry.state
        taskError = entry.lastError
        screen = Screen.TASK
    }

    fun refreshFromRepository() {
        val taskId = currentTaskId ?: return
        try {
            val task = repository.getTask(taskId)
            taskState = task.state.wireName
            taskError = task.lastError
            candidates = task.candidates
            challenge = task.challenge
            upsertHistory(
                HistoryEntry(
                    taskId = task.taskId,
                    state = task.state.wireName,
                    pattern = task.plan.searchPattern,
                    deviceName = prefs.pairedDeviceName ?: "paired PC",
                    updatedAt = task.updatedAt,
                    lastError = task.lastError,
                ),
            )
        } catch (e: IllegalArgumentException) {
            // History summary survives after the in-memory session task is gone.
            taskState = history.firstOrNull { it.taskId == taskId }?.state
        }
    }

    private fun refreshTaskHistory() {
        val taskId = currentTaskId ?: return
        refreshFromRepository()
        if (history.none { it.taskId == taskId }) {
            upsertHistory(
                HistoryEntry(taskId, "blocked", "", prefs.pairedDeviceName ?: "paired PC", "", "blocked by policy"),
            )
        }
    }

    private fun upsertHistory(entry: HistoryEntry) {
        val updated = listOf(entry) + history.filter { it.taskId != entry.taskId }
        history = updated
        prefs.saveHistory(updated)
    }

    private fun appendMessage(speaker: String, text: String) {
        messages = messages + ChatMessage(speaker, text)
    }
}

class MainActivity : ComponentActivity() {

    private lateinit var voice: VoiceController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = VanessaPrefs(this)
        voice = VoiceController(this)
        setContent {
            MaterialTheme {
                VanessaApp(prefs, voice)
            }
        }
    }

    override fun onDestroy() {
        if (::voice.isInitialized) voice.shutdown()
        super.onDestroy()
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun VanessaApp(prefs: VanessaPrefs, voice: VoiceController) {
    val context = LocalContext.current
    val state = remember { VanessaUiState(prefs, voice) }
    var micPermissionRequested by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        micPermissionRequested = false
        if (granted) {
            state.listening = true
            voice.start(state.voiceLocale)
        } else {
            state.banner = "Microphone permission denied. Typing still works; voice needs the mic."
        }
    }

    fun startListening() {
        if (!voice.isRecognitionAvailable) {
            state.banner = "Speech recognition is not available on this device. Type the request instead."
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            state.listening = true
            voice.start(state.voiceLocale)
        } else if (!micPermissionRequested) {
            micPermissionRequested = true
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    voice.onTranscript = { transcript ->
        state.listening = false
        state.partialTranscript = ""
        state.submitRequest(transcript, "voice")
    }
    voice.onPartial = { partial -> state.partialTranscript = partial }
    voice.onError = { message ->
        state.listening = false
        state.banner = message
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Vanessa — pilot") }) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(12.dp),
        ) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Screen.entries.forEach { screen ->
                    val approvalBadge = screen == Screen.APPROVAL &&
                        state.challenge != null && state.taskState == OrchestrationState.AWAITING_APPROVAL.wireName
                    Button(
                        onClick = { state.screen = screen },
                        colors = if (state.screen == screen) {
                            ButtonDefaults.buttonColors()
                        } else {
                            ButtonDefaults.outlinedButtonColors()
                        },
                    ) {
                        Text(if (approvalBadge) "${screen.label} !" else screen.label)
                    }
                }
            }
            state.banner?.let { banner ->
                Spacer(Modifier.height(8.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(banner, modifier = Modifier.padding(12.dp))
                }
            }
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                when (state.screen) {
                    Screen.HOME -> HomeScreen(state, ::startListening)
                    Screen.VOICE -> VoiceScreen(state, ::startListening)
                    Screen.TASK -> TaskScreen(state)
                    Screen.APPROVAL -> ApprovalScreen(state)
                    Screen.HISTORY -> HistoryScreen(state)
                    Screen.DEVICES -> DevicesScreen(state)
                    Screen.SETTINGS -> SettingsScreen(state)
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(state: VanessaUiState, startListening: () -> Unit) {
    if (!state.isConfigured) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("First-run setup", style = MaterialTheme.typography.titleMedium)
                Text(
                    "1. Pair your Windows PC in Devices.  2. Set the trusted read/write " +
                        "folders on that PC in Settings.  3. Then ask Vanessa to find a file — " +
                        "she will show the exact transfer and wait for your approval.",
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { state.screen = Screen.DEVICES }) { Text("Pair a PC") }
                    OutlinedButton(onClick = { state.screen = Screen.SETTINGS }) { Text("Set folders") }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
    state.messages.forEach { message ->
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(message.speaker, style = MaterialTheme.typography.titleSmall)
                Text(message.text)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    if (state.partialTranscript.isNotBlank()) {
        Text("Listening… ${state.partialTranscript}")
        Spacer(Modifier.height(8.dp))
    }
    OutlinedTextField(
        value = state.input,
        onValueChange = { state.input = it },
        label = { Text("Request, e.g. Find report.pdf") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
        ),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(
            onDone = {
                val text = state.input
                state.input = ""
                state.submitRequest(text, "text")
            },
        ),
    )
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = {
                val text = state.input
                state.input = ""
                state.submitRequest(text, "text")
            },
        ) { Text("Send") }
        OutlinedButton(onClick = startListening) {
            Text(if (state.listening) "Listening…" else "Push to talk")
        }
    }
}

@Composable
private fun VoiceScreen(state: VanessaUiState, startListening: () -> Unit) {
    Text("Voice", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(8.dp))
    Text(
        "Push-to-talk uses on-device speech recognition (English/Hindi). " +
            "Spoken requests enter the exact same pipeline as typed text, and voice " +
            "can never approve a transfer — approval only happens on the Approval screen.",
    )
    Spacer(Modifier.height(12.dp))
    Text("Language: ${state.voiceLocale} (change in Settings)")
    Spacer(Modifier.height(8.dp))
    if (state.partialTranscript.isNotBlank()) {
        Text(state.partialTranscript)
        Spacer(Modifier.height(8.dp))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = startListening) {
            Text(if (state.listening) "Listening…" else "Push to talk")
        }
        OutlinedButton(onClick = { state.voice.stop(); state.listening = false }) { Text("Stop") }
    }
    Spacer(Modifier.height(12.dp))
    Text("Spoken responses (TTS): ${if (state.ttsEnabled) "on" else "off"} — toggle in Settings.")
    Spacer(Modifier.height(16.dp))
    state.messages.takeLast(4).forEach { message ->
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(message.speaker, style = MaterialTheme.typography.titleSmall)
                Text(message.text)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun TaskScreen(state: VanessaUiState) {
    Text("Task", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(8.dp))
    val taskId = state.currentTaskId
    if (taskId == null) {
        Text("No active task yet. Send a request from Home.")
        return
    }
    Text("Task: $taskId")
    Text("State: ${state.taskState ?: "—"}")
    state.taskError?.let { Text("Last error: $it") }
    Spacer(Modifier.height(12.dp))
    Text("Steps: planned → searching → candidates → approval → transfer → verified", style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(12.dp))
    if (state.candidates.isEmpty()) {
        Text("No candidates yet. When the paired-PC channel is connected (Day 2), search results appear here.")
    } else {
        state.candidates.forEach { candidate ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(candidate.name, style = MaterialTheme.typography.titleSmall)
                    Text(candidate.path)
                    Text("Size: ${candidate.size} bytes · SHA-256: ${candidate.sha256.take(16)}…")
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { state.selectedCandidateId = candidate.candidateId }) {
                            Text(if (state.selectedCandidateId == candidate.candidateId) "Selected" else "Select")
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        OutlinedTextField(
            value = state.destinationName,
            onValueChange = { state.destinationName = it },
            label = { Text("Destination filename (optional)") },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { state.selectedCandidateId?.let(state::prepareApproval) },
            enabled = state.selectedCandidateId != null,
        ) { Text("Prepare exact approval") }
    }
    Spacer(Modifier.height(12.dp))
    if (state.taskState == OrchestrationState.OUTCOME_UNKNOWN.wireName) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Text(
                "Outcome unknown: the transfer may have completed on the PC. " +
                    "Vanessa will not retry it automatically — reconcile on the PC first.",
                modifier = Modifier.padding(12.dp),
            )
        }
    }
}

@Composable
private fun ApprovalScreen(state: VanessaUiState) {
    Text("Approval", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(8.dp))
    val shown = state.challenge
    if (shown == null || state.taskState != OrchestrationState.AWAITING_APPROVAL.wireName) {
        Text("No pending approval. When candidates are ready, the exact transfer appears here before anything is sent.")
        return
    }
    Text("Please review the exact action. Any change voids this approval.")
    Spacer(Modifier.height(12.dp))
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Source: ${shown.source}")
            Text("Destination: ${shown.destination}")
            Text("Size: ${shown.size} bytes")
            Text("SHA-256: ${shown.sha256}")
            Text("Expires: ${shown.expiresAt}")
            Text("Transfer digest: ${shown.transferDigest}")
            Text("Policy digest: ${shown.policyDigest}")
        }
    }
    Spacer(Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = state::approveDisplayedChallenge) { Text("Approve exact transfer") }
        OutlinedButton(onClick = state::rejectDisplayedChallenge) { Text("Reject") }
    }
    Spacer(Modifier.height(8.dp))
    Text("Approving here is the only approval path. Voice and chat messages cannot approve.")
}

@Composable
private fun HistoryScreen(state: VanessaUiState) {
    Text("History", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(8.dp))
    Text("Task summaries persist on this device. Full encrypted task storage lands Day 2.")
    Spacer(Modifier.height(12.dp))
    if (state.history.isEmpty()) {
        Text("No tasks yet.")
        return
    }
    state.history.forEach { entry ->
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(entry.pattern.ifBlank { "(task)" }, style = MaterialTheme.typography.titleSmall)
                Text("State: ${entry.state}")
                Text("PC: ${entry.deviceName}")
                if (entry.updatedAt.isNotBlank()) Text("Updated: ${entry.updatedAt}")
                entry.lastError?.let { Text("Error: $it") }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { state.selectEndedTask(entry) }) { Text("Open") }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun DevicesScreen(state: VanessaUiState) {
    Text("Paired devices", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(8.dp))
    val deviceId = state.prefs.pairedDeviceId
    if (deviceId == null) {
        Text("Not paired yet.")
    } else {
        Text("Paired PC: ${state.prefs.pairedDeviceName ?: "Windows PC"}")
        Text("Device id: $deviceId")
    }
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = state.deviceNameInput,
        onValueChange = { state.deviceNameInput = it },
        label = { Text("PC name (e.g. Study PC)") },
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
            state.prefs.pairedDeviceId = UUID.randomUUID().toString()
            state.prefs.pairedDeviceName = state.deviceNameInput.trim().ifBlank { "Windows PC" }
            val code = "%06d".format(kotlin.random.Random.nextInt(0, 1_000_000))
            state.pairingCode = code
            state.prefs.pairingCode = code
            state.banner = "Pairing code $code — enter it on the PC worker to finish pairing (Day 2 channel)."
        }) { Text("Generate pairing") }
        if (deviceId != null) {
            OutlinedButton(onClick = {
                state.prefs.pairedDeviceId = null
                state.prefs.pairedDeviceName = null
                state.prefs.pairingCode = null
                state.pairingCode = ""
                state.banner = "Unpaired. Vanessa will not contact that PC."
            }) { Text("Unpair") }
        }
    }
    if (state.pairingCode.isNotBlank()) {
        Spacer(Modifier.height(12.dp))
        Text("Pairing code: ${state.pairingCode}")
    }
    Spacer(Modifier.height(12.dp))
    Text(
        "Day-1 pilot note: pairing identity is stored on this phone. The authenticated " +
            "phone↔PC channel (and its tests) land on Day 2 — the app fails closed until then.",
    )
}

@Composable
private fun SettingsScreen(state: VanessaUiState) {
    Text("Settings & permissions", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = state.readRootInput,
        onValueChange = { state.readRootInput = it },
        label = { Text("PC read root, e.g. C:\\Users\\you\\Documents") },
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = state.writeRootInput,
        onValueChange = { state.writeRootInput = it },
        label = { Text("PC write root, e.g. C:\\Users\\you\\Downloads") },
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    Button(onClick = {
        state.prefs.readRoot = state.readRootInput.trim()
        state.prefs.writeRoot = state.writeRootInput.trim()
        state.banner = "Folders saved. Vanessa treats them as your trusted grants; the PC re-checks them independently."
    }) { Text("Save folders") }
    Spacer(Modifier.height(16.dp))
    Text("Voice language")
    Spacer(Modifier.height(4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("en-IN", "hi-IN", "en-US").forEach { locale ->
            OutlinedButton(
                onClick = {
                    state.voiceLocale = locale
                    state.prefs.voiceLocale = locale
                },
            ) { Text(if (state.voiceLocale == locale) "● $locale" else locale) }
        }
    }
    Spacer(Modifier.height(12.dp))
    Row {
        Text("Speak responses (TTS)")
        Spacer(Modifier.weight(1f))
        Switch(
            checked = state.ttsEnabled,
            onCheckedChange = {
                state.ttsEnabled = it
                state.prefs.ttsEnabled = it
            },
        )
    }
    Spacer(Modifier.height(12.dp))
    Text(
        "Permissions: microphone is requested only when you push-to-talk. Vanessa never " +
            "reads passwords, OTPs, or authentication secrets, and agents cannot grant " +
            "themselves folders or approvals.",
    )
}
