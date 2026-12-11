package pc

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"time"
)

// Candidate is stable, unambiguous file metadata for phone-side selection.
type Candidate struct {
	Path    string `json:"path"`
	Name    string `json:"name"`
	Size    int64  `json:"size"`
	ModTime string `json:"mod_time"`
	SHA256  string `json:"sha256"`
}

// Worker executes accepted, scoped tasks. Acceptance is durable before ack;
// no success result is emitted before a verified commit.
type Worker struct {
	Self   string
	ledger *Ledger
	tasks  map[string]*TaskEnvelope
}

func NewWorker(selfDeviceID string, ledgerDir string) (*Worker, error) {
	l, err := NewLedger(ledgerDir)
	if err != nil {
		return nil, err
	}
	return &Worker{Self: selfDeviceID, ledger: l, tasks: map[string]*TaskEnvelope{}}, nil
}

// Accept validates and durably persists a task envelope. Must be called
// before any acknowledgement.
func (w *Worker) Accept(data []byte, now time.Time) (bool, error) {
	env, err := Parse(data, w.Self, now)
	if err != nil {
		return false, err
	}
	// Persist and collision-check before exposing the envelope to execution.
	// A rejected duplicate must never replace the original in-memory scopes.
	isNew, err := w.ledger.Accept(env)
	if err != nil {
		return false, err
	}
	w.tasks[env.TaskID] = env
	return isNew, nil
}

func (w *Worker) accepted(taskID string) (*TaskEnvelope, error) {
	env, ok := w.tasks[taskID]
	if !ok {
		return nil, fmt.Errorf("task %s not accepted", taskID)
	}
	return env, nil
}

// Search runs a scoped file search for an accepted task and returns
// candidate metadata (path, size, mtime, SHA-256) for unambiguous selection.
func (w *Worker) Search(taskID, pattern string) ([]Candidate, error) {
	env, err := w.accepted(taskID)
	if err != nil {
		return nil, err
	}
	adapter, err := New(map[string][]string(env.Scopes))
	if err != nil {
		return nil, err
	}
	paths, err := adapter.Search(pattern)
	if err != nil {
		return nil, err
	}
	candidates := make([]Candidate, 0, len(paths))
	for _, p := range paths {
		// Skip symlinks: a link inside an approved root may point outside it.
		if linfo, err := os.Lstat(p); err != nil || linfo.Mode()&os.ModeSymlink != 0 {
			continue
		}
		info, err := os.Stat(p)
		if err != nil {
			continue
		}
		sum, err := fileSHA256(p)
		if err != nil {
			continue
		}
		candidates = append(candidates, Candidate{
			Path:    filepath.ToSlash(p),
			Name:    info.Name(),
			Size:    info.Size(),
			ModTime: info.ModTime().UTC().Format(time.RFC3339),
			SHA256:  sum,
		})
	}
	return candidates, nil
}

func fileSHA256(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// Has reports whether taskID was durably accepted by this worker.
func (w *Worker) Has(taskID string) bool { return w.ledger.Has(taskID) }
