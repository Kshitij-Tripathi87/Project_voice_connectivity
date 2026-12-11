// Task envelope validation for the PC companion
// (spec: task_envelope.schema.json, ARC-VAN-001 section 4.2).
//
// The PC independently validates every delegated task before execution:
// identity, protocol version, expiry, scopes, limits and disconnect policy.
// Validation fails closed.
package pc

import (
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

// TaskEnvelope is the canonical phone-to-PC task envelope.
type TaskEnvelope struct {
	ProtocolVersion   string            `json:"protocol_version"`
	MessageID         string            `json:"message_id"`
	TaskID            string            `json:"task_id"`
	TaskRevision      int               `json:"task_revision"`
	IdempotencyKey    string            `json:"idempotency_key"`
	IssuedAt          time.Time         `json:"issued_at"`
	ExpiresAt         time.Time         `json:"expires_at"`
	IssuerDeviceID    string            `json:"issuer_device_id"`
	TargetDeviceID    string            `json:"target_device_id"`
	AllowedTools      []string          `json:"allowed_tools"`
	Scopes            map[string][]string `json:"scopes"`
	Limits            Limits            `json:"limits"`
	DisconnectPolicy  string            `json:"disconnect_policy"`
	ApprovalRefs      []string          `json:"approval_refs"`
	VerificationPlanRef string          `json:"verification_plan_ref"`
	PayloadRef        string            `json:"payload_ref"`
}

// Limits bounds execution resources.
type Limits struct {
	MaxRuntimeSeconds int `json:"max_runtime_seconds"`
	MaxOutputBytes    int `json:"max_output_bytes"`
}

// Validate checks the envelope against this PC's identity and the protocol
// rules. now is injected for testability. Security-relevant unknown fields are
// rejected by strict JSON decoding in Parse.
func (e *TaskEnvelope) Validate(selfDeviceID string, now time.Time) error {
	if !strings.HasPrefix(e.ProtocolVersion, "1.") {
		return fmt.Errorf("unsupported protocol version %q", e.ProtocolVersion)
	}
	if e.MessageID == "" || e.TaskID == "" || e.IdempotencyKey == "" {
		return errors.New("missing message_id/task_id/idempotency_key")
	}
	if e.TaskRevision < 0 {
		return errors.New("negative task_revision")
	}
	if e.TargetDeviceID != selfDeviceID {
		return fmt.Errorf("wrong target device %q (this PC is %q)", e.TargetDeviceID, selfDeviceID)
	}
	if now.After(e.ExpiresAt) {
		return fmt.Errorf("task expired at %s", e.ExpiresAt.Format(time.RFC3339))
	}
	if e.ExpiresAt.Before(e.IssuedAt) {
		return errors.New("expires_at before issued_at")
	}
	if len(e.AllowedTools) == 0 {
		return errors.New("no allowed tools")
	}
	if e.Limits.MaxRuntimeSeconds <= 0 || e.Limits.MaxOutputBytes <= 0 {
		return errors.New("limits must be positive")
	}
	switch e.DisconnectPolicy {
	case "continue_pre_authorized_bounded_steps", "stop":
	default:
		return fmt.Errorf("unknown disconnect_policy %q", e.DisconnectPolicy)
	}
	if e.VerificationPlanRef == "" {
		return errors.New("missing verification_plan_ref")
	}
	if len(e.Scopes) == 0 {
		return errors.New("no scopes granted")
	}
	return nil
}

// Parse decodes an envelope rejecting unknown fields (fail closed on
// security-relevant extension) and then validates it.
func Parse(data []byte, selfDeviceID string, now time.Time) (*TaskEnvelope, error) {
	dec := json.NewDecoder(strings.NewReader(string(data)))
	dec.DisallowUnknownFields()
	var env TaskEnvelope
	if err := dec.Decode(&env); err != nil {
		return nil, fmt.Errorf("envelope decode: %w", err)
	}
	if err := env.Validate(selfDeviceID, now); err != nil {
		return nil, err
	}
	return &env, nil
}
