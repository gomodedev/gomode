// Tests v2 data channel sessions over real peer connections and paced RTP.

//go:build integration

// TODO(2026-12-22): delete this file with voiceapi.ProtocolV2; see its removal condition.

package voicertc

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"testing"
	"time"

	"github.com/pion/webrtc/v4"

	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

func TestIntegrationVoiceRTCClientClose(t *testing.T) {
	t.Parallel()
	b := &sessionContextConnector{ctx: make(chan context.Context, 1)}
	bridge := newTestBridge(t.Context(), t, b)
	client, _ := newDataChannelTestSession(t.Context(), t, bridge, dataChannelSetup())
	ctx := <-b.ctx
	if err := client.pc.Close(); err != nil {
		t.Fatal(err)
	}
	<-ctx.Done()
	if got := context.Cause(ctx); got == nil || got.Error() != "client closed the WebRTC connection" {
		t.Fatalf("cause = %v, want the client close", got)
	}
}

func TestIntegrationVoiceRTCRenegotiation(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	backend := &kindRecordingConnector{kinds: make(chan voicev3.MessageKind, 8)}
	b := newTestBridge(ctx, t, backend)
	setup := dataChannelSetup()
	setup.Renegotiation = true
	client, id := newDataChannelTestSession(ctx, t, b, setup)
	var offer voicev2.RTCOffer
	if err := json.Unmarshal(client.waitMessage(ctx, t, voicev3.MessageKind(voicev2.MessageKindRTCOffer)), &offer); err != nil {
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
	client.send(ctx, t, &voicev2.RTCAnswer{Kind: voicev2.MessageKindRTCAnswer, SDP: client.pc.LocalDescription().SDP})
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
		got := b.DiagnoseVoiceRTC(ctx, id, nil).Server.SignalingState
		if got == voicev2.VoiceRTCSignalingState(webrtc.SignalingStateStable.String()) {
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

// sessionContextConnector exposes the session context each connection receives.
type sessionContextConnector struct {
	fakeBackendConnector

	ctx chan context.Context
}

func (b *sessionContextConnector) connect(ctx context.Context, id string, sink backendSink) (backendSession, error) {
	b.ctx <- ctx
	return b.fakeBackendConnector.connect(ctx, id, sink)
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
