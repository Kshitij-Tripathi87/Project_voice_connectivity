package pc

// Result envelope returned to the phone (spec: result_envelope.schema.json).
// A SUCCEEDED state is only ever emitted after verified commit.

type ResultEnvelope struct {
	MessageID    string   `json:"message_id"`
	TaskID       string   `json:"task_id"`
	StepID       string   `json:"step_id"`
	State        string   `json:"state"`
	Timestamp    string   `json:"timestamp"`
	ExitClass    string   `json:"exit_class"`
	OutputRef    string   `json:"output_ref,omitempty"`
	EvidenceRefs []string `json:"evidence_refs,omitempty"`
	ContentHash  string   `json:"content_hash,omitempty"`
	Verification string   `json:"verification_verdict,omitempty"`
	Retryable    bool     `json:"retryable"`
	Error        string   `json:"error,omitempty"`
}

func newResult(taskID, stepID, state, exitClass string) ResultEnvelope {
	return ResultEnvelope{
		MessageID:    newUUID(),
		TaskID:       taskID,
		StepID:       stepID,
		State:        state,
		Timestamp:    nowRFC3339(),
		ExitClass:    exitClass,
		EvidenceRefs: []string{},
	}
}
