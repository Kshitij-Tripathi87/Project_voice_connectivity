package pc

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"os"
)

// Result constructors and the staging copy routine.

func deniedResult(taskID, stepID, reason string) *ResultEnvelope {
	return &ResultEnvelope{
		MessageID: newUUID(), TaskID: taskID, StepID: stepID,
		State: "failed", Timestamp: nowRFC3339(),
		ExitClass: "DENIED", Error: reason, Retryable: false,
	}
}

func failedResult(taskID, stepID, reason string, retryable bool) *ResultEnvelope {
	return &ResultEnvelope{
		MessageID: newUUID(), TaskID: taskID, StepID: stepID,
		State: "failed", Timestamp: nowRFC3339(),
		ExitClass: "ERROR", Error: reason, Retryable: retryable,
	}
}

func uncertainResult(taskID, stepID, reason string) *ResultEnvelope {
	return &ResultEnvelope{
		MessageID: newUUID(), TaskID: taskID, StepID: stepID,
		State: "failed", Timestamp: nowRFC3339(),
		ExitClass: "VERIFICATION_FAILED", Error: reason, Retryable: true,
	}
}

func stepID() string { return newUUID() }

// copyFile streams src to dst in one pass, computing SHA-256 as it goes, and
// refuses to leave dst behind on any mismatch.
func copyFile(src, dst, wantHash string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	h := sha256.New()
	if _, err := io.Copy(io.MultiWriter(out, h), in); err != nil {
		out.Close()
		os.Remove(dst)
		return err
	}
	if hex.EncodeToString(h.Sum(nil)) != wantHash {
		out.Close()
		os.Remove(dst)
		return fmt.Errorf("copy checksum mismatch")
	}
	return out.Close()
}
