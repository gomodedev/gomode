// Tests the v2 session projections at the transport boundaries.

// TODO(2026-12-22): delete this file with voiceapi.ProtocolV2; see its removal condition.

package voicertc

import (
	"context"
	"encoding/json/v2"
	"errors"
	"net"
	"testing"
	"testing/synctest"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

func TestClientProtocolMessage(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		for _, tc := range []struct {
			name    string
			version voiceapi.ProtocolVersion
			in      string
			want    string
		}{
			{
				name:    "v2 tools run as sync",
				version: voiceapi.ProtocolV2,
				in:      `{"kind":"session.setup","voice":{"language":"en-US"},"tools":[{"name":"find","description":"Find","parameters":{"type":"object"},"readOnly":true,"async":true}],"context":{}}`,
				want:    `{"kind":"session.setup","voice":{"language":"en-US"},"tools":[{"name":"find","description":"Find","parameters":{"type":"object"}}],"context":{}}`,
			},
			{
				name:    "v2 other messages pass through",
				version: voiceapi.ProtocolV2,
				in:      `{"kind":"tool.result","id":"a","name":"find","result":{},"extra":1}`,
				want:    `{"kind":"tool.result","id":"a","name":"find","result":{},"extra":1}`,
			},
			{
				name:    "v3 passes through",
				version: voiceapi.ProtocolV3,
				in:      `{"kind":"session.setup","tools":[{"name":"find","readOnly":true,"async":true}]}`,
				want:    `{"kind":"session.setup","tools":[{"name":"find","readOnly":true,"async":true}]}`,
			},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				got, err := clientProtocolMessage(tc.version, []byte(tc.in))
				if err != nil {
					t.Fatal(err)
				}
				if string(got) != tc.want {
					t.Fatalf("got  %s\nwant %s", got, tc.want)
				}
			})
		}
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		if _, err := clientProtocolMessage(voiceapi.ProtocolV2, []byte(`{"kind":"session.setup","tools":{}}`)); err == nil {
			t.Fatal("accepted a malformed v2 setup")
		}
	})
}

func TestServerProtocolMessage(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name    string
		version voiceapi.ProtocolVersion
		in      string
		want    string
	}{
		{
			name:    "v2 tool cancellation interrupts by tool",
			version: voiceapi.ProtocolV2,
			in:      `{"kind":"tool.cancel","id":"bg-1"}`,
			want:    `{"kind":"interrupted","source":"tool","message":"tool call cancelled"}`,
		},
		{
			name:    "v2 interruption is by the user",
			version: voiceapi.ProtocolV2,
			in:      `{"kind":"interrupted","message":"turn cancelled"}`,
			want:    `{"kind":"interrupted","source":"user","message":"turn cancelled"}`,
		},
		{
			name:    "v2 other messages pass through",
			version: voiceapi.ProtocolV2,
			in:      `{"kind":"tool.call","id":"a","name":"find","args":{}}`,
			want:    `{"kind":"tool.call","id":"a","name":"find","args":{}}`,
		},
		{
			name:    "v3 passes through",
			version: voiceapi.ProtocolV3,
			in:      `{"kind":"tool.cancel","id":"bg-1"}`,
			want:    `{"kind":"tool.cancel","id":"bg-1"}`,
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			got, err := serverProtocolMessage(tc.version, []byte(tc.in))
			if err != nil {
				t.Fatal(err)
			}
			if string(got) != tc.want {
				t.Fatalf("got  %s\nwant %s", got, tc.want)
			}
		})
	}
}

func TestClassifyVoiceRTCConnectivity(t *testing.T) {
	t.Parallel()
	cases := []struct {
		name       string
		server     voicev2.VoiceRTCServerDiagnostics
		client     voicev2.VoiceRTCClientDiagnostics
		wantIssue  voicev2.VoiceRTCConnectivityIssue
		wantSide   voicev2.VoiceRTCConnectivitySide
		wantReason string
	}{
		{
			name:       "server session missing",
			server:     voicev2.VoiceRTCServerDiagnostics{SessionFound: false},
			wantIssue:  voicev2.VoiceRTCConnectivityIssueServerSessionMissing,
			wantSide:   voicev2.VoiceRTCConnectivitySideServer,
			wantReason: "session missing",
		},
		{
			name:       "udp unreachable",
			server:     voicev2.VoiceRTCServerDiagnostics{SessionFound: true, UDPEndpoints: []voicev2.VoiceRTCUDPEndpoint{{Host: "192.0.2.10", Port: 3478}}},
			client:     voicev2.VoiceRTCClientDiagnostics{ICEConnectionState: "failed"},
			wantIssue:  voicev2.VoiceRTCConnectivityIssueUDPUnreachable,
			wantSide:   voicev2.VoiceRTCConnectivitySideNetwork,
			wantReason: "no ICE with UDP candidates 192.0.2.10:3478",
		},
		{
			name:       "backend connecting",
			server:     voicev2.VoiceRTCServerDiagnostics{SessionFound: true, DataChannelOpened: true},
			wantIssue:  voicev2.VoiceRTCConnectivityIssueVoiceBackendConnecting,
			wantSide:   voicev2.VoiceRTCConnectivitySideServer,
			wantReason: "backend not connected",
		},
		{
			name: "ready not delivered",
			server: voicev2.VoiceRTCServerDiagnostics{
				SessionFound:      true,
				DataChannelOpened: true,
				BackendConnected:  true,
				SessionReadySent:  true,
			},
			wantIssue:  voicev2.VoiceRTCConnectivityIssueSessionReadyNotDelivered,
			wantSide:   voicev2.VoiceRTCConnectivitySideClient,
			wantReason: "session.ready not received",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			gotIssue, gotSide, gotReason := classifyVoiceRTCConnectivity(&tc.server, &tc.client)
			if gotIssue != tc.wantIssue || gotSide != tc.wantSide || gotReason != tc.wantReason {
				t.Fatalf("diagnosis = (%q, %q, %q), want (%q, %q, %q)", gotIssue, gotSide, gotReason, tc.wantIssue, tc.wantSide, tc.wantReason)
			}
		})
	}
}

func TestDataChannelSession(t *testing.T) {
	t.Parallel()
	t.Run("Close", func(t *testing.T) {
		t.Parallel()
		t.Run("timeout", func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				blocked := &blockingCloseSession{entered: make(chan struct{}), release: make(chan struct{})}
				t.Cleanup(func() { close(blocked.release) })
				ctx, cancel := context.WithCancelCause(t.Context())
				t.Cleanup(func() { cancel(nil) })
				b := &Bridge{log: testlog.New(t), sessions: make(map[string]*session)}
				sess := &session{log: testlog.New(t), id: "first", cancel: cancel, backend: blocked}
				b.registerSession(ctx, sess)
				start := time.Now()
				b.Close(sess.id)
				if elapsed := time.Since(start); elapsed != 5*time.Second {
					t.Fatalf("Close returned after %s, want 5s", elapsed)
				}
				if hasSession(b, sess.id) {
					t.Fatal("closing session remains active")
				}
				if got := context.Cause(ctx); got == nil || got.Error() != "closed by API request" {
					t.Fatalf("cause = %v, want the API close", got)
				}
			})
		})
	})
	t.Run("DiagnoseVoiceRTC", func(t *testing.T) {
		t.Parallel()
		t.Run("surfaces the UDP mapping error", func(t *testing.T) {
			t.Parallel()
			mapping := &upnpMapping{log: testlog.New(t)}
			mapping.setRefreshErr(errors.New("refresh failed"))
			b := &Bridge{
				log:         testlog.New(t),
				upnpMapping: mapping,
				advertisedEndpoints: []udpCandidate{{
					host: net.ParseIP("192.168.1.20"),
					port: 3478,
				}},
			}
			got := b.DiagnoseVoiceRTC(t.Context(), "missing", nil)
			if got.Server.UDPMappingError != "refresh failed" {
				t.Fatalf("UDPMappingError = %q, want refresh failed", got.Server.UDPMappingError)
			}
		})
	})
	t.Run("acceptClientMessage", func(t *testing.T) {
		t.Parallel()
		t.Run("rejects rtc.answer in a stable signaling state", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
			t.Cleanup(cancel)
			client, _ := newDataChannelTestSession(ctx, t, newTestBridge(ctx, t, &fakeBackendConnector{}), dataChannelSetup())
			client.send(ctx, t, &voicev2.RTCAnswer{Kind: voicev2.MessageKindRTCAnswer, SDP: "v=0"})
			for {
				select {
				case msg := <-client.messages:
					if msg.kind != voicev3.MessageKindError {
						continue
					}
					var e voicev3.Error
					if err := json.Unmarshal(msg.data, &e); err != nil {
						t.Fatal(err)
					}
					if e.Message != "session: rtc.answer in signaling state stable" {
						t.Fatalf("error = %q", e.Message)
					}
					return
				case <-ctx.Done():
					t.Fatal(ctx.Err())
				}
			}
		})
	})
}

type blockingCloseSession struct {
	fakeBackendSession

	entered chan struct{}
	release chan struct{}
}

func (s *blockingCloseSession) close() error {
	close(s.entered)
	<-s.release
	return nil
}

// dataChannelSetup is a v2 setup for the fake backends.
func dataChannelSetup() *voicev2.SessionSetup {
	return &voicev2.SessionSetup{Kind: voicev2.MessageKindSessionSetup, Voice: voicev2.VoiceConfig{Name: "local", Language: "en"}}
}
