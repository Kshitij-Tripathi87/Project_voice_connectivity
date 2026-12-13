package pc

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func testGrants(t *testing.T, readRoot, writeRoot string) *Grants {
	t.Helper()
	g := &Grants{
		DeviceID:          "pc-1",
		Tools:             []string{"filesystem.search", "filesystem.read", "file.transfer"},
		Roots:             map[string][]string{"filesystem.read": {readRoot}, "filesystem.write": {writeRoot}},
		MaxRuntimeSeconds: 300,
		MaxOutputBytes:    1048576,
	}
	if err := g.validate(); err != nil {
		t.Fatal(err)
	}
	return g
}

func grantsWorker(t *testing.T, readRoot, writeRoot string) *Worker {
	t.Helper()
	w, err := NewWorkerWithGrants("pc-1", filepath.Join(t.TempDir(), "ledger"), testGrants(t, readRoot, writeRoot))
	if err != nil {
		t.Fatal(err)
	}
	return w
}

func TestEnvelopeWithinGrantsAccepted(t *testing.T) {
	read := filepath.ToSlash(t.TempDir())
	write := filepath.ToSlash(t.TempDir())
	w := grantsWorker(t, read, write)
	now := time.Now()
	m := testEnvelope("pc-1", now)
	m["scopes"] = map[string][]string{"filesystem.read": {read}, "filesystem.write": {write}}
	m["allowed_tools"] = []string{"filesystem.search", "file.transfer"}
	if _, err := w.Accept(envelopeJSON(t, m), now); err != nil {
		t.Fatalf("within-grants envelope must be accepted: %v", err)
	}
}

func TestEnvelopeRootWiderThanGrantRejected(t *testing.T) {
	root := t.TempDir()
	granted := filepath.Join(root, "docs")
	if err := os.Mkdir(granted, 0o755); err != nil {
		t.Fatal(err)
	}
	w := grantsWorker(t, filepath.ToSlash(granted), filepath.ToSlash(t.TempDir()))
	now := time.Now()
	m := testEnvelope("pc-1", now)
	// Envelope asks for the parent of the granted root: self-widening.
	m["scopes"] = map[string][]string{"filesystem.read": {filepath.ToSlash(root)}}
	if _, err := w.Accept(envelopeJSON(t, m), now); err == nil {
		t.Fatal("envelope root wider than PC grant must be rejected")
	}
}

func TestEnvelopeUngrantedToolRejected(t *testing.T) {
	w := grantsWorker(t, filepath.ToSlash(t.TempDir()), filepath.ToSlash(t.TempDir()))
	now := time.Now()
	m := testEnvelope("pc-1", now)
	m["allowed_tools"] = []string{"filesystem.search", "shell.exec"}
	if _, err := w.Accept(envelopeJSON(t, m), now); err == nil {
		t.Fatal("envelope requesting an ungranted tool must be rejected")
	}
}

func TestEnvelopeLimitsAboveCapsRejected(t *testing.T) {
	w := grantsWorker(t, filepath.ToSlash(t.TempDir()), filepath.ToSlash(t.TempDir()))
	now := time.Now()
	m := testEnvelope("pc-1", now)
	m["limits"] = map[string]int{"max_runtime_seconds": 99999, "max_output_bytes": 1048576}
	if _, err := w.Accept(envelopeJSON(t, m), now); err == nil {
		t.Fatal("envelope limits above PC caps must be rejected")
	}
}

func TestEnvelopeSiblingPrefixEscapeRejected(t *testing.T) {
	root := t.TempDir()
	granted := filepath.Join(root, "docs")
	sibling := filepath.Join(root, "docs-evil")
	for _, d := range []string{granted, sibling} {
		if err := os.Mkdir(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	w := grantsWorker(t, filepath.ToSlash(granted), filepath.ToSlash(t.TempDir()))
	now := time.Now()
	m := testEnvelope("pc-1", now)
	m["scopes"] = map[string][]string{"filesystem.read": {filepath.ToSlash(sibling)}}
	if _, err := w.Accept(envelopeJSON(t, m), now); err == nil {
		t.Fatal("sibling-prefix root must not satisfy a grant")
	}
}

func TestLoadGrantsRejectsMissingDirectory(t *testing.T) {
	path := filepath.Join(t.TempDir(), "grants.json")
	content := `{"device_id":"pc-1","tools":["filesystem.search"],"roots":{"filesystem.read":["` +
		strings.ReplaceAll(filepath.Join(t.TempDir(), "nope"), "\\", "/") +
		`"]},"max_runtime_seconds":300,"max_output_bytes":1024}`
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadGrants(path); err == nil {
		t.Fatal("grant root that does not exist must be rejected at load")
	}
}
