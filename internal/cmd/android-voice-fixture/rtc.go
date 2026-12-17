// Provides real Opus WebRTC media and transport observations for Android voice acceptance tests.

// Copyright 2026 Marc-Antoine Ruel. All Rights Reserved. Use of this
// source code is governed by the GNU Affero General Public License v3 that
// can be found in the LICENSE file.

package main

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"math"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/rtcp"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
	"github.com/tphakala/go-opus/opus"

	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

type fixtureStats struct {
	FrontendPreparations int `json:"frontendPreparations"`
	FrontendPublished    int `json:"frontendPublished"`
	MCPToolLists         int `json:"mcpToolLists"`
	// MCPToolCalls lists the tool of each tools/call, in arrival order.
	MCPToolCalls []string `json:"mcpToolCalls"`
	// MCPToolCallsCancelled lists the tool of each tools/call its caller
	// abandoned before the response, in order.
	MCPToolCallsCancelled []string         `json:"mcpToolCallsCancelled"`
	SettingsRequests      int              `json:"settingsRequests"`
	SettingsServed        int              `json:"settingsServed"`
	SettingsAbandoned     int              `json:"settingsAbandoned"`
	TextActive            int              `json:"textActive"`
	TextSetups            int              `json:"textSetups"`
	TextTurns             int              `json:"textTurns"`
	RTCActive             int              `json:"rtcActive"`
	RTCOffers             int              `json:"rtcOffers"`
	RTCSetups             int              `json:"rtcSetups"`
	MicFrames             int              `json:"micFrames"`
	AssistantPackets      int              `json:"assistantPackets"`
	ReceiverReports       int              `json:"receiverReports"`
	ToolResults           []jsontext.Value `json:"toolResults"`
	// RTCSetup is the most recent WebRTC session.setup frame.
	RTCSetup jsontext.Value `json:"rtcSetup"`
	// RTCUserMessages lists user.message texts received over WebRTC.
	RTCUserMessages []string `json:"rtcUserMessages"`
	RTCTurnCancels  int      `json:"rtcTurnCancels"`

	// MicFrameSamples counts decoded microphone packets by samples per packet,
	// which is the sender's frame size at the 48kHz decode rate.
	MicFrameSamples map[string]int `json:"micFrameSamples"`
	// MicTones counts decoded microphone packets that carry a loud tone, by
	// its frequency in Hz rounded to 100 Hz.
	MicTones map[string]int `json:"micTones"`

	// ProductionTurns and ProductionSpeech count the production gateway's
	// language model and synthesis requests.
	ProductionTurns  int `json:"productionTurns"`
	ProductionSpeech int `json:"productionSpeech"`
	// ProductionCleanups lists the cause of each production gateway session
	// cleanup, in order.
	ProductionCleanups []string `json:"productionCleanups"`
	// ProductionRenegotiations counts the production gateway's applied
	// rtc.answer messages.
	ProductionRenegotiations int `json:"productionRenegotiations"`
}

type mediaPeer struct {
	fixture     *fixture
	id          string
	pc          *webrtc.PeerConnection
	ctx         context.Context
	cancel      context.CancelFunc
	closed      sync.Once
	dataChannel *webrtc.DataChannel
	mu          sync.Mutex
	closing     bool
	workers     sync.WaitGroup
	lifecycle   sync.WaitGroup
	done        chan struct{}
	// speech holds the stage owners session.setup selected; nil before setup.
	speech *voicev3.SpeechConfig
	// held is true while a "hold" reply waits for turn.cancel.
	held bool
	// clientOutput silences gateway audio while the client owns speech.
	clientOutput atomic.Bool
}

func (p *mediaPeer) close() {
	p.requestClose()
	select {
	case <-p.done:
		p.lifecycle.Wait()
	case <-time.After(5 * time.Second):
		p.fixture.log.Warn("timed out closing fixture peer", "session", p.id)
	}
}

func (p *mediaPeer) requestClose() {
	p.closed.Do(p.cancel)
}

// handleMessages answers the data channel. A session without client stages
// gets a canned greeting: a user transcript and an assistant transcript. With a
// client stage, gateway recognition produces that user transcript and a reply,
// while client recognition waits for user.message. Replies stream
// assistant.text.delta for client speech and transcripts between
// speech.started and speech.ended for gateway speech. The user text "hold"
// starts a reply that only turn.cancel ends, with an interrupted message.
func (p *mediaPeer) handleMessages(dc *webrtc.DataChannel) {
	p.fixture.mu.Lock()
	p.dataChannel = dc
	p.fixture.mu.Unlock()
	dc.OnClose(p.requestClose)
	dc.OnMessage(func(msg webrtc.DataChannelMessage) {
		var env voicev3.MessageEnvelope
		if err := json.Unmarshal(msg.Data, &env); err != nil {
			p.fixture.log.Warn("decode RTC message", "err", err)
			return
		}
		switch env.Kind {
		case voicev3.MessageKindToolResult:
			p.fixture.recordToolResult(msg.Data)
		case voicev3.MessageKindSessionSetup:
			p.handleSetup(dc, msg.Data)
		case voicev3.MessageKindUserMessage:
			var user voicev3.UserMessage
			if err := json.Unmarshal(msg.Data, &user); err != nil {
				p.fixture.log.Warn("decode user message", "err", err)
				return
			}
			p.fixture.mu.Lock()
			p.fixture.stats.RTCUserMessages = append(p.fixture.stats.RTCUserMessages, user.Text)
			speech := p.speech
			p.held = user.Text == "hold"
			p.fixture.mu.Unlock()
			if speech == nil {
				return
			}
			if user.Text == "hold" {
				p.send(dc, p.replyStart(speech, "Holding the reply.")...)
				return
			}
			p.send(dc, p.reply(speech, "Your service is ready.")...)
		case voicev3.MessageKindTurnCancel:
			p.fixture.mu.Lock()
			p.fixture.stats.RTCTurnCancels++
			held := p.held
			p.held = false
			p.fixture.mu.Unlock()
			if held {
				p.send(dc, voicev3.Interrupted{Kind: voicev3.MessageKindInterrupted})
			}
		default:
		}
	})
}

func (p *mediaPeer) handleSetup(dc *webrtc.DataChannel, data []byte) {
	var setup voicev3.SessionSetup
	if err := json.Unmarshal(data, &setup); err != nil {
		p.fixture.log.Warn("decode session setup", "err", err)
		return
	}
	speech := setup.Speech
	if speech != nil && speech.Input == voicev3.SpeechLocationGateway && speech.Output == voicev3.SpeechLocationGateway {
		speech = nil
	}
	p.clientOutput.Store(speech != nil && speech.Output == voicev3.SpeechLocationClient)
	p.fixture.mu.Lock()
	p.fixture.stats.RTCSetups++
	p.fixture.stats.RTCSetup = append(jsontext.Value(nil), data...)
	p.speech = speech
	p.held = false
	p.fixture.mu.Unlock()
	userTranscript := voicev3.TranscriptDelta{
		Kind: voicev3.MessageKindTranscriptDelta, Speaker: voicev3.SpeakerUser,
		Text: "How is the service doing?",
	}
	switch {
	case speech == nil:
		p.send(dc,
			voicev3.SessionReady{Kind: voicev3.MessageKindSessionReady},
			userTranscript,
			voicev3.TranscriptDelta{
				Kind: voicev3.MessageKindTranscriptDelta, Speaker: voicev3.SpeakerAssistant,
				Text: "Your service is ready.",
			},
		)
	case speech.Input == voicev3.SpeechLocationGateway:
		p.send(dc, append([]any{voicev3.SessionReady{Kind: voicev3.MessageKindSessionReady}, userTranscript},
			p.reply(speech, "Your service is ready.")...)...)
	default:
		p.send(dc, voicev3.SessionReady{Kind: voicev3.MessageKindSessionReady})
	}
}

// replyStart starts an assistant turn that has not finished speaking.
func (p *mediaPeer) replyStart(speech *voicev3.SpeechConfig, text string) []any {
	thinking := voicev3.TurnStatus{Kind: voicev3.MessageKindTurnStatus, State: voicev3.TurnStateThinking}
	if speech.Output == voicev3.SpeechLocationClient {
		return []any{thinking, voicev3.AssistantTextDelta{Kind: voicev3.MessageKindAssistantTextDelta, Text: text}}
	}
	return []any{
		thinking,
		voicev3.SpeechStarted{Kind: voicev3.MessageKindSpeechStarted, Speaker: voicev3.SpeakerAssistant},
		voicev3.TranscriptDelta{Kind: voicev3.MessageKindTranscriptDelta, Speaker: voicev3.SpeakerAssistant, Text: text},
	}
}

// reply is a complete assistant turn.
func (p *mediaPeer) reply(speech *voicev3.SpeechConfig, text string) []any {
	messages := p.replyStart(speech, text)
	if speech.Output == voicev3.SpeechLocationGateway {
		messages = append(messages, voicev3.SpeechEnded{Kind: voicev3.MessageKindSpeechEnded, Speaker: voicev3.SpeakerAssistant})
	}
	return append(messages, voicev3.TurnStatus{Kind: voicev3.MessageKindTurnStatus, State: voicev3.TurnStateIdle})
}

func (p *mediaPeer) send(dc *webrtc.DataChannel, messages ...any) {
	for _, message := range messages {
		data, err := json.Marshal(message)
		if err != nil {
			p.fixture.log.Error("encode RTC message", "err", err)
			return
		}
		if err := dc.SendText(string(data)); err != nil {
			p.fixture.log.Warn("send RTC message", "err", err)
			return
		}
	}
}

func (p *mediaPeer) receiveMic(track *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
	decoder, err := opus.NewDecoder(opusRate, 1)
	if err != nil {
		p.fixture.log.Error("create mic decoder", "err", err)
		return
	}
	pcm := make([]int16, 5760)
	for {
		packet, _, err := track.ReadRTP()
		if err != nil {
			return
		}
		n, err := decoder.Decode(packet.Payload, pcm)
		if err != nil {
			p.fixture.log.Warn("decode microphone Opus", "err", err)
			continue
		}
		if n > 0 {
			p.fixture.mu.Lock()
			p.fixture.stats.MicFrames++
			if p.fixture.stats.MicFrameSamples == nil {
				p.fixture.stats.MicFrameSamples = map[string]int{}
			}
			p.fixture.stats.MicFrameSamples[strconv.Itoa(n)]++
			if hz := toneHz(pcm[:n]); hz > 0 {
				if p.fixture.stats.MicTones == nil {
					p.fixture.stats.MicTones = map[string]int{}
				}
				p.fixture.stats.MicTones[strconv.Itoa(hz)]++
			}
			p.fixture.mu.Unlock()
		}
	}
}

// opusRate is the 48 kHz sample rate at which the fixture decodes and encodes Opus.
const opusRate = 48000

// toneHz estimates the frequency of a tone in opusRate PCM louder than -20 dBFS
// from its zero crossings, rounded to 100 Hz; 0 means quieter audio.
func toneHz(pcm []int16) int {
	if len(pcm) < 2 {
		return 0
	}
	var squares float64
	crossings := 0
	prev := pcm[0]
	for _, s := range pcm {
		squares += float64(s) * float64(s)
		if (prev < 0) != (s < 0) {
			crossings++
		}
		prev = s
	}
	if math.Sqrt(squares/float64(len(pcm))) < 3277 {
		return 0
	}
	hz := float64(crossings) * opusRate / float64(2*len(pcm))
	return int(math.Round(hz/100)) * 100
}

func (p *mediaPeer) receiveReports(sender *webrtc.RTPSender) {
	for {
		packets, _, err := sender.ReadRTCP()
		if err != nil {
			return
		}
		for _, packet := range packets {
			report, ok := packet.(*rtcp.ReceiverReport)
			if !ok {
				continue
			}
			for _, reception := range report.Reports {
				if reception.LastSequenceNumber > 0 {
					p.fixture.mu.Lock()
					p.fixture.stats.ReceiverReports++
					p.fixture.mu.Unlock()
				}
			}
		}
	}
}

func (p *mediaPeer) sendTone(track *webrtc.TrackLocalStaticSample) {
	encoder, err := opus.NewEncoder(opus.EncoderConfig{
		SampleRate: opusRate,
		Channels:   1,
		Bitrate:    40000,
		// Match the gateway encoder: libopus' constrained VBR and complexity.
		ConstrainedVBR: true,
		Complexity:     9,
	})
	if err != nil {
		p.fixture.log.Error("create assistant encoder", "err", err)
		return
	}
	pcm := make([]int16, 960)
	for i := range pcm {
		pcm[i] = int16(6000 * math.Sin(float64(i)*2*math.Pi*440/opusRate))
	}
	encoded := make([]byte, 4000)
	ticker := time.NewTicker(20 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case <-p.ctx.Done():
			return
		case <-ticker.C:
			// Client speech leaves the gateway's audio track silent.
			if p.pc.ConnectionState() != webrtc.PeerConnectionStateConnected || p.clientOutput.Load() {
				continue
			}
			n, err := encoder.Encode(pcm, encoded)
			if err != nil {
				p.fixture.log.Error("encode assistant Opus", "err", err)
				return
			}
			if err := track.WriteSample(media.Sample{Data: encoded[:n], Duration: 20 * time.Millisecond}); err != nil {
				p.fixture.log.Warn("write assistant audio", "err", err)
				return
			}
			p.fixture.mu.Lock()
			p.fixture.stats.AssistantPackets++
			p.fixture.mu.Unlock()
		}
	}
}

// fixtureConfig closes or opens the fixture's request gates.
type fixtureConfig struct {
	SettingsBlocked *bool `json:"settingsBlocked"`
	FrontendBlocked *bool `json:"frontendBlocked"`
}
