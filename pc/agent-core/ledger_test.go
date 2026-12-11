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
