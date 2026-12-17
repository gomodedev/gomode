// Tests real peer connections, paced RTP, and local backend behavior over WebRTC.

//go:build integration

package voicertc

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/webrtc/v4"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"
)

func TestIntegrationVoiceRTCLocalStackPlaceholders(t *testing.T) {
	t.Parallel()
	t.Run("choices", testBridgeChoiceRuntime)

	t.Run("ASR", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		t.Cleanup(cancel)
		s := newVoiceRTCTestSession(ctx, t, newTestLocalStackBackend(t, newFixedLiveASR("smoke transcript"), &smokeLLM{text: "ack"}, placeholderTTS{}))
		s.writeMicAudio(ctx, t, 24)
		data := s.waitMessage(ctx, t, voicev3.MessageKindTranscriptDelta)
		var msg voicev3.TranscriptDelta
		if err := json.Unmarshal(data, &msg); err != nil {
			t.Fatal(err)
		}
		if msg.Speaker != voicev3.SpeakerUser || msg.Text != "smoke transcript" {
			t.Fatalf("transcript = %+v, want user smoke transcript", msg)
		}
	})

	t.Run("LLM", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		t.Cleanup(cancel)
		s := newVoiceRTCTestSession(ctx, t, newTestLocalStackBackend(t, newFixedLiveASR("hello"), &smokeLLM{text: "smoke llm response"}, placeholderTTS{}))
		s.writeMicAudio(ctx, t, 24)
		data := s.waitMessage(ctx, t, voicev3.MessageKindAssistantTextDelta)
		var msg voicev3.AssistantTextDelta
		if err := json.Unmarshal(data, &msg); err != nil {
			t.Fatal(err)
		}
		if msg.Text != "smoke llm response" {
			t.Fatalf("assistant text = %q, want smoke llm response", msg.Text)
		}
	})

	t.Run("TTS", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		t.Cleanup(cancel)
		s := newVoiceRTCTestSession(ctx, t, newTestLocalStackBackend(t, newFixedLiveASR("hello"), &smokeLLM{text: "smoke tts response"}, placeholderTTS{}))
		s.writeMicAudio(ctx, t, 24)
		s.waitMessage(ctx, t, voicev3.MessageKindSpeechStarted)
		select {
		case energy := <-s.remoteAudioEnergy:
			if energy < 1_000 {
				t.Fatalf("assistant RTP audio energy = %.0f, want audible signal", energy)
			}
		case err := <-s.mediaErrs:
			t.Fatal(err)
		case err := <-s.signalErrs:
			t.Fatal(err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
	})
	t.Run("speech with no trailing packets", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		const transcript = "DTX turn"
		s := newVoiceRTCTestSession(ctx, t, newTestLocalStackBackend(t, newFixedLiveASR(transcript), &smokeLLM{text: "ack"}, placeholderTTS{}))
		// TestMicAudioClock checks the turn timing with controlled timestamps.
		// Each burst here must produce its own user transcript while RTP is idle.
		var lastDraftID string
		for range 2 {
			s.writeMicAudio(ctx, t, 10)
			for {
				data := s.waitMessage(ctx, t, voicev3.MessageKindTranscriptDelta)
				var msg voicev3.TranscriptDelta
				if err := json.Unmarshal(data, &msg); err != nil {
					t.Fatal(err)
				}
				if msg.Speaker != voicev3.SpeakerUser {
					continue
				}
				if msg.Text != transcript || msg.DraftID == "" || msg.DraftID == lastDraftID {
					t.Fatalf("transcript = %+v, want %q with a new draft ID after %q", msg, transcript, lastDraftID)
				}
				lastDraftID = msg.DraftID
				break
			}
		}
	})
	t.Run("mute tool skips one microphone turn", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		t.Cleanup(cancel)
		conv := &fakeConversation{
			userStep: fakeLLMStep{reply: llmReply{toolCalls: []llmToolCall{{
				id: "mute-call", name: "mute", args: jsontext.Value(`{}`),
			}}}},
			toolResultStep: fakeLLMStep{reply: llmReply{text: "Okay."}},
		}
		b := newTestLocalStackBackend(t, newFixedLiveASR("speech"), fixedConversationLLM{conv: conv}, placeholderTTS{})
		s := newVoiceRTCTestSession(ctx, t, b)
		s.writeMicAudio(ctx, t, 24)
		s.waitMessage(ctx, t, voicev3.MessageKindToolCall)
		s.send(ctx, t, &voicev3.ToolResult{
			Kind: voicev3.MessageKindToolResult, ID: "mute-call", Name: "mute", Result: jsontext.Value(`{}`),
			IgnoreNextMicrophoneTurn: true,
		})
		s.waitMessage(ctx, t, voicev3.MessageKindSpeechEnded)

		s.writeMicAudio(ctx, t, 40)
		if got := conv.userCalls(); got != 1 {
			t.Fatalf("model received %d user turns after the skipped audio, want only the initial turn", got)
		}
		s.writeMicAudio(ctx, t, 24)
		s.waitMessage(ctx, t, voicev3.MessageKindToolCall)
		if got := conv.userCalls(); got != 2 {
			t.Fatalf("model received %d user turns, want the initial and following turns", got)
		}
	})
}

func TestIntegrationVoiceRTCGeminiMute(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	t.Cleanup(cancel)
	before := make(chan int, 1)
	after := make(chan struct{}, 1)
	b := newGeminiFixtureBackend(t, func(ctx context.Context, ws *websocket.Conn) {
		readRealtimeFixture(t, ctx, ws)
		writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
		writeRealtimeFixture(t, ctx, ws, `{"toolCall":{"functionCalls":[{"id":"mute-call","name":"mute","args":{}}]}}`)
		if msg := readRealtimeFixture(t, ctx, ws); msg["toolResponse"] == nil {
			t.Errorf("missing tool response: %v", msg)
			return
		}
		writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"turnComplete":true}}`)
		var audio int
		for {
			msg := readRealtimeFixture(t, ctx, ws)
			if msg == nil {
				return
			}
			if msg["clientContent"] != nil {
				before <- audio
				break
			}
			if msg["realtimeInput"] != nil {
				audio++
			}
		}
		if msg := readRealtimeFixture(t, ctx, ws); msg["realtimeInput"] == nil {
			t.Errorf("missing audio after mute: %v", msg)
			return
		}
		after <- struct{}{}
		<-ctx.Done()
	})
	br := newTestBridge(ctx, t, b)
	s := connectVoiceRTCClient(ctx, t, br.HandleOffer, &voicev3.SessionSetup{
		Kind:  voicev3.MessageKindSessionSetup,
		Voice: voicev3.VoiceConfig{Language: "en"},
		Tools: []voicev3.ToolDeclaration{{Name: "mute", Parameters: jsontext.Value(`{"type":"object"}`)}},
	})
	s.waitMessage(ctx, t, voicev3.MessageKindToolCall)
	s.send(ctx, t, &voicev3.ToolResult{
		Kind: voicev3.MessageKindToolResult, ID: "mute-call", Name: "mute", Result: jsontext.Value(`{}`),
		IgnoreNextMicrophoneTurn: true,
	})
	s.waitMessage(ctx, t, voicev3.MessageKindSpeechEnded)
	// The first burst is followed by a mid-utterance pause. The second ends
	// with enough silence to close the server-mode microphone gate.
	s.writeMicAudio(ctx, t, 28)
	s.writeMicAudio(ctx, t, 65)
	s.send(ctx, t, &voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate, Context: voicev3.Context{Text: "barrier"}})
	select {
	case n := <-before:
		if n != 0 {
			t.Fatalf("provider received %d microphone messages during the muted utterance", n)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	s.writeMicAudio(ctx, t, 12)
	select {
	case <-after:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

func TestIntegrationVoiceRTCClientClose(t *testing.T) {
	t.Parallel()
	b := &sessionContextConnector{ctx: make(chan context.Context, 1)}
	bridge := newTestBridge(t.Context(), t, b)
	client := dialVoiceRTCClient(t.Context(), t, bridge.HandleOffer)
	client.send(t.Context(), t, &voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Name: "local", Language: "en"}})
	ctx := <-b.ctx
	if err := client.pc.Close(); err != nil {
		t.Fatal(err)
	}
	<-ctx.Done()
	if got := context.Cause(ctx); got == nil || got.Error() != "client closed the WebRTC connection" {
		t.Fatalf("cause = %v, want the client close", got)
	}
}

func TestIntegrationStagedLanguageReachesClient(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	t.Cleanup(cancel)
	// The contributed staged choice; setup fails before any model request.
	b, err := newLlamaRealtimeBackend(ctx, testlog.New(t), &voicegateway.RealtimeConfig{
		ID:       "lfm3-audio-staged",
		Provider: "llamacpp", Server: "http://127.0.0.1:1", Model: "LiquidAI/LFM3-Audio-2B-GGUF/LFM3-Audio-2B-Q4_K_M.gguf",
		Slots:  1,
		Staged: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	// CloseAll closes b only once the bridge exists.
	br, err := newBridgeWithBackend(ctx, testlog.New(t), b, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
	if err != nil {
		t.Fatal(errors.Join(err, b.Close()))
	}
	t.Cleanup(func() { br.CloseAll(ctx) })
	s := dialVoiceRTCClient(ctx, t, br.HandleOffer)
	s.send(ctx, t, &voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Language: "fr-FR"}})
	for {
		select {
		case m := <-s.messages:
			if m.kind == voicev3.MessageKindSessionReady {
				t.Fatal("staged session accepted French")
			}
			if m.kind != voicev3.MessageKindError {
				continue
			}
			var msg voicev3.Error
			if err := json.Unmarshal(m.data, &msg); err != nil {
				t.Fatal(err)
			}
			if msg.Message != "session: LiquidAI/LFM3-Audio-2B-GGUF does not support French" {
				t.Fatalf("client error %q, want the model repository and language", msg.Message)
			}
			return
		case err := <-s.signalErrs:
			t.Fatal(err)
		case <-ctx.Done():
			t.Fatal("no client error for an unsupported staged language")
		}
	}
}

// sessionContextConnector exposes the session context each connection receives.
type sessionContextConnector struct {
	fakeBackendConnector

	ctx chan context.Context
}

func (b *sessionContextConnector) connect(ctx context.Context, id string, sink backendSink) (backendSession, error) {
	b.ctx <- ctx
	return b.fakeBackendConnector.connect(ctx, id, sink)
}

func testBridgeChoiceRuntime(t *testing.T) {
	t.Parallel()
	first := &fakeBackendConnector{}
	second := &fakeBackendConnector{}
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	b, err := newBridgeWithBackend(ctx, testlog.New(t), first, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	var firstID, secondID string
	t.Cleanup(func() {
		b.CloseAll(ctx)
		if first.session == nil || second.session == nil || first.session.id != firstID || second.session.id != secondID {
			t.Error("sessions were not routed to their selected backends")
		}
		if !first.closed || !second.closed {
			t.Fatal("shutdown did not close all choice backends")
		}
	})
	b.backends["second"] = second
	b.choices.Choices = append(b.choices.Choices, voicev3.VoiceChoice{ID: "second", Label: "Second", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}})
	if _, _, err := b.HandleChoiceOffer(ctx, "", "missing"); err == nil {
		t.Fatal("unknown choice accepted")
	}
	one := connectVoiceRTCClient(ctx, t, b.HandleOffer, &voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
	two := connectVoiceRTCClient(ctx, t, func(ctx context.Context, sdp string) (string, string, error) {
		return b.HandleChoiceOffer(ctx, sdp, "second")
	}, &voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
	firstID, secondID = one.sessionID, two.sessionID
	b.Close(one.sessionID)
	diagnostics := b.DiagnoseVoiceRTC(ctx, two.sessionID, &voicev3.VoiceRTCClientDiagnostics{})
	if !diagnostics.Server.SessionFound {
		t.Fatal("closing first choice closed second session")
	}
}

func TestIntegrationVoiceRTCRenegotiation(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	backend := &kindRecordingConnector{kinds: make(chan voicev3.MessageKind, 8)}
	b := newTestBridge(ctx, t, backend)
	client := connectVoiceRTCClient(ctx, t, b.HandleOffer, &voicev3.SessionSetup{
		Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Name: "local", Language: "en"}, Renegotiation: true,
	})
	var offer voicev3.RTCOffer
	if err := json.Unmarshal(client.waitMessage(ctx, t, voicev3.MessageKindRTCOffer), &offer); err != nil {
		t.Fatal(err)
	}
	// The fake backend takes 16 kHz microphone audio.
	if got, ok := opusFmtp(offer.SDP); !ok || got != "useinbandfec=1;usedtx=1;maxplaybackrate=16000" {
		t.Fatalf("rtc.offer opus fmtp = %q", got)
	}
	if err := client.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer.SDP}); err != nil {
		t.Fatal(err)
	}
	answer, err := client.pc.CreateAnswer(nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := client.pc.SetLocalDescription(answer); err != nil {
		t.Fatal(err)
	}
	client.send(ctx, t, &voicev3.RTCAnswer{Kind: voicev3.MessageKindRTCAnswer, SDP: client.pc.LocalDescription().SDP})
	// The data channel delivers in order, so the gateway has applied the
	// answer once the backend sees the next message.
	client.send(ctx, t, &voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate})
	for _, want := range []voicev3.MessageKind{voicev3.MessageKindSessionSetup, voicev3.MessageKindContextUpdate} {
		select {
		case got := <-backend.kinds:
			if got != want {
				t.Fatalf("backend received %s, want %s", got, want)
			}
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
	}
	// Pion updates the cached diagnostics through an asynchronous callback.
	ticker := time.NewTicker(time.Millisecond)
	t.Cleanup(ticker.Stop)
	for {
		got := b.DiagnoseVoiceRTC(ctx, client.sessionID, nil).Server.SignalingState
		if got == voicev3.VoiceRTCSignalingState(webrtc.SignalingStateStable.String()) {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("gateway signaling state %q after rtc.answer", got)
		case <-ticker.C:
		}
	}
	// The fake backend echoes microphone PCM, so audio survives renegotiation.
	client.writeMicAudio(ctx, t, 25)
	select {
	case <-client.remoteAudioEnergy:
	case err := <-client.mediaErrs:
		t.Fatal(err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

// kindRecordingConnector reports the kind of each client message its sessions
// receive.
type kindRecordingConnector struct {
	fakeBackendConnector

	kinds chan voicev3.MessageKind
}

func (b *kindRecordingConnector) connect(ctx context.Context, id string, sink backendSink) (backendSession, error) {
	s, err := b.fakeBackendConnector.connect(ctx, id, sink)
	if err != nil {
		return nil, err
	}
	fs, ok := s.(*fakeBackendSession)
	if !ok {
		return nil, errors.Join(fmt.Errorf("session is %T", s), s.close())
	}
	return &kindRecordingSession{fakeBackendSession: fs, kinds: b.kinds}, nil
}

type kindRecordingSession struct {
	*fakeBackendSession

	kinds chan voicev3.MessageKind
}

func (s *kindRecordingSession) acceptClientMessage(ctx context.Context, data []byte) error {
	var env voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return err
	}
	s.kinds <- env.Kind
	return s.fakeBackendSession.acceptClientMessage(ctx, data)
}
