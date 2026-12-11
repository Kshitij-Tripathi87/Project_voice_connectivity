// Scoped, path-constrained file operations for the
// PC worker (spec: ARC-VAN-001 section 3.2). Operations are refused when the
// resolved path escapes an authorised root, mirroring the policy engine's
// containment rule on the phone.
package pc

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// scope holds an authorised root for one permission (e.g. "filesystem.read").
type scope struct {
	permission string
	root       string
}

// Adapter executes file operations inside granted roots only.
type Adapter struct {
	scopes []scope
}

// New builds an Adapter from scopes of form "permission:/absolute/root".
func New(scopes map[string][]string) (*Adapter, error) {
	var out []scope
	for perm, roots := range scopes {
		for _, r := range roots {
			root, err := canonicalRoot(perm, r)
			if err != nil {
				return nil, err
			}
			out = append(out, scope{permission: perm, root: root})
		}
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("no usable scopes")
	}
	return &Adapter{scopes: out}, nil
}

func canonicalRoot(_ string, raw string) (string, error) {
	abs, err := filepath.Abs(strings.ReplaceAll(raw, "/", string(filepath.Separator)))
	if err != nil {
		return "", err
	}
	if !filepath.IsAbs(abs) {
		return "", fmt.Errorf("root %q must be an absolute path", raw)
	}
	return filepath.Clean(abs), nil
}

// Contains reports whether the resolved candidate path lies inside root,
// rejecting traversal and drive mismatches. Containment is checked on the
// fully link-resolved real path (junctions and symlinks followed component by
// component), so a link inside the root cannot reach outside it.
func Contains(root, candidate string) bool {
	realCand, err := resolveReal(candidate)
	if err != nil {
		return false
	}
	realRoot, err := resolveReal(root)
	if err != nil {
		realRoot = filepath.Clean(root)
	}
	return lexicalWithin(realRoot, realCand)
}

// resolveReal returns the physical path with every symlink/junction resolved.
// Go 1.27 on Windows: Lstat does not flag junctions as symlinks and
// EvalSymlinks fails on junction paths, but Readlink succeeds on both, so we
// probe Readlink per component.
func resolveReal(path string) (string, error) {
	abs, err := filepath.Abs(strings.ReplaceAll(path, "/", string(filepath.Separator)))
	if err != nil {
		return "", err
	}
	cur := filepath.VolumeName(abs)
	if cur != "" && !strings.HasSuffix(cur, string(filepath.Separator)) {
		cur += string(filepath.Separator) // drive-relative "C:" + "Users" -> "C:\Users"
	}
	rest := strings.TrimPrefix(abs, cur)
	for _, part := range strings.Split(rest, string(filepath.Separator)) {
		if part == "" {
			continue
		}
		next := filepath.Join(cur, part)
		if target, err := os.Readlink(next); err == nil {
			if !filepath.IsAbs(target) {
				target = filepath.Join(cur, target)
			}
			cur = target
		} else {
			cur = next
		}
	}
	return filepath.Clean(cur), nil
}

// lexicalWithin is a pure string-prefix containment check (case-insensitive on
// Windows) with no filesystem access.
func lexicalWithin(root, candidate string) bool {
	base := strings.ToLower(filepath.Clean(root))
	cur := strings.ToLower(filepath.Clean(candidate))
	if cur == base {
		return true
	}
	return strings.HasPrefix(cur, base+string(filepath.Separator))
}

// rootFor returns the first root authorising permission for candidate, or an
// empty string when no granted root contains the candidate.
func (a *Adapter) rootFor(permission, candidate string) string {
	for _, s := range a.scopes {
		if s.permission == permission && Contains(s.root, candidate) {
			return s.root
		}
	}
	return ""
}

// Search lists files matching a glob pattern within every root granted for
// `files.read`. Results are returned with their absolute paths.
func (a *Adapter) Search(pattern string) ([]string, error) {
	var matches []string
	for _, s := range a.scopes {
		if s.permission != "filesystem.read" {
			continue
		}
		walk := s.root
		err := filepath.Walk(walk, func(path string, info os.FileInfo, err error) error {
			if err != nil {
				return nil // skip unreadable entries, do not fail the whole walk
			}
			if info.IsDir() {
				return nil
			}
			if matched, _ := filepath.Match(pattern, info.Name()); matched {
				// Walk descends into junctions; their children appear
				// lexically inside the root. Re-verify real-path containment
				// so a junctioned subtree cannot leak outside files.
				if !Contains(s.root, path) {
					return nil
				}
				matches = append(matches, path)
			}
			return nil
		})
		if err != nil {
			return nil, err
		}
	}
	return matches, nil
}

// ResolveRead returns the authorised absolute path to candidate for
// `files.read`, or an error if the candidate is outside every granted root.
// Callers must read via the returned path only.
func (a *Adapter) ResolveRead(candidate string) (string, error) {
	if root := a.rootFor("filesystem.read", candidate); root != "" {
		abs, _ := filepath.Abs(strings.ReplaceAll(candidate, "/", string(filepath.Separator)))
		return filepath.Clean(abs), nil
	}
	return "", fmt.Errorf("files.read: %q is outside every authorised root", candidate)
}
