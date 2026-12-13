"""Day-2 authenticated transport E2E against the real vanessa-pc server.

Covers: PC-owned grants refusal to serve without config, one-time pairing,
HMAC-authenticated accept/search/transfer with verified SHA-256, replay
rejection, over-grant envelope rejection, and CLI revocation taking effect
on the running server.
"""
from __future__ import annotations

import hashlib
import hmac
import json
import socket
import ssl
import subprocess
import time
import uuid
from pathlib import Path

import pytest

from tests.e2e.harness import PC_ID, transfer_digest

REPO = Path(__file__).resolve().parents[2]
SERVER = REPO / "pc" / "agent-core" / "bin" / "vanessa-pc.exe"
PHONE_ID = "11111111-2222-4333-8444-555555555555"


def frame_mac(token_hex: str, device_id: str, seq: int, nonce: str, ts: int, op: str, body: bytes) -> str:
    canonical = "\n".join([
        "vanessa.auth.v1", device_id, str(seq), nonce, str(ts), op,
        hashlib.sha256(body).hexdigest(),
    ])
    return hmac.new(bytes.fromhex(token_hex), canonical.encode(), hashlib.sha256).hexdigest()


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class PcServer:
    def __init__(self, tmp: Path, read_root: Path, write_root: Path):
        self.state = tmp / "state"
        self.port = free_port()
        self.config = tmp / "grants.json"
        self.config.write_text(json.dumps({
            "device_id": PC_ID,
            "tools": ["filesystem.search", "filesystem.read", "file.transfer"],
            "roots": {
                "filesystem.read": [str(read_root).replace("\\", "/")],
                "filesystem.write": [str(write_root).replace("\\", "/")],
            },
            "max_runtime_seconds": 300,
            "max_output_bytes": 1048576,
        }))
        self.proc = subprocess.Popen(
            [str(SERVER), "-config", str(self.config), "-state", str(self.state),
             "-addr", f"127.0.0.1:{self.port}"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
        self.sock: socket.socket | None = None
        self.file = None
        self.seq = 0
        self.token: str | None = None
        self._wait_ready()

    def _wait_ready(self):
        deadline = time.time() + 15
        while time.time() < deadline:
            if self.proc.poll() is not None:
                out = self.proc.stdout.read() if self.proc.stdout else ""
                raise RuntimeError(f"server exited early: {out}")
            try:
                with socket.create_connection(("127.0.0.1", self.port), timeout=1):
                    return
            except OSError:
                time.sleep(0.2)
        raise RuntimeError("server did not start listening")

    def cli(self, *args: str) -> str:
        result = subprocess.run(
            [str(SERVER), "-state", str(self.state), *args],
            capture_output=True, text=True, timeout=30,
        )
        assert result.returncode == 0, result.stdout + result.stderr
        return result.stdout

    def connect(self):
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE  # fingerprint pinning is asserted via -fingerprint in the Android flow
        raw = socket.create_connection(("127.0.0.1", self.port), timeout=10)
        self.sock = ctx.wrap_socket(raw, server_hostname="localhost")
        self.file = self.sock.makefile("r", encoding="utf-8", newline="\n")

    def send(self, frame: dict) -> dict:
        assert self.sock and self.file
        self.sock.sendall((json.dumps(frame) + "\n").encode())
        line = self.file.readline()
        assert line, "server closed connection"
        return json.loads(line)

    def pair(self, code: str) -> dict:
        resp = self.send({
            "v": 1, "device_id": PHONE_ID, "seq": 0, "nonce": "pair-1",
            "ts": int(time.time()), "op": "pair",
            "body": {"device_id": PHONE_ID, "name": "Test Phone", "code": code},
            "mac": "",
        })
        assert resp["ok"], resp
        self.token = resp["body"]["device_token"]
        return resp["body"]

    def authed(self, op: str, body: dict) -> dict:
        self.seq += 1
        body_raw = json.dumps(body, separators=(",", ":")).encode()
        ts = int(time.time())
        nonce = f"n-{self.seq}"
        mac = frame_mac(self.token, PHONE_ID, self.seq, nonce, ts, op, body_raw)
        # Embed body bytes verbatim: the MAC covers the exact wire bytes.
        frame = (
            '{"v":1,"device_id":%s,"seq":%d,"nonce":%s,"ts":%d,"op":%s,"body":%s,"mac":"%s"}'
            % (json.dumps(PHONE_ID), self.seq, json.dumps(nonce), ts, json.dumps(op),
               body_raw.decode(), mac)
        )
        assert self.sock and self.file
        self.sock.sendall((frame + "\n").encode())
        line = self.file.readline()
        assert line, "server closed connection"
        return json.loads(line)

    def close(self):
        if self.file:
            self.file.close()
        if self.sock:
            self.sock.close()
        if self.proc.poll() is None:
            self.proc.terminate()
            self.proc.wait(timeout=10)


def make_envelope(read_root: str, write_root: str, task_id: str) -> dict:
    now = int(time.time())
    from datetime import datetime, timezone
    def rfc(ts):
        return datetime.fromtimestamp(ts, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    return {
        "protocol_version": "1.0.0",
        "message_id": str(uuid.uuid4()),
        "task_id": task_id,
        "task_revision": 1,
        "idempotency_key": str(uuid.uuid4()),
        "issued_at": rfc(now),
        "expires_at": rfc(now + 3600),
        "issuer_device_id": PHONE_ID,
        "target_device_id": PC_ID,
        "allowed_tools": ["filesystem.search", "filesystem.read", "file.transfer"],
        "scopes": {"filesystem.read": [read_root], "filesystem.write": [write_root]},
        "limits": {"max_runtime_seconds": 300, "max_output_bytes": 1048576},
        "disconnect_policy": "continue_pre_authorized_bounded_steps",
        "approval_refs": [],
        "verification_plan_ref": "vp-1",
        "payload_ref": "payload-1",
    }


@pytest.fixture()
def server(tmp_path):
    if not SERVER.exists():
        pytest.skip("vanessa-pc binary not built")
    read_root = tmp_path / "read"
    write_root = tmp_path / "write"
    read_root.mkdir()
    write_root.mkdir()
    (read_root / "report.pdf").write_bytes(b"day2 transport evidence")
    srv = PcServer(tmp_path, read_root, write_root)
    srv.read_root = read_root
    srv.write_root = write_root
    try:
        yield srv
    finally:
        srv.close()


def test_server_refuses_to_serve_without_grants(tmp_path):
    if not SERVER.exists():
        pytest.skip("vanessa-pc binary not built")
    result = subprocess.run(
        [str(SERVER), "-state", str(tmp_path / "state"), "-addr", f"127.0.0.1:{free_port()}"],
        capture_output=True, text=True, timeout=15,
    )
    assert result.returncode != 0
    assert "grants are required" in (result.stdout + result.stderr)


def test_pair_search_transfer_over_authenticated_tls(server):
    server.connect()
    code_line = server.cli("-paircode")
    code = code_line.split(":")[1].split()[0]
    body = server.pair(code)
    assert len(body["device_token"]) == 64
    assert ":" in body["fingerprint"]

    task_id = str(uuid.uuid4())
    envelope = make_envelope(
        str(server.read_root).replace("\\", "/"),
        str(server.write_root).replace("\\", "/"),
        task_id,
    )
    resp = server.authed("accept", {"envelope": envelope})
    assert resp["ok"], resp
    assert resp["body"]["accepted"] is True, resp

    resp = server.authed("search", {"task_id": task_id, "pattern": "report.pdf"})
    assert resp["ok"], resp
    candidates = resp["body"]["candidates"]
    assert len(candidates) == 1
    candidate = candidates[0]
    assert candidate["sha256"] == hashlib.sha256(b"day2 transport evidence").hexdigest()

    from datetime import datetime, timezone, timedelta
    expires = (datetime.now(timezone.utc) + timedelta(minutes=5)).strftime("%Y-%m-%dT%H:%M:%SZ")
    dest = str(server.write_root / "report.pdf").replace("\\", "/")
    digest = transfer_digest(candidate["path"], dest, candidate["size"], candidate["sha256"], expires)
    resp = server.authed("transfer", {
        "task_id": task_id,
        "transfer": {
            "task_id": task_id, "source": candidate["path"], "destination": dest,
            "size": candidate["size"], "sha256": candidate["sha256"],
            "approval_digest": digest, "expires_at": expires,
        },
    })
    assert resp["ok"], resp
    result = resp["body"]["result"]
    assert result["state"] == "succeeded", result
    assert result["content_hash"] == candidate["sha256"]
    assert (server.write_root / "report.pdf").read_bytes() == b"day2 transport evidence"


def test_replay_overgrant_and_revocation_rejected(server):
    server.connect()
    code = server.cli("-paircode").split(":")[1].split()[0]
    server.pair(code)

    task_id = str(uuid.uuid4())
    envelope = make_envelope(
        str(server.read_root).replace("\\", "/"),
        str(server.write_root).replace("\\", "/"),
        task_id,
    )
    resp = server.authed("accept", {"envelope": envelope})
    assert resp["body"]["accepted"] is True

    # Replay: resend a frame with the already-consumed seq 1 (valid MAC for
    # its exact bytes, so rejection must come from the sequence check).
    body_raw = json.dumps({"task_id": task_id}, separators=(",", ":")).encode()
    ts = int(time.time())
    mac = frame_mac(server.token, PHONE_ID, 1, "n-1", ts, "has", body_raw)
    replay_raw = (
        '{"v":1,"device_id":%s,"seq":1,"nonce":"n-1","ts":%d,"op":"has","body":%s,"mac":"%s"}'
        % (json.dumps(PHONE_ID), ts, body_raw.decode(), mac)
    )
    assert server.sock and server.file
    server.sock.sendall((replay_raw + "\n").encode())
    replay = json.loads(server.file.readline())
    assert replay["ok"] is False and "replay" in replay["error"], replay

    # Over-grant: envelope root wider than the PC grant (parent of read root).
    wide = make_envelope(
        str(server.read_root.parent).replace("\\", "/"),
        str(server.write_root).replace("\\", "/"),
        str(uuid.uuid4()),
    )
    resp = server.authed("accept", {"envelope": wide})
    assert resp["ok"] and resp["body"]["accepted"] is False, resp

    # Revocation via CLI takes effect on the running server.
    server.cli("-revoke", PHONE_ID)
    resp = server.authed("has", {"task_id": task_id})
    assert resp["ok"] is False, resp
