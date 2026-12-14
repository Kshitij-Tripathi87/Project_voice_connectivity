// PC inference gateway (Day 3, P4).
//
// The phone asks for a fixed, narrow operation ("chat") over the existing
// authenticated TLS frame channel. This file is the PC-side authority:
//
//   - only registered provider/model IDs exist; the model id must belong to
//     the provider it was requested for (no arbitrary target URL or proxy);
//   - provider credentials live in an owner-only file on the PC and are
//     loaded only inside the adapter call; they never appear in responses,
//     errors, logs or the config handed to Android;
//   - explicit cloud-text consent is required per request;
//   - per-request input/output budgets and a deadline are enforced;
//   - quota must be confirmed for the exact provider/model; planned use stops
//     at 80% of the allowance (the 20% reserve is protected), usage is charged
//     pessimistically before the call, refunded on failure, and no paid
//     fallback or provider switching exists.
//
// Every violation fails closed.
package pc

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	gatewayMaxMessages     = 20
	gatewayMaxMessageChars = 8_000
	gatewayMaxTotalChars   = 32_000
	gatewayMaxOutputTokens = 2_048
	gatewayMaxDeadlineMS   = 120_000
	gatewayMinDeadlineMS   = 100

	credentialFileEnv = "VANESSA_PC_CREDENTIALS"
)

// --- Registered configuration -------------------------------------------------

// GatewayModel is one registered provider/model pair. No fields are secrets;
// the credential is resolved from the credential store by ProviderID at call
// time and never leaves the PC process.
type GatewayModel struct {
	ProviderID  string `json:"provider_id"`
	ModelID     string `json:"model_id"`
	Adapter     string `json:"adapter"` // "fake" or "openai_compatible"
	BaseURL     string `json:"base_url,omitempty"`
	MaxInputTokens  int `json:"max_input_tokens"`
	MaxOutputTokens int `json:"max_output_tokens"`
}

// GatewayQuota is the PC operator's confirmed free allocation for one
// provider/model. Unlisted pairs have no confirmed quota and are ineligible.
type GatewayQuota struct {
	ProviderID      string `json:"provider_id"`
	ModelID         string `json:"model_id"`
	AllowanceTokens int64  `json:"allowance_tokens"`
	UsedTokens      int64  `json:"used_tokens"`
	Period          string `json:"period"`
}

// GatewayConfig is the PC-owned inference configuration (inference.json).
type GatewayConfig struct {
	Models []GatewayModel `json:"models"`
	Quotas []GatewayQuota `json:"quotas"`
}

// LoadGatewayConfig reads and validates inference.json strictly.
func LoadGatewayConfig(path string) (*GatewayConfig, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	dec := json.NewDecoder(strings.NewReader(string(data)))
	dec.DisallowUnknownFields()
	var cfg GatewayConfig
	if err := dec.Decode(&cfg); err != nil {
		return nil, fmt.Errorf("inference config decode: %w", err)
	}
	if err := cfg.validate(); err != nil {
		return nil, err
	}
	return &cfg, nil
}

var idPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

func (c *GatewayConfig) validate() error {
	if len(c.Models) == 0 {
		return errors.New("inference config: no provider models registered")
	}
	seen := map[string]bool{}
	for _, m := range c.Models {
		if !idPattern.MatchString(m.ProviderID) || !idPattern.MatchString(m.ModelID) {
			return fmt.Errorf("inference config: invalid provider/model id %q/%q", m.ProviderID, m.ModelID)
		}
		key := m.ProviderID + "/" + m.ModelID
		if seen[key] {
			return fmt.Errorf("inference config: duplicate registration %s", key)
		}
		seen[key] = true
		switch m.Adapter {
		case "fake":
			if m.BaseURL != "" {
				return fmt.Errorf("inference config: fake adapter %s must not set base_url", key)
			}
		case "openai_compatible":
			if !strings.HasPrefix(m.BaseURL, "https://") {
				return fmt.Errorf("inference config: %s requires an https base_url", key)
			}
		default:
			return fmt.Errorf("inference config: unknown adapter %q for %s (allowed: fake, openai_compatible)", m.Adapter, key)
		}
		if m.MaxInputTokens <= 0 || m.MaxInputTokens > gatewayMaxTotalChars {
			return fmt.Errorf("inference config: %s max_input_tokens must be 1..%d", key, gatewayMaxTotalChars)
		}
		if m.MaxOutputTokens <= 0 || m.MaxOutputTokens > gatewayMaxOutputTokens {
			return fmt.Errorf("inference config: %s max_output_tokens must be 1..%d", key, gatewayMaxOutputTokens)
		}
	}
	for _, q := range c.Quotas {
		if !seen[q.ProviderID+"/"+q.ModelID] {
			return fmt.Errorf("inference config: quota for unregistered %s/%s", q.ProviderID, q.ModelID)
		}
		if q.AllowanceTokens <= 0 || q.UsedTokens < 0 {
			return fmt.Errorf("inference config: quota %s/%s needs a positive allowance and non-negative usage", q.ProviderID, q.ModelID)
		}
		if q.UsedTokens > q.AllowanceTokens {
			return fmt.Errorf("inference config: quota %s/%s already over its allowance", q.ProviderID, q.ModelID)
		}
		if strings.TrimSpace(q.Period) == "" {
			return fmt.Errorf("inference config: quota %s/%s needs a period", q.ProviderID, q.ModelID)
		}
	}
	return nil
}

// --- Credentials ----------------------------------------------------------------

// CredentialStore holds provider API keys in one owner-only JSON file on the
// PC ({provider_id: api_key}). Keys are read only by adapters at call time.
type CredentialStore struct {
	keys map[string]string
}

// OpenCredentialStore loads the credential file. A missing file is an empty
// store (fake-only setups are valid); a world-readable file is refused.
func OpenCredentialStore(path string) (*CredentialStore, error) {
	s := &CredentialStore{keys: map[string]string{}}
	info, err := os.Stat(path)
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil {
		return nil, err
	}
	// Windows does not model Unix permission bits (every file reads 0666), so
	// the owner-only check applies only on platforms where it means something.
	if runtime.GOOS != "windows" && info.Mode().Perm()&0o077 != 0 {
		return nil, fmt.Errorf("credential file %s is readable by others (mode %o); fix to 0600", path, info.Mode().Perm())
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal(raw, &s.keys); err != nil {
		return nil, fmt.Errorf("credential file corrupt: %w", err)
	}
	return s, nil
}

func (s *CredentialStore) key(providerID string) (string, bool) {
	k, ok := s.keys[providerID]
	return k, ok && k != ""
}

// --- Quota ledger ---------------------------------------------------------------

// GPU is one confirmed quota allocation. The 20% reserve is the last fifth of
// the allowance and is never planned against.
type GPU struct {
	ProviderID      string
	ModelID         string
	AllowanceTokens int64
	UsedTokens      int64
	Period          string
}

// UsableCeiling is the planned-use limit: 80% of the allowance.
func (q GPU) UsableCeiling() int64 { return q.AllowanceTokens - q.AllowanceTokens/5 }

// QuotaLedger is durable quota accounting. It is reloaded from disk on every
// mutation so the CLI and the server never disagree about what was spent.
type QuotaLedger struct {
	path string
	mu   sync.Mutex
}

// OpenQuotaLedger seeds ledger.json from the config quotas on first use and
// returns the ledger.
func OpenQuotaLedger(dir string, seed []GatewayQuota) (*QuotaLedger, error) {
	if err := os.MkdirAll(dir, dirMode); err != nil {
		return nil, err
	}
	l := &QuotaLedger{path: filepath.Join(dir, "ledger.json")}
	if _, err := os.Stat(l.path); errors.Is(err, os.ErrNotExist) {
		initial := map[string]GPU{}
		for _, q := range seed {
			initial[quotaKey(q.ProviderID, q.ModelID)] = GPU{
				ProviderID: q.ProviderID, ModelID: q.ModelID,
				AllowanceTokens: q.AllowanceTokens, UsedTokens: q.UsedTokens, Period: q.Period,
			}
		}
		if err := l.save(initial); err != nil {
			return nil, err
		}
	} else if err != nil {
		return nil, err
	}
	return l, nil
}

func quotaKey(providerID, modelID string) string { return providerID + "/" + modelID }

func (l *QuotaLedger) load() (map[string]GPU, error) {
	raw, err := os.ReadFile(l.path)
	if err != nil {
		return nil, err
	}
	m := map[string]GPU{}
	if err := json.Unmarshal(raw, &m); err != nil {
		return nil, fmt.Errorf("quota ledger corrupt: %w", err)
	}
	return m, nil
}

func (l *QuotaLedger) save(m map[string]GPU) error {
	data, err := json.MarshalIndent(m, "", "  ")
	if err != nil {
		return err
	}
	return atomicWrite(l.path+".tmp", l.path, data)
}

// Snapshot returns the stored allocation, or ok=false when unconfirmed.
func (l *QuotaLedger) Snapshot(providerID, modelID string) (GPU, bool, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	m, err := l.load()
	if err != nil {
		return GPU{}, false, err
	}
	q, ok := m[quotaKey(providerID, modelID)]
	return q, ok, nil
}

// Charge adds tokens to the used count. It refuses to exceed the allowance.
func (l *QuotaLedger) Charge(providerID, modelID string, tokens int64) error {
	if tokens < 0 {
		return errors.New("charge must be non-negative")
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	m, err := l.load()
	if err != nil {
		return err
	}
	q, ok := m[quotaKey(providerID, modelID)]
	if !ok {
		return fmt.Errorf("no confirmed quota for %s/%s; refusing to charge", providerID, modelID)
	}
	if q.UsedTokens+tokens > q.AllowanceTokens {
		return fmt.Errorf("charge of %d would exceed the allowance for %s/%s", tokens, providerID, modelID)
	}
	q.UsedTokens += tokens
	m[quotaKey(providerID, modelID)] = q
	return l.save(m)
}

// Refund returns tokens after a failed provider call.
func (l *QuotaLedger) Refund(providerID, modelID string, tokens int64) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	m, err := l.load()
	if err != nil {
		return err
	}
	q, ok := m[quotaKey(providerID, modelID)]
	if !ok {
		return fmt.Errorf("no quota record for %s/%s", providerID, modelID)
	}
	q.UsedTokens -= tokens
	if q.UsedTokens < 0 {
		q.UsedTokens = 0
	}
	m[quotaKey(providerID, modelID)] = q
	return l.save(m)
}

// --- Gateway --------------------------------------------------------------------

// InferenceMessage is one chat message.
type InferenceMessage struct {
	Role    string `json:"role"`
	Content string `json:"content"`
}

// GatewayRequest is the strict request schema for the "chat" op. It carries
// no provider secrets, URLs, or authority: the PC resolves everything else
// from its own config.
type GatewayRequest struct {
	RequestID       string             `json:"request_id"`
	ConversationID  string             `json:"conversation_id"`
	AgentID         string             `json:"agent_id"`
	ProviderID      string             `json:"provider_id"`
	ModelID         string             `json:"model_id"`
	Messages        []InferenceMessage `json:"messages"`
	MaxOutputTokens int                `json:"max_output_tokens"`
	DeadlineMS      int64              `json:"deadline_ms"`
	CloudTextConsent bool              `json:"cloud_text_consent"`
}

// GatewayResponse is the normalized result. It never contains credentials.
type GatewayResponse struct {
	Content          string `json:"content"`
	ProviderID       string `json:"provider_id"`
	ModelID          string `json:"model_id"`
	PromptTokens     int64  `json:"prompt_tokens"`
	CompletionTokens int64  `json:"completion_tokens"`
	FinishReason     string `json:"finish_reason,omitempty"`
}

// InferenceAdapter performs one provider call. Implementations must honor
// ctx and must never leak credentials into errors.
type InferenceAdapter interface {
	Complete(ctx context.Context, model GatewayModel, apiKey string, messages []InferenceMessage, maxOutputTokens int) (*GatewayResponse, error)
}

// InferenceGateway is the PC-side authority for model calls.
type InferenceGateway struct {
	cfg     *GatewayConfig
	ledger  *QuotaLedger
	creds   *CredentialStore
	models  map[string]GatewayModel // "provider/model"
	adapter map[string]InferenceAdapter
	now     func() time.Time
}

// NewInferenceGateway wires a gateway. Adapters are keyed by adapter name.
func NewInferenceGateway(cfg *GatewayConfig, ledger *QuotaLedger, creds *CredentialStore, adapters map[string]InferenceAdapter) *InferenceGateway {
	if creds == nil {
		creds = &CredentialStore{keys: map[string]string{}}
	}
	if adapters == nil {
		adapters = map[string]InferenceAdapter{}
	}
	if _, ok := adapters["fake"]; !ok {
		adapters["fake"] = FakeAdapter{}
	}
	models := map[string]GatewayModel{}
	for _, m := range cfg.Models {
		models[quotaKey(m.ProviderID, m.ModelID)] = m
	}
	return &InferenceGateway{
		cfg: cfg, ledger: ledger, creds: creds, models: models, adapter: adapters, now: time.Now,
	}
}

// estimateTokens is the conservative planning estimate (chars/4 + 1 per
// message plus the requested output).
func estimateTokens(messages []InferenceMessage, maxOutputTokens int) int64 {
	var total int64 = int64(maxOutputTokens)
	for _, m := range messages {
		total += int64(utf8.RuneCountInString(m.Content)/4 + 1)
	}
	return total
}

// Complete validates, authorizes, charges, calls and normalizes one request.
func (g *InferenceGateway) Complete(ctx context.Context, req *GatewayRequest) (*GatewayResponse, error) {
	model, err := g.validate(req)
	if err != nil {
		return nil, err
	}
	estimated := estimateTokens(req.Messages, req.MaxOutputTokens)
	quota, ok, err := g.ledger.Snapshot(model.ProviderID, model.ModelID)
	if err != nil {
		return nil, err
	}
	if !ok || quota.AllowanceTokens <= 0 {
		return nil, fmt.Errorf("quota unknown for %s/%s; refusing to call", model.ProviderID, model.ModelID)
	}
	if quota.UsedTokens+estimated > quota.UsableCeiling() {
		return nil, fmt.Errorf("reserve protected for %s/%s: planned %d would cross the 80%% ceiling (%d of %d used)",
			model.ProviderID, model.ModelID, estimated, quota.UsedTokens, quota.AllowanceTokens)
	}
	// Charge pessimistically before spending: a concurrent request sees this usage.
	if err := g.ledger.Charge(model.ProviderID, model.ModelID, estimated); err != nil {
		return nil, err
	}
	callCtx, cancel := context.WithTimeout(ctx, time.Duration(req.DeadlineMS)*time.Millisecond)
	defer cancel()
	apiKey, _ := g.creds.key(model.ProviderID)
	resp, callErr := g.adapter[model.Adapter].Complete(callCtx, model, apiKey, req.Messages, req.MaxOutputTokens)
	if callErr != nil {
		// Refund the estimate; the provider was not successfully used.
		_ = g.ledger.Refund(model.ProviderID, model.ModelID, estimated)
		if errors.Is(callErr, context.DeadlineExceeded) || errors.Is(callCtx.Err(), context.DeadlineExceeded) {
			return nil, errors.New("provider call timed out")
		}
		return nil, fmt.Errorf("provider call failed: %w", callErr)
	}
	resp.ProviderID = model.ProviderID
	resp.ModelID = model.ModelID
	actual := resp.PromptTokens + resp.CompletionTokens
	if actual > estimated {
		if err := g.ledger.Charge(model.ProviderID, model.ModelID, actual-estimated); err != nil {
			return nil, fmt.Errorf("provider reported %d tokens beyond the charged estimate: %w", actual-estimated, err)
		}
	} else if actual < estimated {
		_ = g.ledger.Refund(model.ProviderID, model.ModelID, estimated-actual)
	}
	return resp, nil
}

func (g *InferenceGateway) validate(req *GatewayRequest) (GatewayModel, error) {
	if req == nil {
		return GatewayModel{}, errors.New("request required")
	}
	for name, v := range map[string]string{
		"request_id": req.RequestID, "conversation_id": req.ConversationID,
		"agent_id": req.AgentID, "provider_id": req.ProviderID, "model_id": req.ModelID,
	} {
		if !idPattern.MatchString(v) {
			return GatewayModel{}, fmt.Errorf("%s is missing or invalid", name)
		}
	}
	model, ok := g.models[quotaKey(req.ProviderID, req.ModelID)]
	if !ok {
		return GatewayModel{}, fmt.Errorf("provider/model %s/%s is not registered on this PC", req.ProviderID, req.ModelID)
	}
	if !req.CloudTextConsent {
		return GatewayModel{}, errors.New("cloud text consent is required for inference")
	}
	if len(req.Messages) == 0 || len(req.Messages) > gatewayMaxMessages {
		return GatewayModel{}, fmt.Errorf("messages must be 1..%d", gatewayMaxMessages)
	}
	total := 0
	for _, m := range req.Messages {
		if m.Role != "system" && m.Role != "user" && m.Role != "assistant" {
			return GatewayModel{}, fmt.Errorf("unsupported message role %q", m.Role)
		}
		if m.Content == "" || utf8.RuneCountInString(m.Content) > gatewayMaxMessageChars {
			return GatewayModel{}, fmt.Errorf("message content must be 1..%d characters", gatewayMaxMessageChars)
		}
		total += utf8.RuneCountInString(m.Content)
	}
	if total > gatewayMaxTotalChars || total > model.MaxInputTokens {
		return GatewayModel{}, fmt.Errorf("prompt too large (%d characters; this model allows %d)", total, min(gatewayMaxTotalChars, model.MaxInputTokens))
	}
	if req.MaxOutputTokens <= 0 || req.MaxOutputTokens > min(gatewayMaxOutputTokens, model.MaxOutputTokens) {
		return GatewayModel{}, fmt.Errorf("max_output_tokens must be 1..%d for this model", min(gatewayMaxOutputTokens, model.MaxOutputTokens))
	}
	if req.DeadlineMS < gatewayMinDeadlineMS || req.DeadlineMS > gatewayMaxDeadlineMS {
		return GatewayModel{}, fmt.Errorf("deadline_ms must be %d..%d", gatewayMinDeadlineMS, gatewayMaxDeadlineMS)
	}
	return model, nil
}

// --- Fake adapter (deterministic CI) --------------------------------------------

// FakeAdapter is a deterministic provider for tests: it echoes a bounded
// summary and reports a fixed usage, or fails when the last user message
// starts with "FAIL:".
type FakeAdapter struct{}

// Complete implements InferenceAdapter.
func (FakeAdapter) Complete(ctx context.Context, model GatewayModel, _ string, messages []InferenceMessage, maxOutputTokens int) (*GatewayResponse, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}
	last := messages[len(messages)-1]
	if strings.HasPrefix(last.Content, "FAIL:") {
		return nil, errors.New("fake provider failure")
	}
	content := "fake:" + model.ModelID + ":" + strings.Join(strings.Fields(last.Content), " ")
	if runs := []rune(content); len(runs) > maxOutputTokens*4 {
		content = string(runs[:maxOutputTokens*4])
	}
	var prompt int64
	for _, m := range messages {
		prompt += int64(utf8.RuneCountInString(m.Content)/4 + 1)
	}
	return &GatewayResponse{
		Content:          content,
		PromptTokens:     prompt,
		CompletionTokens: int64(utf8.RuneCountInString(content)/4 + 1),
		FinishReason:     "stop",
	}, nil
}
