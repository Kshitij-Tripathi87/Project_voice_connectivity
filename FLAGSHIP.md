# Flagship Vertical Slice — Implemented

Status: **implemented and E2E-tested** (the full acceptance path in the delivery
plan's Gate D minus voice/Android UI, which are later milestones).

## What exists

- **PC worker (Go, `pc/agent-core`)**: validates and durably accepts task
  envelopes before acknowledgement, executes scoped search inside granted
  roots, and performs verified transfers (staging copy, SHA-256 compare,
  source-mutation detection, atomic rename commit, post-commit verification).
- **Canonical transfer digest** (`canonical.go` + `tests/e2e/harness.py`):
  identical construction on both sides, `vanessa.transfer.v1` fields joined
  with `\x1f`, SHA-256. Any change to source/destination/size/hash/expiry
  voids the approval.
- **Result envelope** (`result.go`): SUCCEEDED is only ever emitted after the
  destination is verified on disk.
- **Harness CLI** (`cmd/flagship`): stdio JSON loop for the Python E2E driver.
- **Python E2E driver** (`tests/e2e/test_flagship.py`): drives the real Go
  binary over line-delimited JSON.

## Exit-criteria evidence (all automated)

| Criterion | Test |
|---|---|
| Positive end-to-end transfer | `test_positive_end_to_end_transfer` |
| Wrong-device rejection | `test_wrong_device_rejected` |
| Expired-task rejection | `test_expired_task_rejected` |
| Traversal escape rejected | `test_traversal_escape_rejected` |
| Symlink/junction escape rejected | `test_symlink_escape_rejected`, Go `TestContainsSymlink` |
| Approval-digest mismatch rejected | `test_approval_digest_mismatch_rejected` |
| Source mutation detected | `test_source_mutation_detected` |
| Interrupted-copy recovery | `test_interrupted_copy_recovery` |
| Duplicate-task idempotency | `test_duplicate_task_idempotent` |
| Checksum mismatch fails | `test_checksum_mismatch_fails` |
| No success before verified commit | `test_no_success_before_verified_commit` |

## Security notes

- Containment is enforced on the **link-resolved real path** (component-wise
  `os.Readlink` probing), because Go 1.27 on Windows does not flag junctions
  in `Lstat` and `EvalSymlinks` fails on junction paths.
- The symlink test falls back to a directory junction (`mklink /J`) when the
  OS lacks symlink privilege; junctions need no elevation.
- No credential access, no privilege escalation, no transfer without exact
  digest-bound approval.

## Run

```powershell
$env:PATH = "$env:LOCALAPPDATA\Programs\workflo-go\go\bin;$env:PATH"
cd pc\agent-core; go build -o bin\flagship.exe ./cmd/flagship
cd ..\..; $env:PYTHONPATH = 'shared/python'
.venv\Scripts\python -m pytest tests/ -q
```
