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
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/mcp"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

func TestFixtureFrontendPreparation(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	resp, err := httpPost(t, srv.URL+"/fixture/config", strings.NewReader(`{"frontendBlocked":true}`))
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
	resp, err = httpPost(t, srv.URL+"/fixture/config", strings.NewReader(`{"frontendBlocked":false}`))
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

// httpPost posts a JSON body to url.
func httpPost(t *testing.T, url string, body io.Reader) (*http.Response, error) {
	req, err := http.NewRequestWithContext(t.Context(), http.MethodPost, url, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	return http.DefaultClient.Do(req)
}

func TestFixtureServesSettings(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	resp, err := httpGet(t, srv.URL+"/.well-known/gomode.json")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = resp.Body.Close() })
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
	resp, err := httpGet(t, srv.URL+"/api/voicegateway/v3/voice/choices")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = resp.Body.Close() })
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status = %d, want 200", resp.StatusCode)
	}
	var catalog voicev3.VoiceChoicesResp
	if err := json.UnmarshalRead(resp.Body, &catalog); err != nil {
		t.Fatal(err)
	}
	if len(catalog.Choices) != 1 || catalog.Choices[0].ID != catalog.DefaultChoiceID(voicev3.VoiceTransportText) ||
		catalog.Choices[0].ID != catalog.DefaultChoiceID(voicev3.VoiceTransportWebRTC) {
		t.Fatalf("catalog must select its single fixture choice: %+v", catalog)
	}
	choice := catalog.Choices[0]
	if got := choice.Transports; len(got) != 2 || got[0] != voicev3.VoiceTransportText || got[1] != voicev3.VoiceTransportWebRTC {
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
			resp, err := httpPost(t, srv.URL+"/api/mcp", strings.NewReader(body))
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = resp.Body.Close() })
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
	body := `{"jsonrpc":"2.0","id":3,"method":"prompts/list","params":{}}`
	resp, err := httpPost(t, srv.URL+"/api/mcp", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = resp.Body.Close() })
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(data), `"error"`) {
		t.Fatalf("response = %s, want a JSON-RPC error", data)
	}
}

// TestFixtureToolCall checks the read-only tool clients declare async:
// it answers no caller that abandons it, and records the cancellation.
func TestFixtureToolCall(t *testing.T) {
	t.Parallel()
	t.Run("cancelled", func(t *testing.T) {
		t.Parallel()
		f := &fixture{log: testlog.New(t)}
		ctx, cancel := context.WithCancel(t.Context())
		cancel()
		if result, ok := f.callTool(ctx, fixtureLookupTool); ok {
			t.Fatalf("abandoned lookup answered %+v", result)
		}
		if got := f.stats.MCPToolCallsCancelled; !slices.Equal(got, []string{fixtureLookupTool}) {
			t.Fatalf("cancelled = %q", got)
		}
	})
	t.Run("note", func(t *testing.T) {
		t.Parallel()
		f := &fixture{log: testlog.New(t)}
		result, ok := f.callTool(t.Context(), fixtureNoteTool)
		if r, isResult := result.(mcp.ToolCallResult); !ok || !isResult || r.IsError {
			t.Fatalf("note = %+v, %v", result, ok)
		}
		if got := f.stats.MCPToolCalls; !slices.Equal(got, []string{fixtureNoteTool}) {
			t.Fatalf("calls = %q", got)
		}
	})
}

// TestFixtureTextSession drives the message sequence the app performs on connect.
func TestFixtureTextSession(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	ctx := t.Context()
	conn, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(srv.URL, "http")+"/api/voicegateway/v3/voice/session?transport=text",
		&websocket.DialOptions{Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()}})
	if resp != nil && resp.Body != nil {
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.CloseNow() })

	write := func(msg any) {
		data, err := json.Marshal(msg)
		if err != nil {
			t.Fatal(err)
		}
		if err := conn.Write(ctx, websocket.MessageText, data); err != nil {
			t.Fatal(err)
		}
	}
	read := func() voicev3.MessageEnvelope {
		_, data, err := conn.Read(ctx)
		if err != nil {
			t.Fatal(err)
		}
		var env voicev3.MessageEnvelope
		if err := json.Unmarshal(data, &env); err != nil {
			t.Fatal(err)
		}
		return env
	}

	write(voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
	if got := read().Kind; got != voicev3.MessageKindSessionReady {
		t.Fatalf("after setup: kind = %q, want %q", got, voicev3.MessageKindSessionReady)
	}

	write(voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "hi"})
	want := []voicev3.MessageKind{
		voicev3.MessageKindTurnStatus,
		voicev3.MessageKindAssistantTextDelta,
		voicev3.MessageKindTurnStatus,
	}
	for i, kind := range want {
		if got := read().Kind; got != kind {
			t.Fatalf("turn message %d: kind = %q, want %q", i, got, kind)
		}
	}

	resp, err = httpPost(t, srv.URL+"/fixture/cancel", strings.NewReader(`{"id":"call-1"}`))
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("cancel: HTTP %d", resp.StatusCode)
	}
	_, data, err := conn.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var cancel voicev3.ToolCancel
	if err := json.Unmarshal(data, &cancel); err != nil {
		t.Fatal(err)
	}
	if cancel.Kind != voicev3.MessageKindToolCancel || cancel.ID != "call-1" {
		t.Fatalf("cancel = %s", data)
	}
}

func TestFixtureWebRTCSession(t *testing.T) {
	t.Parallel()
	srv := newFixture(t)
	url := "ws" + strings.TrimPrefix(srv.URL, "http") + "/api/voicegateway/v3/voice/session?transport=webrtc"
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		ctx := t.Context()
		conn, resp, err := websocket.Dial(ctx, url, &websocket.DialOptions{Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()}})
		if resp != nil && resp.Body != nil {
			_ = resp.Body.Close()
		}
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = conn.CloseNow() })
		write := func(msg any) {
			data, err := json.Marshal(msg)
			if err != nil {
				t.Fatal(err)
			}
			if err := conn.Write(ctx, websocket.MessageText, data); err != nil {
				t.Fatal(err)
			}
		}
		write(voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		_, data, err := conn.Read(ctx)
		if err != nil {
			t.Fatal(err)
		}
		var plan voicev3.PeerPlan
		if err := json.Unmarshal(data, &plan); err != nil {
			t.Fatal(err)
		}
		if plan.Kind != voicev3.MessageKindPeerPlan || plan.ID == "" || plan.Remote != voicev3.PeerRemoteGateway {
			t.Fatalf("plan = %s", data)
		}
		// An offer pion cannot parse ends the session with an error, as the gateway's media failure does.
		write(voicev3.PeerOffer{Kind: voicev3.MessageKindPeerOffer, PlanID: plan.ID, SDP: "v=0"})
		if _, data, err = conn.Read(ctx); err != nil {
			t.Fatal(err)
		}
		var failure voicev3.Error
		if err := json.Unmarshal(data, &failure); err != nil {
			t.Fatal(err)
		}
		if failure.Kind != voicev3.MessageKindError || failure.Recoverable {
			t.Fatalf("after an invalid offer: %s", data)
		}
		if _, _, err := conn.Read(ctx); err == nil {
			t.Fatal("the session outlived its failed offer")
		}
	})
	t.Run("requires the session subprotocol", func(t *testing.T) {
		t.Parallel()
		resp, err := httpGet(t, srv.URL+"/api/voicegateway/v3/voice/session?transport=webrtc")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = resp.Body.Close() })
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatalf("status = %d, want %d", resp.StatusCode, http.StatusBadRequest)
		}
	})
}

func TestFixtureSettingsGate(t *testing.T) {
	t.Parallel()
	config := func(t *testing.T, url, body string) {
		resp, err := httpPost(t, url+"/fixture/config", strings.NewReader(body))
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
		t.Parallel()
		t.Run("served", func(t *testing.T) {
			t.Parallel()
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
			t.Parallel()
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
		t.Parallel()
		resp, err := httpGet(t, srv.URL+"/api/voicegateway/v3/voice/choices")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = resp.Body.Close() })
		var catalog voicev3.VoiceChoicesResp
		if err := json.UnmarshalRead(resp.Body, &catalog); err != nil {
			t.Fatal(err)
		}
		// The native audio choice takes the WebRTC default; separate stages pick the composable one.
		ids := make([]string, len(catalog.Choices))
		for i := range catalog.Choices {
			ids[i] = catalog.Choices[i].ID
		}
		if !slices.Equal(ids, []string{providerChoiceID, duplexChoiceID, turnChoiceID, "production"}) ||
			catalog.Choices[0].Media != voicev3.PeerRemoteProvider || catalog.Choices[1].Media != voicev3.PeerRemoteProvider ||
			catalog.Choices[2].Media != voicev3.PeerRemoteProvider ||
			catalog.DefaultChoiceID(voicev3.VoiceTransportText) != "production" {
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
		t.Parallel()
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
	log.Info("voicertc: peer answered", "session", "s1", "plan", "p1", "maxPlaybackRate", 16000)
	if got := f.stats.ProductionCleanups; len(got) != 1 || got[0] != "client closed the WebRTC connection" {
		t.Fatalf("cleanups = %q", got)
	}
	if got := f.stats.ProductionMicrophoneRates; len(got) != 1 || got[0] != 16000 {
		t.Fatalf("microphone rates = %v", got)
	}
}
