package pc

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func testConfig() *GatewayConfig {
	return &GatewayConfig{
		Models: []GatewayModel{
			{ProviderID: "fake-provider", ModelID: "fake-model", Adapter: "fake", MaxInputTokens: 4000, MaxOutputTokens: 512},
			{ProviderID: "cloud-provider", ModelID: "cloud-model", Adapter: "fake", MaxInputTokens: 4000, MaxOutputTokens: 512},
		},
		Quotas: []GatewayQuota{
			{ProviderID: "fake-provider", ModelID: "fake-model", AllowanceTokens: 1000, Period: "2026-12"},
			{ProviderID: "cloud-provider", ModelID: "cloud-model", AllowanceTokens: 1000, Period: "2026-12"},
		},
	}
}

func testGateway(t *testing.T, cfg *GatewayConfig, creds *CredentialStore) (*InferenceGateway, *QuotaLedger) {
	t.Helper()
	dir := t.TempDir()
	ledger, err := OpenQuotaLedger(dir, cfg.Quotas)
	if err != nil {
		t.Fatal(err)
	}
	return NewInferenceGateway(cfg, ledger, creds, nil), ledger
}

func validRequest() *GatewayRequest {
	return &GatewayRequest{
		RequestID: "req-1", ConversationID: "conv-1", AgentID: "general_assistant",
		ProviderID: "fake-provider", ModelID: "fake-model",
		Messages: []InferenceMessage{
			{Role: "system", Content: "You are Vanessa."},
			{Role: "user", Content: "hello there"},
		},
		MaxOutputTokens: 100, DeadlineMS: 5000, CloudTextConsent: true,
	}
}

func TestInferenceHappyPathChargesActualUsage(t *testing.T) {
	g, ledger := testGateway(t, testConfig(), nil)
	resp, err := g.Complete(context.Background(), validRequest())
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(resp.Content, "fake:fake-model:hello there") {
		t.Fatalf("unexpected content %q", resp.Content)
	}
	if resp.ProviderID != "fake-provider" || resp.ModelID != "fake-model" {
		t.Fatalf("identity not normalized: %+v", resp)
	}
	q, ok, err := ledger.Snapshot("fake-provider", "fake-model")
	if err != nil || !ok {
		t.Fatalf("snapshot: %v %v", ok, err)
	}
	if q.UsedTokens != resp.PromptTokens+resp.CompletionTokens {
		t.Fatalf("charged %d, provider reported %d", q.UsedTokens, resp.PromptTokens+resp.CompletionTokens)
	}
}

func TestInferenceRequiresConsent(t *testing.T) {
	g, ledger := testGateway(t, testConfig(), nil)
	req := validRequest()
	req.CloudTextConsent = false
	if _, err := g.Complete(context.Background(), req); err == nil || !strings.Contains(err.Error(), "consent") {
		t.Fatalf("expected consent error, got %v", err)
	}
	q, _, _ := ledger.Snapshot("fake-provider", "fake-model")
	if q.UsedTokens != 0 {
		t.Fatalf("rejected request must not be charged: %d", q.UsedTokens)
	}
}

func TestInferenceUnregisteredProviderOrModelFailsClosed(t *testing.T) {
	g, _ := testGateway(t, testConfig(), nil)
	req := validRequest()
	req.ProviderID = "unknown-provider"
	if _, err := g.Complete(context.Background(), req); err == nil || !strings.Contains(err.Error(), "not registered") {
		t.Fatalf("expected unregistered provider error, got %v", err)
	}
	req = validRequest()
	req.ModelID = "fake-model" // registered, but under a different provider
	req.ProviderID = "cloud-provider"
	if _, err := g.Complete(context.Background(), req); err == nil || !strings.Contains(err.Error(), "not registered") {
		t.Fatalf("expected cross-provider model rejection, got %v", err)
	}
}

func TestInferenceUnknownQuotaFailsClosed(t *testing.T) {
	cfg := testConfig()
	cfg.Quotas = cfg.Quotas[:1] // cloud-provider has no confirmed quota
	g, _ := testGateway(t, cfg, nil)
	req := validRequest()
	req.ProviderID = "cloud-provider"
	req.ModelID = "cloud-model"
	if _, err := g.Complete(context.Background(), req); err == nil || !strings.Contains(err.Error(), "quota unknown") {
		t.Fatalf("expected quota unknown error, got %v", err)
	}
}

func TestInferenceReserveIsProtected(t *testing.T) {
	cfg := testConfig()
	cfg.Quotas[0].UsedTokens = 699 // ceiling 800; estimate for validRequest is ~103
	g, _ := testGateway(t, cfg, nil)
	if _, err := g.Complete(context.Background(), validRequest()); err == nil || !strings.Contains(err.Error(), "reserve protected") {
		t.Fatalf("expected reserve protection, got %v", err)
	}
}

func TestInferenceBudgetsAndSizes(t *testing.T) {
	g, _ := testGateway(t, testConfig(), nil)
	cases := map[string]func(*GatewayRequest){
		"max_output_tokens": func(r *GatewayRequest) { r.MaxOutputTokens = 0 },
		"deadline_ms":       func(r *GatewayRequest) { r.DeadlineMS = 0 },
		"request_id":        func(r *GatewayRequest) { r.RequestID = "" },
		"role":              func(r *GatewayRequest) { r.Messages[1].Role = "tool" },
		"too large":         func(r *GatewayRequest) { r.Messages[1].Content = strings.Repeat("x", 9000) },
	}
	for name, mutate := range cases {
		req := validRequest()
		mutate(req)
		if _, err := g.Complete(context.Background(), req); err == nil {
			t.Errorf("%s: expected a validation error", name)
		}
	}
}

func TestInferenceFailureRefundsAndTypedError(t *testing.T) {
	g, ledger := testGateway(t, testConfig(), nil)
	req := validRequest()
	req.Messages[1].Content = "FAIL: please"
	_, err := g.Complete(context.Background(), req)
	if err == nil || !strings.Contains(err.Error(), "provider call failed") {
		t.Fatalf("expected provider failure, got %v", err)
	}
	q, _, _ := ledger.Snapshot("fake-provider", "fake-model")
	if q.UsedTokens != 0 {
		t.Fatalf("failed call must be refunded, got %d", q.UsedTokens)
	}
}

func TestInferenceDeadlineIsEnforced(t *testing.T) {
	cfg := testConfig()
	cfg.Models = append(cfg.Models, GatewayModel{
		ProviderID: "fake-provider", ModelID: "slow-model", Adapter: "slow",
		MaxInputTokens: 4000, MaxOutputTokens: 512,
	})
	cfg.Quotas = append(cfg.Quotas, GatewayQuota{
		ProviderID: "fake-provider", ModelID: "slow-model", AllowanceTokens: 1000, Period: "2026-12",
	})
	g, ledger := testGateway(t, cfg, nil)
	g.adapter["slow"] = slowAdapter{}
	req := validRequest()
	req.ModelID = "slow-model"
	req.DeadlineMS = 100
	_, err := g.Complete(context.Background(), req)
	if err == nil || !strings.Contains(err.Error(), "timed out") {
		t.Fatalf("expected timeout, got %v", err)
	}
	q, _, _ := ledger.Snapshot("fake-provider", "slow-model")
	if q.UsedTokens != 0 {
		t.Fatalf("timed-out call must be refunded, got %d", q.UsedTokens)
	}
}

type slowAdapter struct{}

func (slowAdapter) Complete(ctx context.Context, _ GatewayModel, _ string, _ []InferenceMessage, _ int) (*GatewayResponse, error) {
	<-ctx.Done()
	return nil, ctx.Err()
}

func TestCredentialStoreRefusesPermissiveFile(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "credentials.json")
	if err := os.WriteFile(path, []byte(`{"cloud-provider":"sk-test"}`), 0o644); err != nil {
		t.Fatal(err)
	}
	if runtime.GOOS != "windows" { // Windows has no Unix permission bits to check
		if _, err := OpenCredentialStore(path); err == nil || !strings.Contains(err.Error(), "readable by others") {
			t.Fatalf("expected permission refusal, got %v", err)
		}
	}
	// Missing file is an empty store (fake-only setups).
	if _, err := OpenCredentialStore(filepath.Join(dir, "absent.json")); err != nil {
		t.Fatalf("missing file should be an empty store: %v", err)
	}
}

func TestCredentialNeverAppearsInResponseOrError(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "credentials.json")
	secret := "sk-very-secret-value"
	if err := os.WriteFile(path, []byte(`{"fake-provider":"`+secret+`"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	creds, err := OpenCredentialStore(path)
	if err != nil {
		t.Fatal(err)
	}
	g, _ := testGateway(t, testConfig(), creds)
	resp, err := g.Complete(context.Background(), validRequest())
	if err != nil {
		t.Fatal(err)
	}
	raw, _ := json.Marshal(resp)
	if strings.Contains(string(raw), secret) {
		t.Fatal("credential leaked into the response")
	}
	req := validRequest()
	req.Messages[1].Content = "FAIL: leak check"
	if _, err := g.Complete(context.Background(), req); err == nil || strings.Contains(err.Error(), secret) {
		t.Fatalf("credential leaked (or missing error): %v", err)
	}
}

func TestChatOpOverServerRejectsUnknownFields(t *testing.T) {
	g, _ := testGateway(t, testConfig(), nil)
	worker, err := NewWorker("pc-1", t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	store, err := OpenDeviceStore(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	srv := NewServer(worker, store, "fp").WithInference(g)

	body, _ := json.Marshal(map[string]any{
		"request_id": "r", "conversation_id": "c", "agent_id": "a",
		"provider_id": "fake-provider", "model_id": "fake-model",
		"messages": []map[string]string{{"role": "user", "content": "hi"}},
		"max_output_tokens": 10, "deadline_ms": 1000, "cloud_text_consent": true,
		"base_url": "http://evil.example", // must be rejected: no arbitrary proxy
	})
	if resp := srv.handleChat(body); resp.OK {
		t.Fatalf("expected rejection of unknown field, got %s", resp.Body)
	}

	good, _ := json.Marshal(validRequest())
	resp := srv.handleChat(good)
	if !resp.OK {
		t.Fatalf("expected success, got %s", resp.Error)
	}
	var out GatewayResponse
	if err := json.Unmarshal(resp.Body, &out); err != nil || out.ProviderID != "fake-provider" {
		t.Fatalf("bad response: %s (%v)", resp.Body, err)
	}

	// Without inference configured the op is unavailable, not silently ignored.
	unconfigured := NewServer(worker, store, "fp")
	if resp := unconfigured.handleChat(good); resp.OK || !strings.Contains(resp.Error, "not configured") {
		t.Fatalf("expected not-configured error, got %+v", resp)
	}
}

func TestLoadGatewayConfigStrict(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "inference.json")
	write := func(s string) {
		if err := os.WriteFile(path, []byte(s), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write(`{"models":[{"provider_id":"p","model_id":"m","adapter":"fake","max_input_tokens":100,"max_output_tokens":10}],"extra":true}`)
	if _, err := LoadGatewayConfig(path); err == nil {
		t.Fatal("unknown top-level field must be rejected")
	}
	write(`{"models":[{"provider_id":"p","model_id":"m","adapter":"openai_compatible","base_url":"http://insecure","max_input_tokens":100,"max_output_tokens":10}]}`)
	if _, err := LoadGatewayConfig(path); err == nil || !strings.Contains(err.Error(), "https") {
		t.Fatalf("non-https base_url must be rejected, got %v", err)
	}
	write(`{"models":[{"provider_id":"p","model_id":"m","adapter":"fake","max_input_tokens":100,"max_output_tokens":10}],
	        "quotas":[{"provider_id":"p","model_id":"nope","allowance_tokens":10,"period":"2026-12"}]}`)
	if _, err := LoadGatewayConfig(path); err == nil || !strings.Contains(err.Error(), "unregistered") {
		t.Fatalf("quota for unregistered model must be rejected, got %v", err)
	}
	write(`{"models":[{"provider_id":"p","model_id":"m","adapter":"fake","max_input_tokens":100,"max_output_tokens":10}],
	        "quotas":[{"provider_id":"p","model_id":"m","allowance_tokens":10,"period":"2026-12"}]}`)
	if _, err := LoadGatewayConfig(path); err != nil {
		t.Fatalf("valid config rejected: %v", err)
	}
}

func TestQuotaLedgerPersistsAcrossInstances(t *testing.T) {
	dir := t.TempDir()
	cfg := testConfig()
	l1, err := OpenQuotaLedger(dir, cfg.Quotas)
	if err != nil {
		t.Fatal(err)
	}
	if err := l1.Charge("fake-provider", "fake-model", 120); err != nil {
		t.Fatal(err)
	}
	l2, err := OpenQuotaLedger(dir, cfg.Quotas) // re-open: must not reseed over usage
	if err != nil {
		t.Fatal(err)
	}
	q, ok, err := l2.Snapshot("fake-provider", "fake-model")
	if err != nil || !ok || q.UsedTokens != 120 {
		t.Fatalf("usage lost across instances: %+v %v %v", q, ok, err)
	}
	if err := l2.Charge("fake-provider", "fake-model", 10_000); err == nil {
		t.Fatal("charge beyond the allowance must be refused")
	}
}
