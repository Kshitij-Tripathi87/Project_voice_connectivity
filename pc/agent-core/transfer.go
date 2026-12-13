package pc

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Transfer executes a user-approved file transfer. It validates the
// approval digest, re-checks source identity, copies through a staging
// location, verifies the SHA-256, and atomically commits the destination.
// No success receipt is emitted until every check passes.
func (w *Worker) Transfer(req TransferRequest) *ResultEnvelope {
	env, err := w.accepted(req.TaskID)
	if err != nil {
		return failedResult(req.TaskID, stepID(), err.Error(), true)
	}
	stepIDVal := stepID()

	// 1. Approval digest must match the exact action.
	got := TransferDigest("file.transfer", "1.0.0",
		req.Source, req.Destination, req.Size, req.SHA256, req.ExpiresAt)
	if got != req.ApprovalDigest {
		return deniedResult(req.TaskID, stepIDVal,
			"Approval digest mismatch; action changed since grant.")
	}

	// 2. Expiry check.
	expiresAt, err := time.Parse(time.RFC3339, req.ExpiresAt)
	if err != nil || time.Now().After(expiresAt) {
		return deniedResult(req.TaskID, stepIDVal, "Approval expired")
	}

	// 3. Containment: source inside a read root, destination inside a write root.
	scopes, err := w.effectiveScopes(env)
	if err != nil {
		return deniedResult(req.TaskID, stepIDVal, "Scope outside PC grants: "+err.Error())
	}
	adapter, err := New(scopes)
	if err != nil {
		return failedResult(req.TaskID, stepIDVal, err.Error(), true)
	}
	srcPath, err := adapter.ResolveRead(req.Source)
	if err != nil {
		return deniedResult(req.TaskID, stepIDVal, "Source outside granted scope: "+err.Error())
	}
	if writeRootFor(adapter, req.Destination) == "" {
		return deniedResult(req.TaskID, stepIDVal, "Destination outside granted write scope")
	}
	return w.executeCopy(env.TaskID, stepIDVal, srcPath, req)
}

// executeCopy performs staging copy, mutation detection, checksum verify,
// atomic commit, and post-commit verification.
func (w *Worker) executeCopy(taskID, stepIDVal, srcPath string, req TransferRequest) *ResultEnvelope {
	pre, err := os.Stat(srcPath)
	if err != nil {
		return failedResult(taskID, stepIDVal, "Source inaccessible: "+err.Error(), true)
	}
	preSize, preMtime := pre.Size(), pre.ModTime().Unix()

	staging := req.Destination + ".vanessa-staging"
	if err := copyFile(srcPath, staging, req.SHA256); err != nil {
		os.Remove(staging)
		return failedResult(taskID, stepIDVal, "Copy failed: "+err.Error(), false)
	}

	// Source mutation detection: re-stat after copy.
	if post, err := os.Stat(srcPath); err == nil &&
		(post.Size() != preSize || post.ModTime().Unix() != preMtime) {
		os.Remove(staging)
		return uncertainResult(taskID, stepIDVal, "Source file changed during copy")
	}

	gotHash, _ := fileSHA256(staging)
	if gotHash != req.SHA256 {
		os.Remove(staging)
		return failedResult(taskID, stepIDVal,
			"Checksum mismatch after copy; destination removed", false)
	}

	if err := os.Rename(staging, req.Destination); err != nil {
		os.Remove(staging)
		return failedResult(taskID, stepIDVal, "Commit failed: "+err.Error(), true)
	}
	if _, err := os.Stat(req.Destination); err != nil {
		return failedResult(taskID, stepIDVal, "Post-commit verification failed", false)
	}
	return &ResultEnvelope{
		MessageID: newUUID(), TaskID: taskID, StepID: stepIDVal,
		State: "succeeded", Timestamp: nowRFC3339(),
		ExitClass: "SUCCESS", EvidenceRefs: []string{}, ContentHash: gotHash,
		Verification: "pass", Retryable: false,
	}
}

func writeRootFor(a *Adapter, destPath string) string {
	abs, _ := filepath.Abs(strings.ReplaceAll(destPath, "/", string(filepath.Separator)))
	for _, s := range a.scopes {
		if s.permission == "filesystem.write" && Contains(s.root, abs) {
			return s.root
		}
	}
	return ""
}

var _ = fmt.Sprintf
