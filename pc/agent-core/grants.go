// PC-owned permission grants (Day 2, step 1).
//
// Authority lives on the PC, not in the phone-supplied envelope: every
// accepted envelope must request only tools, filesystem roots, and resource
// limits that this PC's local grant configuration already allows. An
// envelope cannot widen its own authority. Validation fails closed.
package pc

import (
	"encoding/json"
	"fmt"
	"os"
	"strings"
)

// Grants is the PC-local authority configuration. It is the on-disk config
// format for cmd/vanessa-pc as well as the in-memory policy object.
type Grants struct {
	DeviceID          string              `json:"device_id"`
	TrustedIssuers    []string            `json:"trusted_issuers,omitempty"`
	Tools             []string            `json:"tools"`
	Roots             map[string][]string `json:"roots"`
	MaxRuntimeSeconds int                 `json:"max_runtime_seconds"`
	MaxOutputBytes    int                 `json:"max_output_bytes"`

	toolSet map[string]bool
	roots   map[string][]string // canonicalized
}

// LoadGrants reads and validates a grants configuration file. Grant roots
// must be existing absolute directories owned by this PC's operator.
func LoadGrants(path string) (*Grants, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	dec := json.NewDecoder(strings.NewReader(string(data)))
	dec.DisallowUnknownFields()
	var g Grants
	if err := dec.Decode(&g); err != nil {
		return nil, fmt.Errorf("grants decode: %w", err)
	}
	if err := g.validate(); err != nil {
		return nil, err
	}
	return &g, nil
}

func (g *Grants) validate() error {
	if g.DeviceID == "" {
		return fmt.Errorf("grants: device_id required")
	}
	if len(g.Tools) == 0 {
		return fmt.Errorf("grants: at least one tool must be granted")
	}
	if g.MaxRuntimeSeconds <= 0 || g.MaxOutputBytes <= 0 {
		return fmt.Errorf("grants: resource caps must be positive")
	}
	if len(g.Roots) == 0 {
		return fmt.Errorf("grants: at least one filesystem root must be granted")
	}
	g.toolSet = map[string]bool{}
	for _, tool := range g.Tools {
		g.toolSet[tool] = true
	}
	g.roots = map[string][]string{}
	for perm, roots := range g.Roots {
		if len(roots) == 0 {
			return fmt.Errorf("grants: permission %q has no roots", perm)
		}
		for _, r := range roots {
			clean, err := canonicalRoot(perm, r)
			if err != nil {
				return fmt.Errorf("grants: %w", err)
			}
			info, err := os.Stat(clean)
			if err != nil || !info.IsDir() {
				return fmt.Errorf("grants: root %q for %q must be an existing directory", r, perm)
			}
			g.roots[perm] = append(g.roots[perm], clean)
		}
	}
	return nil
}

// ValidateEnvelope enforces PC-owned authority over a parsed envelope:
// issuer trust, tool subset, scope roots inside PC grant roots, and limits
// within PC caps. Any violation rejects the envelope.
func (g *Grants) ValidateEnvelope(env *TaskEnvelope) error {
	if len(g.TrustedIssuers) > 0 {
		ok := false
		for _, issuer := range g.TrustedIssuers {
			if issuer == env.IssuerDeviceID {
				ok = true
			}
		}
		if !ok {
			return fmt.Errorf("grants: issuer %q is not trusted by this PC", env.IssuerDeviceID)
		}
	}
	for _, tool := range env.AllowedTools {
		if !g.toolSet[tool] {
			return fmt.Errorf("grants: tool %q is not granted on this PC", tool)
		}
	}
	if env.Limits.MaxRuntimeSeconds > g.MaxRuntimeSeconds {
		return fmt.Errorf("grants: max_runtime_seconds %d exceeds PC cap %d",
			env.Limits.MaxRuntimeSeconds, g.MaxRuntimeSeconds)
	}
	if env.Limits.MaxOutputBytes > g.MaxOutputBytes {
		return fmt.Errorf("grants: max_output_bytes %d exceeds PC cap %d",
			env.Limits.MaxOutputBytes, g.MaxOutputBytes)
	}
	return g.ValidateScopes(env.Scopes)
}

// ValidateScopes requires every requested root to lie inside a PC grant
// root for the same permission. Requesting a root wider than the grant (or
// a permission the PC never granted) is rejected, never clamped silently.
func (g *Grants) ValidateScopes(scopes map[string][]string) error {
	for perm, roots := range scopes {
		grantRoots, ok := g.roots[perm]
		if !ok {
			return fmt.Errorf("grants: permission %q is not granted on this PC", perm)
		}
		for _, r := range roots {
			clean, err := canonicalRoot(perm, r)
			if err != nil {
				return fmt.Errorf("grants: %w", err)
			}
			within := false
			for _, grantRoot := range grantRoots {
				if lexicalWithin(grantRoot, clean) {
					within = true
					break
				}
			}
			if !within {
				return fmt.Errorf("grants: requested %s root %q is outside this PC's granted roots %v",
					perm, r, grantRoots)
			}
		}
	}
	return nil
}
