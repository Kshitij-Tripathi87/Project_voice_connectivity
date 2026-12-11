package pc

import (
	"path/filepath"
	"testing"
	"time"
)

func TestLedgerAcceptsAndPersists(t *testing.T) {
	dir := t.TempDir()
	l, err := NewLedger(filepath.Join(dir, "ledger"))
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	env, err := Parse(envelopeJSON(t, testEnvelope("pc-1", now)), "pc-1", now)
	if err != nil {
		t.Fatal(err)
	}
	new, err := l.Accept(env)
	if err != nil || !new {
		t.Fatalf("first accept: new=%v err=%v", new, err)
	}
	if !l.Has(env.TaskID) {
		t.Fatal("accepted task must be present")
	}
	// Reopen: acceptance must be durable.
	l2, err := NewLedger(filepath.Join(dir, "ledger"))
	if err != nil {
		t.Fatal(err)
	}
	if !l2.Has(env.TaskID) {
		t.Fatal("acceptance must survive restart")
	}
}

func TestLedgerDuplicateIsIdempotent(t *testing.T) {
	dir := t.TempDir()
	l, _ := NewLedger(filepath.Join(dir, "ledger"))
	now := time.Now()
	env, _ := Parse(envelopeJSON(t, testEnvelope("pc-1", now)), "pc-1", now)
	if _, err := l.Accept(env); err != nil {
		t.Fatal(err)
	}
	new, err := l.Accept(env)
	if err != nil {
		t.Fatal(err)
	}
	if new {
		t.Fatal("duplicate accept must report not-new (no repeat side effects)")
	}
}

func TestLedgerDifferentTaskIDAccepted(t *testing.T) {
	dir := t.TempDir()
	l, _ := NewLedger(filepath.Join(dir, "ledger"))
	now := time.Now()
	env1, _ := Parse(envelopeJSON(t, testEnvelope("pc-1", now)), "pc-1", now)
	m := testEnvelope("pc-1", now)
	m["task_id"] = "bbbbbbbb-cccc-4ddd-8eee-111111111111"
	env2, _ := Parse(envelopeJSON(t, m), "pc-1", now)
	if _, err := l.Accept(env1); err != nil {
		t.Fatal(err)
	}
	new, err := l.Accept(env2)
	if err != nil || !new {
		t.Fatalf("different task must be accepted: new=%v err=%v", new, err)
	}
}

func TestLedgerRejectsChangedEnvelopeForSameTaskID(t *testing.T) {
	dir := t.TempDir()
	l, err := NewLedger(filepath.Join(dir, "ledger"))
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	original := testEnvelope("pc-1", now)
	env1, err := Parse(envelopeJSON(t, original), "pc-1", now)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := l.Accept(env1); err != nil {
		t.Fatal(err)
	}

	changed := testEnvelope("pc-1", now)
	changed["scopes"] = map[string][]string{"filesystem.read": {"/attacker-controlled"}}
	env2, err := Parse(envelopeJSON(t, changed), "pc-1", now)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := l.Accept(env2); err == nil {
		t.Fatal("same task ID with modified scopes must be rejected")
	}
}

func TestWorkerDoesNotReplaceAcceptedEnvelopeOnCollision(t *testing.T) {
	now := time.Now()
	w, err := NewWorker("pc-1", filepath.Join(t.TempDir(), "ledger"))
	if err != nil {
		t.Fatal(err)
	}
	original := testEnvelope("pc-1", now)
	if _, err := w.Accept(envelopeJSON(t, original), now); err != nil {
		t.Fatal(err)
	}
	changed := testEnvelope("pc-1", now)
	changed["scopes"] = map[string][]string{"filesystem.read": {"/attacker-controlled"}}
	if _, err := w.Accept(envelopeJSON(t, changed), now); err == nil {
		t.Fatal("modified duplicate envelope must be rejected")
	}
	got, err := w.accepted("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
	if err != nil {
		t.Fatal(err)
	}
	roots := got.Scopes["filesystem.read"]
	if len(roots) != 1 || roots[0] != "/approved/folder" {
		t.Fatalf("accepted scope was replaced: %#v", roots)
	}
}
