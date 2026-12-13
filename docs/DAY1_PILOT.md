# Vanessa — Day 1 pilot (installable Android app)

**Six-day release plan, Day 1 exit gate:** debug APK installs and launches;
CI builds the app; all existing suites stay green.

## What landed

- Published the locally verified Kotlin work that was missing from the remote
  M5 branch: policy parity + orchestration foundation (`ce5ba70`), plus the
  previously untracked orchestration `model/` and `ports/` packages.
- Completed the pure-Kotlin orchestration core in `:orchestration`:
  `PhoneOrchestrator` (create → search → exact approval → one-time dispatch →
  verified result / `OUTCOME_UNKNOWN`), `InMemoryTaskRepository` with the same
  CAS/one-time-consumption/recovery semantics as the Python store, and
  `DefaultResultVerifier`. Unit-tested against fakes, including the Python
  golden candidate-identity digest.
- Added the Android application module (`android/app`, AGP 8.5.2,
  Kotlin 2.0.21, Jetpack Compose, SDK 35) connected to `:core-domain`,
  `:policy-engine`, and `:orchestration`, with screens: Home/conversation,
  Voice (push-to-talk), Task details/progress, Approval, History, Paired
  devices, and Settings/permissions.
- Supervisor + two bounded specialists (`GeneralAssistant`,
  `FileDeviceSpecialist`): specialists propose a validated `FileSearchPlan`;
  the policy engine and orchestrator decide. Typed and spoken requests share
  one pipeline. Voice can never approve — approval proofs are minted only by
  the Approval screen tap (`SecureUiApprovalVerifier`).
- Push-to-talk via on-device `SpeechRecognizer` (en-IN/hi-IN/en-US selectable)
  and spoken responses via TTS, both permission-gated.
- CI: new Android job (unit tests + debug APK artifact) alongside the existing
  Windows Python/Go/Kotlin job. Nothing was removed.

## Verified (this machine, 2026-12-13)

- `./gradlew :core-domain:test :policy-engine:test :orchestration:test
  :app:testDebugUnitTest :app:assembleDebug` — BUILD SUCCESSFUL.
- Python: `51 passed`. Go: `go test ./...` + `go vet ./...` pass; worker builds.
- APK installed (`adb install -r`) and launched on the `Vanessa` emulator
  (API 35): cold start OK, Home/onboarding renders, typed request submits
  through the supervisor pipeline (IME Done; an emulator smoke test caught a
  keyboard-hidden Send button, fixed before this commit).

## Honest limitations (by design — later days)

| Item | Status |
|---|---|
| Physical-device install | Not tested here: no device attached; emulator only. Day 4 tests on real hardware. |
| Phone↔PC transport | Fails closed (`UnavailablePcGateway`). Authenticated pairing channel is Day 2. |
| Durable Android store | In-memory session tasks + persisted history summaries. Encrypted Room/Keystore store is Day 2. |
| Approval verifier | Pilot secure-UI tap proofs. Biometric/system assertion adapter is Day 2. |
| LLM routing | Deterministic intent routing only. Provider integration is Day 3. |

No simulated candidates, transfers, or successes: without a transport, tasks
rest at `planned` with a visible error, ready to retry safely after Day 2.
