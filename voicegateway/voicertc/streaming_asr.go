// Utterance-owned live transcription with bounded microphone queues and ephemeral drafts.

package voicertc

import (
	"context"
	"sync/atomic"
	"time"
)

// At most four recognizers may be connecting, receiving audio or awaiting
// their final transcript. An utterance whose transcript waits only for an
// earlier utterance's commit holds no recognizer and does not count, so a slow
// recognition cannot exhaust the bound with finished successors. The manual
// gate ends an utterance after 200ms of quiet, so pauses within one sentence
// start successive recognizers. realtimeAudioGate normalizes every queued chunk
// to 20ms except the first, bounded to 200ms of preroll. Thus 512 queued chunks
// retain at most 10.42s of mono PCM16 at the recognizer's rate per utterance,
// 1000320 bytes at 48 kHz, including while a managed llama.cpp server holds
// every slot for other utterances.
const liveASRQueueFrames = 512
const liveASRMaxRecognizing = 4

type liveASRAudio struct {
	pcm []byte
	end bool
}

type liveUtterance struct {
	id       string
	ctx      context.Context //nolint:containedctx // Recognition identity and cancellation belong to this utterance.
	cancel   context.CancelFunc
	started  time.Time
	audio    chan liveASRAudio
	previous <-chan struct{}
	done     chan struct{}
	// connected is set once the recognizer accepted the session. A queue that
	// fills before then waited on the recognizer, not on recognition speed.
	connected atomic.Bool
}
