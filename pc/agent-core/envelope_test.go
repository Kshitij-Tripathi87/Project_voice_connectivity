package pc

import (
	"testing"
	"time"
)

func testEnvelope(self string, now time.Time) map[string]any {
	return map[string]any{
		"protocol_version":  "1.0.0",
		"message_id":        "11111111-2222-4333-8444-555555555555",
		"task_id":           "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
		"task_revision":     1,
		"idempotency_key":   "key-1",
		"issued_at":         now.Add(-time.Minute).Format(time.RFC3339),
		"expires_at":        now.Add(time.Hour).Format(time.RFC3339),
		"issuer_device_id":  "99999999-8888-4777-8666-555555555555",
		"target_device_id":  self,
		"allowed_tools":     []string{"filesystem.search", "filesystem.read"},
		"scopes":            map[string][]string{"filesystem.read": {"/approved/folder"}},
		"limits":            map[string]int{"max_runtime_seconds": 300, "max_output_bytes": 1048576},
		"disconnect_policy": "continue_pre_authorized_bounded_steps",
		"approval_refs":     []string{},
		"verification_plan_ref": "vp-1",
		"payload_ref":       "payload-1",
	}
}

func envelopeJSON(t *testing.T, m map[string]any) []byte {
	t.Helper()
	b, err := jsonMarshal(m)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestParseValidEnvelope(t *testing.T) {
	now := time.Now()
	env, err := Parse(envelopeJSON(t, testEnvelope("pc-1", now)), "pc-1", now)
	if err != nil {
		t.Fatalf("expected valid, got %v", err)
	}
	if env.TaskID != "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee" {
		t.Fatalf("unexpected task id %q", env.TaskID)
	}
}

func TestWrongTargetDeviceRejected(t *testing.T) {
	now := time.Now()
	_, err := Parse(envelopeJSON(t, testEnvelope("pc-1", now)), "pc-OTHER", now)
	if err == nil {
		t.Fatal("expected wrong-target rejection")
	}
}

func TestExpiredTaskRejected(t *testing.T) {
	now := time.Now()
	_, err := Parse(envelopeJSON(t, testEnvelope("pc-1", now.Add(-2*time.Hour))), "pc-1", now)
	if err == nil {
		t.Fatal("expected expiry rejection")
	}
}

func TestUnknownFieldRejected(t *testing.T) {
	now := time.Now()
	m := testEnvelope("pc-1", now)
	m["credential"] = "injected"
	if _, err := Parse(envelopeJSON(t, m), "pc-1", now); err == nil {
		t.Fatal("expected unknown-field rejection (fail closed)")
	}
}

func TestNegativeRevisionRejected(t *testing.T) {
	now := time.Now()
	m := testEnvelope("pc-1", now)
	m["task_revision"] = -1
	if _, err := Parse(envelopeJSON(t, m), "pc-1", now); err == nil {
		t.Fatal("expected negative revision rejection")
	}
}
