# Vanessa — Day 2 pilot (real phone↔PC execution)

**Six-day release plan, Day 2 exit gate:** the Android app securely talks to a
real Windows PC and executes a real task end-to-end — PC-owned grants gate
every operation, pairing + authenticated TLS transport, encrypted on-phone
persistence, and challenge-bound biometric approval — demonstrated live
(emulator → real `vanessa-pc`) with a verified SHA-256 transfer.

## What landed

1. **PC-owned grants** (`pc/agent-core/grants.go`): the PC independently
   validates tools, roots, and limits against its own grants config on every
   accept/search/transfer (fail closed, never silently clamped). The network
   server refuses to serve without a grants config. Sibling-prefix path
   escapes are rejected. Stdio harness mode (`cmd/flagship` without
   `-grants`) is unchanged for local tests.
2. **Pairing** (`devices.go`): one-time 6-digit codes (5-minute TTL, stored
   hashed), device tokens AES-GCM-encrypted at rest under a PC master key,
   persisted monotonic sequences (replay protection survives restart), and
   CLI revocation that takes effect on the running server.
3. **Authenticated transport** (`server.go`, `cmd/vanessa-pc`): TLS 1.2+ with
   a self-signed certificate (phone pins the SHA-256 fingerprint), framed
   JSON ops (`pair/accept/search/transfer/has`), HMAC-SHA256 frame MAC over
   device/seq/nonce/timestamp/op/body-hash (golden-vector tested in Go,
   Python, and Kotlin), ±5-minute timestamp window. Android side:
   `TlsPcGateway.kt` retries once only for idempotent accept/search — a
   transfer is never auto-replayed. Uncertain transfer outcomes surface as
   `OUTCOME_UNKNOWN`, never as success.
4. **Encrypted persistence** (Room + Keystore): tasks, events, and approvals
   stored with AES-GCM field encryption under an Android-Keystore key;
   CAS transitions, one-time approval consumption, and a recovery sweep on
   startup. Instrumented test proves reopen durability and that plaintext is
   not at rest.
5. **Biometric approval** (`BiometricApproval.kt`): the exact transfer is
   canonicalized (`vanessa.approval.v1`) and signed per-use by a Keystore EC
   key via `BiometricPrompt` (CryptoObject, STRONG biometrics, invalidated
   by enrollment change). The phone-side verifier requires a valid signature
   over the challenge fields for *this* task with *this* digest and expiry;
   string/voice/chat approvals and signatures for other tasks/keys are
   rejected (JVM-tested). `SecureUiApprovalVerifier` was removed.

## Verified (this machine, 2026-12-13)

- Go: `go test -count=1 ./...` + `go vet ./...` pass; both `flagship.exe` and
  `vanessa-pc.exe` build. Grants, pairing, replay/revocation, and full
  TLS pair→accept→search→transfer are covered by Go tests.
- Python: `54 passed` (incl. `tests/e2e/test_day2_transport.py` against the
  real `vanessa-pc.exe`: refuses to serve without grants, pairing, verified
  SHA-256 transfer, replay + over-grant + revocation rejection). Note: under
  this sandbox the suite must run with `--basetemp` inside the workspace —
  the sandbox blocks Go subprocesses writing to the system Temp dir; this is
  a local-environment restriction, not a product issue (hosted CI is
  unaffected).
- Kotlin/Android: `:core-domain:test :policy-engine:test
  :orchestration:test :app:testDebugUnitTest :app:assembleDebug` — BUILD
  SUCCESSFUL (frame-MAC golden, field-cipher, and biometric-verifier JVM
  tests included). Room instrumented tests (2) passed on the emulator.
- **Live demo** (emulator app → real `vanessa-pc` on this PC): paired with a
  one-time code over fingerprint-pinned TLS; typed `Find report.pdf` → real
  search returned 1 candidate; the Approval screen showed the exact
  source/destination/SHA-256/expiry; `Approve with biometrics` +
  `adb emu finger touch 1` signed the challenge; the app reported
  “Transfer verified. The PC reported success with matching evidence.” and
  `VanessaDemo/write/report.pdf` matches the source SHA-256
  (`aa1bc49d…f73`, 27 bytes). Conversation/history persisted across app
  restart (Room).
- CI: the Windows job now also builds `vanessa-pc.exe` so the Day-2 Python
  E2E runs instead of skipping.

## Honest limitations (by design — later days)

| Item | Status |
|---|---|
| Physical phone | Not yet tested: emulator (API 35) app against a real PC process. Real-hardware flagship run is a Day 4 gate. |
| Biometric signature verification | Verified on the phone (the approval gate). The PC receives the digest-bound transfer from the authenticated paired device and re-validates grants/digest/expiry, but does not itself verify the ECDSA signature. |
| Network reachability | LAN/direct connection only (host/port + fingerprint entered or seeded at pairing). No relay, discovery, or NAT traversal — deferred past the pilot. |
| Certificate | Self-signed PC certificate; trust comes from out-of-band fingerprint pinning at pairing, not a CA. |
| Demo state | `VanessaDemo/` (grants, keys, ledger, paired-device state) is local-only and git-ignored; it is never committed. |

Next: Day 3 adds provider/LLM routing behind the same propose-only
supervisor/specialist boundary; Day 4 runs the flagship journey on a real
phone.
