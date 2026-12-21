// Minimal backend boundary for WebRTC voice sessions.

package voicertc

import (
	"context"
	"io"

	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

type backendConnector interface {
	io.Closer
	connect(ctx context.Context, sessionID string, sink backendSink) (backendSession, error)
}

type backendSession interface {
	acceptClientMessage(ctx context.Context, data []byte) error
	acceptMicPCM(ctx context.Context, pcm []byte) error
	// inputSampleRate is the native mono PCM16LE rate accepted by acceptMicPCM.
	// It is 0 when the session takes no microphone audio, before the backend
	// reports ready, and after close.
	inputSampleRate() int
	// microphoneAudioMode describes the backend's voice activity policy after setup.
	microphoneAudioMode() realtimeAudioMode
	close() error
}

type backendSink interface {
	backendReady(ctx context.Context)
	sendGatewayMessage(ctx context.Context, data []byte) error
	// sendGatewayError reports a fatal gateway failure that ends the session.
	sendGatewayError(ctx context.Context, message string)
	// sendTurnError reports a failed turn and leaves the session usable.
	sendTurnError(ctx context.Context, message string)
	cancelSession()
	addAssistantPCM(pcm []byte)
	clearAssistantAudio()
}

// mediaConnector is a backendConnector that reports the remote end of its
// WebRTC sessions' media peer. Other connectors' media peer is the gateway.
type mediaConnector interface {
	mediaRemote() voicev3.PeerRemote
}

// providerPeerSink is the backendSink of a WebRTC control session whose media
// a provider peer carries.
type providerPeerSink interface {
	// planProviderPeer sends plan as the peer.plan of a new connection to the
	// provider, and sets its Kind, ID and Remote. Without ICEServers, the plan
	// gets the gateway's.
	planProviderPeer(ctx context.Context, plan *voicev3.PeerPlan) error
	// answerProviderPeer sends a peer.answer with the provider's SDP answer to
	// the client's offer for plan planID.
	answerProviderPeer(ctx context.Context, planID, sdp string) error
	// mutePlayback interrupts the speech the client hears, if any, by muting
	// the client until the provider's speech ends. It is for a provider that
	// cannot cancel its reply.
	mutePlayback(ctx context.Context) error
	// endPlayback ends the speech the client hears, if any, because the
	// provider dropped the rest of it. The client may still play some of it.
	endPlayback(ctx context.Context) error
	// expectPlayback tells that the provider produced output since endPlayback,
	// so the audio of a new reply follows.
	expectPlayback()
}

// providerPeerSession is a backendSession whose media a provider peer carries.
// It reports ready once the provider session that the answer starts is
// attached.
type providerPeerSession interface {
	// answerPeer exchanges the client's SDP offer for plan planID for the
	// provider's answer and sends it through the [providerPeerSink]. It reports
	// the backend ready only after that.
	answerPeer(ctx context.Context, planID, offer string) error
	// acceptPlayback passes a client's report for the current plan to a
	// provider that paces its speech by it. It does not wait for the other
	// messages in progress.
	acceptPlayback(ctx context.Context, report *voicev3.PeerPlayback)
}
