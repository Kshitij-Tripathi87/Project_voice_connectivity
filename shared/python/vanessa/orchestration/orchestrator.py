"""Phone-side plan -> policy -> approval -> dispatch -> verification pipeline.

The Python implementation is the deterministic integration authority for the
flagship driver. The model only supplies a FileSearchPlan proposal. Policy,
approval, persistence, device dispatch and result verification are controlled
here, outside model-generated code.
"""
from __future__ import annotations

import hashlib
import json
from datetime import timedelta
from pathlib import Path
from typing import Any, Callable, Protocol
from uuid import uuid4

from jsonschema import Draft7Validator, FormatChecker
from pydantic import ValidationError

from vanessa.policy import (
    ActionContext,
    Decision,
    Idempotency,
    Platform,
    PolicyEngine,
    Publisher,
    RiskClass,
    ScopeSet,
    ToolManifest,
)

from .canonical import TRANSFER_TOOL_ID, TRANSFER_TOOL_VERSION, transfer_digest
from .models import (
    ApprovalChallenge,
    ApprovalProof,
    FileCandidate,
    FileSearchPlan,
    TaskState,
    canonical_json,
    iso_utc,
    safe_destination_name,
    utc_now,
)
from .store import StoreConflict, TaskStore


class OrchestrationError(RuntimeError):
    """A safe orchestration failure; no unapproved action was dispatched."""


class ApprovalRejected(OrchestrationError):
    """Approval proof was absent, invalid, or not bound to this exact action."""


class ApprovalVerifier(Protocol):
    def verify(self, task_id: str, challenge: ApprovalChallenge, proof: ApprovalProof) -> bool:
        """Verify a trusted user/OS assertion; never trust model or voice output."""


class RejectAllApprovalVerifier:
    """Fail-closed default until a native Android approval adapter is installed."""

    def verify(self, task_id: str, challenge: ApprovalChallenge, proof: ApprovalProof) -> bool:
        return False


class PCWorkerClient:
    """Small adapter for the real Go worker's line-delimited JSON protocol.

    The send callback is normally PCProcess.send from tests/e2e/harness.py.
    Production transport will implement the same operations over the authenticated channel.
    """

    def __init__(self, send: Callable[[dict[str, Any]], dict[str, Any]]):
        self._send = send

    def accept(self, envelope: dict[str, Any]) -> dict[str, Any]:
        response = self._send({"op": "accept", "envelope": envelope})
        if response.get("accepted") is not True:
            raise OrchestrationError(f"PC rejected task envelope: {response.get('error', 'unknown error')}")
        return response

    def search(self, task_id: str, pattern: str) -> list[dict[str, Any]]:
        response = self._send({"op": "search", "task_id": task_id, "pattern": pattern})
        if "error" in response:
            raise OrchestrationError(f"PC search failed: {response['error']}")
        candidates = response.get("candidates")
        if not isinstance(candidates, list):
            raise OrchestrationError("PC returned a malformed candidate list")
        return candidates

    def transfer(self, request: dict[str, Any]) -> dict[str, Any]:
        response = self._send({"op": "transfer", "task_id": request["task_id"], "transfer": request})
        result = response.get("result")
        if not isinstance(result, dict):
            raise OrchestrationError(f"PC returned no result envelope: {response!r}")
        return result


def _manifest(tool_id: str, risk: RiskClass, required_scopes: list[str],
              input_properties: dict[str, Any] | None = None) -> ToolManifest:
    return ToolManifest(
        tool_id=tool_id,
        version="1.0.0",
        publisher=Publisher.FIRST_PARTY,
        platforms=[Platform.WINDOWS, Platform.LINUX],
        input_schema={"type": "object", "properties": input_properties or {}},
        risk_class=risk,
        required_scopes=required_scopes,
        data_classes=["personal"],
        idempotency=Idempotency.CONDITIONAL,
        timeout=300,
        verification="sha256",
    )


class PhoneOrchestrator:
    """Authoritative state machine for one bounded PC file-search/transfer task."""

    def __init__(
        self,
        store: TaskStore,
        pc: PCWorkerClient,
        issuer_device_id: str,
        approval_verifier: ApprovalVerifier | None = None,
        approval_ttl: timedelta = timedelta(minutes=5),
        schema_dir: Path | None = None,
        granted_roots: dict[str, list[str]] | None = None,
    ):
        self.store = store
        self.pc = pc
        self.issuer_device_id = issuer_device_id
        self.approval_verifier = approval_verifier or RejectAllApprovalVerifier()
        self.approval_ttl = approval_ttl
        self.schema_dir = schema_dir or Path(__file__).resolve().parents[3] / "schemas"
        # This authority is supplied by the trusted permission manager, never
        # by the plan/model. An empty grant set fails closed.
        self.granted_roots: dict[str, tuple[Path, ...]] = {}
        for permission in ("filesystem.read", "filesystem.write"):
            resolved_roots = []
            for raw_root in (granted_roots or {}).get(permission, []):
                try:
                    root = Path(raw_root).resolve(strict=True)
                except OSError as exc:
                    raise OrchestrationError(f"invalid user-granted root for {permission}") from exc
                if not root.is_dir():
                    raise OrchestrationError(f"user-granted root for {permission} is not a directory")
                resolved_roots.append(root)
            self.granted_roots[permission] = tuple(resolved_roots)

    def create_file_task(self, proposal: FileSearchPlan | dict[str, Any]) -> str:
        """Validate the plan, evaluate search policy, then persist before dispatch."""
        try:
            plan = proposal if isinstance(proposal, FileSearchPlan) else FileSearchPlan.model_validate(proposal)
        except ValidationError as exc:
            raise OrchestrationError(f"invalid task plan: {exc}") from exc

        read_root = self._existing_directory(plan.read_root, "read_root")
        write_root = self._existing_directory(plan.write_root, "write_root")
        read_grant_root = self._matching_grant_root("filesystem.read", read_root, strict=True)
        write_grant_root = self._matching_grant_root("filesystem.write", write_root, strict=True)
        normalised = plan.model_copy(update={"read_root": str(read_root), "write_root": str(write_root)})
        task_id = str(uuid4())
        now = utc_now()
        expires = now + timedelta(seconds=normalised.expires_in_seconds)
        plan_data = normalised.model_dump(mode="json")
        payload_ref = hashlib.sha256(canonical_json(plan_data).encode("utf-8")).hexdigest()
        envelope = {
            "protocol_version": "1.0.0",
            "message_id": str(uuid4()),
            "task_id": task_id,
            "task_revision": 1,
            "idempotency_key": str(uuid4()),
            "issued_at": iso_utc(now),
            "expires_at": iso_utc(expires),
            "issuer_device_id": self.issuer_device_id,
            "target_device_id": normalised.target_device_id,
            "allowed_tools": ["filesystem.search", TRANSFER_TOOL_ID],
            "scopes": {
                "filesystem.read": [str(read_root)],
                "filesystem.write": [str(write_root)],
            },
            "limits": {
                "max_runtime_seconds": normalised.max_runtime_seconds,
                "max_output_bytes": normalised.max_output_bytes,
            },
            "disconnect_policy": "continue_pre_authorized_bounded_steps",
            "approval_refs": [],
            "verification_plan_ref": "flagship.file-transfer.sha256.v1",
            "payload_ref": payload_ref,
        }
        self._validate_schema(envelope, "task_envelope.schema.json")

        search_manifest = _manifest("filesystem.search", RiskClass.R0, ["filesystem.read"], {
            "pattern": {"type": "string", "maxLength": 255},
        })
        search_policy = PolicyEngine(ScopeSet(tool_scopes={
            "filesystem.search": [f"filesystem.read:{read_grant_root}"],
        }))
        decision = search_policy.evaluate(
            search_manifest,
            ActionContext(
                tool_id=search_manifest.tool_id,
                tool_version=search_manifest.version,
                arguments={"pattern": normalised.search_pattern},
                target_resource=str(read_root),
            ),
        )
        state = TaskState.PLANNED if decision.decision == Decision.ALLOW else TaskState.BLOCKED
        reason = None if state == TaskState.PLANNED else (decision.denial_reason or "search policy did not allow execution")
        self.store.create_task(task_id, plan_data, envelope, state=state, reason=reason)
        if state == TaskState.BLOCKED:
            raise OrchestrationError(f"search blocked by policy: {reason}")
        return task_id

    def run_search(self, task_id: str) -> list[FileCandidate]:
        """Persist intent to dispatch, durably accept on PC, then fetch candidates."""
        task = self.store.get_task(task_id)
        if task["state"] != TaskState.PLANNED.value:
            raise OrchestrationError(f"task is {task['state']}; search requires planned")
        self.store.transition(
            task_id, [TaskState.PLANNED], TaskState.SEARCH_DISPATCHING, "search_dispatch_started"
        )
        try:
            self.pc.accept(task["envelope"])
            raw_candidates = self.pc.search(task_id, task["plan"]["search_pattern"])
            candidates = [FileCandidate.from_worker(item) for item in raw_candidates]
            encoded = canonical_json([item.model_dump(mode="json") for item in candidates])
            self.store.transition(
                task_id, [TaskState.SEARCH_DISPATCHING], TaskState.CANDIDATES_READY,
                "search_candidates_received", {"candidate_count": len(candidates)},
                candidates_json=encoded,
                last_error=None,
            )
            return candidates
        except OrchestrationError as exc:
            self.store.transition(
                task_id, [TaskState.SEARCH_DISPATCHING], TaskState.FAILED,
                "search_failed", {"reason": str(exc)}, last_error=str(exc),
            )
            raise
        except Exception as exc:
            # Search is read-only and idempotent. Re-accept is also idempotent,
            # so a lost response can be retried after reconnect/restart.
            self.store.transition(
                task_id, [TaskState.SEARCH_DISPATCHING], TaskState.PLANNED,
                "search_transport_uncertain_retryable", {"reason": type(exc).__name__},
                last_error="Search response unavailable; safe to retry.",
            )
            raise OrchestrationError("search transport failed; task is safe to retry") from exc

    def prepare_transfer(self, task_id: str, candidate_id: str,
                         destination_name: str | None = None) -> ApprovalChallenge:
        """Revalidate candidate identity, evaluate policy, and mint exact challenge."""
        task = self.store.get_task(task_id)
        if task["state"] != TaskState.CANDIDATES_READY.value:
            raise OrchestrationError("transfer preparation requires candidates_ready")
        plan = FileSearchPlan.model_validate(task["plan"])
        candidates = [FileCandidate.model_validate(item) for item in task["candidates"]]
        selected = next((item for item in candidates if item.candidate_id == candidate_id), None)
        if selected is None:
            raise OrchestrationError("candidate is not part of this task's persisted search result")

        # Re-accept the identical envelope to rehydrate the PC worker's
        # in-memory task context after a worker restart. The durable PC ledger
        # makes this operation idempotent and rejects any changed envelope.
        self.pc.accept(task["envelope"])

        # Re-search immediately before approval. A changed file gets a new
        # candidate identity and must be presented to the user again.
        fresh = [FileCandidate.from_worker(item) for item in self.pc.search(task_id, plan.search_pattern)]
        fresh_selected = next((item for item in fresh if item.candidate_id == candidate_id), None)
        if fresh_selected is None:
            raise OrchestrationError("candidate changed since search; run search again and reselect")

        name = safe_destination_name(destination_name or selected.name)
        destination = str(Path(plan.write_root) / name)
        source = selected.path
        if Path(destination).exists():
            raise OrchestrationError("destination already exists; overwrite is not authorised")

        # Check read and write roots independently. The policy engine's scoped
        # target check is intentionally applied once per root; applying both
        # roots to a single source path would incorrectly require the source to
        # be inside the destination root as well.
        source_grant_root = self._matching_grant_root("filesystem.read", source, strict=True)
        destination_grant_root = self._matching_grant_root("filesystem.write", destination, strict=False)
        read_engine = PolicyEngine(ScopeSet(tool_scopes={
            "filesystem.read": [f"filesystem.read:{source_grant_root}"],
        }))
        read_manifest = _manifest("filesystem.read", RiskClass.R0, ["filesystem.read"])
        read_decision = read_engine.evaluate(
            read_manifest,
            ActionContext(
                tool_id=read_manifest.tool_id, tool_version=read_manifest.version,
                target_resource=source, arguments={"candidate_sha256": selected.sha256},
            ),
        )
        write_engine = PolicyEngine(ScopeSet(tool_scopes={
            "filesystem.write": [f"filesystem.write:{destination_grant_root}"],
        }))
        write_manifest = _manifest("filesystem.write", RiskClass.R0, ["filesystem.write"])
        write_decision = write_engine.evaluate(
            write_manifest,
            ActionContext(
                tool_id=write_manifest.tool_id, tool_version=write_manifest.version,
                target_resource=destination, arguments={"destination_name": name},
            ),
        )

        transfer_manifest = _manifest(
            TRANSFER_TOOL_ID, RiskClass.R2,
            ["filesystem.read", "filesystem.write"],
            {
                "source": {"type": "string"},
                "destination": {"type": "string"},
                "size": {"type": "integer", "minimum": 0},
                "sha256": {"type": "string", "pattern": "^[a-f0-9]{64}$"},
            },
        )
        transfer_engine = PolicyEngine(ScopeSet(tool_scopes={
            TRANSFER_TOOL_ID: ["filesystem.read", "filesystem.write"],
        }))
        expiry = min(
            datetime_from_iso(task["envelope"]["expires_at"]),
            utc_now() + self.approval_ttl,
        )
        expires_at = iso_utc(expiry)
        transfer_action = ActionContext(
            tool_id=TRANSFER_TOOL_ID,
            tool_version=TRANSFER_TOOL_VERSION,
            arguments={
                "source": source,
                "destination": destination,
                "size": selected.size,
                "sha256": selected.sha256,
                "expires_at": expires_at,
                "candidate_id": selected.candidate_id,
            },
            external_effect=True,
        )
        transfer_decision = transfer_engine.evaluate(transfer_manifest, transfer_action)
        decisions = (read_decision, write_decision, transfer_decision)
        denied = next((item for item in decisions if item.decision == Decision.DENY), None)
        if denied is not None:
            self.store.transition(
                task_id, [TaskState.CANDIDATES_READY], TaskState.BLOCKED,
                "transfer_blocked_by_policy", {"reason": denied.denial_reason},
                last_error=denied.denial_reason,
            )
            raise OrchestrationError(f"transfer blocked by policy: {denied.denial_reason}")
        if transfer_decision.decision != Decision.APPROVAL_REQUIRED or not transfer_decision.approval_digest:
            raise OrchestrationError("transfer policy failed closed: exact approval was not required")

        challenge = ApprovalChallenge(
            challenge_id=str(uuid4()),
            task_id=task_id,
            candidate_id=selected.candidate_id,
            source=source,
            destination=destination,
            size=selected.size,
            sha256=selected.sha256,
            expires_at=expires_at,
            transfer_digest=transfer_digest(source, destination, selected.size, selected.sha256, expires_at),
            policy_digest=transfer_decision.approval_digest,
        )
        self.store.create_challenge(challenge)
        return challenge

    def approve_transfer(self, task_id: str, challenge_id: str,
                         confirmed_transfer_digest: str, proof: ApprovalProof) -> None:
        challenge = self._load_challenge(task_id)
        if challenge.challenge_id != challenge_id:
            raise ApprovalRejected("challenge does not belong to this task")
        if confirmed_transfer_digest != challenge.transfer_digest:
            raise ApprovalRejected("the confirmed digest does not match the displayed action")
        if not self.approval_verifier.verify(task_id, challenge, proof):
            raise ApprovalRejected("trusted UI/OS approval assertion was not verified")
        self.store.approve_challenge(
            task_id, challenge_id, challenge.transfer_digest, challenge.policy_digest,
            proof.method.value, proof.assertion_id,
        )

    def dispatch_transfer(self, task_id: str) -> dict[str, Any]:
        """Consume the approval once, dispatch to Go, and verify the result contract."""
        task = self.store.get_task(task_id)
        challenge = self._load_challenge(task_id)

        # Re-accept before consuming approval. This operation is idempotent
        # and rehydrates the PC worker after restart, but does not transfer
        # anything. If the PC is unavailable, the approval remains usable.
        try:
            self.pc.accept(task["envelope"])
        except Exception as exc:
            raise OrchestrationError(
                "PC did not accept the persisted task; no transfer was sent and approval remains available"
            ) from exc

        try:
            self.store.claim_transfer_dispatch(
                task_id, challenge.challenge_id, challenge.transfer_digest, challenge.policy_digest,
            )
        except StoreConflict as exc:
            raise OrchestrationError(str(exc)) from exc

        request = {
            "task_id": task_id,
            "source": challenge.source,
            "destination": challenge.destination,
            "size": challenge.size,
            "sha256": challenge.sha256,
            "approval_digest": challenge.transfer_digest,
            "expires_at": challenge.expires_at,
        }
        try:
            result = self.pc.transfer(request)
        except Exception as exc:
            # The remote side may have committed before the response was lost.
            # Never replay this transfer under the same approval.
            self.store.record_transfer_result(
                task_id, TaskState.OUTCOME_UNKNOWN, None,
                "PC response lost after dispatch; reconcile on the PC before any new attempt.",
            )
            raise OrchestrationError("transfer outcome is unknown; approval was consumed and will not be replayed") from exc

        try:
            self._validate_schema(result, "result_envelope.schema.json")
            if result["task_id"] != task_id:
                raise ValueError("result task_id does not match dispatched task")
            if result["state"] == "succeeded":
                if result["exit_class"] != "SUCCESS":
                    raise ValueError("success state requires SUCCESS exit_class")
                if result.get("verification_verdict") != "pass":
                    raise ValueError("success result lacks a passing verification verdict")
                if result.get("content_hash") != challenge.sha256:
                    raise ValueError("success result hash does not match the approved file")
                state = TaskState.SUCCEEDED
                error = None
            else:
                if result["state"] not in {"failed", "cancelled", "paused", "needs_user_session", "accepted", "running"}:
                    raise ValueError("unexpected result state")
                state = TaskState.FAILED
                error = result.get("error") or result["exit_class"]
        except Exception as exc:
            self.store.record_transfer_result(
                task_id, TaskState.FAILED, result,
                f"result verification failed: {exc}",
            )
            raise OrchestrationError(f"PC result rejected: {exc}") from exc

        self.store.record_transfer_result(task_id, state, result, error)
        return result

    def get_task(self, task_id: str) -> dict[str, Any]:
        return self.store.get_task(task_id)

    def task_events(self, task_id: str) -> list[dict[str, Any]]:
        return self.store.events(task_id)

    def _load_challenge(self, task_id: str) -> ApprovalChallenge:
        task = self.store.get_task(task_id)
        if not task["challenge"]:
            raise OrchestrationError("task has no approval challenge")
        return ApprovalChallenge.model_validate(task["challenge"])

    def _validate_schema(self, instance: dict[str, Any], filename: str) -> None:
        schema_path = self.schema_dir / filename
        schema = json.loads(schema_path.read_text(encoding="utf-8"))
        Draft7Validator(schema, format_checker=FormatChecker()).validate(instance)

    def _matching_grant_root(self, permission: str, path: str | Path, *, strict: bool) -> Path:
        requested = Path(path).resolve(strict=strict)
        for root in self.granted_roots.get(permission, ()):
            if requested == root or root in requested.parents:
                return root
        raise OrchestrationError(
            f"requested path is outside the trusted user-granted roots for {permission}"
        )

    @staticmethod
    def _existing_directory(value: str, field: str) -> Path:
        path = Path(value)
        try:
            resolved = path.resolve(strict=True)
        except OSError as exc:
            raise OrchestrationError(f"{field} does not exist or cannot be resolved") from exc
        if not resolved.is_dir():
            raise OrchestrationError(f"{field} must be an existing directory")
        return resolved


def datetime_from_iso(value: str):
    from datetime import datetime
    return datetime.fromisoformat(value.replace("Z", "+00:00"))
