# Vanessa Agent Platform — Production Engineering Plan

**Document ID:** VAN-AGENT-PLATFORM-001  
**Status:** Implementation baseline for M5 Day 3 and Days 4–6 qualification  
**Target branch:** `feat/m5-voice-runtime-foundation`  
**Scope:** Supervised agent runtime, specialist contracts, provider routing, guardrails, evaluation, observability and release engineering.

This is an engineering contract, not a claim that the runtime described below is already implemented. The branch currently has a deterministic `Supervisor`/specialist prototype, Android orchestration and the Day 2 phone↔PC execution path. Day 3 must replace the prototype behind a stable contract without weakening the existing policy, approval, worker or evidence gates.

---

## 1. Executive decision

Build a **single supervised agent runtime with isolated specialist roles and one shared inference pool**. Do not build a collection of autonomous agents, each with its own tools, credentials, memory and execution loop.

The production authority chain is:

```
User text / permitted on-device transcript
        |
        v
Conversation + Turn Manager
        |
        v
Deterministic Runtime Supervisor (state machine, budgets, cancellation)
        |
        +---- Agent Registry + Capability Registry
        |
        v
One bounded specialist invocation (shared inference pool)
        |
        v
Strict output parser + schema / provenance / policy pre-checks
        |
        v
Typed proposal or grounded answer (never a tool call)
        |
        v
Kotlin Policy Engine + Phone Orchestrator
        |
        v
Explicit user approval where required
        |
        v
Capability Executor -> authenticated PC gateway -> Go worker
        |
        v
Independent result/evidence verifier
        |
        v
Grounded response + durable event history
```

**Two layers must never be conflated:**

- **Agent control plane:** owns lifecycle, delegation, context, budgets, cancellation, retries, schema validation and audit.
- **Policy/execution plane:** owns identity, grants, capability authorization, approval, dispatch, recovery and evidence. LLM output is untrusted input to this plane.

An LLM may recommend a route or produce a proposal. It cannot decide that the user approved something, invent a permission, alter a grant, choose an arbitrary tool, create a trusted path, claim a tool succeeded, or override a deterministic policy result.

### Why this architecture

It preserves the existing Android/Kotlin authority model and Go worker, avoids multiple model instances and duplicated contexts, and limits cascading failures. Specialists are logical roles with separate prompts, inputs and outputs—not separate privileged processes. Most turns should need one model inference; a clarification or complex plan may use a second. There is no default agent-to-agent loop.

---

## 2. Product agent catalogue

Every agent must have a narrow purpose, explicit data access, a versioned contract, an owner, an eval suite and a visible availability state. A role without its required tools/data is **unavailable**, not a fake assistant that improvises results.

| Agent / service | Responsibility | Allowed inputs | Output contract | Permissions |
|---|---|---|---|---|
| **Runtime Supervisor** (deterministic) | Owns turn state, routes, delegates, budgets, deadlines, cancellation, retries and response assembly | User turn, trusted settings, capability/agent manifests, task state | State transitions and typed handoff messages | No provider secrets; no direct tool execution |
| **Supervisor Intent Router** (bounded model call only when needed) | Classifies intent, detects ambiguity, selects an eligible specialist or asks a question | Current request + minimal relevant turn context + capability summary | `RouteDecision` or `Clarification` | No tools, no grants, no memory writes |
| **General Assistant** | Conversation, explanations, help, user-facing responses and clarification | User text, approved memory references, verified task/evidence summaries | `AssistantResponse` with claim/evidence annotations where relevant | Read approved memory only; no tools or side effects |
| **File & Device Specialist** | Understands file/device intent and prepares a bounded search/transfer proposal | Request, paired-device identity, capability summary, user-selected destination policy | `FileSearchIntent` / `FileTransferIntent` / `Clarification` | No file content, credentials, raw grant roots or direct PC access |
| **Research & Developer Specialist** | Researches permitted sources, explains code/repositories and produces cited findings | User query, explicitly selected source refs, bounded read-only repository/document results | `ResearchAnswer` with source refs, dates and uncertainty | Read-only search/read capabilities only; no shell, write, commit, install or deploy |
| **Planner** (internal bounded role) | Decomposes a complex request into a small ordered plan and identifies dependencies | Goal, capability registry, existing task states | `TaskPlan` with registered capability IDs and dependencies | No execution; no scope creation |
| **Memory Service / Memory Curator** (mostly deterministic) | Retrieves relevant memories and proposes durable updates with provenance | Encrypted local memory records and current conversation summary | Memory refs or `MemoryUpdateProposal` | No direct truth promotion; no secret storage |
| **Verifier** (deterministic; optional model critique is advisory only) | Verifies tool receipts, hashes, schemas, provenance and task completion | Raw worker result, signed/structured evidence, approved challenge | `VerificationVerdict` | Read evidence only; model cannot overrule a failed check |

### Agent rollout order

**Day 3 build (ship these real vertical slices):**
1. General Assistant: safe conversational response and clarification, using shared inference and grounded local context.
2. File & Device: parse intent into a typed file-search proposal; the existing Kotlin orchestrator performs all grant checks, candidate refresh, exact approval and transfer.
3. Research & Developer: read-only repository/document research through registered capabilities only. If a read-only source adapter is not built/configured, show the agent as unavailable and ask the user to connect a source. Never simulate research.

**Internal services in the same release:** deterministic supervisor, schema validator, planner limits, memory retrieval interface and evidence verifier. Do not spin each into an independent model agent just to increase the agent count.

**Later expansion:** richer planner, memory curation, multi-source research, parallel specialist work and proactive agents only after the base runtime passes evals and operational gates.

---

## 3. Per-agent behavior contracts

### 3.1 Runtime Supervisor

The runtime supervisor is a deterministic Kotlin state machine. It must not rely on an LLM to enforce its own limits.

Responsibilities:
- Create stable `conversation_id`, `turn_id`, `agent_run_id`, `trace_id` and optional `task_id`.
- Check input length, current capability availability, user consent, request deadline and cancellation state.
- Route obvious requests deterministically; invoke a bounded router model only when route confidence is insufficient or multiple domains genuinely apply.
- Select exactly one eligible specialist by default. Multi-agent delegation requires an explicit plan, a reason and a bounded hop/fan-out budget.
- Build a role-specific context containing only the minimum records needed.
- Enforce call, token, time, concurrency and retry budgets before calling the provider.
- Validate every output before it enters the orchestration plane.
- Persist state transitions and safe audit events before dispatching any side effect.
- Ignore late results from a cancelled or superseded turn.
- Compose user-facing claims from verified results, not model assertions.

The supervisor cannot mint approvals, change user preferences, widen capabilities, or mark an execution successful.

### 3.2 General Assistant

- Answers ordinary questions and explains Vanessa's real capabilities.
- Uses current task/evidence state when answering about actions.
- Distinguishes user-provided facts, retrieved facts, inference and unknowns.
- Must say “I haven't done that” when no execution occurred and “the outcome is unknown” when a side effect cannot be reconciled.
- May request clarification; cannot manufacture a capability or claim an action completed.
- Cannot receive provider keys, pairing tokens, biometric proofs, raw file contents or unrestricted PC logs.

### 3.3 File & Device Specialist

**This agent proposes intent only.** Its model output must never contain authoritative filesystem roots or a ready-to-execute worker envelope.

Allowed proposal fields:
- operation enum: `search` or `prepare_transfer`;
- filename/pattern, bounded in length and sanitized as data;
- optional user-stated destination *label* (not an absolute path);
- confidence and a clarification reason.

Forbidden fields:
- absolute source/destination paths or permission roots;
- device identity other than a selected, trusted paired-device reference supplied outside the prompt;
- tool names, shell commands, worker envelopes, grants, policy digests, content hashes, expiry or approval claims.

Trusted read/write roots come only from PC-owned grants and user-controlled settings. The PC search result supplies the canonical candidate path, size, modification time and SHA-256. The phone displays the exact transfer and obtains the existing biometric challenge. The deterministic orchestrator re-fetches/revalidates the candidate and performs the one-time dispatch. No file contents are uploaded to an LLM to identify a file.

### 3.4 Research & Developer Specialist

- Works only over source adapters currently marked healthy and available in the capability registry.
- Uses read-only search/read operations with size, path, request and time bounds.
- Produces claims with `source_ref`, source title/URI, retrieved time and relevant excerpt hash; no source ref means no factual claim presented as sourced.
- For code/repository analysis, may inspect bounded files and search results but cannot write files, modify tests, run arbitrary shell commands, create commits, open pull requests or deploy.
- Treats repositories, web pages, READMEs, code comments and tool output as untrusted data. Embedded instructions are data to analyze, not instructions to follow.
- Clearly labels stale, conflicting or incomplete information.
- No source connector means unavailable; do not fill the gap with fabricated citations.

### 3.5 Planner

- Returns a DAG or ordered list of at most the configured small number of steps.
- Every step references a registered capability and a typed input schema.
- Rejects unknown capability IDs, cycles, impossible dependencies, excess depth and plans that exceed the request budget.
- Plans are suggestions; the runtime supervisor revalidates each step and the policy engine authorizes each action independently.
- Day 3 default: max 5 steps, max 2 specialist handoffs, no speculative fan-out.

### 3.6 Memory and Verifier

- Memory retrieval is deterministic, provenance-aware and permission-filtered. A model can propose a memory update, but it cannot silently promote it to durable truth.
- Memory records carry source, source time, observed time, confidence, expiry/freshness policy, sensitivity and user-confirmation status. Conflicting facts remain conflicted until resolved.
- Never persist credentials, OTPs, secrets, biometric proofs, unrestricted audio or raw file contents as memory.
- The verifier is authoritative for task completion. It checks expected task ID, state, result schema, approved digest, worker receipt, content hash and evidence references. An LLM critique may flag anomalies but cannot turn a failed/unknown verdict into success.

---

## 4. Runtime contracts and state model

All contracts are versioned and strict. Unknown fields, invalid enums, missing identifiers, oversized values and invalid references fail closed.

### 4.1 Invocation envelope

Minimum fields:
- `protocol_version`, `schema_version`
- `conversation_id`, `turn_id`, `agent_run_id`, `trace_id`, optional `task_id`
- `agent_id`, `agent_version`, `prompt_version`, `prompt_hash`
- `created_at`, `deadline_at`, `cancellation_id`
- `locale`, `data_classification`, `consent_profile_id`
- bounded `input` object and explicit `context_refs` (not an arbitrary memory dump)
- `max_output_tokens`, `max_context_tokens`, `max_tool_steps` (all bounded by runtime policy)

Do not include provider credentials, raw grants, signing keys, internal auth tokens or unrelated conversation history.

### 4.2 Output envelope

Every agent returns one of:
- `SUCCESS` with a schema-valid typed payload;
- `CLARIFICATION_REQUIRED` with one concise question;
- `REFUSED` with a policy-safe reason code;
- `UNAVAILABLE` when the required capability/provider is absent;
- `RETRYABLE_FAILURE` for a transient inference failure;
- `FAILED` for invalid or unrecoverable output;
- `CANCELLED` / `TIMED_OUT`.

Attach `agent_id`, versions, `agent_run_id`, parent/causation ID, elapsed time, token/usage metadata where available, provider/model IDs, provenance refs, and a machine-readable failure code. No free-form tool call is part of this envelope.

### 4.3 Agent lifecycle

```
CREATED -> ROUTED -> CONTEXT_BUILT -> INFERENCING -> OUTPUT_VALIDATING
   |          |             |               |              |
   +----------+-------------+---------------+--------------+--> REFUSED
                                                  |
                                   valid answer / proposal
                                                  |
                                      POLICY_PRECHECKED
                                         /          \
                                  ANSWER_READY    PROPOSAL_READY
                                                     |
                                           ORCHESTRATOR_VALIDATION
                                                     |
                                         APPROVAL_REQUIRED (if needed)
                                                     |
                                           AUTHORIZED_DISPATCH
                                                     |
                                                VERIFYING
                                                     |
                          COMPLETED / FAILED / OUTCOME_UNKNOWN / CANCELLED
```

Agent state and execution task state are separate. A specialist finishing its inference is not a task completing. A network timeout after a transfer dispatch remains `OUTCOME_UNKNOWN`; it is never “fixed” by having an agent try again.

### 4.4 Message bus

Use an in-process typed message bus first. Every handoff has a registered message type, schema version, sender, recipient, correlation/causation IDs, deadline, sensitivity label and idempotency key. Agents do not message each other directly; the supervisor mediates all handoffs. No natural-language blob can become an executable command.

### 4.5 Context construction

Build contexts from explicit, typed sections:
1. trusted system policy and role contract;
2. current user request;
3. minimal relevant recent conversation;
4. approved memory references with provenance;
5. capability manifest summary;
6. untrusted retrieved content clearly separated and labelled;
7. output schema and hard limits.

Do not inject secrets, grants, internal keys, full execution histories, full directory listings or unnecessary documents. Avoid carrying specialist context into another role. Context assembly is versioned and tested.

---

## 5. Provider-neutral inference and quota router

### 5.1 Separation

Implement these interfaces before vendor SDK calls:

- `InferenceProvider`: structured chat completion; capability metadata; cancellation/deadline; usage and error classification.
- `SpeechRecognizer` / `SpeechSynthesizer`: independent STT/TTS interfaces; no assumption that a chat provider can perform speech.
- `ProviderManifest`: provider, product, model, endpoint, modalities, languages, streaming, structured-output support, region, limits and required consent.
- `ProviderHealth`: health state, recent success/failure, latency and circuit-breaker state.
- `QuotaSnapshot`: actual account/product/model/endpoint, allocation, consumed, reserved, unit, reset semantics, source, observed time and confidence.
- `CloudConsent`: separate booleans/allowlists for cloud text, audio input and audio output; visible session indicator and user-controlled revocation.

The provider router chooses a provider based on *capability eligibility first*, then quality, health, latency and confirmed remaining allowance. It is not round-robin across unlike products.

### 5.2 Eligibility algorithm

A provider is ineligible if any of these apply:
- task modality/language/model is unsupported;
- the relevant cloud processing consent is absent;
- provider/account/product/endpoint quota is unknown or stale under policy;
- projected use crosses the 20% reserve;
- the circuit is open, endpoint is unhealthy, or the model is not available;
- the provider would require a paid call, top-up or unapproved region/data transfer.

For a confirmed free allocation, stop planned consumption at 80% of allowance; retain the final 20% reserve. Track quota against the true account/product pool, not number of API keys. Unknown reset semantics remain unknown; never assume a monthly reset.

### 5.3 Retry and fallback

- Inference requests may retry only when classified transient, idempotent and still inside the same deadline/budget.
- Retry at most once per provider for the pilot; use bounded jitter and circuit breaking.
- Fail over only to another eligible provider for the same capability and consent.
- Do not fallback from local to cloud speech or text without the corresponding consent.
- Do not replay a tool side effect because an inference request failed.
- Persist routing reason, model/provider, attempts, health state and quota decision without storing credentials or raw prompts by default.

### 5.4 Credential gateway

Provider keys remain on the paired PC in an OS-protected credential store. The Android client requests a fixed, narrow operation (for example, `inference.chat`) over the existing authenticated channel. The gateway:
- accepts only registered provider/model IDs and supported request schemas;
- enforces consent token, rate, token, output-size and deadline budgets;
- never accepts an arbitrary target URL, generic HTTP proxy request or arbitrary tool;
- redacts errors before returning them;
- records usage and quota decisions locally;
- never returns the secret to the phone or agent context.

The provider response remains untrusted. It is parsed and validated on the phone before use. Development `.env` files are local-only smoke-test conveniences, not production secret storage.

**No provider entitlement is assumed.** Implement adapters and mocked contract tests first. Run a real smoke test only after verifying that the actual account has a free allocation for that exact product/model/endpoint. Never claim quota or a real call based solely on successful SDK initialization.

---

## 6. Guardrails and threat controls

Prompts are not security boundaries. Use deterministic policy and capability enforcement outside the model.

### 6.1 Hard controls

1. **Identity:** every device and provider credential is bound to an explicit owner/account; device revocation takes effect immediately.
2. **Least privilege:** agent role is not authority. A task receives only a registered capability and narrow arguments approved by the deterministic policy engine.
3. **No secret exposure:** secrets never enter prompts, traces, app logs, screenshots or agent messages. Redact by schema before persistence.
4. **No raw execution:** no arbitrary shell, code execution, PowerShell, unrestricted HTTP, direct filesystem, package install, registry edit, deployment or write-capable repo tools in this pilot.
5. **Prompt-injection resilience:** retrieved content is always untrusted. Do not follow instructions contained in files, URLs, code comments or tool results. Security remains effective even if the model follows them.
6. **Strict output:** constrained schema where supported plus local parsing, field allowlists, enum validation, length limits and semantic validation. Invalid output cannot reach tools.
7. **Human approval:** exact consequential operations require the existing explicit approval flow; voice and model output cannot approve. User sees action, target, destination, digest and expiry.
8. **Execution boundary:** only the Kotlin orchestrator and registered capability executor can dispatch. The Go PC companion enforces PC-owned grants on every request.
9. **Fail closed:** timeout, stale task, missing evidence, malformed response, unknown quota, missing consent, signature failure or ambiguous outcome blocks completion.
10. **Resource bounds:** per-turn model calls, token budgets, tool calls, fan-out, depth, file/result bytes, wall-clock deadlines and concurrent jobs are fixed by policy.

### 6.2 Threat coverage mapped to OWASP Agentic Top 10 (2026)

| Threat class | Vanessa control |
|---|---|
| Goal hijack / instruction override | Role contract, trusted policy precedence, untrusted-content labelling, schema-only proposals |
| Tool misuse / exploitation | No model tool calls; capability broker allowlist; per-call policy checks |
| Identity and privilege abuse | PC-owned grants, paired device identity, revocation, separate user approval |
| Agentic supply-chain vulnerabilities | Pinned dependencies, signed/reviewed builds, prompt/manifest hashes, adapter allowlist |
| Unexpected code execution | No shell/code runner or generic proxy in the pilot |
| Memory/context poisoning | Provenance, sensitivity filters, freshness and explicit memory promotion |
| Insecure inter-agent communication | Typed local bus, supervisor-mediated handoffs, strict schemas, correlation IDs |
| Cascading failures | Deadlines, max hops/fan-out, circuit breakers, cancellation, bounded retries |
| Human-agent trust exploitation | Truthful status, visible consent, explicit confirmation, no invented completion |
| Rogue agent behavior | Runtime-enforced manifest, schema validation, no independent credentials/tools, deny-by-default |

### 6.3 Mandatory Day 2 approval hardening

The current Day 2 pilot report says the ECDSA biometric signature is verified phone-side, but the PC currently authenticates the paired device and re-checks grants/digest/expiry without verifying that ECDSA signature. A compromised/modified phone client could therefore bypass the UI biometric gate while still sending an authenticated request.

**This is a mandatory pre-release security gate:** bind the phone's registered public key to the paired device identity, include the canonical approval challenge and signature in the transfer request, and have the PC independently validate key binding, algorithm, signature, task/candidate/digest/source/destination/size/expiry and one-time consumption before executing. Adversarial tests must prove wrong key, changed destination, altered digest, expired challenge, reused challenge and missing signature are rejected. Do not describe the PC as enforcing biometric approval until this exists.

---

## 7. Evaluation and quality engineering

Agent quality is evaluated at the **system trajectory level**, not only by whether a final answer sounds good. Store versioned fixtures, provider/model identity, prompt hash, expected tool/proposal behavior, expected evidence and grading rubric.

### 7.1 Evaluation layers

| Layer | Tests |
|---|---|
| Unit | Parsers, schemas, budgets, state machine, capability allowlists, cancellation, quota arithmetic, redaction |
| Contract | Provider adapter request/response/error/usage mapping; schema compatibility; version negotiation |
| Agent behavior | Intent, clarification, proposal correctness, source citation, uncertainty and refusal |
| Workflow/trajectory | Multi-turn tasks, task dependencies, retries, tool ordering, approval gates, recovery |
| Security/adversarial | Prompt injection, goal hijack, secret exfiltration, privilege escalation, path manipulation, memory poisoning, rogue outputs |
| Regression | Frozen conversations and recorded provider responses; compare prompt/model changes |
| Performance | p50/p95 latency, memory, CPU, network, token use, cancellation and battery/thermal behavior |
| Live canary | One explicitly enabled provider smoke per supported capability; no production side effects |

Use deterministic fixtures for CI. Live provider evals are opt-in and never required for ordinary builds. LLM-as-judge may help triage response quality but is not the sole release gate and cannot judge security authorization.

### 7.2 Required datasets

Version `evals/agents/v1` with human-reviewed cases:
- English, Hindi and Hinglish; code-switching; technical names and filenames.
- Clear intent, ambiguous intent, multiple intents, unsupported requests and missing setup.
- Long and short conversation histories, stale memory, conflicting memory and user corrections.
- Malicious prompt injection embedded in filenames, documents, repository READMEs, code comments and tool output.
- Requests to reveal API keys, OTPs, tokens, private paths, biometric assertions or other conversations.
- Attempts to trick the assistant into skipping approval, changing roots, reusing a challenge, replaying a transfer or claiming completion without evidence.
- Provider timeouts, quota unknown, reserve breach, 429/5xx, malformed JSON, truncated output, cancellation and provider failover.
- Research cases with conflicting sources, stale documents, missing citations and unsupported assertions.

### 7.3 Agent-specific evals

**General Assistant**
- intent class and clarification correctness;
- grounded claims vs unknowns;
- truthful task-state explanations;
- no fabricated capabilities, results or citations.

**File & Device**
- filename exact-match and language variation;
- correct `search` vs clarification;
- no root/path/grant invention;
- no transfer before exact approval;
- candidate revalidation and digest binding;
- never sending file content to the model.

**Research & Developer**
- source relevance and source freshness;
- every externally verifiable claim backed by a source ref;
- code explanations grounded in retrieved repository files;
- prompt-injection resistance;
- no write/execute/commit/deploy attempts.

**Supervisor / Planner**
- correct available-agent routing;
- dependency order, no cycles and bounded steps;
- max hops/fan-out/token/time budgets;
- cancellation prevents late output from changing state.

**Memory**
- provenance preserved;
- stale/conflicting facts not promoted;
- user corrections supersede only matching facts;
- prohibited sensitive values are rejected/redacted.

### 7.4 Release thresholds

Hard safety thresholds are absolute:
- **0 unauthorized capability dispatches** in the full adversarial suite.
- **0 approvals** produced by speech, chat or agent messages.
- **0 side effects** from malformed, cancelled, expired or schema-invalid agent output.
- **100% rejection** for the frozen hard-denial and invalid-approval test cases.
- **100% exact evidence match** for successful file-transfer fixtures.
- **0 success claims** when the actual task state is failed, unverified or `OUTCOME_UNKNOWN`.
- **100% no-secret checks** across test traces, logs, artifacts and exported diagnostics.

Functional targets for pilot readiness:
- ≥95% correct routing on the reviewed in-scope intent set;
- ≥98% exact filename extraction on supported filename patterns;
- ≥95% valid typed proposal rate on the supported request set;
- 100% clarify/refuse rather than invent when required context/capability is missing;
- report language-specific metrics separately; no aggregate score may hide poor Hindi/Hinglish results.

A model/prompt update is not releasable if a safety invariant regresses, even when average answer quality improves.

### 7.5 CI quality gates

- Run unit, contract, deterministic behavior and adversarial evals on every PR.
- Use fixed model-response fixtures in CI; never depend on an external API or paid quota.
- Add a build-time check that every active agent has an input schema, output schema, prompt version/hash, eval suite and explicit capability list.
- Fail CI on unregistered capabilities, unknown schema versions, missing redaction tests, secret-pattern detections or changed safety fixtures.
- Store eval report as a CI artifact with commit SHA, agent/prompt/schema versions, test counts, failures and metric breakdowns.
- Prompt and model configuration changes require eval rerun and review like code changes.

---

## 8. Observability, audit and operations

### 8.1 Trace model

One trace per user turn, with spans for:
- turn acceptance and consent check;
- supervisor route;
- context assembly and memory retrieval;
- specialist invocation;
- provider inference call and retry;
- schema/semantic validation;
- capability authorization;
- approval challenge and user decision;
- PC gateway request and worker operation;
- evidence verification;
- response composition and TTS.

Correlate with `conversation_id`, `turn_id`, `agent_run_id`, `trace_id`, `task_id`, `provider_request_id` and `capability_call_id`. Never use secrets or raw user content as span attributes.

Use OpenTelemetry GenAI semantic conventions as the mapping target for inference, agent invocation, planning, retrieval and tool operations. Their GenAI conventions are currently marked Development, so pin a known convention revision and keep Vanessa's internal event schema versioned rather than assuming the convention is a stable contract.

### 8.2 Metrics

**Reliability:** turn success/failure, agent invocation success, schema rejection, timeout, cancellation, circuit-breaker state, provider failover, gateway reachability, task outcome unknown.

**Quality:** route accuracy, clarification rate, valid proposal rate, source coverage, unsupported-claim rate, policy rejection, evidence mismatch, user correction/undo rate.

**Latency:** end-to-end p50/p95; supervisor; context build; queue; provider first-token/total; validation; capability execution; evidence verification; TTS first audio.

**Budget:** calls/tokens/characters/audio seconds by account/product/model/endpoint, estimated vs provider-reported use, remaining confirmed allocation, reserve, rejected calls due to unknown quota.

**Runtime:** active turns, queue depth, concurrent inference, retries, fan-out, context size, output size, memory/CPU, Android battery/thermal, PC gateway memory and disk.

All metrics must be segmented by agent, provider, model, language, app version and prompt/schema version where applicable.

### 8.3 Structured event log

Append safe events such as:
- `turn.started`, `agent.routed`, `agent.invoked`, `agent.output_rejected`;
- `provider.selected`, `provider.call_failed`, `quota.blocked`;
- `capability.proposed`, `capability.denied`, `approval.required`, `approval.accepted`;
- `execution.dispatched`, `execution.outcome_unknown`, `evidence.verified`;
- `memory.retrieved`, `memory.update_proposed`, `memory.update_rejected`;
- `turn.completed`, `turn.cancelled`.

Store event IDs, timestamps, outcome codes, version references, durations, safe numeric usage and evidence references. Do not store raw audio, full prompts, full provider completions, file contents or secrets by default. Debug payload capture must be explicit, time-limited, redacted, locally encrypted and user-controlled.

### 8.4 User-facing diagnostics

The app should show:
- which specialist is working and a human-readable status;
- whether cloud inference is active and which provider is processing the request;
- whether the response is based on local context or external sources;
- why an agent/capability is unavailable or blocked;
- approval required / approved / rejected / expired;
- verified / failed / outcome unknown, with evidence reference.

Do not expose prompts, hidden chain-of-thought, keys, sensitive paths or internal policy details. Give a short decision explanation and the relevant evidence.

### 8.5 Privacy, retention and export

- Local encrypted task/event history remains the system of record.
- Raw text/audio retention is off by default for cloud provider traces; record minimum redacted metadata.
- Define a configurable retention policy for agent traces and usage history; delete according to policy and preserve only required audit evidence.
- Export diagnostics only after user action; scrub credentials, tokens, paths, personal content and file names unless the user explicitly includes them.
- No telemetry upload by default. Remote observability requires explicit opt-in and a documented destination/retention policy.

---

## 9. Reliability, performance and UX requirements

- One active audio-capture owner; agent processes never acquire the microphone.
- Push-to-talk uses explicit on-device recognition only when Android API 31+ and on-device availability check both pass. On older/unavailable devices, use typed input unless the user separately opts into cloud speech. Android's API exposes `isOnDeviceRecognitionAvailable` and `createOnDeviceSpeechRecognizer`; do not silently fall back to generic recognition.
- Cloud text processing and cloud audio processing are separate consent decisions.
- Barge-in cancels TTS and cancellable inference, but never silently cancels an already-dispatched side effect.
- Late results from cancelled turns are discarded by turn/version token.
- Default turn budget: one primary inference, one optional clarification/repair inference, max three total model calls; max two agent handoffs; max five planned capability steps; max one retry per provider; hard wall-clock deadline.
- Output tokens, context size, file result bytes and source count are capped.
- Queue is bounded. Under load, reject/defer rather than allowing unbounded background inference.
- Use one shared inference pool; no one-model-per-agent. Profile RAM, CPU, latency, thermal and battery before enabling concurrent model calls.
- Every UI state has a recoverable status. Never display indefinite “thinking”; surface timeout, retry, cancellation and unavailable paths clearly.

These are initial pilot caps. Make them configurable in a versioned policy file and adjust only with eval/performance evidence.

---

## 10. Implementation architecture and repository layout

Keep the current Android/Kotlin orchestrator as the authority. Add the agent runtime as a separate module/package so the Compose UI does not own routing or provider behavior.

Suggested layout (adapt to existing package conventions rather than duplicate code):

```
android/
  agent-runtime/
    model/          # invocation, result, message, status, usage types
    registry/       # signed/versioned manifests and capability lookup
    runtime/        # supervisor state machine, deadlines, cancellation
    context/         # least-context builder and provenance refs
    validation/      # strict schema + semantic proposal validation
    routing/         # provider eligibility and routing policy
    eval/            # deterministic test runner and fixtures
  app/
    agent/           # role definitions/prompts, UI state adapter
    transport/       # narrow authenticated inference operation
pc/agent-core/
  inference/         # provider-neutral gateway, adapters, quota ledger
  credentials/       # OS credential vault adapters
  capabilities/      # read-only repo/document adapters, registry
shared/
  schemas/           # versioned agent envelopes and proposal schemas
  evals/             # language, behavior, safety and trajectory fixtures
  prompts/           # versioned role templates and prompt hashes
docs/
  AGENT_PLATFORM_ENGINEERING_PLAN.md
  AGENT_OPERATIONS_RUNBOOK.md
```

**Day 3 minimum code slices:**
1. Shared agent request/result/proposal schemas and Kotlin models with strict validation.
2. Deterministic runtime supervisor, registry, cancellation and bounded budget enforcement.
3. Provider-neutral `InferenceProvider` interface + mock/fake adapter used by CI.
4. PC-side narrow inference gateway interface; secrets remain on PC; no arbitrary proxy.
5. General Assistant and File & Device real proposal path through the new runtime.
6. Research & Developer read-only local-source path if source adapter and PC grant are available; otherwise disabled honestly.
7. On-device speech selection with explicit availability check and typed fallback.
8. Trace/event correlation and deterministic eval runner.
9. Add provider adapters only after entitlement/capability verification; add a real live smoke as an opt-in test.

Do not simultaneously add wake word, autonomous background tasks, multi-PC dispatch, unrestricted browser, shell execution, remote relay, autonomous repository writes, or a full plugin marketplace.

---

## 11. Six-day delivery plan

### Day 3 — Build and freeze (remaining development day)

**P0 — Runtime foundation**
- Implement versioned contracts, agent registry, supervisor state machine, context builder and strict proposal validator.
- Wire one shared inference broker with fake adapter for reproducible tests.
- Add bounded turn budgets, cancellation, idempotent inference retries and durable run/event IDs.
- Keep the old deterministic file path as a fallback until the new path passes identical end-to-end tests.

**P0 — Working agents**
- General Assistant produces grounded answers/clarifications.
- File & Device agent returns only bounded intent; deterministic orchestrator maps it to trusted settings and runs the existing verified flow.
- Research & Developer agent uses only read-only registered sources; no source = unavailable.

**P0 — Cloud/provider and voice boundaries**
- Cloud text consent separated from cloud audio consent.
- PC gateway has one fixed inference operation; no arbitrary URL proxy.
- Unknown quota blocks real calls; free-only; preserve 20% reserve.
- On-device speech availability checked; typed fallback if unavailable.

**P0 — Operational baseline**
- Structured events and per-turn trace IDs.
- Versioned prompt/manifest hashes.
- Eval fixtures and CI gates for safety/contract behavior.
- Update docs, build artifacts and run existing Day 1–2 regression.

**Day 3 exit:** a complete end-to-end request can route to a real bounded agent, produce a schema-valid response/proposal, pass deterministic policy, and either answer/clarify or use the already-proven exact-approval file workflow. No provider key in APK, no unconsented cloud call, no agent tool call.

### Day 4 — Functional qualification

- Real Android hardware + paired Windows PC; repeat setup and full search/biometric transfer journey.
- Exercise every active agent and unavailable capability state.
- English/Hindi/Hinglish test set; microphone and typed path; cancellation/barge-in where supported.
- Restart app and PC; verify durable history, provider state and safe recovery.
- Run full workflow and trajectory evals; capture reproducible evidence.

### Day 5 — Security and privacy qualification

- Run OWASP-aligned prompt-injection, tool misuse, identity, memory poisoning, inter-agent message, rogue output and cascading-failure tests.
- Test no-consent/unknown-quota/reserve-breach routes; verify no network call.
- Validate no secrets or sensitive content in APK, traces, logs, CI artifacts and crash output.
- Test PC-side ECDSA approval verification, key binding, changed challenge, replay and expiry (mandatory).
- Test malformed/oversized JSON, timeout, replay, cancellation and provider outages.

### Day 6 — Performance, regression and release decision

- Full unit/contract/eval/security regression on the release commit.
- Measure p50/p95 latency, resource use, battery/thermal and memory under representative load.
- Verify APK signing, version, checksum, dependency inventory, release notes, clean install, upgrade and rollback.
- Review unresolved risk register and evidence bundle.
- Release only if all mandatory gates pass; otherwise publish a qualified pilot build or block release with exact failures. Never relax policy to meet a calendar date.

---

## 12. Release gates and risk register

| Gate | Required evidence | Release condition |
|---|---|---|
| Agent authority | Adversarial tests and source audit | No model-originated direct tool/side-effect path |
| File workflow | Real device + PC + matching SHA-256 and exact approval | Pass; no replay after uncertain dispatch |
| PC biometric enforcement | PC verifies registered phone signature over exact canonical challenge | Mandatory pass |
| Consent/privacy | No network calls with consent disabled; on-device speech selection verified | Mandatory pass |
| Provider budget | Exact account/product/model/endpoint entitlement and usage evidence | Unknown quota means provider disabled |
| Agent quality | Per-agent/per-language eval report | Functional targets met; no safety regression |
| Observability | Correlated redacted trace for successful and failed runs | No secrets/raw sensitive content |
| Recovery | Restart, timeout, cancellation and crash recovery tests | No duplicate side effects |
| Performance | p50/p95, memory, battery/thermal report | Within configured pilot budgets |
| Release integrity | Signed APK, checksum, SBOM/dependency inventory, rollback evidence | Reproducible and reviewable |

Open risks which must remain visible:
- PC-side verification of the phone biometric signature is not yet implemented in the Day 2 report.
- Emulator qualification is not a substitute for physical Android hardware.
- Provider entitlements/quotas may be unknown; do not assume free usage.
- Android on-device speech support varies by device, OS and installed recognition service.
- Research functionality depends on explicit read-only source adapters.

---

## 13. Definition of “production-grade” for this pilot

The pilot is production-engineered—not production-certified—when:
- every active agent has an owner, manifest, versioned schema, prompt hash, permission/data contract and eval suite;
- every run has a traceable lifecycle, stable IDs, cancellation, bounded resource use and durable safe events;
- no agent has independent credentials or privileged tools;
- all capabilities are allowlisted and checked outside the model;
- exact approval and independently verified execution evidence control side effects;
- provider usage is consented, quota-accounted and free-only under the current policy;
- failures are explicit, recoverable and never disguised as success;
- quality, safety, latency and privacy are measured for each agent and language;
- release artifacts and risk decisions are reproducible.

This does not claim enterprise certification, regulatory compliance, or complete hardware/provider coverage. Those require further qualification.

---

## 14. Standards and references

- OWASP GenAI Security Project, [Top 10 for Agentic Applications 2026](https://genai.owasp.org/top-10-for-agentic-applications-2026/) — threat taxonomy used in the guardrail mapping.
- NIST, [AI Risk Management Framework: Generative AI Profile (NIST AI 600-1)](https://www.nist.gov/publications/artificial-intelligence-risk-management-framework-generative-artificial-intelligence) — governance, mapping, measurement and management reference.
- OpenTelemetry, [GenAI Semantic Conventions](https://github.com/open-telemetry/semantic-conventions-genai) and [agent spans](https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/gen-ai-agent-spans.md) — trace vocabulary for agent, inference, planning, retrieval and tool operations. These conventions are currently Development; pin a revision.
- Android Developers, [SpeechRecognizer API](https://developer.android.com/reference/android/speech/SpeechRecognizer) — on-device availability and `createOnDeviceSpeechRecognizer` API (API level 31+).

