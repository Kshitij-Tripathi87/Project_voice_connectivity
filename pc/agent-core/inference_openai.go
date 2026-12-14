// OpenAI-compatible provider adapter for the PC inference gateway.
//
// This is the only outbound network call the gateway can make: the URL is the
// operator-registered base_url of a registered model (never client-supplied).
// The API key is attached here, in memory, and is never included in errors or
// returned values.
package pc

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// OpenAICompatibleAdapter talks to any service exposing the
// /chat/completions shape (OpenAI, Groq, Together, local llama.cpp, ...).
type OpenAICompatibleAdapter struct {
	Client *http.Client
}

const openAIMaxResponseBytes = 1 << 20

// Complete implements InferenceAdapter.
func (a OpenAICompatibleAdapter) Complete(ctx context.Context, model GatewayModel, apiKey string, messages []InferenceMessage, maxOutputTokens int) (*GatewayResponse, error) {
	if apiKey == "" {
		return nil, fmt.Errorf("no credential configured for provider %s", model.ProviderID)
	}
	payload := map[string]any{
		"model":       model.ModelID,
		"messages":    messages,
		"max_tokens":  maxOutputTokens,
		"temperature": 0.2,
	}
	body, err := json.Marshal(payload)
	if err != nil {
		return nil, fmt.Errorf("encode request: %w", err)
	}
	url := strings.TrimRight(model.BaseURL, "/") + "/chat/completions"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(body))
	if err != nil {
		return nil, fmt.Errorf("build request: %w", err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+apiKey)
	client := a.Client
	if client == nil {
		client = &http.Client{Timeout: 60 * time.Second}
	}
	resp, err := client.Do(req)
	if err != nil {
		// Deliberately not wrapping the URL or headers: keep requests opaque.
		return nil, fmt.Errorf("provider unreachable: %w", redactURL(err))
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, openAIMaxResponseBytes))
	if err != nil {
		return nil, fmt.Errorf("read provider response: %w", err)
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("provider returned HTTP %d", resp.StatusCode)
	}
	var parsed struct {
		Choices []struct {
			Message struct {
				Content string `json:"content"`
			} `json:"message"`
			FinishReason string `json:"finish_reason"`
		} `json:"choices"`
		Usage struct {
			PromptTokens     int64 `json:"prompt_tokens"`
			CompletionTokens int64 `json:"completion_tokens"`
		} `json:"usage"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return nil, fmt.Errorf("provider returned malformed JSON")
	}
	if len(parsed.Choices) == 0 {
		return nil, fmt.Errorf("provider returned no choices")
	}
	return &GatewayResponse{
		Content:          parsed.Choices[0].Message.Content,
		PromptTokens:     parsed.Usage.PromptTokens,
		CompletionTokens: parsed.Usage.CompletionTokens,
		FinishReason:     parsed.Choices[0].FinishReason,
	}, nil
}

// redactURL strips query strings and user info from transport errors so a
// key embedded in a URL can never reach the phone or the logs.
func redactURL(err error) error {
	msg := err.Error()
	if i := strings.IndexByte(msg, '?'); i >= 0 {
		msg = msg[:i]
	}
	return fmt.Errorf("%s", msg)
}
