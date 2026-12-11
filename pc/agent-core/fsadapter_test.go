package pc

import (
	"bytes"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

func jsonMarshal(m map[string]any) ([]byte, error) {
	var buf bytes.Buffer
	if err := json.NewEncoder(&buf).Encode(m); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

func TestAdapterContains(t *testing.T) {
	root := filepath.Join(t.TempDir(), "approved")
	if err := os.MkdirAll(filepath.Join(root, "sub"), 0o700); err != nil {
		t.Fatal(err)
	}
	if !Contains(root, filepath.Join(root, "sub", "f.txt")) {
		t.Fatal("inner path must be contained")
	}
	if Contains(root, filepath.Join(root, "..", "elsewhere")) {
		t.Fatal("traversal must be rejected")
	}
	if Contains(root, "C:\\Windows\\system32") && !filepath.IsAbs(root) {
		t.Fatal("unrelated absolute path must be rejected")
	}
}

func TestAdapterResolveRead(t *testing.T) {
	tmp := t.TempDir()
	root := filepath.Join(tmp, "docs")
	if err := os.MkdirAll(root, 0o700); err != nil {
		t.Fatal(err)
	}
	// Authorised root uses forward-slash form as the phone sends it.
	slashed := filepath.ToSlash(root)
	a, err := New(map[string][]string{"filesystem.read": {slashed}})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := a.ResolveRead(filepath.ToSlash(filepath.Join(root, "a.txt"))); err != nil {
		t.Fatalf("inside root must resolve: %v", err)
	}
	if _, err := a.ResolveRead(filepath.ToSlash(filepath.Join(tmp, "secret.txt"))); err == nil {
		t.Fatal("outside root must be refused")
	}
}

func TestAdapterSearchOnlyWithinRoots(t *testing.T) {
	tmp := t.TempDir()
	docs := filepath.Join(tmp, "docs")
	priv := filepath.Join(tmp, "private")
	for _, d := range []string{docs, priv} {
		if err := os.MkdirAll(d, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(docs, "report.txt"), []byte("hi"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(priv, "secret.txt"), []byte("s"), 0o600); err != nil {
		t.Fatal(err)
	}
	a, err := New(map[string][]string{"filesystem.read": {filepath.ToSlash(docs)}})
	if err != nil {
		t.Fatal(err)
	}
	matches, err := a.Search("*.txt")
	if err != nil {
		t.Fatal(err)
	}
	if len(matches) != 1 || filepath.Base(matches[0]) != "report.txt" {
		t.Fatalf("expected only report.txt, got %v", matches)
	}
}

func TestContainsSymlink(t *testing.T) {
	tmp := t.TempDir()
	root := filepath.Join(tmp, "root")
	victimDir := filepath.Join(tmp, "victim")
	secretFile := filepath.Join(victimDir, "secret.txt")
	if err := os.MkdirAll(victimDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(secretFile, []byte("secret"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(root, 0o700); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(root, "link.txt")
	if err := os.Symlink(secretFile, link); err != nil {
		// Windows without symlink privilege: fall back to a directory
		// junction, which needs no elevation and is resolved the same way.
		junction := filepath.Join(root, "jlink")
		out := exec.Command("cmd", "/c", "mklink", "/J", junction, victimDir)
		if err := out.Run(); err != nil {
			t.Skip("neither symlink nor junction privilege available:", err)
		}
		through := filepath.Join(junction, "secret.txt")
		if Contains(root, through) {
			t.Fatal("path through junction escaping root must be rejected")
		}
		return
	}
	// Lexically inside root, but the real target is outside it.
	if Contains(root, link) {
		t.Fatal("symlink escaping root must be rejected")
	}
}

