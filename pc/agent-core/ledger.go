// The PC's durable execution ledger. An accepted task
// envelope is persisted atomically *before* any acknowledgement is returned,
// so an acknowledgement implies durable acceptance (spec: ARC-VAN-001 4.4).
package pc

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sync"
)

const dirMode = 0o700
const fileMode = 0o600

// Ledger stores accepted task envelopes keyed by task ID.
type Ledger struct {
	dir  string
	mu   sync.Mutex
	seen map[string]bool
}

// NewLedger opens (or creates) a ledger rooted at dir.
func NewLedger(dir string) (*Ledger, error) {
	if err := os.MkdirAll(dir, dirMode); err != nil {
		return nil, err
	}
	l := &Ledger{dir: dir, seen: map[string]bool{}}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil, err
	}
	for _, e := range entries {
		if !e.IsDir() && filepath.Ext(e.Name()) == ".json" {
			l.seen[trimExt(e.Name())] = true
		}
	}
	return l, nil
}

// Accept persists the envelope (idempotent over task_id + revision) and
// reports whether it is new. Must be called before acknowledging receipt.
func (l *Ledger) Accept(env *TaskEnvelope) (new bool, err error) {
	l.mu.Lock()
	defer l.mu.Unlock()

	if l.seen[env.TaskID] {
		final := filepath.Join(l.dir, env.TaskID+".json")
		data, readErr := os.ReadFile(final)
		if readErr != nil {
			return false, fmt.Errorf("ledger entry for task %s cannot be read: %w", env.TaskID, readErr)
		}
		var existing TaskEnvelope
		if decodeErr := json.Unmarshal(data, &existing); decodeErr != nil {
			return false, fmt.Errorf("ledger entry for task %s is corrupt: %w", env.TaskID, decodeErr)
		}
		existingCanonical, marshalErr := json.Marshal(&existing)
		if marshalErr != nil {
			return false, marshalErr
		}
		incomingCanonical, marshalErr := json.Marshal(env)
		if marshalErr != nil {
			return false, marshalErr
		}
		if !bytes.Equal(existingCanonical, incomingCanonical) {
			return false, fmt.Errorf("task id %s already accepted with a different envelope", env.TaskID)
		}
		return false, nil
	}
	data, err := json.MarshalIndent(env, "", "  ")
	if err != nil {
		return false, err
	}
	tmp := filepath.Join(l.dir, env.TaskID+".tmp")
	final := filepath.Join(l.dir, env.TaskID+".json")
	if err := atomicWrite(tmp, final, data); err != nil {
		return false, err
	}
	l.seen[env.TaskID] = true
	return true, nil
}

// Has reports whether taskID was durably accepted.
func (l *Ledger) Has(taskID string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.seen[taskID]
}

func atomicWrite(tmp, final string, data []byte) error {
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, fileMode)
	if err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Close(); err != nil {
		os.Remove(tmp)
		return err
	}
	return os.Rename(tmp, final)
}

func trimExt(name string) string { return name[:len(name)-len(filepath.Ext(name))] }
