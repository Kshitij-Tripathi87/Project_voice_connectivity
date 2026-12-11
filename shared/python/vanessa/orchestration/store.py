"""Durable local task journal for the phone-side orchestrator.

SQLite is used by the Python integration driver. The Android production
implementation must provide the same transaction semantics using an encrypted
application database backed by Android Keystore; this file is not that adapter.
"""
from __future__ import annotations

import json
import sqlite3
import threading
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterator, Sequence

from .models import ApprovalChallenge, TaskState, canonical_json, iso_utc, utc_now


class StoreConflict(RuntimeError):
    """A compare-and-set state transition was stale or invalid."""


class TaskStore:
    """Append-audited task state with one-time approval consumption."""

    def __init__(self, database: str | Path):
        self.path = str(database)
        self._lock = threading.RLock()
        self._db = sqlite3.connect(self.path, timeout=10, isolation_level=None, check_same_thread=False)
        self._db.row_factory = sqlite3.Row
        self._db.execute("PRAGMA foreign_keys=ON")
        self._db.execute("PRAGMA synchronous=FULL")
        if self.path != ":memory:":
            self._db.execute("PRAGMA journal_mode=WAL")
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS tasks (
                task_id TEXT PRIMARY KEY,
                state TEXT NOT NULL,
                plan_json TEXT NOT NULL,
                envelope_json TEXT NOT NULL,
                candidates_json TEXT NOT NULL DEFAULT '[]',
                selected_candidate_id TEXT,
                challenge_json TEXT,
                result_json TEXT,
                last_error TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                version INTEGER NOT NULL DEFAULT 1
            );
            CREATE TABLE IF NOT EXISTS approvals (
                challenge_id TEXT PRIMARY KEY,
                task_id TEXT NOT NULL REFERENCES tasks(task_id),
                transfer_digest TEXT NOT NULL,
                policy_digest TEXT NOT NULL,
                expires_at TEXT NOT NULL,
                status TEXT NOT NULL CHECK(status IN ('pending','approved','consumed','expired','revoked')),
                method TEXT,
                assertion_id TEXT,
                approved_at TEXT
            );
            CREATE TABLE IF NOT EXISTS task_events (
                event_id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id TEXT NOT NULL REFERENCES tasks(task_id),
                from_state TEXT,
                to_state TEXT NOT NULL,
                event_type TEXT NOT NULL,
                event_json TEXT NOT NULL,
                occurred_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_task_events_task
                ON task_events(task_id, event_id);
            """
        )
        self.recover_after_restart()

    @contextmanager
    def _transaction(self) -> Iterator[sqlite3.Connection]:
        with self._lock:
            self._db.execute("BEGIN IMMEDIATE")
            try:
                yield self._db
                self._db.execute("COMMIT")
            except Exception:
                self._db.execute("ROLLBACK")
                raise

    def close(self) -> None:
        with self._lock:
            self._db.close()

    def create_task(self, task_id: str, plan: dict[str, Any], envelope: dict[str, Any],
                    state: TaskState = TaskState.PLANNED, reason: str | None = None) -> None:
        now = iso_utc(utc_now())
        with self._transaction() as db:
            db.execute(
                """INSERT INTO tasks(task_id,state,plan_json,envelope_json,created_at,updated_at,last_error)
                   VALUES(?,?,?,?,?,?,?)""",
                (task_id, state.value, canonical_json(plan), canonical_json(envelope), now, now, reason),
            )
            self._event(db, task_id, None, state.value, "task_created", {"reason": reason})

    def get_task(self, task_id: str) -> dict[str, Any]:
        with self._lock:
            row = self._db.execute("SELECT * FROM tasks WHERE task_id=?", (task_id,)).fetchone()
        if row is None:
            raise KeyError(f"unknown task {task_id}")
        result = dict(row)
        for key in ("plan_json", "envelope_json", "candidates_json", "challenge_json", "result_json"):
            source = result.pop(key)
            target = key.removesuffix("_json")
            result[target] = json.loads(source) if source is not None else None
        return result

    def transition(self, task_id: str, expected: Sequence[TaskState], new: TaskState,
                   event_type: str, event: dict[str, Any] | None = None,
                   **updates: Any) -> None:
        allowed_columns = {
            "candidates_json", "selected_candidate_id", "challenge_json",
            "result_json", "last_error",
        }
        if set(updates) - allowed_columns:
            raise ValueError("unsupported task update field")
        expected_values = tuple(x.value for x in expected)
        if not expected_values:
            raise ValueError("expected state set cannot be empty")
        with self._transaction() as db:
            row = db.execute("SELECT state FROM tasks WHERE task_id=?", (task_id,)).fetchone()
            if row is None:
                raise KeyError(f"unknown task {task_id}")
            old = row["state"]
            if old not in expected_values:
                raise StoreConflict(f"task {task_id} is {old}, expected {expected_values}")
            if not self._transition_allowed(TaskState(old), new):
                raise StoreConflict(f"illegal task transition {old} -> {new.value}")
            assignments = ["state=?", "updated_at=?", "version=version+1"]
            values: list[Any] = [new.value, iso_utc(utc_now())]
            for key, value in updates.items():
                assignments.append(f"{key}=?")
                values.append(value)
            values.append(task_id)
            db.execute(f"UPDATE tasks SET {','.join(assignments)} WHERE task_id=?", values)
            self._event(db, task_id, old, new.value, event_type, event or {})

    def create_challenge(self, challenge: ApprovalChallenge) -> None:
        now = iso_utc(utc_now())
        with self._transaction() as db:
            row = db.execute("SELECT state FROM tasks WHERE task_id=?", (challenge.task_id,)).fetchone()
            if row is None:
                raise KeyError(challenge.task_id)
            if row["state"] != TaskState.CANDIDATES_READY.value:
                raise StoreConflict("a transfer challenge requires candidates_ready")
            db.execute(
                """INSERT INTO approvals(challenge_id,task_id,transfer_digest,policy_digest,
                   expires_at,status) VALUES(?,?,?,?,?,'pending')""",
                (challenge.challenge_id, challenge.task_id, challenge.transfer_digest,
                 challenge.policy_digest, challenge.expires_at),
            )
            db.execute(
                """UPDATE tasks SET state=?,challenge_json=?,selected_candidate_id=?,
                   updated_at=?,version=version+1 WHERE task_id=?""",
                (TaskState.AWAITING_APPROVAL.value, canonical_json(challenge.model_dump()),
                 challenge.candidate_id, now, challenge.task_id),
            )
            self._event(
                db, challenge.task_id, TaskState.CANDIDATES_READY.value,
                TaskState.AWAITING_APPROVAL.value, "approval_challenge_created",
                {"challenge_id": challenge.challenge_id, "transfer_digest": challenge.transfer_digest},
            )

    def approve_challenge(self, task_id: str, challenge_id: str, transfer_digest: str,
                          policy_digest: str, method: str, assertion_id: str) -> None:
        now_dt = utc_now()
        now = iso_utc(now_dt)
        expired = False
        with self._transaction() as db:
            task = db.execute("SELECT state FROM tasks WHERE task_id=?", (task_id,)).fetchone()
            if task is None:
                raise KeyError(task_id)
            if task["state"] != TaskState.AWAITING_APPROVAL.value:
                raise StoreConflict("task is not awaiting approval")
            row = db.execute("SELECT * FROM approvals WHERE challenge_id=? AND task_id=?",
                             (challenge_id, task_id)).fetchone()
            if row is None or row["status"] != "pending":
                raise StoreConflict("approval challenge is missing or no longer pending")
            if row["transfer_digest"] != transfer_digest or row["policy_digest"] != policy_digest:
                raise StoreConflict("approval digest mismatch")
            expiry = datetime.fromisoformat(row["expires_at"].replace("Z", "+00:00"))
            if now_dt >= expiry:
                db.execute("UPDATE approvals SET status='expired' WHERE challenge_id=?", (challenge_id,))
                db.execute("UPDATE tasks SET state=?,updated_at=?,version=version+1 WHERE task_id=?",
                           (TaskState.EXPIRED.value, now, task_id))
                self._event(db, task_id, TaskState.AWAITING_APPROVAL.value,
                            TaskState.EXPIRED.value, "approval_expired", {"challenge_id": challenge_id})
                expired = True
            else:
                db.execute(
                    """UPDATE approvals SET status='approved',method=?,assertion_id=?,approved_at=?
                       WHERE challenge_id=? AND status='pending'""",
                    (method, assertion_id, now, challenge_id),
                )
                db.execute(
                    "UPDATE tasks SET state=?,updated_at=?,version=version+1 WHERE task_id=?",
                    (TaskState.APPROVED.value, now, task_id),
                )
                self._event(db, task_id, TaskState.AWAITING_APPROVAL.value,
                            TaskState.APPROVED.value, "user_approved", {
                                "challenge_id": challenge_id, "method": method,
                            })
        if expired:
            raise StoreConflict("approval challenge expired")

    def claim_transfer_dispatch(self, task_id: str, challenge_id: str,
                                transfer_digest: str, policy_digest: str) -> dict[str, Any]:
        """Atomically consume approval and claim the only dispatch attempt."""
        now_dt = utc_now()
        expired = False
        challenge: dict[str, Any] | None = None
        with self._transaction() as db:
            task = db.execute("SELECT state,challenge_json FROM tasks WHERE task_id=?", (task_id,)).fetchone()
            if task is None:
                raise KeyError(task_id)
            if task["state"] != TaskState.APPROVED.value:
                raise StoreConflict("task is not approved or dispatch was already claimed")
            row = db.execute("SELECT * FROM approvals WHERE challenge_id=? AND task_id=?",
                             (challenge_id, task_id)).fetchone()
            if row is None or row["status"] != "approved":
                raise StoreConflict("approval is missing, consumed, or revoked")
            if row["transfer_digest"] != transfer_digest or row["policy_digest"] != policy_digest:
                raise StoreConflict("approval no longer matches the action")
            expiry = datetime.fromisoformat(row["expires_at"].replace("Z", "+00:00"))
            if now_dt >= expiry:
                db.execute("UPDATE approvals SET status='expired' WHERE challenge_id=?", (challenge_id,))
                db.execute("UPDATE tasks SET state=?,updated_at=?,version=version+1 WHERE task_id=?",
                           (TaskState.EXPIRED.value, iso_utc(now_dt), task_id))
                self._event(db, task_id, TaskState.APPROVED.value, TaskState.EXPIRED.value,
                            "approval_expired_before_dispatch", {"challenge_id": challenge_id})
                expired = True
            else:
                db.execute("UPDATE approvals SET status='consumed' WHERE challenge_id=? AND status='approved'",
                           (challenge_id,))
                db.execute(
                    "UPDATE tasks SET state=?,updated_at=?,version=version+1 WHERE task_id=?",
                    (TaskState.TRANSFER_DISPATCHING.value, iso_utc(now_dt), task_id),
                )
                self._event(db, task_id, TaskState.APPROVED.value,
                            TaskState.TRANSFER_DISPATCHING.value, "approval_consumed_dispatch_claimed",
                            {"challenge_id": challenge_id})
                challenge = json.loads(task["challenge_json"])
        if expired:
            raise StoreConflict("approval expired before dispatch")
        assert challenge is not None
        return challenge

    def record_transfer_result(self, task_id: str, new_state: TaskState,
                               result: dict[str, Any] | None, error: str | None = None) -> None:
        if new_state not in {TaskState.SUCCEEDED, TaskState.FAILED, TaskState.OUTCOME_UNKNOWN}:
            raise ValueError("invalid transfer terminal state")
        payload = canonical_json(result) if result is not None else None
        self.transition(
            task_id, [TaskState.TRANSFER_DISPATCHING], new_state, "transfer_result",
            {"error": error, "result_state": result.get("state") if result else None},
            result_json=payload, last_error=error,
        )

    def recover_after_restart(self) -> None:
        """Never replay a transfer whose remote outcome may already have occurred."""
        with self._transaction() as db:
            rows = db.execute(
                "SELECT task_id,state FROM tasks WHERE state IN (?,?)",
                (TaskState.SEARCH_DISPATCHING.value, TaskState.TRANSFER_DISPATCHING.value),
            ).fetchall()
            for row in rows:
                task_id, old = row["task_id"], row["state"]
                new = (TaskState.PLANNED if old == TaskState.SEARCH_DISPATCHING.value
                       else TaskState.OUTCOME_UNKNOWN)
                db.execute(
                    "UPDATE tasks SET state=?,updated_at=?,version=version+1,last_error=? WHERE task_id=?",
                    (new.value, iso_utc(utc_now()),
                     "Recovered after restart; remote transfer was not replayed." if new == TaskState.OUTCOME_UNKNOWN else None,
                     task_id),
                )
                self._event(db, task_id, old, new.value, "restart_recovery", {
                    "automatic_retry": new == TaskState.PLANNED,
                })

    @staticmethod
    def _transition_allowed(old: TaskState, new: TaskState) -> bool:
        transitions = {
            TaskState.PLANNED: {TaskState.SEARCH_DISPATCHING, TaskState.BLOCKED, TaskState.FAILED},
            TaskState.SEARCH_DISPATCHING: {TaskState.CANDIDATES_READY, TaskState.PLANNED, TaskState.FAILED},
            TaskState.CANDIDATES_READY: {TaskState.AWAITING_APPROVAL, TaskState.BLOCKED, TaskState.FAILED},
            TaskState.AWAITING_APPROVAL: {TaskState.APPROVED, TaskState.EXPIRED, TaskState.BLOCKED},
            TaskState.APPROVED: {TaskState.TRANSFER_DISPATCHING, TaskState.EXPIRED},
            TaskState.TRANSFER_DISPATCHING: {TaskState.SUCCEEDED, TaskState.FAILED, TaskState.OUTCOME_UNKNOWN},
        }
        return new in transitions.get(old, set())

    @staticmethod
    def _event(db: sqlite3.Connection, task_id: str, old: str | None, new: str,
               event_type: str, event: dict[str, Any]) -> None:
        db.execute(
            """INSERT INTO task_events(task_id,from_state,to_state,event_type,event_json,occurred_at)
               VALUES(?,?,?,?,?,?)""",
            (task_id, old, new, event_type, canonical_json(event), iso_utc(utc_now())),
        )

    def events(self, task_id: str) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._db.execute(
                "SELECT * FROM task_events WHERE task_id=? ORDER BY event_id", (task_id,)
            ).fetchall()
        return [dict(row) | {"event": json.loads(row["event_json"])} for row in rows]
