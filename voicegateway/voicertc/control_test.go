// Tests for sessions on the control WebSocket: media negotiation, resume and session end.

package voicertc

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json/v2"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/maruel/apisdkgen/apidto"
	"github.com/pion/webrtc/v4"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

func TestControlSession(t *testing.T) {
	t.Parallel()
	t.Run("text resumes a dropped connection and keeps the conversation", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		conv := &fakeConversation{userStep: fakeLLMStep{deltas: []string{"Ready."}, reply: llmReply{text: "Ready."}}}
		bridge := newTestTextBridge(t, fixedConversationLLM{conv: conv})
		url := controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportText, Owner: "owner"})
		conn := dialControl(ctx, t, url)
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		received, data := readUntilReady(ctx, t, conn)
		var ready voicev3.SessionReady
		if err := json.Unmarshal(data, &ready); err != nil || ready.ResumeToken == "" {
			t.Fatalf("session.ready = %s, want a resume token", data)
		}
		_ = conn.CloseNow()

		// Another owner cannot take the session over.
		other := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportText, Owner: "other"}))
		writeMessage(t, ctx, other, voicev3.SessionResume{Kind: voicev3.MessageKindSessionResume, ResumeToken: ready.ResumeToken, Received: received})
		expectKind(t, ctx, other, voicev3.MessageKindError)

		// The client claims it missed session.ready, which comes again without
		// the token.
		conn = dialControl(ctx, t, url)
		writeMessage(t, ctx, conn, voicev3.SessionResume{Kind: voicev3.MessageKindSessionResume, ResumeToken: ready.ResumeToken, Received: received - 1})
		var resumed voicev3.SessionResumed
		if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindSessionResumed), &resumed); err != nil {
			t.Fatal(err)
		}
		if resumed.Received != 1 || resumed.ResumeToken == "" || resumed.ResumeToken == ready.ResumeToken {
			t.Fatalf("session.resumed = %+v, want one received message and a new token", resumed)
		}
		var replayed voicev3.SessionReady
		if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindSessionReady), &replayed); err != nil || replayed.ResumeToken != "" {
			t.Fatalf("replayed session.ready = %+v, %v; want no token", replayed, err)
		}
		writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "hi"})
		if got := expectAssistantTextSkippingStatus(t, ctx, conn); got != "Ready." {
			t.Fatalf("assistant text = %q, want %q", got, "Ready.")
		}

		// The replaced token no longer resumes the session.
		stale := dialControl(ctx, t, url)
		writeMessage(t, ctx, stale, voicev3.SessionResume{Kind: voicev3.MessageKindSessionResume, ResumeToken: ready.ResumeToken})
		expectKind(t, ctx, stale, voicev3.MessageKindError)
	})
	t.Run("the native route resumes for the same service subject only", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		publicKey, privateKey, err := ed25519.GenerateKey(rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		encodedPublicKey, err := gomode.EncodeServiceSigningPublicKey(publicKey)
		if err != nil {
			t.Fatal(err)
		}
		const origin = "https://service.example.com"
		bridge := newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
		h, err := voicegateway.NewHandler(testlog.New(t), []voicegateway.TrustedIssuerConfig{{Service: "example", Issuer: origin, PublicKey: encodedPublicKey}}, bridge, bridge, bridge)
		if err != nil {
			t.Fatal(err)
		}
		server := httptest.NewServer(h)
		t.Cleanup(server.Close)
		url := "ws" + strings.TrimPrefix(server.URL, "http") + "/api/voicegateway/v3/voice/session?transport=text"
		dial := func(subject string) *websocket.Conn {
			token, err := gomode.IssueServiceScopedToken(&gomode.ScopedTokenClaims{
				ServiceKind:       "example",
				ServiceInstanceID: "home",
				BackendOrigin:     origin,
				Subject:           subject,
				Capabilities:      []string{voicegateway.DefaultVoiceScope},
				Audience:          gomode.ScopedTokenAudience,
				Expiry:            apidto.FromTime(time.Now().Add(time.Hour)),
			}, privateKey)
			if err != nil {
				t.Fatal(err)
			}
			header := http.Header{}
			header.Set("Authorization", "Bearer "+token)
			header.Set("X-Service-Kind", "example")
			header.Set("X-Service-Instance", "home")
			header.Set("X-Service-Origin", origin)
			conn, resp, err := websocket.Dial(ctx, url, &websocket.DialOptions{HTTPHeader: header, Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()}})
			if resp != nil && resp.Body != nil {
				_ = resp.Body.Close()
			}
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = conn.CloseNow() })
			return conn
		}
		conn := dial("user-1")
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		received, data := readUntilReady(ctx, t, conn)
		var ready voicev3.SessionReady
		if err := json.Unmarshal(data, &ready); err != nil || ready.ResumeToken == "" {
			t.Fatalf("session.ready = %s, want a resume token", data)
		}
		_ = conn.CloseNow()

		other := dial("user-2")
		writeMessage(t, ctx, other, voicev3.SessionResume{Kind: voicev3.MessageKindSessionResume, ResumeToken: ready.ResumeToken, Received: received})
		expectKind(t, ctx, other, voicev3.MessageKindError)

		conn = dial("user-1")
		writeMessage(t, ctx, conn, voicev3.SessionResume{Kind: voicev3.MessageKindSessionResume, ResumeToken: ready.ResumeToken, Received: received})
		var resumed voicev3.SessionResumed
		if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindSessionResumed), &resumed); err != nil {
			t.Fatal(err)
		}
		if resumed.Received != 1 || resumed.ResumeToken == "" {
			t.Fatalf("session.resumed = %+v, want the setup received and a new token", resumed)
		}
	})
	t.Run("a normal close ends the session", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		bridge := newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
		closed := sessionClosed(bridge)
		conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportText}))
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		readUntilReady(ctx, t, conn)
		if err := conn.Close(websocket.StatusNormalClosure, ""); err != nil {
			t.Fatal(err)
		}
		waitClosed(ctx, t, closed)
	})
	t.Run("gateway shutdown closes with going away", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		bridge := buildTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
		conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportText}))
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		readUntilReady(ctx, t, conn)
		// CloseAll writes the activity log, which the test directory holds.
		closed := make(chan struct{})
		go func() {
			defer close(closed)
			bridge.CloseAll(ctx)
		}()
		t.Cleanup(func() { <-closed })
		for {
			if _, _, err := conn.Read(ctx); err != nil {
				if got := websocket.CloseStatus(err); got != websocket.StatusGoingAway {
					t.Fatalf("close status = %v (%v), want going away", got, err)
				}
				break
			}
		}
	})
	t.Run("a drop before session.ready ends the session", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		bridge := newTestBridge(ctx, t, &fakeBackendConnector{})
		closed := sessionClosed(bridge)
		conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC}))
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		// Media never connects, so the session never becomes ready.
		expectKind(t, ctx, conn, voicev3.MessageKindPeerPlan)
		_ = conn.CloseNow()
		waitClosed(ctx, t, closed)
	})
	t.Run("a dropped connection ends the session after the resume window", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			ctx := t.Context()
			bridge := newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
			closed := sessionClosed(bridge)
			client, server := net.Pipe()
			conn := dialInMemory(t, controlServe(bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportText}), client, server, &websocket.DialOptions{Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()}})
			writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
			start := time.Now()
			_ = client.Close()
			<-closed
			if got := time.Since(start); got != controlResumeWindow {
				t.Fatalf("session ended %s after the drop, want %s", got, controlResumeWindow)
			}
		})
	})
	t.Run("webrtc negotiates media and answers at the backend rate", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		t.Cleanup(cancel)
		bridge := newTestBridge(ctx, t, &fakeBackendConnector{})
		conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC}))
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Name: "local", Language: "en"}})
		var plan voicev3.PeerPlan
		if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindPeerPlan), &plan); err != nil {
			t.Fatal(err)
		}
		if plan.ID == "" || plan.Remote != voicev3.PeerRemoteGateway {
			t.Fatalf("peer.plan = %+v", plan)
		}
		client := newControlPeerClient(t)
		writeMessage(t, ctx, conn, voicev3.PeerOffer{Kind: voicev3.MessageKindPeerOffer, PlanID: plan.ID, SDP: gatheredOffer(ctx, t, client.pc)})
		// The answer comes before session.ready: media must connect first.
		var answer voicev3.PeerAnswer
		if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindPeerAnswer), &answer); err != nil {
			t.Fatal(err)
		}
		if fmtp, _ := opusFmtp(answer.SDP); answer.PlanID != plan.ID || !strings.Contains(fmtp, "maxplaybackrate=16000") {
			t.Fatalf("peer.answer plan %q fmtp %q, want plan %q at 16 kHz", answer.PlanID, fmtp, plan.ID)
		}
		if err := client.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.SDP}); err != nil {
			t.Fatal(err)
		}
		expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
		// The fake backend echoes the microphone to the assistant voice.
		client.writeMicAudio(ctx, t, 50)
		select {
		case <-client.remoteAudioEnergy:
		case err := <-client.mediaErrs:
			t.Fatal(err)
		case <-ctx.Done():
			t.Fatal("no assistant audio")
		}
	})
	t.Run("webrtc holds a turn the backend starts before session.ready", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		t.Cleanup(cancel)
		bridge := newTestBridge(ctx, t, &eagerToolConnector{})
		client := dialVoiceRTCClient(ctx, t, controlDialer(controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC})))
		client.send(ctx, t, &voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		for _, want := range []voicev3.MessageKind{voicev3.MessageKindSessionReady, voicev3.MessageKindToolCall} {
			select {
			case msg := <-client.messages:
				if msg.kind != want {
					t.Fatalf("message %s, want %s", msg.kind, want)
				}
			case err := <-client.signalErrs:
				t.Fatal(err)
			case <-ctx.Done():
				t.Fatalf("no %s", want)
			}
		}
	})
	t.Run("rejects peer.offer on a text session and closes normally", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		bridge := newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
		conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportText}))
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		readUntilReady(ctx, t, conn)
		writeMessage(t, ctx, conn, voicev3.PeerOffer{Kind: voicev3.MessageKindPeerOffer, PlanID: "p", SDP: "v=0\r\nm=audio "})
		expectKind(t, ctx, conn, voicev3.MessageKindError)
		// The session ends with a normal close, which the client does not resume.
		if _, _, err := conn.Read(ctx); websocket.CloseStatus(err) != websocket.StatusNormalClosure {
			t.Fatalf("read after the error = %v, want a normal close", err)
		}
	})
	t.Run("a closed session drops a late peer.offer", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		bridge := newTestBridge(ctx, t, &fakeBackendConnector{})
		track, err := webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus}, "audio", "assistant-voice")
		if err != nil {
			t.Fatal(err)
		}
		// close ran while the offer was being applied: it found no peer
		// connection to close.
		sess := &session{log: bridge.log, id: "late", bridge: bridge, ctx: ctx, audioTrack: track, planID: "p", closing: true}
		client := newControlPeerClient(t)
		offer := mustGatewayServerMessage(&voicev3.PeerOffer{Kind: voicev3.MessageKindPeerOffer, PlanID: "p", SDP: gatheredOffer(ctx, t, client.pc)})
		if err := sess.acceptPeerOffer(ctx, offer); err != nil {
			t.Fatal(err)
		}
		if sess.pc != nil {
			_ = sess.pc.Close()
			t.Fatal("a closed session kept a peer connection that nothing closes")
		}
	})
}

// controlServe serves a v3 control WebSocket for start on bridge.
func controlServe(bridge *Bridge, start voicegateway.SessionStart) func(context.Context, http.ResponseWriter, *http.Request) error {
	return func(ctx context.Context, w http.ResponseWriter, r *http.Request) error {
		ctx = voiceapi.WithProtocolVersion(ctx, voiceapi.ProtocolV3)
		return bridge.ServeSession(ctx, w, r.WithContext(ctx), start)
	}
}

// controlServer returns the WebSocket URL of a control WebSocket server.
func controlServer(t *testing.T, bridge *Bridge, start voicegateway.SessionStart) string {
	serve := controlServe(bridge, start)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if err := serve(r.Context(), w, r); err != nil {
			t.Errorf("ServeSession() error = %v", err)
		}
	}))
	t.Cleanup(server.Close)
	return "ws" + strings.TrimPrefix(server.URL, "http")
}

func dialControl(ctx context.Context, t *testing.T, url string) *websocket.Conn {
	conn, resp, err := websocket.Dial(ctx, url, &websocket.DialOptions{Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()}})
	if resp != nil && resp.Body != nil {
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.CloseNow() })
	return conn
}

// readUntilReady reads conn up to session.ready and returns how many messages
// it read, that one included.
func readUntilReady(ctx context.Context, t *testing.T, conn *websocket.Conn) (read int64, data []byte) {
	for read = 1; ; read++ {
		var kind voicev3.MessageKind
		kind, data = readMessage(t, ctx, conn)
		if kind == voicev3.MessageKindError {
			t.Fatalf("gateway error while waiting for session.ready: %s", data)
		}
		if kind == voicev3.MessageKindSessionReady {
			return read, data
		}
	}
}

// sessionClosed reports each session bridge removes.
func sessionClosed(bridge *Bridge) <-chan string {
	closed := make(chan string, 1)
	bridge.SetOnSessionClosed(func(id string) { closed <- id })
	return closed
}

func waitClosed(ctx context.Context, t *testing.T, closed <-chan string) {
	select {
	case <-closed:
	case <-ctx.Done():
		t.Fatal("session still open")
	}
}

// gatheredOffer returns the offer of pc once ICE gathering completes.
func gatheredOffer(ctx context.Context, t *testing.T, pc *webrtc.PeerConnection) string {
	sdp, err := gatherOffer(ctx, pc)
	if err != nil {
		t.Fatal(err)
	}
	return sdp
}

// gatherOffer sets and returns an offer of pc once ICE gathering completes.
func gatherOffer(ctx context.Context, pc *webrtc.PeerConnection) (string, error) {
	offer, err := pc.CreateOffer(nil)
	if err != nil {
		return "", err
	}
	done := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(offer); err != nil {
		return "", err
	}
	select {
	case <-done:
	case <-ctx.Done():
		return "", ctx.Err()
	}
	return pc.LocalDescription().SDP, nil
}

// eagerToolConnector's sessions call a tool as soon as they are ready, before
// media connects.
type eagerToolConnector struct{ fakeBackendConnector }

func (*eagerToolConnector) connect(_ context.Context, id string, sink backendSink) (backendSession, error) {
	return eagerToolSession{&fakeBackendSession{id: id, sink: sink}}, nil
}

type eagerToolSession struct{ *fakeBackendSession }

func (s eagerToolSession) acceptClientMessage(ctx context.Context, _ []byte) error {
	s.sink.backendReady(ctx)
	return s.sink.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.ToolCall{Kind: voicev3.MessageKindToolCall, ID: "call", Name: "lookup"}))
}
