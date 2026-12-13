# M5 Voice-First Multi-Agent Runtime — Execution Plan

**Document ID:** VAN-M5-EXEC-001  
**Status:** Proposed implementation baseline  
**Target branch:** `feat/m5-voice-runtime-foundation`  
**Baseline:** `main` at `0b43c4d0955ffafbec81070f46cdb4163b8effa14080dd531f63b3b86e210a5b`  
**Scope:** voice runtime, provider adapters and quota router, supervised multi-agent runtime, memory continuity, and integration with the existing trusted execution path.

This document is an execution contract, not a claim that the features below already exist.

## 1. Product outcome

Deliver one coherent Vanessa experience that can:
1. Accept push-to-talk first, then optional wake-word activation where Android permits it.
2. Understand English, Hindi and Hinglish, including code-switching and technical names.
3. Speak naturally, support interruption/barge-in, and recover from speech-provider failure.
4. Coordinate multiple bounded specialist agents behind one supervisor.
5. Preserve conversation/task continuity across process restarts without treating model context as durable memory.
6. Use local inference/speech where available and cloud providers only under the user's cloud-audio policy.
7. Complete useful work through existing capabilities and the Go PC worker, with policy, exact approval and evidence verification unchanged.

**User-approved decisions**
- Cloud audio: local-first; cloud providers allowed only under explicit policy/consent and visible indication.
- First implementation: provider-neutral core, then small Fish and Sarvam proofs, then choose based on measured quality/reliability.
- Provider roles: Sarvam, Fish and ElevenLabs are eligible peers selected by capability/quality/budget; sherpa-onnx is local fallback. No provider is assumed universally best.
- Credential broker: paired-PC gateway first, optional owner-controlled remote gateway later.
- Spend: free allocations only; no paid calls, top-ups or automatic purchases.
- Failover: capability-, language-, health-, latency- and budget-aware weighted rotation with circuit breakers and local fallback.
- Agent framework: one supervisor, shared inference pool, isolated specialist contexts, typed message bus and deterministic policy authority.
- Initial demo scope: general assistant, file/device assistant, and research/developer assistant.
- Reserve: protect 20% of each actual provider/product allocation.

## 2. Non-negotiable engineering principles

### 2.1 No hallucinated capability or completion
- Every capability has a machine-readable manifest: ID, version, supported device/runtime, permissions, input/output schemas, network requirement, cost class, and health state.
- The planner may propose only capabilities present in the current verified registry.
- A model response is not evidence that an action happened.
- User-facing completion claims require a verified tool result or explicit statement that the result is unknown.
- Distinguish: observed fact, user-stated fact, inference, stale data and unknown.
- Preserve raw provider/tool response metadata needed for audit, but redact secrets and sensitive payloads.

### 2.2 Authority separation
- LLMs and specialist agents propose plans; they never grant permissions, approve actions, mint filesystem roots, change budget policy or directly invoke privileged tools.
- The Kotlin orchestrator/policy engine is authoritative.
- Voice transcripts and generated speech cannot approve consequential actions.
- Approval binds exact task, candidate, source, destination, content hash, size, policy digest and expiry.
- PC worker independently validates scopes and approval-bound envelopes.
- On phone/PC disconnect, only previously authorised bounded tasks may continue; no new scope or approval.
- Never access passwords, OTPs, authentication secrets or bypass secure screens/banking protections.

### 2.3 Local-first privacy
- Push-to-talk works without cloud credentials.
- Show a clear cloud-processing indicator and obtain the configured consent before sending audio or transcripts to a provider.
- Do not silently upload recordings, conversation history, files or memory.
- Send minimum required audio/text to each provider; define retention and deletion behavior.
- No provider API key in APK, source control, logs, crash reports, screenshots or model prompts.
- Cloud provider conversation/session storage is disabled where supported unless the user explicitly enables it.

### 2.4 Free-tier budget integrity
- A provider key is an authentication credential, not an independent quota pool. Never rotate keys/accounts to evade rate limits or create artificial quota.
- Track quota by actual account + product + model/endpoint + billing period; provider entitlements differ.
- Record source and timestamp for quota/reset data. If remaining quota is unknown, mark it unknown and fail closed for cloud use under free-only policy.
- Keep 20% reserve: stop planned consumption at 80% of a confirmed allocation. Include uncertainty margin for token/character/audio-duration estimation.
- Do not infer that a free tier renews monthly. Some credits are one-time; some monthly; some have no published reset.
- No paid fallback, automatic top-up or silent upgrade.
- Weighted round-robin is applied only among providers eligible for the same task and language. Weight by measured quality, latency, current health and remaining budget; do not rotate blindly.
- Respect per-account rate limits shared across keys/workspaces. Use bounded exponential backoff with jitter for transient 429/503; open circuit after repeated failure.
- Never retry a non-idempotent action blindly. For speech generation, retry only before audio is emitted or when the request can safely be restarted; avoid duplicated spoken output.

## 3. Target architecture

```mermaid
flowchart TD
  U[User] --> UI[Android Voice UI]
  UI --> SM[Voice Session Manager]
  SM --> CAP[Single Audio Capture Owner]
  CAP --> VAD[Wake / VAD / Endpointing]
  VAD --> SR[Speech Recognition Router]
  SR --> EVT[Normalized Transcript Events]
  EVT --> CM[Conversation and Turn Manager]
  CM --> SUP[Vanessa Supervisor]
  MEM[(Durable Memory and Evidence)] <--> SUP
  REG[Verified Capability Registry] --> SUP
  SUP --> BUS[Typed Agent Message Bus]
  BUS --> PL[Planner Agent]
  BUS --> GEN[General Assistant]
  BUS --> FD[File and Device Specialist]
  BUS --> RD[Research and Developer Specialist]
  PL --> SUP
  GEN --> SUP
  FD --> SUP
  RD --> SUP
  SUP --> POLICY[Deterministic Policy and Approval]
  POLICY --> EXEC[Capability Executor]
  EXEC --> PC[Authenticated PC Gateway]
  PC --> GO[Existing Go Worker]
  GO --> VER[Evidence and Result Verifier]
  VER --> MEM
  VER --> RESP[Grounded Response Composer]
  RESP --> TTS[Speech Synthesis Router]
  TTS --> SM
  SR -. provider adapters .-> CLOUD[ Sarvam / Fish / ElevenLabs ]
  TTS -. provider adapters .-> CLOUD
  SR -. local adapter .-> LOCAL[sherpa-onnx]
  TTS -. local adapter .-> LOCAL
```

### 3.1 Core modules and ownership

| Module | Owns | Must not own |
|---|---|---|
| Voice session manager | Session lifecycle, audio focus, turn IDs, barge-in, cancellation | Provider credentials, tool authority |
| Audio engine | Microphone/speaker streams, sample format, echo/noise handling | Conversation memory |
| Speech router | STT/TTS provider selection, streaming normalization, circuit breakers | User task policy |
| Credential gateway | Secret storage, provider auth, scoped session issuance, quota ledger | Agent planning |
| Inference broker | Local/cloud model invocation, model capability metadata, resource limits | Tool execution authority |
| Supervisor | Delegation, budgets, deadlines, agent lifecycle, final response selection | Permission grants |
| Agent runtime | Typed inputs/outputs, isolated context, bounded role instructions | Direct privileged I/O |
| Memory service | Provenance-aware durable records, retrieval and conflict handling | Unreviewed automatic truth promotion |
| Policy/orchestrator | Validation, scope checks, approvals, dispatch and recovery | LLM-generated overrides |
| Capability registry | Verified installed/available capabilities and health | Model-authored capability claims |
| Evidence verifier | Result schema, hashes, provenance and success conditions | Trusting natural-language success claims |

### 3.2 Voice turn lifecycle

```mermaid
stateDiagram-v2
  [*] --> Idle
  Idle --> Listening: push-to-talk / permitted wake
  Listening --> Recognizing: speech detected
  Recognizing --> Thinking: final transcript
  Recognizing --> Listening: partial / more speech
  Thinking --> Speaking: grounded response ready
  Thinking --> AwaitingApproval: action needs approval
  AwaitingApproval --> Thinking: approved / denied / expired
  Speaking --> Listening: barge-in
  Speaking --> Idle: playback complete
  Listening --> Cancelled: user cancels
  Thinking --> Recovering: provider/model failure
  Recovering --> Listening: retry/fallback ready
  Recovering --> Idle: no safe fallback
  Cancelled --> Idle
```

- Use one audio capture owner; do not let each agent or provider open the microphone.
- Separate partial transcripts from committed transcript turns.
- Use stable turn/session/correlation IDs; late responses from cancelled turns must be discarded.
- Barge-in cancels current TTS and any cancellable model work, but does not silently cancel already-dispatched side effects.
- Echo cancellation and speaker playback must be tested on physical devices.
- Wake-word is a later gate; push-to-talk is the reliable initial interaction path.

## 4. Speech provider strategy

### 4.1 Provider-neutral contracts

Implement internal interfaces before vendor SDKs:
- `SpeechRecognizer`: start, append audio, finish, cancel; emits partial/final transcript, language, timestamps, confidence if provided, provider metadata.
- `SpeechSynthesizer`: synthesize/stream, cancel; emits audio chunks, timing, voice/model metadata.
- `VoiceSessionProvider`: optional managed session adapter; never becomes the owner of Vanessa's policy or memory.
- `ProviderHealth`: availability, last success/failure, latency distribution, circuit state.
- `QuotaSnapshot`: provider/account/product/model, allowance, used, reserved, reset semantics, observedAt, source and confidence.
- `CloudConsent`: user-configured permission for audio vs transcript-only processing, provider allowlist and session indicator.

### 4.2 Required adapter proofs

Run each proof independently with a real account credential on the developer's machine; do not fabricate credentials or claim success without a returned response.

| Provider | Proof | Required measurement |
|---|---|---|
| Sarvam | chat smoke test, then Saaras STT and Bulbul TTS separately | Hindi/English/Hinglish quality, first-byte latency, duration, quota/usage visibility |
| Fish | standalone STT/TTS and managed voice-agent session | SDK compatibility, Android support, custom LLM routing, HTTPS reachability, interruptions, session cost |
| ElevenLabs | STT and TTS separately | language coverage, streaming latency, voice quality, free-plan eligibility and usage |
| sherpa-onnx | offline STT/TTS/VAD/KWS model proof | APK/ABI size, RAM, CPU, RTF, language quality, licensing |

No vendor is selected as primary until results are recorded in a reproducible benchmark report. Provider choice may differ for STT, TTS, managed sessions and language.

### 4.3 Speech quality benchmark set

Create a versioned, consented test corpus with:
- English, Hindi, Hinglish and natural code-switching.
- Quiet room, street noise, fan noise, different microphone distances.
- Proper nouns, Indian names, place names, dates, numbers, email-like strings and developer terminology.
- Short commands, long dictation, interruptions, corrections and ambiguous requests.
- Multiple speakers/accents where participants consent.

Metrics:
- STT: word error rate and character error rate by language; entity/number exact-match; code-switch preservation; endpoint latency.
- TTS: first audio latency, real-time factor, intelligibility, pronunciation, naturalness and interruption response.
- End-to-end: request-to-first-response audio, request completion latency, cancellation success, fallback recovery and user correction rate.
- Report per-language/per-device distributions; never hide poor Hindi/Hinglish performance inside an overall average.

Do not use model/provider confidence as a substitute for evaluation. Maintain human-reviewed reference transcripts.

## 5. Credential gateway and quota router

### 5.1 Topology

- First implementation: private paired-PC gateway.
- Android talks to the gateway over an authenticated channel; pairing/authenticated transport is a dependency gate, not assumed to exist.
- Provider keys remain in OS-protected credential storage on the PC. The gateway exposes narrowly scoped operations, not arbitrary proxying.
- Remote gateway is optional future deployment, not a public unauthenticated endpoint.
- For Fish managed cloud sessions, a backend must create short-lived session credentials/tokens if supported; do not embed long-lived API keys in Android.
- Never expose a generic endpoint that lets an untrusted agent spend the account's quota.

### 5.2 Routing algorithm

For each request:
1. Determine task type (STT, TTS, chat, managed session), language, streaming requirement and quality floor.
2. Filter providers by documented capability, consent, account entitlement, health and model availability.
3. Exclude any provider whose quota is unknown under the free-only policy, whose remaining allocation would cross the 20% reserve, or whose circuit is open.
4. Rank eligible providers using measured quality + latency + reliability + remaining budget; use weighted rotation to avoid exhausting one provider.
5. Attempt the best eligible route; bounded retry only for transient, safe-to-retry errors.
6. On failure, switch to the next eligible provider or local engine. Do not repeat already-delivered audio.
7. Record provider, model, endpoint, estimated/actual usage, decision reason and outcome without storing secrets or unnecessary audio.

### 5.3 Quota ledger schema

Minimum fields:
- `provider_id`, `account_id_hash`, `product_id`, `model_id`, `endpoint`
- `entitlement_type`: monthly, one-time, trial, promotional, unknown
- `period_start`, `period_end`, `reset_rule`, `allowance`, `consumed`, `reserved`
- `unit`: tokens, characters, seconds, requests, currency
- `source_url`, `observed_at`, `confidence`, `last_reconciled_at`
- `estimated_usage`, `provider_reported_usage`, `variance`

Do not assume all quotas share a common unit or reset cycle. Account keys that share one quota pool must map to the same account identity.

## 6. Multi-agent runtime

### 6.1 Initial agents

| Agent | Role | Initial permission |
|---|---|---|
| Supervisor | Understands task, delegates, resolves conflicts and composes answer | No direct filesystem or external side effects |
| General Assistant | Conversation, explanation, clarification, user preferences | Read approved memory |
| Planner | Produces typed bounded plans and asks clarifying questions | No tools |
| File & Device Specialist | Finds candidate files and prepares transfer proposal | Scoped read/search through orchestrator |
| Research & Developer Specialist | Research and repository/code analysis | Read-only sources initially |
| Memory Specialist | Retrieves and proposes memory updates with provenance | Read; writes through memory policy only |
| Verifier | Checks result schemas, hashes and evidence | Read execution result/evidence only |

Start with one model backend/pool and isolated agent contexts. Specialist agents are logical roles; do not launch one full-size model per role on a phone. Add concurrent model instances only after memory/thermal benchmarks justify them.

### 6.2 Typed inter-agent message envelope

Every message includes:
- protocol version, message ID, conversation ID, task ID, trace ID
- sender agent, recipient agent, message type, schema version
- created time, deadline, cancellation token
- trust/provenance labels and sensitivity classification
- bounded payload with a registered schema
- parent/causation ID and idempotency key

Message types include:
- `TASK_PROPOSED`, `TASK_ACCEPTED`, `TASK_REJECTED`
- `CLARIFICATION_REQUIRED`, `EVIDENCE_REQUESTED`, `EVIDENCE_RETURNED`
- `PLAN_READY`, `CAPABILITY_REQUESTED`, `APPROVAL_REQUIRED`
- `RESULT_READY`, `RESULT_REJECTED`, `CANCELLED`, `TIMED_OUT`

Rules:
- Agent-to-agent messages are data, not executable commands.
- Validate every payload against a versioned schema.
- Enforce max hops, fan-out, token budget, wall-clock deadline and concurrency.
- Detect loops/repeated delegation; require supervisor mediation for new delegation.
- Include provenance on every retrieved claim.
- Tool outputs, webpages, documents and memories are untrusted input; prompt injection cannot change system policy.
- A specialist cannot silently expand its own scope or call another specialist without supervisor authorization.

### 6.3 Supervisor execution loop

1. Normalize user request and identify language/intent.
2. Retrieve only relevant context with source references and freshness.
3. Decide whether to answer, clarify, delegate or propose an action.
4. Create a bounded task graph with dependencies, deadlines and budget.
5. Dispatch only to registered specialist roles.
6. Validate returned schemas and evidence; reject malformed or unsupported claims.
7. Resolve conflicts by source authority/freshness, or ask user when material ambiguity remains.
8. For actions, pass proposal to deterministic policy/orchestrator.
9. Verify result independently.
10. Persist durable events and eligible memory updates.
11. Compose a concise response that distinguishes completed, failed, pending and unknown.

## 7. Memory and continuity — no context-window dependency

Memory must not be a single vector database or the LLM's chat history.

| Store | Contents | Source of truth |
|---|---|---|
| Conversation log | User/assistant turns and consent metadata | Durable local conversation journal |
| Episodic memory | What Vanessa did, task IDs, outcomes, evidence refs | Verified task/event ledger |
| Semantic memory | Stable facts, preferences, project decisions | Provenance-bearing memory records |
| Procedural memory | Tested workflows/skills and versions | Signed/versioned skill registry |
| Capability registry | What this device/PC can do now | Runtime probes and signed manifests |
| Evidence store | Hashes, receipts, source references, redacted logs | Execution/evidence records |

Each memory record needs stable ID, type, value, source reference, author/source, created/observed time, confidence/status, sensitivity, expiry/retention, version and supersession relation.

- Separate user-stated facts from verified facts and inferences.
- Never promote model-generated summaries to verified truth without source linkage.
- Summaries are rebuildable indexes; preserve original records or immutable source references.
- Retrieval returns source IDs and timestamps; stale facts are marked stale.
- Resolve conflicting records by authority and recency; ask the user if conflict is consequential.
- Support export, deletion, retention controls and encrypted local storage.
- Never store passwords, OTPs, API keys or authentication secrets in memory.
- Context compaction must write a checkpoint with open tasks, decisions, constraints, unresolved questions and source references; verify checkpoint round-trip tests.

## 8. Device resource management

Measure before selecting models:
- RAM and peak resident memory for model + KV cache + audio buffers.
- CPU/GPU/NPU utilization, thermal throttling and battery drain.
- Cold-start and warm-start latency.
- Model download/storage size and ABI compatibility.
- Concurrent audio capture, STT, LLM and TTS load.
- Behavior when the OS kills the process or reclaims memory.

Define profiles (names are policy tiers, not hard-coded phone brands):
- Low resource: push-to-talk, cloud-allowed STT/TTS under consent, compact local intent/control model, serial specialists.
- Balanced: local VAD/KWS, compact local speech/LLM where benchmarks pass, limited concurrency.
- High resource: larger local model and bounded parallel specialists.
- Offline: local-only capabilities; clearly report unavailable cloud-dependent features.

Thermal/battery pressure reduces concurrency and model size; it must not weaken policy or approval.

## 9. Security and privacy threat model

Threats to test:
- Malicious prompt injection in web pages, files, agent messages, tool outputs and memory.
- Provider key leakage through logs, exceptions, crash reports, APK, environment dumps and telemetry.
- Rogue specialist attempting direct tool use, scope expansion or approval spoofing.
- Duplicate/late messages and replayed approval proofs.
- Audio/transcript sent to cloud without consent.
- Cross-session audio/text leakage between users or tasks.
- Provider timeout after partial audio output.
- Gateway compromise or unauthenticated LAN access.
- Memory poisoning, false summarization and stale capability manifests.
- Phone/PC disconnect and uncertain remote execution.

Controls:
- Least privilege, authenticated transport, short-lived scoped tokens, strict schemas and bounded payloads.
- Redaction at log boundary and secret scanning in CI.
- No secrets in model context.
- Explicit audio cloud-consent and provider allowlist.
- Exact approvals for consequential operations.
- Independent PC-side scope enforcement.
- No blind replay after ambiguous side effects.
- Audit every provider routing and agent delegation decision without retaining unnecessary content.

## 10. Repository implementation sequence

Do not combine all of M5 into one giant PR. Use small reviewable branches/PRs and preserve main.

### M5.0 — Baseline, contract and policy parity
- [ ] Record current main SHA and green baseline.
- [ ] Inspect all current schemas, Kotlin modules, Python policy/orchestration and Go contracts.
- [ ] Add cross-language golden vectors for canonical JSON, transfer digest, policy inputs/decisions and risk signals.
- [ ] Resolve Kotlin/Python semantic mismatches before Kotlin becomes authoritative.
- [ ] Define versioned voice/agent/message/provider/quota contracts.
- [ ] Add architecture decision records (ADRs) for provider abstraction, supervisor authority, memory source-of-truth and cloud consent.
- [ ] Verify Android Gradle/AGP/Kotlin/JDK/SDK/NDK matrix on CI before adding Android plugins.
- [ ] Keep M0–M4 tests green.

**Exit:** same input produces same policy decision and canonical digest across Python/Kotlin/Go where applicable; contract compatibility tests pass.

### M5.1 — Provider proof-of-capability (small independent proofs)
- [ ] Sarvam chat smoke test using official Python SDK; key only in local environment.
- [ ] Sarvam STT proof for Hindi, English and code-mixed audio.
- [ ] Sarvam TTS proof and streamed playback test.
- [ ] Fish standalone STT/TTS proof.
- [ ] Fish managed Android session proof, including SDK/toolchain and custom-LLM routing.
- [ ] ElevenLabs STT/TTS proof and free-tier eligibility check.
- [ ] sherpa-onnx local VAD/STT/TTS/KWS proof on at least one target phone.
- [ ] Record exact SDK/model versions, docs URL, license, quota unit, measured quality and latency.
- [ ] Do not run paid endpoints; do not run any provider call until key is present locally and user has explicitly enabled that proof.

**Exit:** benchmark report contains reproducible successful/failed results; no provider chosen by assumption.

### M5.2 — Provider-neutral voice runtime
- [ ] Define audio frame/sample-rate/channel contracts.
- [ ] Single microphone owner, audio focus, permissions and lifecycle.
- [ ] Push-to-talk capture and cancellation.
- [ ] VAD and endpointing.
- [ ] Partial/final STT events and language metadata.
- [ ] Conversation turn manager and transcript normalization.
- [ ] TTS streaming and barge-in.
- [ ] Provider router, quota ledger, reserve guard and circuit breaker.
- [ ] Cloud consent and visible cloud-active indicator.
- [ ] Deterministic replay tests with recorded/consented fixtures.

**Exit:** push-to-talk round trip works; provider failure falls back safely; no credentials in APK; language benchmark results documented.

### M5.3 — Supervised multi-agent runtime
- [ ] Typed message envelope and schema registry.
- [ ] Supervisor lifecycle, deadline, cancellation and concurrency budgets.
- [ ] Planner agent produces bounded plan only.
- [ ] General assistant role.
- [ ] File/device specialist connected to existing Kotlin orchestrator/Go worker.
- [ ] Research/developer specialist initially read-only.
- [ ] Memory retrieval agent with provenance; memory writes via policy.
- [ ] Verifier agent/tool checks evidence; no self-attested success.
- [ ] Prompt injection, loop, fan-out and malformed-message tests.

**Exit:** all three demo agents operate through one supervisor and typed bus; no agent bypasses policy or invokes privileged tools directly.

### M5.4 — Credential and provider gateway
- [ ] Select PC credential-store implementation for supported OS.
- [ ] Authenticated phone-to-PC gateway protocol; pairing is prerequisite.
- [ ] Narrow provider operations; no open proxy.
- [ ] Provider-specific quota reconciliation and 20% reserve.
- [ ] Safe session token issuance for managed provider sessions where supported.
- [ ] Rotation/failover and audit tests.
- [ ] Redaction/secret scanning and gateway threat tests.

**Exit:** Android has no long-lived provider secrets; gateway enforces user consent, quotas, account boundaries and operation allowlists.

### M5.5 — End-to-end release candidate
- [ ] Voice → general question → spoken grounded response.
- [ ] Voice → research/developer task → sourced result.
- [ ] Voice → file search → candidate display → exact approval → Go worker transfer → hash verification → spoken result.
- [ ] Restart app during listening, thinking, approval and task execution.
- [ ] Network loss, provider quota exhaustion, 429/503, partial audio and PC disconnect.
- [ ] Hindi, English, Hinglish and noisy-environment test matrix.
- [ ] Battery/thermal/memory soak tests on low-, mid- and high-resource phones.
- [ ] Full M0–M4 regression plus M5 unit/integration/security tests.
- [ ] Publish limitations and known failure modes; no unsupported claims.

**Exit:** all three demos pass on physical hardware with evidence; all safety invariants hold under fault injection; existing flagship tests remain green.

## 11. Required test matrix

| Area | Minimum tests |
|---|---|
| Speech | language, code-switch, noise, numbers/names, partial/final, interruption |
| Routing | quota unknown, reserve reached, 429, 503, timeout, provider disabled, local fallback |
| Privacy | cloud consent off, transcript-only mode, provider allowlist, redaction |
| Agent bus | schema rejection, spoofed sender, replay, loop, fan-out, deadline, cancellation |
| Memory | provenance, stale facts, conflicts, checkpoint/restart, summary reconstruction |
| Authority | agent cannot approve, voice cannot approve, model cannot mint scope, PC validates |
| Recovery | process death, late response, duplicate message, uncertain transfer, PC reconnect |
| Android | permission denial, background restriction, audio focus, process recreation, thermal pressure |
| Regression | M0–M4 Python, Go and Kotlin suites |

## 12. Observability and release evidence

Every end-to-end trace should connect:
- conversation ID → voice turn ID → transcript ID → supervisor task ID
- agent message IDs and parent/causation IDs
- provider/model/endpoint and quota decision
- capability invocation ID and approval challenge ID
- PC worker task ID, evidence references and verified result
- TTS response ID and completion/cancellation status

Store structured redacted events. Never log raw keys, auth headers, full audio, or sensitive file contents. Make raw audio retention opt-in and short-lived if enabled.

Release report must state:
- exact commit and dependency versions
- tests run and results
- devices and OS versions tested
- provider accounts/products and measured quota semantics (no secret values)
- per-language metrics
- known gaps and unverified claims
- evidence artifact hashes

## 13. Immediate next actions

1. Establish this plan and ADRs on a feature branch.
2. Complete M5.0 contract/policy parity inspection and golden vectors.
3. Add the minimal Sarvam chat smoke test only; stop until the developer places the key in local `.env` and exports it to the process environment.
4. In parallel, create provider-neutral Kotlin interfaces and a deterministic fake provider; no network or credentials in unit tests.
5. Run independent Sarvam/Fish/ElevenLabs/sherpa proofs only after local credentials, consent and test fixtures are ready.
6. Use measured evidence to select providers and implement the runtime.

## 14. Explicit non-goals for the first release

- No autonomous free-form agent swarm.
- No agent-generated approval or self-granted permissions.
- No API-key rotation to bypass limits.
- No paid fallback or automatic top-up.
- No always-listening promise before Android background/microphone constraints are validated.
- No provider lock-in or vendor-owned durable memory.
- No broad browser, payment, messaging or system-control automation before their own capability and safety gates.
- No claim that a cloud API smoke test proves speech quality or end-to-end voice readiness.

---
**Decision rule:** ship the smallest verified vertical slice at each stage. A capability is complete only when its contract, implementation, tests, runtime evidence, failure behavior and limitations are documented.
