// Package rtctest supplies the WebRTC media of fake provider endpoints: an answering Pion API and a voice that streams Opus silence or a tone in real time.
package rtctest

import (
	"errors"
	"log/slog"
	"math"
	"net/http"
	"net/url"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
	"github.com/tphakala/go-opus/opus"
)

// Media constants: 20 ms Opus frames of 48 kHz mono, and a 440 Hz tone at a
// third of full scale.
const (
	opusRate      = 48000
	frameDuration = 20 * time.Millisecond
	frameSamples  = opusRate / 50
	toneHz        = 440
	toneAmplitude = 10000
)

// NewAPI returns a Pion API whose peers answer with Opus 48 kHz stereo, as
// providers do, and gather IPv4 host candidates on every interface, so a
// browser or an Android emulator on the host reaches them.
func NewAPI() (*webrtc.API, error) {
	m := &webrtc.MediaEngine{}
	if err := m.RegisterCodec(webrtc.RTPCodecParameters{
		MimeType: webrtc.MimeTypeOpus, ClockRate: opusRate, Channels: 2, SDPFmtpLine: "minptime=10;useinbandfec=1",
		PayloadType: 111,
	}, webrtc.RTPCodecTypeAudio); err != nil {
		return nil, err
	}
	se := webrtc.SettingEngine{}
	se.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	se.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	return webrtc.NewAPI(webrtc.WithMediaEngine(m), webrtc.WithSettingEngine(se)), nil
}

// Voice streams a 20 ms Opus frame of silence or tone on Track until Close,
// as a provider streams continuous audio. Add Track to each peer connection
// that carries the voice; a peer connection that replaces another continues
// the same stream.
type Voice struct {
	// Track is the voice's audio track.
	Track *webrtc.TrackLocalStaticSample

	log *slog.Logger
	enc *opus.Encoder
	// speech is the tone left to play, in frames.
	speech atomic.Int64
	done   chan struct{}
	once   sync.Once
	wg     sync.WaitGroup
}

// NewVoice starts a voice whose track has the stream ID id.
func NewVoice(log *slog.Logger, id string) (*Voice, error) {
	if log == nil {
		return nil, errors.New("rtctest: logger is required")
	}
	track, err := webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus}, "audio", id)
	if err != nil {
		return nil, err
	}
	enc, err := opus.NewEncoder(opus.EncoderConfig{SampleRate: opusRate, Channels: 1, Bitrate: 32000})
	if err != nil {
		return nil, err
	}
	v := &Voice{Track: track, log: log, enc: enc, done: make(chan struct{})}
	v.wg.Go(v.stream)
	return v, nil
}

// Speak plays the tone for d, then silence again.
func (v *Voice) Speak(d time.Duration) {
	v.speech.Store(int64(d / frameDuration))
}

// Close stops the stream.
func (v *Voice) Close() {
	v.once.Do(func() { close(v.done) })
	v.wg.Wait()
}

// stream writes one frame each 20 ms until Close.
func (v *Voice) stream() {
	t := time.NewTicker(frameDuration)
	defer t.Stop()
	pcm := make([]int16, frameSamples)
	buf := make([]byte, 4000)
	var phase int
	for {
		select {
		case <-v.done:
			return
		case <-t.C:
		}
		tone := v.takeSpeechFrame()
		for i := range pcm {
			pcm[i] = 0
			if tone {
				pcm[i] = int16(toneAmplitude * math.Sin(2*math.Pi*toneHz*float64(phase+i)/opusRate))
			}
		}
		phase += frameSamples
		n, err := v.enc.Encode(pcm, buf)
		if err != nil {
			v.log.Warn("rtctest: encode", "err", err)
			return
		}
		// A track bound to no peer connection yet drops the frame.
		_ = v.Track.WriteSample(media.Sample{Data: append([]byte(nil), buf[:n]...), Duration: frameDuration})
	}
}

// takeSpeechFrame reports whether the next frame plays the tone, and counts it.
func (v *Voice) takeSpeechFrame() bool {
	for {
		n := v.speech.Load()
		if n <= 0 {
			return false
		}
		if v.speech.CompareAndSwap(n, n-1) {
			return true
		}
	}
}

// Redirect returns a round tripper that sends every request, and every
// WebSocket upgrade, to origin, an http URL, whatever the request's host.
func Redirect(origin string) (http.RoundTripper, error) {
	u, err := url.Parse(origin)
	if err != nil {
		return nil, err
	}
	return &redirect{base: http.DefaultTransport, host: u.Host}, nil
}

type redirect struct {
	base http.RoundTripper
	host string
}

func (r *redirect) RoundTrip(req *http.Request) (*http.Response, error) {
	clone := req.Clone(req.Context())
	u := *req.URL
	u.Scheme = "http"
	u.Host = r.host
	clone.URL = &u
	clone.Host = r.host
	return r.base.RoundTrip(clone)
}

// Answer applies offer to pc and returns pc's answer once ICE gathering
// completes: providers do not trickle candidates.
func Answer(pc *webrtc.PeerConnection, offer string) (string, error) {
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer}); err != nil {
		return "", err
	}
	answer, err := pc.CreateAnswer(nil)
	if err != nil {
		return "", err
	}
	gathered := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(answer); err != nil {
		return "", err
	}
	<-gathered
	return pc.LocalDescription().SDP, nil
}
