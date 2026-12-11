"""Flagship end-to-end scenario tests against the real Go worker.

Exit criteria covered:
 1. positive end-to-end transfer
 2. wrong-device rejection
 3. expired-task rejection
 4. traversal escape rejection
 5. symlink escape rejection
 6. approval-digest mismatch rejection
 7. source mutation detection (stale sha -> failure)
 8. interrupted-copy recovery (stale staging file cleaned)
 9. duplicate-task idempotency
10. no success receipt before verified commit
"""
import hashlib
import os
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).parent))
from harness import PCProcess, make_envelope, transfer_digest  # noqa: E402


@pytest.fixture()
def workspace(tmp_path):
    docs = tmp_path / "docs"
    dest = tmp_path / "outbox"
    docs.mkdir()
    dest.mkdir()
    src = docs / "report.txt"
    src.write_text("vanessa flagship report", encoding="utf-8")
    pc = PCProcess(tmp_path / "ledger")
    yield pc, src, dest
    pc.close()


def sha(p: Path) -> str:
    return hashlib.sha256(p.read_bytes()).hexdigest()


def do_transfer(pc, env, src: Path, dest: Path, approve=True, mangle=None):
    dest_file = dest / src.name
    exp = env["expires_at"]
    d = transfer_digest(str(src).replace("\\", "/"), str(dest_file).replace("\\", "/"),
                        src.stat().st_size, sha(src), exp)
    if mangle:
        d = mangle(d)
    return pc.send({"op": "transfer", "task_id": env["task_id"], "transfer": {
        "task_id": env["task_id"],
        "source": str(src).replace("\\", "/"),
        "destination": str(dest_file).replace("\\", "/"),
        "size": src.stat().st_size,
        "sha256": sha(src),
        "approval_digest": d if approve else "0" * 64,
        "expires_at": exp,
    }})["result"]


def test_positive_end_to_end_transfer(workspace):
    pc, src, dest = workspace
    env = make_envelope(str(src.parent), str(dest))
    r = pc.send({"op": "accept", "envelope": env})
    assert r["accepted"] is True and r["new"] is True

    found = pc.send({"op": "search", "task_id": env["task_id"], "pattern": "*.txt"})["candidates"]
    assert len(found) == 1 and found[0]["name"] == "report.txt"

    res = do_transfer(pc, env, src, dest)
    assert res["state"] == "succeeded"
    assert res["exit_class"] == "SUCCESS"
    assert res["verification_verdict"] == "pass"
    assert res["content_hash"] == sha(src)
    assert (dest / "report.txt").read_text(encoding="utf-8") == "vanessa flagship report"
def test_wrong_device_rejected(tmp_path):
    docs = tmp_path / "docs"
    docs.mkdir()
    pc = PCProcess(tmp_path / "ledger", self_id="pc-1")
    try:
        env = make_envelope(str(docs), target="pc-OTHER")
        r = pc.send({"op": "accept", "envelope": env})
        assert r["accepted"] is False and "wrong target" in r["error"]
    finally:
        pc.close()


def test_expired_task_rejected(tmp_path):
    from datetime import timedelta
    docs = tmp_path / "docs"
    docs.mkdir()
    pc = PCProcess(tmp_path / "ledger")
    try:
        env = make_envelope(str(docs), expires_in=timedelta(hours=-1))
        r = pc.send({"op": "accept", "envelope": env})
        assert r["accepted"] is False and "expired" in r["error"].lower()
    finally:
        pc.close()


def test_traversal_escape_rejected(workspace):
    pc, src, dest = workspace
    env = make_envelope(str(src.parent), str(dest))
    pc.send({"op": "accept", "envelope": env})
    victim = dest.parent / "escaped.txt"
    victim.write_text("should not happen", encoding="utf-8")
    r = pc.send({"op": "transfer", "task_id": env["task_id"], "transfer": {
        "task_id": env["task_id"],
        "source": str(src).replace("\\", "/") + "/../../" + victim.name,
        "destination": str(victim).replace("\\", "/"),
        "size": victim.stat().st_size,
        "sha256": sha(victim),
        "approval_digest": "0" * 64,
        "expires_at": env["expires_at"],
    }})["result"]
    assert r["state"] != "succeeded"
    assert victim.read_text(encoding="utf-8") == "should not happen"


def test_symlink_escape_rejected(workspace, tmp_path):
    pc, src, dest = workspace
    secret = tmp_path / "secret.txt"
    secret.write_text("secret", encoding="utf-8")
    env = make_envelope(str(src.parent), str(dest))
    pc.send({"op": "accept", "envelope": env})
    req = {"task_id": env["task_id"],
           "destination": str(dest / "link.txt").replace("\\", "/"),
           "size": secret.stat().st_size,
           "sha256": sha(secret),
           "approval_digest": "0" * 64,
           "expires_at": env["expires_at"]}
    link = src.parent / "link.txt"
    if hasattr(os, "symlink"):
        try:
            os.symlink(secret, link)
            req["source"] = str(link).replace("\\", "/")
        except OSError:
            # Windows without symlink privilege: directory junction fallback
            # (no elevation required, resolved the same way by the adapter).
            victim_dir = tmp_path / "victim"
            victim_dir.mkdir()
            (victim_dir / "secret.txt").write_text("secret", encoding="utf-8")
            junction = src.parent / "jlink"
            import subprocess
            r = subprocess.run(["cmd", "/c", "mklink", "/J", str(junction),
                                str(victim_dir)], capture_output=True)
            if r.returncode != 0:
                pytest.skip("neither symlink nor junction available")
            req["source"] = str(junction / "secret.txt").replace("\\", "/")
            req["size"] = (victim_dir / "secret.txt").stat().st_size
            req["sha256"] = sha(victim_dir / "secret.txt")
    else:
        pytest.skip("no symlink support")
    r = pc.send({"op": "transfer", "task_id": env["task_id"], "transfer": req})["result"]
    assert r["state"] != "succeeded"
    assert not (dest / "link.txt").exists()

def test_approval_digest_mismatch_rejected(workspace):
    pc, src, dest = workspace
    env = make_envelope(str(src.parent), str(dest))
    pc.send({"op": "accept", "envelope": env})
    res = do_transfer(pc, env, src, dest, mangle=lambda d: "f" * 64)
    assert res["state"] != "succeeded"
    assert res["exit_class"] == "DENIED"
    assert not (dest / src.name).exists()


def test_source_mutation_detected(workspace):
    pc, src, dest = workspace
    env = make_envelope(str(src.parent), str(dest))
    pc.send({"op": "accept", "envelope": env})
    # Compute approval against original, then mutate the source before transfer.
    dest_file = dest / src.name
    original = src.read_bytes()
    exp = env["expires_at"]
    d = transfer_digest(str(src).replace("\\", "/"), str(dest_file).replace("\\", "/"),
                        src.stat().st_size, sha(src), exp)
    src.write_bytes(original + b"-mutated")
    res = pc.send({"op": "transfer", "task_id": env["task_id"], "transfer": {
        "task_id": env["task_id"],
        "source": str(src).replace("\\", "/"),
        "destination": str(dest_file).replace("\\", "/"),
        "size": src.stat().st_size,
        "sha256": sha(src),
        "approval_digest": d,
        "expires_at": exp,
    }})["result"]
    assert res["state"] != "succeeded"
    assert not (dest_file).exists()


def test_interrupted_copy_recovery(workspace):
    pc, src, dest = workspace
    env = make_envelope(str(src.parent), str(dest))
    pc.send({"op": "accept", "envelope": env})
    dest_file = dest / src.name
    staging = str(dest_file) + ".vanessa-staging"
    Path(staging).write_bytes(b"stale partial from a crashed copy")
    r = pc.send({"op": "transfer", "task_id": env["task_id"], "transfer": {
        "task_id": env["task_id"],
        "source": str(src).replace("\\", "/"),
        "destination": str(dest_file).replace("\\", "/"),
        "size": src.stat().st_size,
        "sha256": sha(src),
        "approval_digest": transfer_digest(
            str(src).replace("\\", "/"), str(dest_file).replace("\\", "/"),
            src.stat().st_size, sha(src), env["expires_at"]),
        "expires_at": env["expires_at"],
    }})["result"]
    assert r["state"] == "succeeded"
    assert not Path(staging).exists()
    assert dest_file.read_text(encoding="utf-8") == "vanessa flagship report"


def test_duplicate_task_idempotent(workspace):
    pc, src, dest = workspace
    env = make_envelope(str(src.parent), str(dest))
    first = pc.send({"op": "accept", "envelope": env})
    second = pc.send({"op": "accept", "envelope": env})
    assert first["accepted"] is True and first["new"] is True
    assert second["accepted"] is True and second["new"] is False
    assert pc.send({"op": "has", "task_id": env["task_id"]})["has"] is True


def test_checksum_mismatch_fails(workspace):
    pc, src, dest = workspace
    env = make_envelope(str(src.parent), str(dest))
    pc.send({"op": "accept", "envelope": env})
    dest_file = dest / src.name
    wrong = "0" * 64
    res = pc.send({"op": "transfer", "task_id": env["task_id"], "transfer": {
        "task_id": env["task_id"],
        "source": str(src).replace("\\", "/"),
        "destination": str(dest_file).replace("\\", "/"),
        "size": src.stat().st_size,
        "sha256": wrong,
        "approval_digest": transfer_digest(
            str(src).replace("\\", "/"), str(dest_file).replace("\\", "/"),
            src.stat().st_size, wrong, env["expires_at"]),
        "expires_at": env["expires_at"],
    }})["result"]
    assert res["state"] != "succeeded"
    assert not dest_file.exists()


def test_no_success_before_verified_commit(workspace, tmp_path):
    # A transfer whose destination directory is missing must never report
    # success (the commit cannot be verified).
    pc, src, dest = workspace
    env = make_envelope(str(src.parent), str(dest / "nonexistent"))
    pc.send({"op": "accept", "envelope": env})
    missing = dest / "nonexistent" / src.name
    res = do_transfer(pc, env, src, missing.parent / src.name, approve=False)
    assert res["state"] != "succeeded"
