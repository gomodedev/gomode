// Tests the Android voice fixture service and gateway.

// Copyright 2026 Marc-Antoine Ruel. All Rights Reserved. Use of this
// source code is governed by the GNU Affero General Public License v3 that
// can be found in the LICENSE file.

package main

import (
	"bytes"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/testlog"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
)

func TestFixtureFrontendPreparation(t *testing.T) {
	srv := newFixture(t)
	resp, err := httpPost(t, srv.URL+"/fixture/config", "application/json", strings.NewReader(`{"frontendBlocked":true}`))
	if err != nil {
		t.Fatal(err)
	}
	if err := resp.Body.Close(); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	var workers sync.WaitGroup
	t.Cleanup(workers.Wait)
	t.Cleanup(cancel)
	type outcome struct {
		body []byte
		err  error
	}
	done := make(chan outcome, 1)
	workers.Go(func() {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL+"/fixture/frontend", http.NoBody)
		if err != nil {
			done <- outcome{err: err}
			return
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			done <- outcome{err: err}
			return
		}
		body, err := io.ReadAll(io.LimitReader(resp.Body, 1024))
		if closeErr := resp.Body.Close(); err == nil {
			err = closeErr
		}
		done <- outcome{body: body, err: err}
	})
	for {
		resp, err := httpGet(t, srv.URL+"/fixture/stats")
		if err != nil {
			t.Fatal(err)
		}
		var stats fixtureStats
		err = json.UnmarshalRead(resp.Body, &stats)
		if closeErr := resp.Body.Close(); err == nil {
			err = closeErr
		}
		if err != nil {
			t.Fatal(err)
		}
		if stats.FrontendPreparations == 1 {
			break
		}
		if err := ctx.Err(); err != nil {
			t.Fatal(err)
		}
	}
	select {
	case result := <-done:
		t.Fatalf("frontend completed before release: %s, %v", result.body, result.err)
	default:
	}
	resp, err = httpPost(t, srv.URL+"/fixture/config", "application/json", strings.NewReader(`{"frontendBlocked":false}`))
	if err != nil {
		t.Fatal(err)
	}
	if err := resp.Body.Close(); err != nil {
		t.Fatal(err)
	}
	result := <-done
	if result.err != nil {
		t.Fatal(result.err)
	}
	if string(bytes.TrimSpace(result.body)) != "[]" {
		t.Fatalf("initial empty frontend data = %q, want []", result.body)
	}
}

func newFixture(t *testing.T) *httptest.Server {
	t.Helper()
	f := &fixture{log: testlog.New(t)}
	srv := httptest.NewServer(f.routes())
	t.Cleanup(srv.Close)
	return srv
}

func TestFixtureSettingsValidate(t *testing.T) {
	t.Parallel()
	f := &fixture{}
	settings := f.settingsDocument()
	if err := settings.Validate(); err != nil {
		t.Fatalf("settings document does not validate: %v", err)
	}
	if len(settings.WebShell.ToolGroups) != 1 {
		t.Fatalf("toolGroups = %d, want 1", len(settings.WebShell.ToolGroups))
	}
}

// rpcResponse is a JSON-RPC response with its result and error left raw so a
// test can inspect the fields the app's generated DTOs require.
type rpcResponse struct {
	ID     int            `json:"id"`
	Result jsontext.Value `json:"result"`
	Error  jsontext.Value `json:"error"`
}

func httpGet(t *testing.T, url string) (*http.Response, error) {
	req, err := http.NewRequestWithContext(t.Context(), http.MethodGet, url, http.NoBody)
	if err != nil {
		return nil, err
	}
	return http.DefaultClient.Do(req)
}

func httpPost(t *testing.T, url, contentType string, body io.Reader) (*http.Response, error) {
	req, err := http.NewRequestWithContext(t.Context(), http.MethodPost, url, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", contentType)
	return http.DefaultClient.Do(req)
}

func TestFixtureServesSettings(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	resp, err := httpGet(t, srv.URL+"/.well-known/gomode.json")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status = %d, want 200", resp.StatusCode)
	}
	var got gomode.Settings
	if err := json.UnmarshalRead(resp.Body, &got); err != nil {
		t.Fatal(err)
	}
	if got.Service != "gomode-fixture" {
		t.Fatalf("service = %q", got.Service)
	}
	if got.WebShell.VoiceGateway.URL != "/" {
		t.Fatalf("voiceGateway.url = %q, want /", got.WebShell.VoiceGateway.URL)
	}
}

func TestFixtureVoiceChoices(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	resp, err := httpGet(t, srv.URL+"/api/voicegateway/v2/voice/choices")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = resp.Body.Close() })
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status = %d, want 200", resp.StatusCode)
	}
	var catalog voicev2.VoiceChoicesResp
	if err := json.UnmarshalRead(resp.Body, &catalog); err != nil {
		t.Fatal(err)
	}
	if len(catalog.Choices) != 1 || catalog.Choices[0].ID != catalog.DefaultChoiceID(voicev2.VoiceTransportText) ||
		catalog.Choices[0].ID != catalog.DefaultChoiceID(voicev2.VoiceTransportWebRTC) {
		t.Fatalf("catalog must select its single fixture choice: %+v", catalog)
	}
	choice := catalog.Choices[0]
	if got := choice.Transports; len(got) != 2 || got[0] != voicev2.VoiceTransportText || got[1] != voicev2.VoiceTransportWebRTC {
		t.Fatalf("fixture transports = %v, want text and WebRTC", got)
	}
	// Android resolves mixed stage owners only for a composable choice listing them and their models.
	if !choice.Composable || len(choice.SpeechModes) != 4 || len(catalog.RecognitionModels) != 1 || len(catalog.SynthesisModels) != 1 {
		t.Fatalf("fixture must offer every stage owner with gateway models: %+v", catalog)
	}
}

// TestFixtureMCPResultsAreComplete pins the fields the app's generated DTOs
// require; a missing one fails deserialization on the device.
func TestFixtureMCPResultsAreComplete(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	for _, tc := range []struct {
		method string
		fields []string
	}{
		{method: "server/discover", fields: []string{"resultType", "supportedVersions", "capabilities", "serverInfo", "ttlMs", "cacheScope", "instructions"}},
		{method: "tools/list", fields: []string{"resultType", "tools", "ttlMs", "cacheScope"}},
		{method: "resources/list", fields: []string{"resultType", "resources", "ttlMs", "cacheScope"}},
	} {
		t.Run(tc.method, func(t *testing.T) {
			t.Parallel()
			body := `{"jsonrpc":"2.0","id":7,"method":"` + tc.method + `","params":{}}`
			resp, err := httpPost(t, srv.URL+"/api/mcp", "application/json", strings.NewReader(body))
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = resp.Body.Close() }()
			var envelope rpcResponse
			if err := json.UnmarshalRead(resp.Body, &envelope); err != nil {
				t.Fatal(err)
			}
			if envelope.ID != 7 {
				t.Fatalf("id = %d, want 7", envelope.ID)
			}
			if len(envelope.Error) != 0 {
				t.Fatalf("error = %s, want a result", envelope.Error)
			}
			var fields map[string]jsontext.Value
			if err := json.Unmarshal(envelope.Result, &fields); err != nil {
				t.Fatal(err)
			}
			for _, field := range tc.fields {
				if _, ok := fields[field]; !ok {
					t.Errorf("%s result is missing %q: %s", tc.method, field, envelope.Result)
				}
			}
		})
	}
}

func TestFixtureMCPUnknownMethod(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	body := `{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{}}`
	resp, err := httpPost(t, srv.URL+"/api/mcp", "application/json", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = resp.Body.Close() }()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(data), `"error"`) {
		t.Fatalf("response = %s, want a JSON-RPC error", data)
	}
}

// TestFixtureTextSession drives the message sequence the app performs on connect.
func TestFixtureTextSession(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	ctx := t.Context()
	conn, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(srv.URL, "http")+"/api/voicegateway/v2/voice/text", nil)
	if resp != nil && resp.Body != nil {
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = conn.CloseNow() }()

	write := func(msg any) {
		t.Helper()
		data, err := json.Marshal(msg)
		if err != nil {
			t.Fatal(err)
		}
		if err := conn.Write(ctx, websocket.MessageText, data); err != nil {
			t.Fatal(err)
		}
	}
	read := func() voicev2.MessageEnvelope {
		t.Helper()
		_, data, err := conn.Read(ctx)
		if err != nil {
			t.Fatal(err)
		}
		var env voicev2.MessageEnvelope
		if err := json.Unmarshal(data, &env); err != nil {
			t.Fatal(err)
		}
		return env
	}

	write(voicev2.SessionSetup{Kind: voicev2.MessageKindSessionSetup})
	if got := read().Kind; got != voicev2.MessageKindSessionReady {
		t.Fatalf("after setup: kind = %q, want %q", got, voicev2.MessageKindSessionReady)
	}

	write(voicev2.UserMessage{Kind: voicev2.MessageKindUserMessage, Text: "hi"})
	want := []voicev2.MessageKind{
		voicev2.MessageKindTurnStatus,
		voicev2.MessageKindAssistantTextDelta,
		voicev2.MessageKindTurnStatus,
	}
	for i, kind := range want {
		if got := read().Kind; got != kind {
			t.Fatalf("turn message %d: kind = %q, want %q", i, got, kind)
		}
	}
}

func TestFixtureRejectsInvalidOffer(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	resp, err := httpPost(t, srv.URL+"/api/voicegateway/v2/voice/rtc/offer", "application/json", bytes.NewReader([]byte(`{"sdp":"v=0"}`)))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("status = %d, want %d", resp.StatusCode, http.StatusBadRequest)
	}
}

func TestFixtureSettingsGate(t *testing.T) {
	config := func(t *testing.T, url, body string) {
		resp, err := httpPost(t, url+"/fixture/config", "application/json", strings.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		if err := resp.Body.Close(); err != nil {
			t.Fatal(err)
		}
	}
	stats := func(t *testing.T, url string) fixtureStats {
		resp, err := httpGet(t, url+"/fixture/stats")
		if err != nil {
			t.Fatal(err)
		}
		var s fixtureStats
		err = json.UnmarshalRead(resp.Body, &s)
		if closeErr := resp.Body.Close(); err == nil {
			err = closeErr
		}
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	// start issues a settings request and returns its status once it ends.
	start := func(t *testing.T, ctx context.Context, url string) <-chan int {
		done := make(chan int, 1)
		var workers sync.WaitGroup
		t.Cleanup(workers.Wait)
		workers.Go(func() {
			req, err := http.NewRequestWithContext(ctx, http.MethodGet, url+"/.well-known/gomode.json", http.NoBody)
			if err != nil {
				done <- -1
				return
			}
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				done <- 0
				return
			}
			_ = resp.Body.Close()
			done <- resp.StatusCode
		})
		for stats(t, url).SettingsRequests == 0 {
			if err := t.Context().Err(); err != nil {
				t.Fatal(err)
			}
		}
		return done
	}
	t.Run("valid", func(t *testing.T) {
		t.Run("served", func(t *testing.T) {
			srv := newFixture(t)
			config(t, srv.URL, `{"settingsBlocked":true}`)
			done := start(t, t.Context(), srv.URL)
			// Opening another gate must leave this one closed.
			config(t, srv.URL, `{"frontendBlocked":false}`)
			select {
			case code := <-done:
				t.Fatalf("settings completed before release with status %d", code)
			default:
			}
			config(t, srv.URL, `{"settingsBlocked":false}`)
			if code := <-done; code != http.StatusOK {
				t.Fatalf("status = %d, want 200", code)
			}
			if s := stats(t, srv.URL); s.SettingsServed != 1 || s.SettingsAbandoned != 0 {
				t.Fatalf("served=%d abandoned=%d, want 1 and 0", s.SettingsServed, s.SettingsAbandoned)
			}
		})
		t.Run("abandoned", func(t *testing.T) {
			srv := newFixture(t)
			config(t, srv.URL, `{"settingsBlocked":true}`)
			ctx, cancel := context.WithCancel(t.Context())
			done := start(t, ctx, srv.URL)
			cancel()
			<-done
			for {
				s := stats(t, srv.URL)
				if s.SettingsAbandoned == 1 {
					if s.SettingsServed != 0 {
						t.Fatalf("served = %d, want 0", s.SettingsServed)
					}
					break
				}
				if err := t.Context().Err(); err != nil {
					t.Fatal(err)
				}
			}
		})
	})
}

func TestProductionGateway(t *testing.T) {
	t.Parallel()
	f := &fixture{log: testlog.New(t)}
	production, err := newProductionGateway(t.Context(), f)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := production.close(context.WithoutCancel(t.Context())); err != nil {
			t.Error(err)
		}
	})
	srv := httptest.NewServer(production.routes(f.routes()))
	t.Cleanup(srv.Close)

	t.Run("advertises the production choice with gateway stages", func(t *testing.T) {
		resp, err := httpGet(t, srv.URL+"/api/voicegateway/v2/voice/choices")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = resp.Body.Close() })
		var catalog voicev2.VoiceChoicesResp
		if err := json.UnmarshalRead(resp.Body, &catalog); err != nil {
			t.Fatal(err)
		}
		if len(catalog.Choices) != 1 || catalog.Choices[0].ID != "production" ||
			catalog.DefaultChoiceID(voicev2.VoiceTransportWebRTC) != "production" {
			t.Fatalf("production catalog = %+v", catalog)
		}
		if len(catalog.RecognitionModels) != 1 || catalog.RecognitionModels[0].ID != "production-asr" {
			t.Fatalf("production recognition models = %+v", catalog.RecognitionModels)
		}
		if len(catalog.SynthesisModels) != 1 || catalog.SynthesisModels[0].ID != "production-tts" {
			t.Fatalf("production synthesis models = %+v", catalog.SynthesisModels)
		}
	})
	t.Run("serves the fixture service routes", func(t *testing.T) {
		resp, err := httpGet(t, srv.URL+"/.well-known/gomode.json")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = resp.Body.Close() })
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("settings status = %d", resp.StatusCode)
		}
	})
}

func TestProductionRecorder(t *testing.T) {
	t.Parallel()
	f := &fixture{}
	log := slog.New(productionRecorder{Handler: testlog.New(t).Handler(), fixture: f}).With("component", "test")
	log.Info("voicertc: session cleaned up", "session", "s1", "cause", errors.New("client closed the WebRTC connection"))
	log.Info("voicertc: data channel closed", "session", "s1")
	log.Info("voicertc: microphone rate renegotiated", "session", "s1")
	if got := f.stats.ProductionCleanups; len(got) != 1 || got[0] != "client closed the WebRTC connection" {
		t.Fatalf("cleanups = %q", got)
	}
	if got := f.stats.ProductionRenegotiations; got != 1 {
		t.Fatalf("renegotiations = %d", got)
	}
}
