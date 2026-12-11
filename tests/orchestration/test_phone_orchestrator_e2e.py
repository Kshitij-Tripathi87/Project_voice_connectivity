"""M4 phone authority integration tests against the real Go worker binary."""
from __future__ import annotations

import hashlib
import sys
from datetime import timedelta
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "e2e"))
from harness import PCProcess, PC_ID, SELF  # noqa: E402

from vanessa.orchestration import (
    ApprovalMethod,
    ApprovalProof,
    FileSearchPlan,
    OrchestrationError,
    PCWorkerClient,
    PhoneOrchestrator,
)
from vanessa.orchestration.canonical import transfer_digest
from vanessa.orchestration.store import StoreConflict, TaskStore


class AllowTestApprovalVerifier:
    """A test double; never ship this verifier in the Android application."""

    def verify(self, task_id, challenge, proof):
        return (
            proof.method == ApprovalMethod.SECURE_UI
            and proof.assertion_id == "test-user-gesture"
        )


@pytest.fixture()
def runtime(tmp_path):
    read_root = tmp_path / "documents"
    write_root = tmp_path / "outbox"
    read_root.mkdir()
    write_root.mkdir()
    source = read_root / "presentation.txt"
    source.write_text("Vanessa verified presentation", encoding="utf-8")

    pc = PCProcess(tmp_path / "pc-ledger")
    store = TaskStore(tmp_path / "phone-authority.sqlite3")
    orchestrator = PhoneOrchestrator(
        store=store,
        pc=PCWorkerClient(pc.send),
        issuer_device_id=SELF,
        approval_verifier=AllowTestApprovalVerifier(),
        approval_ttl=timedelta(minutes=5),
        granted_roots={
            "filesystem.read": [str(read_root)],
            "filesystem.write": [str(write_root)],
        },
    )
    plan = FileSearchPlan(
        search_pattern="*.txt",
        read_root=str(read_root),
        write_root=str(write_root),
        target_device_id=PC_ID,
    )
    yield orchestrator, store, pc, plan, source, write_root
    pc.close()
    store.close()


def create_and_search(runtime):
    orchestrator, _store, _pc, plan, _source, _destination = runtime
    task_id = orchestrator.create_file_task(plan)
    candidates = orchestrator.run_search(task_id)
    assert len(candidates) == 1
    return task_id, candidates[0]


def test_phone_authority_completes_verified_flagship_transfer(runtime):
    orchestrator, _store, _pc, _plan, source, destination_root = runtime
    task_id, candidate = create_and_search(runtime)

    challenge = orchestrator.prepare_transfer(task_id, candidate.candidate_id)
    assert challenge.source == source.resolve().as_posix()
    assert challenge.destination == str(destination_root / source.name)
    assert challenge.transfer_digest == transfer_digest(
        challenge.source, challenge.destination, challenge.size,
        challenge.sha256, challenge.expires_at,
    )

    orchestrator.approve_transfer(
        task_id,
        challenge.challenge_id,
        challenge.transfer_digest,
        ApprovalProof(method=ApprovalMethod.SECURE_UI, assertion_id="test-user-gesture"),
    )
    result = orchestrator.dispatch_transfer(task_id)

    assert result["state"] == "succeeded"
    assert result["exit_class"] == "SUCCESS"
    assert result["verification_verdict"] == "pass"
    assert result["content_hash"] == hashlib.sha256(source.read_bytes()).hexdigest()
    assert (destination_root / source.name).read_bytes() == source.read_bytes()
    assert orchestrator.get_task(task_id)["state"] == "succeeded"


def test_digest_mismatch_cannot_be_approved_or_dispatched(runtime):
    orchestrator, _store, _pc, _plan, _source, _destination_root = runtime
    task_id, candidate = create_and_search(runtime)
    challenge = orchestrator.prepare_transfer(task_id, candidate.candidate_id)

    with pytest.raises(Exception, match="digest"):
        orchestrator.approve_transfer(
            task_id, challenge.challenge_id, "0" * 64,
            ApprovalProof(method=ApprovalMethod.SECURE_UI, assertion_id="test-user-gesture"),
        )
    assert orchestrator.get_task(task_id)["state"] == "awaiting_approval"


def test_missing_trusted_approval_is_rejected_by_default(runtime):
    _orchestrator, store, pc, _plan, _source, _destination_root = runtime
    strict = PhoneOrchestrator(
        store, PCWorkerClient(pc.send), SELF,
        granted_roots={
            "filesystem.read": [str(_plan.read_root)],
            "filesystem.write": [str(_plan.write_root)],
        },
    )
    task_id = strict.create_file_task(_plan)
    candidate = strict.run_search(task_id)[0]
    challenge = strict.prepare_transfer(task_id, candidate.candidate_id)

    with pytest.raises(Exception, match="assertion"):
        strict.approve_transfer(
            task_id, challenge.challenge_id, challenge.transfer_digest,
            ApprovalProof(method=ApprovalMethod.SECURE_UI, assertion_id="fabricated"),
        )
    assert strict.get_task(task_id)["state"] == "awaiting_approval"


def test_changed_candidate_is_not_presented_for_approval(runtime):
    orchestrator, _store, _pc, _plan, source, _destination_root = runtime
    task_id, candidate = create_and_search(runtime)
    source.write_text("changed after search", encoding="utf-8")

    with pytest.raises(OrchestrationError, match="changed since search"):
        orchestrator.prepare_transfer(task_id, candidate.candidate_id)
    assert orchestrator.get_task(task_id)["state"] == "candidates_ready"


def test_destination_path_injection_is_rejected(runtime):
    orchestrator, _store, _pc, _plan, _source, _destination_root = runtime
    task_id, candidate = create_and_search(runtime)

    with pytest.raises(ValueError, match="filename"):
        orchestrator.prepare_transfer(task_id, candidate.candidate_id, "../outside.txt")


def test_transfer_approval_is_one_time(runtime):
    orchestrator, _store, _pc, _plan, _source, _destination_root = runtime
    task_id, candidate = create_and_search(runtime)
    challenge = orchestrator.prepare_transfer(task_id, candidate.candidate_id)
    orchestrator.approve_transfer(
        task_id, challenge.challenge_id, challenge.transfer_digest,
        ApprovalProof(method=ApprovalMethod.SECURE_UI, assertion_id="test-user-gesture"),
    )
    orchestrator.dispatch_transfer(task_id)

    with pytest.raises(OrchestrationError, match="approved|dispatch"):
        orchestrator.dispatch_transfer(task_id)


 
def test_pc_unavailable_before_dispatch_does_not_consume_approval(runtime):
    orchestrator, _store, _pc, _plan, _source, _destination_root = runtime
    task_id, candidate = create_and_search(runtime)
    challenge = orchestrator.prepare_transfer(task_id, candidate.candidate_id)
    orchestrator.approve_transfer(
        task_id, challenge.challenge_id, challenge.transfer_digest,
        ApprovalProof(method=ApprovalMethod.SECURE_UI, assertion_id="test-user-gesture"),
    )

    def unavailable(_request):
        raise ConnectionError("PC unavailable")

    orchestrator.pc = PCWorkerClient(unavailable)
    with pytest.raises(OrchestrationError, match="no transfer was sent"):
        orchestrator.dispatch_transfer(task_id)
    assert orchestrator.get_task(task_id)["state"] == "approved"


def test_source_change_after_approval_cannot_produce_success(runtime):
    orchestrator, _store, _pc, _plan, source, destination_root = runtime
    task_id, candidate = create_and_search(runtime)
    challenge = orchestrator.prepare_transfer(task_id, candidate.candidate_id)
    orchestrator.approve_transfer(
        task_id, challenge.challenge_id, challenge.transfer_digest,
        ApprovalProof(method=ApprovalMethod.SECURE_UI, assertion_id="test-user-gesture"),
    )
    source.write_text("mutated after user approval", encoding="utf-8")

    result = orchestrator.dispatch_transfer(task_id)
    assert result["state"] != "succeeded"
    assert orchestrator.get_task(task_id)["state"] == "failed"
    assert not (destination_root / source.name).exists()



def test_plan_cannot_mint_filesystem_scopes(runtime, tmp_path):
    _orchestrator, _store, pc, plan, _source, write_root = runtime
    other_root = tmp_path / "not-granted"
    other_root.mkdir()
    store = TaskStore(tmp_path / "scope-rejection.sqlite3")
    untrusted = PhoneOrchestrator(
        store, PCWorkerClient(pc.send), SELF,
        granted_roots={
            "filesystem.read": [str(other_root)],
            "filesystem.write": [str(write_root)],
        },
    )
    with pytest.raises(OrchestrationError, match="trusted user-granted roots"):
        untrusted.create_file_task(plan)
    store.close()

def test_voice_or_model_cannot_be_an_approval_method():
    with pytest.raises(ValueError):
        ApprovalProof.model_validate({"method": "voice", "assertion_id": "voice-transcript"})
    with pytest.raises(ValueError):
        ApprovalProof.model_validate({"method": "model", "assertion_id": "model-output"})



def test_pc_worker_restart_rehydrates_task_before_transfer(tmp_path):
    read_root = tmp_path / "documents"
    write_root = tmp_path / "outbox"
    ledger_dir = tmp_path / "pc-ledger"
    read_root.mkdir()
    write_root.mkdir()
    source = read_root / "restart.txt"
    source.write_text("survive the PC process restart", encoding="utf-8")

    store = TaskStore(tmp_path / "phone.sqlite3")
    first_pc = PCProcess(ledger_dir)
    orchestrator = PhoneOrchestrator(
        store=store,
        pc=PCWorkerClient(first_pc.send),
        issuer_device_id=SELF,
        approval_verifier=AllowTestApprovalVerifier(),
        granted_roots={
            "filesystem.read": [str(read_root)],
            "filesystem.write": [str(write_root)],
        },
    )
    second_pc = None
    try:
        plan = FileSearchPlan(
            search_pattern="*.txt", read_root=str(read_root),
            write_root=str(write_root), target_device_id=PC_ID,
        )
        task_id = orchestrator.create_file_task(plan)
        candidate = orchestrator.run_search(task_id)[0]

        # Simulate PC process restart. Its ledger is durable but its in-memory
        # task map is intentionally empty until the same envelope is accepted.
        first_pc.close()
        second_pc = PCProcess(ledger_dir)
        orchestrator.pc = PCWorkerClient(second_pc.send)

        challenge = orchestrator.prepare_transfer(task_id, candidate.candidate_id)
        orchestrator.approve_transfer(
            task_id, challenge.challenge_id, challenge.transfer_digest,
            ApprovalProof(method=ApprovalMethod.SECURE_UI, assertion_id="test-user-gesture"),
        )
        result = orchestrator.dispatch_transfer(task_id)
        assert result["state"] == "succeeded"
        assert (write_root / source.name).read_bytes() == source.read_bytes()
    finally:
        if second_pc is not None:
            second_pc.close()
        else:
            first_pc.close()
        store.close()


def test_uncertain_transfer_is_not_replayed_after_restart(tmp_path):
    # Simulate the durable boundary after the approval has been consumed and
    # before the PC result arrives. Recovery must not dispatch it again.
    store_path = tmp_path / "phone.sqlite3"
    from uuid import uuid4
    from vanessa.orchestration.models import ApprovalChallenge, TaskState

    task_id = str(uuid4())
    challenge_id = str(uuid4())
    transfer_hash = "a" * 64
    policy_hash = "b" * 64
    store = TaskStore(store_path)
    store.create_task(task_id, {"search_pattern": "*.txt"}, {"task_id": task_id})
    store.transition(task_id, [TaskState.PLANNED], TaskState.SEARCH_DISPATCHING, "search")
    store.transition(task_id, [TaskState.SEARCH_DISPATCHING], TaskState.CANDIDATES_READY, "candidates")
    challenge = ApprovalChallenge(
        challenge_id=challenge_id, task_id=task_id, candidate_id="c",
        source="C:/docs/a.txt", destination="C:/out/a.txt", size=1,
        sha256="c" * 64, expires_at="2099-01-01T00:00:00Z",
        transfer_digest=transfer_hash, policy_digest=policy_hash,
    )
    store.create_challenge(challenge)
    store.approve_challenge(task_id, challenge_id, transfer_hash, policy_hash, "secure_ui", "test")
    store.claim_transfer_dispatch(task_id, challenge_id, transfer_hash, policy_hash)
    store.close()

    recovered = TaskStore(store_path)
    assert recovered.get_task(task_id)["state"] == TaskState.OUTCOME_UNKNOWN.value
    with pytest.raises(StoreConflict):
        recovered.claim_transfer_dispatch(task_id, challenge_id, transfer_hash, policy_hash)
    recovered.close()
