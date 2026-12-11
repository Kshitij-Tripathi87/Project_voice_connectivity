# Project Vanessa — M4 Phone-Side Orchestrator

**Document:** VAN-M4-ORCH-001  
**Status:** Implementation branch; integration tests target the real Go worker  
**Scope:** Python phone-authority reference implementation for the flagship file workflow

## 1. Purpose

M0–M3 established shared contracts, Python and Kotlin policy engines, the Go PC worker, and the verified file-transfer vertical slice. M4 adds the missing task authority on the phone side.

The phone-side orchestrator is responsible for:

1. accepting a bounded structured plan proposal;
2. validating it against shared contracts and user-granted roots;
3. evaluating every tool request through the deterministic policy engine;
4. presenting one exact transfer challenge to a trusted approval surface;
5. consuming approval exactly once before dispatch;
6. dispatching only the bounded envelope and exact transfer request;
7. validating the PC result envelope and its verification evidence;
8. maintaining a durable, auditable task state and recovery decision.

The model is not the orchestrator. It cannot issue grants, approve a challenge, call the PC worker directly, or mark a task successful. The Python reference requires filesystem read/write roots to be injected separately by a trusted permission manager; a proposed plan cannot mint its own grants.

## 2. Component boundary

```mermaid
flowchart LR
  U[User] --> UI[Trusted approval / task UI]
  M[Local model] --> P[Structured plan proposal]
  P --> O[Phone orchestrator]
  UI -->|verified assertion| O
  O --> V[Schema + invariant validation]
  V --> PE[Deterministic policy engine]
  PE --> S[(Durable task store)]
  S --> O
  O --> PC[Authenticated PC transport adapter]
  PC --> GW[Go PC worker]
  GW --> PC
  PC --> O
  O --> RV[Result + evidence verifier]
  RV --> S
  RV --> UI
```

The current Python driver uses SQLite for the durable store and a callback adapter around the real Go stdio harness. Those are reference/test adapters, not production Android persistence or transport.

## 3. State machine

```mermaid
stateDiagram-v2
  [*] --> PLANNED
  PLANNED --> SEARCH_DISPATCHING
  SEARCH_DISPATCHING --> CANDIDATES_READY: accepted + candidate list
  SEARCH_DISPATCHING --> PLANNED: transport uncertain; safe read retry
  SEARCH_DISPATCHING --> FAILED: explicit worker rejection
  CANDIDATES_READY --> AWAITING_APPROVAL: candidate revalidated + policy approval required
  CANDIDATES_READY --> BLOCKED: path/scope/policy denial
  AWAITING_APPROVAL --> APPROVED: trusted UI/OS assertion
  AWAITING_APPROVAL --> EXPIRED: challenge timeout
  APPROVED --> TRANSFER_DISPATCHING: one-time approval consumed
  TRANSFER_DISPATCHING --> SUCCEEDED: result schema + task + hash + verdict pass
  TRANSFER_DISPATCHING --> FAILED: explicit failure or invalid result
  TRANSFER_DISPATCHING --> OUTCOME_UNKNOWN: transport loss / process restart
  OUTCOME_UNKNOWN --> [*]
  SUCCEEDED --> [*]
  FAILED --> [*]
  BLOCKED --> [*]
  EXPIRED --> [*]
```

Terminal outcomes are immutable. A transfer in TRANSFER_DISPATCHING at process restart becomes OUTCOME_UNKNOWN. The system does not blindly retry because the PC may already have committed the file.

## 4. Planning and policy

### 4.1 Independent user grants

The orchestrator receives read and write roots from a trusted permission manager through its granted_roots dependency. The proposal may select a subdirectory only when it is contained by one of those roots. Missing grants or an out-of-scope plan are rejected before a task is persisted or sent to the PC.

The PC envelope is narrowed to the selected plan roots, not the broader onboarding grant.

### 4.2 Accepted plan fields

The current FileSearchPlan contains only:

- filename glob (never an arbitrary path or command);
- an absolute read root and write root;
- target PC UUID;
- bounded expiry, runtime and output budget.

Unknown fields are rejected. Shell commands, arbitrary scripts, credentials, model-created scopes and tool-manifest modifications are not representable.

### 4.3 Search authorization

The orchestrator evaluates filesystem.search as R0 against a scoped filesystem.read grant. The PC then independently validates its task envelope and repeats physical path containment checks.

### 4.4 Transfer authorization

Transfer preparation performs separate scoped checks for:

- reading the exact selected source inside the granted read root;
- writing the exact destination inside the granted destination root;
- the combined file.transfer action, which is R2 and requires approval.

The separate path checks matter because a source path must be inside the read root while the destination path must be inside the write root; requiring both roots to contain one path would be an incorrect policy composition.

Before challenge creation, the phone searches again and compares candidate identity (path, size, modification time and SHA-256). A changed candidate cannot be approved under a stale identity.

## 5. Approval binding

The approval challenge records:

- task and candidate identity;
- canonical source and destination paths;
- exact size and SHA-256;
- task-bounded approval expiry;
- the Go-compatible transfer digest;
- the policy-engine action digest.

The transfer digest format is defined in shared/python/vanessa/orchestration/canonical.py and must remain byte-identical to pc/agent-core/canonical.go:

`vanessa.transfer.v1\x1ffile.transfer\x1f1.0.0\x1fsource\x1fdestination\x1fsize\x1fsha256\x1fexpires_at`

The user-facing confirmation must display the file name, source PC, destination path, size and recipient/destination context. The UI submits the displayed transfer digest; any changed field invalidates approval.

The approval verifier accepts only a verified secure UI or system biometric assertion. The default Python verifier rejects all proofs. Tests inject a clearly named test-only verifier. Voice transcripts and model output are never approval evidence.

## 6. Atomic approval consumption and dispatch

Approval is stored in SQLite with a unique challenge ID. In one BEGIN IMMEDIATE transaction the task store verifies:

- task is APPROVED;
- challenge is approved and not consumed;
- both digests still match;
- challenge has not expired.

It then changes the approval to consumed and the task to TRANSFER_DISPATCHING. The external PC call occurs only after that transaction commits.

If the client loses the response after dispatch, the task becomes OUTCOME_UNKNOWN. It is not resent with the same task or approval. The user must reconcile the PC state and create a new, freshly approved action if another transfer is required.

## 7. Result verification

Before a task becomes SUCCEEDED, the phone validates the result against result_envelope.schema.json and then requires:

- the result task ID equals the dispatched task ID;
- state is succeeded;
- exit class is SUCCESS;
- verification verdict is pass;
- returned content hash equals the exact approved SHA-256.

Any malformed or inconsistent response fails closed. A worker success label alone is insufficient.

## 8. Durability and privacy

The Python implementation uses SQLite WAL mode, FULL synchronous writes, foreign keys, state compare-and-set transitions and an append-only event table. Task state, candidate metadata and approvals are persisted before side effects.

The Python reference database is not encrypted. Before production Android release, replace it with an encrypted application database using a key protected by Android Keystore, ensure database/WAL/journal files are covered, and apply retention/export/delete controls. Never persist raw credentials, OTPs or authentication secrets.

## 9. Current implementation inventory

| Component | Status |
|---|---|
| Strict FileSearchPlan and candidate models | Implemented |
| Go-compatible canonical transfer digest | Implemented |
| SQLite durable task/event/approval store | Implemented |
| Restart recovery: safe search retry | Implemented |
| Restart recovery: uncertain transfer is not replayed | Implemented |
| Search policy + scoped read grant | Implemented |
| Independent source and destination path policy checks | Implemented |
| Candidate refresh before approval | Implemented |
| Exact approval challenge and trusted verifier boundary | Implemented |
| Atomic one-time approval consumption | Implemented |
| Go PC accept/search/transfer adapter | Implemented |
| Result schema/task/hash/verdict verification | Implemented |
| Android encrypted store adapter | Not implemented |
| Android biometric/secure UI verifier | Not implemented |
| Production authenticated PC transport | Not implemented |
| Compose task, candidate and approval screens | Not implemented |

## 10. Test commands

From repository root on Windows after building the worker:

```powershell
python -m venv .venv
.venv\Scripts\activate
pip install -r requirements-dev.txt
$env:PYTHONPATH = 'shared/python'
cd pc\agent-core
go test ./...
go vet ./...
go build -o bin\flagship.exe ./cmd/flagship
cd ..\..
python -m pytest tests/ -q
```

## 11. M4 exit gate

- [ ] Existing M0–M3 Python, Go and Kotlin suites remain green.
- [ ] Full phone-authority flow passes against the real Go worker.
- [ ] A task cannot be dispatched before persisted plan + policy decision.
- [ ] Search and transfer scopes are separately checked against their own roots.
- [ ] Stale candidate identity cannot be approved.
- [ ] Changed destination, size, source or checksum invalidates approval.
- [ ] Voice/model-originated proof is rejected.
- [ ] Approval consumption is one-time and transactionally durable.
- [ ] Process restart during transfer produces OUTCOME_UNKNOWN, never blind replay.
- [ ] No SUCCEEDED state without schema-valid result, matching task ID, SHA-256 and pass verdict.
- [ ] Android storage, verifier and authenticated transport adapters are separately qualified before production claims.
