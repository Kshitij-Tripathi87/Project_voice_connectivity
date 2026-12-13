package pc

import (
	"bufio"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestFrameMACGolden(t *testing.T) {
	key, _ := hex.DecodeString("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff")
	body := []byte(`{"task_id":"task-1","pattern":"report.pdf"}`)
	sum := sha256.Sum256(body)
	if got := hex.EncodeToString(sum[:]); got != "6f1600a2c7ffbf62f4d043334d2376ee927f638106b693e67d811b4c98ec683d" {
		t.Fatalf("body hash golden mismatch: %s", got)
	}
	mac := FrameMAC(key, "phone-1", 7, "nonce-abc", 1767225600, "search", body)
	if mac != "43f581404429bc7b6a73d653783070b265d94cef8fad51c86411a294db45effd" {
		t.Fatalf("MAC golden mismatch: %s", mac)
	}
}

type testClient struct {
	t    *testing.T
	conn net.Conn
	r    *bufio.Reader
}

func dialTestServer(t *testing.T, addr string) *testClient {
	t.Helper()
	conn, err := tls.Dial("tcp", addr, &tls.Config{InsecureSkipVerify: true}) // test seam: fingerprint asserted separately
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	return &testClient{t: t, conn: conn, r: bufio.NewReader(conn)}
}

func (c *testClient) send(frame map[string]any) Response {
	c.t.Helper()
	raw, err := json.Marshal(frame)
	if err != nil {
		c.t.Fatal(err)
	}
	if _, err := c.conn.Write(append(raw, '\n')); err != nil {
		c.t.Fatal(err)
	}
	line, err := c.r.ReadBytes('\n')
	if err != nil {
		c.t.Fatal(err)
	}
	var resp Response
	if err := json.Unmarshal(line, &resp); err != nil {
		c.t.Fatalf("bad response %q: %v", line, err)
	}
	return resp
}

func authedFrame(deviceID string, seq int64, op string, body []byte, tokenHex string) map[string]any {
	key, _ := hex.DecodeString(tokenHex)
	ts := time.Now().Unix()
	nonce := fmt.Sprintf("nonce-%d", seq)
	mac := FrameMAC(key, deviceID, seq, nonce, ts, op, body)
	return map[string]any{
		"v": 1, "device_id": deviceID, "seq": seq, "nonce": nonce,
		"ts": ts, "op": op, "body": json.RawMessage(body), "mac": mac,
	}
}

func TestTransportPairAuthenticateTransferFlow(t *testing.T) {
	now := time.Now()
	readRoot := t.TempDir()
	writeRoot := t.TempDir()
	if err := os.WriteFile(filepath.Join(readRoot, "report.pdf"), []byte("hello vanessa"), 0o600); err != nil {
		t.Fatal(err)
	}
	stateDir := filepath.Join(t.TempDir(), "state")
	worker := grantsWorker(t, filepath.ToSlash(readRoot), filepath.ToSlash(writeRoot))
	store, err := OpenDeviceStore(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	tlsConfig, fingerprint, err := LoadOrCreateTLSConfig(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(fingerprint, ":") {
		t.Fatalf("fingerprint should be colon-separated, got %q", fingerprint)
	}
	server := NewServer(worker, store, fingerprint)
	ln, err := tls.Listen("tcp", "127.0.0.1:0", tlsConfig)
	if err != nil {
		t.Fatal(err)
	}
	go func() { _ = server.ServeListener(ln) }()
	defer ln.Close()
	addr := ln.Addr().String()
	client := dialTestServer(t, addr)

	// Pairing: wrong code rejected, correct code one-time.
	code, err := store.StartPairing(now)
	if err != nil {
		t.Fatal(err)
	}
	resp := client.send(map[string]any{
		"v": 1, "device_id": "phone-1", "seq": 0, "nonce": "p1", "ts": now.Unix(), "op": "pair",
		"body": mustJSON(map[string]string{"device_id": "phone-1", "name": "Pixel", "code": "000000-x"}),
	})
	if resp.OK && code != "000000-x" {
		t.Fatal("wrong pairing code must be rejected")
	}
	pairBody, _ := json.Marshal(map[string]any{"device_id": "phone-1", "name": "Pixel", "code": code})
	var pairFrame = map[string]any{
		"v": 1, "device_id": "phone-1", "seq": 0, "nonce": "p2", "ts": now.Unix(), "op": "pair",
		"body": json.RawMessage(pairBody),
	}
	resp = client.send(pairFrame)
	if !resp.OK {
		t.Fatalf("pairing must succeed: %v", resp.Error)
	}
	var pairResp struct {
		DeviceToken string `json:"device_token"`
		Fingerprint string `json:"fingerprint"`
	}
	if err := json.Unmarshal(resp.Body, &pairResp); err != nil {
		t.Fatal(err)
	}
	if len(pairResp.DeviceToken) != 64 || pairResp.Fingerprint != fingerprint {
		t.Fatalf("unexpected pair response %+v", pairResp)
	}
	token := pairResp.DeviceToken

	// Accept an envelope inside PC grants.
	envMap := testEnvelope("pc-1", now)
	envMap["scopes"] = map[string][]string{
		"filesystem.read":  {filepath.ToSlash(readRoot)},
		"filesystem.write": {filepath.ToSlash(writeRoot)},
	}
	envMap["allowed_tools"] = []string{"filesystem.search", "filesystem.read", "file.transfer"}
	envMap["issuer_device_id"] = "phone-1"
	envBytes := envelopeJSON(t, envMap)
	acceptBody, _ := json.Marshal(map[string]any{"envelope": json.RawMessage(envBytes)})
	frame := authedFrame("phone-1", 1, "accept", acceptBody, token)
	resp = client.send(frame)
	if !resp.OK {
		t.Fatalf("accept frame failed: %v", resp.Error)
	}
	var acceptResp struct {
		Accepted bool `json:"accepted"`
	}
	_ = json.Unmarshal(resp.Body, &acceptResp)
	if !acceptResp.Accepted {
		t.Fatalf("envelope within grants must be accepted, body=%s", resp.Body)
	}

	// Replay of the identical frame must be rejected.
	resp = client.send(frame)
	if resp.OK {
		t.Fatal("replayed frame (same seq) must be rejected")
	}

	// Search finds the real file.
	taskID := envMap["task_id"].(string)
	searchBody, _ := json.Marshal(map[string]any{"task_id": taskID, "pattern": "report.pdf"})
	resp = client.send(authedFrame("phone-1", 2, "search", searchBody, token))
	if !resp.OK {
		t.Fatalf("search failed: %v", resp.Error)
	}
	var searchResp struct {
		Candidates []Candidate `json:"candidates"`
	}
	if err := json.Unmarshal(resp.Body, &searchResp); err != nil {
		t.Fatal(err)
	}
	if len(searchResp.Candidates) != 1 || searchResp.Candidates[0].Name != "report.pdf" {
		t.Fatalf("expected report.pdf candidate, got %+v", searchResp.Candidates)
	}
	candidate := searchResp.Candidates[0]

	// Tampered MAC rejected.
	bad := authedFrame("phone-1", 3, "search", searchBody, token)
	bad["mac"] = strings.Repeat("0", 64)
	resp = client.send(bad)
	if resp.OK {
		t.Fatal("frame with wrong MAC must be rejected")
	}

	// Over-grant envelope: root wider than PC grant rejected by worker grants.
	wideEnv := testEnvelope("pc-1", now)
	wideEnv["task_id"] = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff"
	wideEnv["scopes"] = map[string][]string{"filesystem.read": {filepath.ToSlash(filepath.Dir(readRoot))}}
	wideEnv["issuer_device_id"] = "phone-1"
	wideBytes := envelopeJSON(t, wideEnv)
	wideBody, _ := json.Marshal(map[string]any{"envelope": json.RawMessage(wideBytes)})
	resp = client.send(authedFrame("phone-1", 3, "accept", wideBody, token))
	if !resp.OK {
		t.Fatalf("over-grant accept frame should reach worker: %v", resp.Error)
	}
	acceptResp.Accepted = true
	_ = json.Unmarshal(resp.Body, &acceptResp)
	if acceptResp.Accepted {
		t.Fatal("envelope wider than PC grants must be rejected by the worker")
	}

	// Real verified transfer over the authenticated channel.
	expiresAt := now.Add(5 * time.Minute).UTC().Format(time.RFC3339)
	source := candidate.Path
	dest := filepath.ToSlash(filepath.Join(writeRoot, "report.pdf"))
	digest := TransferDigest("file.transfer", "1.0.0", source, dest, candidate.Size, candidate.SHA256, expiresAt)
	transferReq := TransferRequest{
		TaskID: taskID, Source: source, Destination: dest,
		Size: candidate.Size, SHA256: candidate.SHA256,
		ApprovalDigest: digest, ExpiresAt: expiresAt,
	}
	transferBody, _ := json.Marshal(map[string]any{"task_id": taskID, "transfer": transferReq})
	resp = client.send(authedFrame("phone-1", 4, "transfer", transferBody, token))
	if !resp.OK {
		t.Fatalf("transfer frame failed: %v", resp.Error)
	}
	var transferResp struct {
		Result ResultEnvelope `json:"result"`
	}
	if err := json.Unmarshal(resp.Body, &transferResp); err != nil {
		t.Fatal(err)
	}
	if transferResp.Result.State != "succeeded" || transferResp.Result.ContentHash != candidate.SHA256 {
		t.Fatalf("transfer must succeed with matching hash, got %+v", transferResp.Result)
	}
	if data, err := os.ReadFile(filepath.Join(writeRoot, "report.pdf")); err != nil || string(data) != "hello vanessa" {
		t.Fatalf("transferred file content wrong: %q err=%v", data, err)
	}

	// Revocation cuts the device off immediately.
	if err := store.Revoke("phone-1"); err != nil {
		t.Fatal(err)
	}
	resp = client.send(authedFrame("phone-1", 5, "has", mustJSON(map[string]string{"task_id": taskID}), token))
	if resp.OK {
		t.Fatal("revoked device frames must be rejected")
	}
}
