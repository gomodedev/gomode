// Tests for sessions on the control WebSocket: media negotiation, resume and session end.

package voicertc

import (
	"context"
	"encoding/json/v2"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/webrtc/v4"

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
		url := controlServer(t, bridge, voicev3.VoiceTransportText, "owner")
		conn := dialControl(ctx, t, url)
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		received, data := readUntilReady(ctx, t, conn)
		var ready voicev3.SessionReady
		if err := json.Unmarshal(data, &ready); err != nil || ready.ResumeToken == "" {
			t.Fatalf("session.ready = %s, want a resume token", data)
		}
		_ = conn.CloseNow()

		// Another owner cannot take the session over.
		other := dialControl(ctx, t, controlServer(t, bridge, voicev3.VoiceTransportText, "other"))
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
	t.Run("a normal close ends the session", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		bridge := newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
		closed := sessionClosed(bridge)
		conn := dialControl(ctx, t, controlServer(t, bridge, voicev3.VoiceTransportText, ""))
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
		conn := dialControl(ctx, t, controlServer(t, bridge, voicev3.VoiceTransportText, ""))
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
		conn := dialControl(ctx, t, controlServer(t, bridge, voicev3.VoiceTransportWebRTC, ""))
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
			conn := dialInMemory(t, controlServe(bridge, voicev3.VoiceTransportText, ""), client, server, &websocket.DialOptions{Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()}})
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
		conn := dialControl(ctx, t, controlServer(t, bridge, voicev3.VoiceTransportWebRTC, ""))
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
	t.Run("rejects peer.offer on a text session and closes normally", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		bridge := newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
		conn := dialControl(ctx, t, controlServer(t, bridge, voicev3.VoiceTransportText, ""))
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

// controlServe serves a v3 control WebSocket for owner on bridge.
func controlServe(bridge *Bridge, transport voicev3.VoiceTransport, owner string) func(context.Context, http.ResponseWriter, *http.Request) error {
	return func(ctx context.Context, w http.ResponseWriter, r *http.Request) error {
		ctx = voiceapi.WithProtocolVersion(ctx, voiceapi.ProtocolV3)
		return bridge.ServeSession(ctx, w, r.WithContext(ctx), voicegateway.SessionStart{Transport: transport, Owner: owner})
	}
}

// controlServer returns the WebSocket URL of a control WebSocket server.
func controlServer(t *testing.T, bridge *Bridge, transport voicev3.VoiceTransport, owner string) string {
	serve := controlServe(bridge, transport, owner)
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
	offer, err := pc.CreateOffer(nil)
	if err != nil {
		t.Fatal(err)
	}
	done := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(offer); err != nil {
		t.Fatal(err)
	}
	select {
	case <-done:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	return pc.LocalDescription().SDP
}
