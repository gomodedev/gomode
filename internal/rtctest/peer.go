// Fake provider side of a client's peer connection.

package rtctest

import (
	"errors"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/webrtc/v4"
)

// Peer is a provider's end of one client peer connection. It sends a [Voice]
// and counts the client's microphone.
type Peer struct {
	// PC is the peer connection. Add data channels before [Peer.Answer].
	PC *webrtc.PeerConnection

	log         *slog.Logger
	connected   chan struct{}
	connectOnce sync.Once
	mic         atomic.Int64
	wg          sync.WaitGroup

	// logMu prevents late Pion state callbacks from logging after Close.
	logMu  sync.Mutex
	closed bool
}

// NewPeer returns a peer that sends voice, which the caller owns.
func NewPeer(api *webrtc.API, voice *Voice) (*Peer, error) {
	pc, err := api.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return nil, err
	}
	if _, err := pc.AddTrack(voice.Track); err != nil {
		return nil, errors.Join(err, pc.Close())
	}
	p := &Peer{PC: pc, log: voice.log, connected: make(chan struct{})}
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		p.logState("peer", state.String(), state == webrtc.PeerConnectionStateFailed || state == webrtc.PeerConnectionStateDisconnected)
		if state == webrtc.PeerConnectionStateConnected {
			// A connection that recovers connects again.
			p.connectOnce.Do(func() { close(p.connected) })
		}
	})
	pc.OnICEConnectionStateChange(func(state webrtc.ICEConnectionState) {
		p.logState("ice", state.String(), state == webrtc.ICEConnectionStateFailed || state == webrtc.ICEConnectionStateDisconnected)
	})
	pc.OnTrack(func(t *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		p.wg.Go(func() {
			for {
				if _, _, err := t.ReadRTP(); err != nil {
					return
				}
				p.mic.Add(1)
			}
		})
	})
	return p, nil
}

// Answer applies the client's offer and returns the answer once ICE gathering
// completes: providers do not trickle candidates.
func (p *Peer) Answer(offer string) (string, error) {
	if err := p.PC.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer}); err != nil {
		return "", err
	}
	answer, err := p.PC.CreateAnswer(nil)
	if err != nil {
		return "", err
	}
	gathered := webrtc.GatheringCompletePromise(p.PC)
	if err := p.PC.SetLocalDescription(answer); err != nil {
		return "", err
	}
	<-gathered
	return p.PC.LocalDescription().SDP, nil
}

// Connected is closed once the client's peer connection connects.
func (p *Peer) Connected() <-chan struct{} { return p.connected }

// MicrophonePackets counts the RTP packets of the client's microphone.
func (p *Peer) MicrophonePackets() int64 { return p.mic.Load() }

// Close closes the peer connection. It may be called again.
func (p *Peer) Close() error {
	p.logMu.Lock()
	p.closed = true
	p.logMu.Unlock()
	err := p.PC.Close()
	p.wg.Wait()
	return err
}

// Flush waits until the remote end acknowledged what dc sent, until dc closes,
// or for up to 2 seconds, whichever comes first. Closing the peer connection
// drops the rest. A closed channel keeps its unacknowledged bytes in
// BufferedAmount, so the close ends the wait. Flush replaces dc's OnClose and
// OnBufferedAmountLow handlers.
func Flush(dc *webrtc.DataChannel) {
	done := make(chan struct{})
	var once sync.Once
	end := func() { once.Do(func() { close(done) }) }
	dc.SetBufferedAmountLowThreshold(0)
	dc.OnBufferedAmountLow(end)
	dc.OnClose(end)
	if dc.BufferedAmount() == 0 {
		return
	}
	select {
	case <-done:
	case <-time.After(2 * time.Second):
	}
}

func (p *Peer) logState(kind, state string, warn bool) {
	p.logMu.Lock()
	defer p.logMu.Unlock()
	if p.closed {
		return
	}
	if warn {
		p.log.Warn("rtctest: connection state", "kind", kind, "state", state)
		return
	}
	p.log.Debug("rtctest: connection state", "kind", kind, "state", state)
}
