// Session protocol types for the voice gateway control WebSocket.

package v3

import "encoding/json/jsontext"

// MessageKind identifies a voice gateway session message.
//
// A session's messages travel over one control WebSocket for every transport:
// /voice/session/browser for browsers, which redeem a ticket, and /voice/session
// for native clients, which authorize the upgrade with headers. Media is a
// separate WebRTC peer connection that the peer.plan, peer.offer and peer.answer
// messages negotiate.
type MessageKind string

const (
	// MessageKindSessionSetup starts a provider-neutral voice session.
	MessageKindSessionSetup MessageKind = "session.setup"
	// MessageKindContextUpdate sends provider-neutral text context to the session.
	MessageKindContextUpdate MessageKind = "context.update"
	// MessageKindUserMessage appends completed user text and asks the assistant to respond.
	MessageKindUserMessage MessageKind = "user.message"
	// MessageKindToolResult returns the result of a tool call.
	MessageKindToolResult MessageKind = "tool.result"
	// MessageKindTurnCancel asks the gateway to cancel the current turn.
	MessageKindTurnCancel MessageKind = "turn.cancel"
	// MessageKindSessionClose asks the gateway to close the session.
	MessageKindSessionClose MessageKind = "session.close"
	// MessageKindSessionResume reattaches a session to a new control WebSocket.
	MessageKindSessionResume MessageKind = "session.resume"
	// MessageKindPeerOffer carries the client's SDP offer for a peer.plan.
	MessageKindPeerOffer MessageKind = "peer.offer"
	// MessageKindPeerData carries one message of a relayed data channel, in
	// either direction.
	MessageKindPeerData MessageKind = "peer.data"
	// MessageKindPeerPlayback reports the playback of a provider peer's audio.
	MessageKindPeerPlayback MessageKind = "peer.playback"
	// MessageKindSessionReady reports that the gateway session is ready.
	MessageKindSessionReady MessageKind = "session.ready"
	// MessageKindSessionStatus reports startup progress before session.ready.
	MessageKindSessionStatus MessageKind = "session.status"
	// MessageKindSessionResumed accepts a session.resume.
	MessageKindSessionResumed MessageKind = "session.resumed"
	// MessageKindSessionUsage reports cumulative provider usage for this connection.
	MessageKindSessionUsage MessageKind = "session.usage"
	// MessageKindPeerPlan asks the client to open a media peer connection.
	MessageKindPeerPlan MessageKind = "peer.plan"
	// MessageKindPeerAnswer carries the SDP answer to a peer.offer.
	MessageKindPeerAnswer MessageKind = "peer.answer"
	// MessageKindPeerOutput mutes or unmutes the playback of a provider peer's audio.
	MessageKindPeerOutput MessageKind = "peer.output"
	// MessageKindTranscriptDelta streams transcript text.
	MessageKindTranscriptDelta MessageKind = "transcript.delta"
	// MessageKindTranscriptDraft replaces provisional user text, without committing it.
	MessageKindTranscriptDraft MessageKind = "transcript.draft"
	// MessageKindAssistantTextDelta streams assistant text.
	MessageKindAssistantTextDelta MessageKind = "assistant.text.delta"
	// MessageKindReasoningDelta streams provider reasoning text.
	MessageKindReasoningDelta MessageKind = "reasoning.delta"
	// MessageKindSpeechStarted reports that speech output started.
	MessageKindSpeechStarted MessageKind = "speech.started"
	// MessageKindSpeechEnded reports that speech output ended.
	MessageKindSpeechEnded MessageKind = "speech.ended"
	// MessageKindUserSpeechStarted reports that the gateway detected the start
	// of user speech.
	MessageKindUserSpeechStarted MessageKind = "user.speech.started"
	// MessageKindToolCall asks the client to execute a tool.
	MessageKindToolCall MessageKind = "tool.call"
	// MessageKindToolCancel asks the client to stop executing a tool call.
	MessageKindToolCancel MessageKind = "tool.cancel"
	// MessageKindTurnStatus reports gateway work on the current turn.
	MessageKindTurnStatus MessageKind = "turn.status"
	// MessageKindInterrupted reports an interruption.
	MessageKindInterrupted MessageKind = "interrupted"
	// MessageKindError reports a gateway error.
	MessageKindError MessageKind = "error"
)

// Speaker identifies a transcript or speech speaker.
type Speaker string

const (
	// SpeakerUser is the human speaker.
	SpeakerUser Speaker = "user"
	// SpeakerAssistant is the assistant speaker.
	SpeakerAssistant Speaker = "assistant"
)

// TurnState identifies the gateway work that precedes assistant output.
type TurnState string

const (
	// TurnStateIdle means the gateway has no turn in progress.
	TurnStateIdle TurnState = "idle"
	// TurnStateThinking means the assistant is generating a response.
	TurnStateThinking TurnState = "thinking"
	// TurnStateTranscribing means the gateway is converting user speech to text.
	TurnStateTranscribing TurnState = "transcribing"
)

// MessageEnvelope carries the kind used to dispatch session messages.
// Every message is I-JSON (RFC 7493): valid UTF-8 with unique member names.
// The gateway rejects a client message that is not, and reports an error
// instead of a tool.call whose model arguments are not.
type MessageEnvelope struct {
	// Kind is the message discriminator used to decode the concrete message type.
	Kind MessageKind `json:"kind"`
}

// VoiceConfig describes provider-neutral voice preferences.
type VoiceConfig struct {
	// Name is the requested voice name from the catalog's voices. Empty uses
	// the voice the catalog marks default for the session language, else the
	// configured voice, else the provider default. A voice of another language
	// fails session setup.
	Name string `json:"name,omitempty"`
	// Language is the requested BCP 47 language tag, such as "en-US" or "fr-CA".
	// Empty defaults to "en-US"; an invalid tag fails session setup. A session
	// speaks one language, and the assistant replies in it. Synthesis and
	// recognition models that take a language receive it, recognition as a
	// hint or forced; other models ignore it. A model that declares its
	// languages fails session setup for another one. A model whose server
	// rejects the language fails when its connection starts: at session setup
	// for realtime choices, and at each utterance for recognition.
	Language string `json:"language"`
}

// SpeechLocation identifies which side owns a speech stage.
type SpeechLocation string

const (
	// SpeechLocationClient uses the client's speech facilities.
	SpeechLocationClient SpeechLocation = "client"
	// SpeechLocationGateway uses the gateway's configured speech model.
	SpeechLocationGateway SpeechLocation = "gateway"
)

// SpeechConfig selects recognition and synthesis independently. Empty fields use
// transport defaults: WebRTC uses each configured gateway stage; text uses client
// speech. Explicit unsupported selections fail before model initialization.
type SpeechConfig struct {
	Input  SpeechLocation `json:"input,omitempty"`
	Output SpeechLocation `json:"output,omitempty"`
}

// SessionSetup is the client message that initializes a voice session.
type SessionSetup struct {
	// Kind must be "session.setup".
	Kind MessageKind `json:"kind"`
	// Voice contains the requested voice and language.
	Voice VoiceConfig `json:"voice"`
	// Tools declares the client-side tools the assistant may call.
	Tools []ToolDeclaration `json:"tools"`
	// Context provides initial instructions or text context for the session.
	Context Context `json:"context"`
	// IncludeReasoning requests optional provider reasoning output for this session.
	// It does not enable thinking or change reasoning effort.
	IncludeReasoning bool `json:"includeReasoning,omitzero"`
	// Speech selects the owner of recognition and synthesis for this session.
	Speech *SpeechConfig `json:"speech,omitzero"`
	// RecognitionModelID selects a recognitionModels entry for a composable LLM.
	// Omitted uses the first available entry when input is gateway-owned.
	// It must be omitted for client-owned recognition and indivisible choices.
	RecognitionModelID string `json:"recognitionModelID,omitempty"`
	// SynthesisModelID selects a synthesisModels entry for a composable LLM.
	// Omitted uses the first available entry when output is gateway-owned.
	// It must be omitted for client-owned synthesis and indivisible choices.
	SynthesisModelID string `json:"synthesisModelID,omitempty"`
	// ConversationID is a client-generated identity, stable across the gateway
	// sessions of one conversation: transport recovery and model-session
	// restarts. The gateway treats it as opaque and records it in the activity
	// log, so the logs of one conversation's sessions can be joined.
	ConversationID string `json:"conversationID,omitempty"`
}

// SessionClose is a client message that closes the voice session. The gateway
// ends the provider session, reports its final billed usage as session.usage,
// then closes the control WebSocket with status 1000. The final usage of a
// provider peer whose data channels the client relays arrives through them, so
// the client keeps its peer connection and relays peer.data until that close. A
// client that closes the WebSocket itself loses the final usage.
type SessionClose struct {
	// Kind must be "session.close".
	Kind MessageKind `json:"kind"`
	// Reason optionally explains why the client closed the session.
	Reason string `json:"reason,omitempty"`
}

// SessionResume is the first client message on a control WebSocket that
// replaces a dropped one.
//
// A control WebSocket session is resumable from session.ready on. When its
// connection drops without a close frame, or closes with a status other than
// 1000 or 1001, the gateway keeps the session, its model connection and its
// media peer for 30 seconds and queues what it sends meanwhile. The client
// opens a new control WebSocket, authorized as for a new session, and sends
// session.resume instead of session.setup. The gateway answers with
// session.resumed, then sends again every message the client has not
// received, in order; the client then sends again every message the gateway has
// not received. A late or unknown resume gets a fatal error: the client then
// starts a new session.
//
// Each side counts the messages it receives on a session's control
// WebSockets, session.setup included, apart from session.resume and
// session.resumed. The gateway keeps its last megabyte of messages to send
// again. A connection that resumes the session replaces any connection still
// attached to it.
type SessionResume struct {
	// Kind must be "session.resume".
	Kind MessageKind `json:"kind"`
	// ResumeToken is the latest token from session.ready or session.resumed.
	ResumeToken string `json:"resumeToken"`
	// Received counts the gateway messages the client received.
	Received int64 `json:"received"`
}

// SessionResumed is a gateway message that accepts a session.resume.
type SessionResumed struct {
	// Kind is "session.resumed".
	Kind MessageKind `json:"kind"`
	// ResumeToken replaces the token the session.resume carried, which no
	// longer resumes the session.
	ResumeToken string `json:"resumeToken"`
	// Received counts the client messages the gateway received.
	Received int64 `json:"received"`
}

// PeerRemote identifies the remote end of a media peer connection.
type PeerRemote string

const (
	// PeerRemoteGateway is the gateway's own WebRTC endpoint: it receives the
	// microphone and sends the assistant's speech.
	PeerRemoteGateway PeerRemote = "gateway"
	// PeerRemoteProvider is the model provider's WebRTC endpoint: the client
	// exchanges audio with the model directly, while the gateway keeps the
	// provider's credentials, posts the offer and controls the conversation.
	PeerRemoteProvider PeerRemote = "provider"
)

// ICEServer is one RTCIceServer a client configures for a media peer.
type ICEServer struct {
	// URLs lists stun:, stuns:, turn: or turns: URLs.
	URLs []string `json:"urls"`
	// Username and Credential authenticate to a TURN server. Both are secret,
	// and serve only the plan's peer connection: do not log or store them.
	Username   string `json:"username,omitempty"`
	Credential string `json:"credential,omitempty"`
}

// PeerDataChannel is one data channel the client creates on a media peer
// connection. Absent optional fields select the WebRTC defaults: negotiated
// in-band, ordered and reliable.
type PeerDataChannel struct {
	// Label is the channel label.
	Label string `json:"label"`
	// NegotiatedID, when present, makes the client create the channel with
	// RTCDataChannelInit's negotiated set and this id, which may be 0.
	NegotiatedID *int `json:"negotiatedID,omitempty"`
	// Unordered clears RTCDataChannelInit's ordered.
	Unordered bool `json:"unordered,omitzero"`
	// MaxRetransmits, when present, is RTCDataChannelInit's maxRetransmits,
	// which may be 0.
	MaxRetransmits *int `json:"maxRetransmits,omitempty"`
	// Relay makes the client relay the channel through the control WebSocket
	// with peer.data: it sends each message it receives on a channel with this
	// label, including one the remote end opens with the same label, and
	// writes each peer.data the gateway sends for the label on the channel it
	// created. Without it, the client neither reads nor writes the channel.
	Relay bool `json:"relay,omitzero"`
}

// PeerPlan is a gateway message that asks the client to open a media peer
// connection.
//
// A plan serves one offer: its credentials may expire within minutes.
//
// The gateway sends one for a WebRTC session: after session.setup when the
// remote is the gateway, and once the provider session is prepared when the
// remote is the provider. The client creates an RTCPeerConnection with
// ICEServers, adds its microphone track disabled when the session recognizes
// speech on the gateway or the remote is the provider, otherwise a
// receive-only audio transceiver, creates each of DataChannels, creates an
// offer, waits until ICE gathering completes, and sends peer.offer. The
// gateway answers with peer.answer. session.ready follows once the gateway's
// model is ready and, when the remote is the gateway, the peer connection is
// connected; the client enables its microphone track then.
//
// When the remote is the provider, the client plays the peer's remote audio
// track, reports its playback with peer.playback, and applies peer.output. The
// gateway does not see the audio, so it derives speech.started and
// speech.ended from those reports.
//
// The gateway sends a new plan with a new ID to replace the peer connection:
// after its ICE connection fails when the remote is the gateway, and when the
// provider moves the media to a new connection when the remote is the
// provider. The client closes the previous peer connection and answers the new
// plan as the first one; the session, its conversation and its relayed
// channels continue. A provider that cannot renegotiate media gets no new
// plan: when its peer connection fails, the provider ends the session.
type PeerPlan struct {
	// Kind is "peer.plan".
	Kind MessageKind `json:"kind"`
	// ID identifies the plan; peer.offer and peer.answer repeat it.
	ID string `json:"id"`
	// Remote is the peer connection's remote end. A client rejects a session
	// whose plan names a remote it does not support.
	Remote PeerRemote `json:"remote"`
	// ICEServers lists the ICE servers the client configures. Empty means none:
	// the client gathers host candidates only.
	ICEServers []ICEServer `json:"iceServers,omitempty"`
	// RelayOnly makes the client use only the candidates of the TURN servers in
	// ICEServers, RTCConfiguration's iceTransportPolicy "relay".
	RelayOnly bool `json:"relayOnly,omitzero"`
	// DataChannels lists the data channels the client creates before its
	// offer. Empty means none.
	DataChannels []PeerDataChannel `json:"dataChannels,omitempty"`
}

// PeerOffer is a client message that offers a peer connection for a peer.plan.
// The gateway ignores an offer for a plan it has replaced.
type PeerOffer struct {
	// Kind must be "peer.offer".
	Kind MessageKind `json:"kind"`
	// PlanID is the peer.plan ID the offer answers.
	PlanID string `json:"planID"`
	// SDP is the client's offer after ICE gathering completed.
	SDP string `json:"sdp"`
}

// PeerAnswer is a gateway message that answers a peer.offer.
type PeerAnswer struct {
	// Kind is "peer.answer".
	Kind MessageKind `json:"kind"`
	// PlanID is the peer.plan ID of the offer.
	PlanID string `json:"planID"`
	// SDP is the remote end's answer, to apply as the remote description.
	// When the remote is the gateway and the session's model takes microphone
	// audio below 48 kHz, its Opus fmtp requests that rate as RFC 7587
	// maxplaybackrate, which caps the client's encoder from the first packet.
	SDP string `json:"sdp"`
}

// PeerPlayback is a client message that reports the playback of the remote
// audio track of a peer.plan whose remote is the provider.
//
// The client sends one every 100 ms while the peer connection has inbound
// audio statistics and a control WebSocket carries the session; otherwise it
// drops the report. Reports are outside the resume sequence: the client
// neither counts nor stores them for replay, and session.resumed's received
// excludes them. The counters are the
// cumulative values of the track's RTCInboundRtpStreamStats, as
// RTCRtpReceiver.getStats() reports them
// (https://www.w3.org/TR/webrtc-stats/#inboundrtpstats-dict*). They describe
// the audio the provider sent, whether or not the client plays it. The gateway
// ignores a report for a plan it has replaced. Some providers pace their speech
// by these reports and end a reply without them, so a client also reports
// while its output is muted. It mutes the output and keeps the track attached
// to it: the counters stop when nothing renders the track.
type PeerPlayback struct {
	// Kind must be "peer.playback".
	Kind MessageKind `json:"kind"`
	// PlanID is the peer.plan ID of the peer connection.
	PlanID string `json:"planID"`
	// JitterBufferEmittedCount counts the samples the jitter buffer emitted.
	JitterBufferEmittedCount int64 `json:"jitterBufferEmittedCount"`
	// RemovedSamplesForAcceleration counts the samples playout removed to
	// catch up.
	RemovedSamplesForAcceleration int64 `json:"removedSamplesForAcceleration"`
	// InsertedSamplesForDeceleration counts the samples playout inserted to
	// slow down.
	InsertedSamplesForDeceleration int64 `json:"insertedSamplesForDeceleration"`
	// ConcealedSamples counts the samples concealed for lost or late packets.
	ConcealedSamples int64 `json:"concealedSamples"`
	// TotalSamplesReceived counts the samples decoded from received packets.
	TotalSamplesReceived int64 `json:"totalSamplesReceived"`
	// TotalAudioEnergy sums, over the played samples, the square of their
	// audio level, a linear value from 0 to 1, times their duration.
	TotalAudioEnergy float64 `json:"totalAudioEnergy"`
	// TotalSamplesDuration is the duration of the played samples in seconds.
	TotalSamplesDuration float64 `json:"totalSamplesDuration"`
	// Audible reports that the client plays the audio to an output: false
	// while peer.output mutes it.
	Audible bool `json:"audible"`
}

// PeerOutput is a gateway message that mutes or unmutes the playback of the
// remote audio track of a peer.plan whose remote is the provider. Playback
// starts unmuted.
//
// When the client sends turn.cancel while the assistant speaks and the provider
// cannot stop its reply, the gateway mutes it, and unmutes once the provider's
// audio turns quiet.
type PeerOutput struct {
	// Kind is "peer.output".
	Kind MessageKind `json:"kind"`
	// PlanID is the peer.plan ID of the peer connection.
	PlanID string `json:"planID"`
	// Muted silences the remote audio while true.
	Muted bool `json:"muted"`
}

// PeerData carries one message of a data channel that a peer.plan marks
// relayed, in either direction. The client relays it unread.
//
// The client sends a peer.data for each message it receives on the channel,
// from the time the channel opens, before session.ready too. It writes each
// peer.data the gateway sends as a text message on the channel it created. It
// holds those that arrive while no channel with their label is open, such as
// during a replacement plan, and writes them in order once the next one
// opens. peer.data counts in the resume sequence, so a resumed control
// WebSocket loses none. The gateway treats relayed messages as the
// authenticated user's own: they drive the provider conversation, and the
// usage they report is informational.
type PeerData struct {
	// Kind is "peer.data".
	Kind MessageKind `json:"kind"`
	// Label is the label of the channel that carries the message.
	Label string `json:"label"`
	// Data is the message: its text, or the standard base64 encoding of a
	// binary message when Binary is set.
	Data string `json:"data"`
	// Binary marks a binary message. The gateway sends text messages only.
	Binary bool `json:"binary,omitzero"`
}

// SessionReady is a gateway message that reports the session is ready.
//
// The gateway sends it before any turn and does not follow it with
// turn.status idle: clients that capture speech start listening on
// session.ready unless they request a response first.
type SessionReady struct {
	// Kind is "session.ready".
	Kind MessageKind `json:"kind"`
	// ResumeToken resumes the session on a new control WebSocket; see
	// [SessionResume]. It is a secret: never log or persist it. Empty outside
	// control WebSocket sessions and in a session.ready sent again on resume.
	ResumeToken string `json:"resumeToken,omitempty"`
}

// SessionStatus reports startup progress. Gateways repeat it at least every five
// seconds while loading or waiting for capacity. Clients may refresh their
// setup timeout on receipt; only session.ready enables microphone input.
type SessionStatus struct {
	// Kind is "session.status".
	Kind MessageKind `json:"kind"`
	// Message is a short user-visible description of startup work.
	Message string `json:"message"`
}

// TokenUsage contains provider-reported counts. Nil means unavailable. Cached
// and reasoning counts are breakdowns, never additional tokens to sum with input
// and output; providers differ in how they account for reasoning output.
type TokenUsage struct {
	// InputTokens includes the input processed again on each model request.
	InputTokens *int64 `json:"inputTokens,omitempty"`
	// OutputTokens counts generated output as reported by the provider.
	OutputTokens *int64 `json:"outputTokens,omitempty"`
	// CachedTokens is the reported cached-input breakdown.
	CachedTokens *int64 `json:"cachedTokens,omitempty"`
	// ReasoningTokens is the reported reasoning breakdown.
	ReasoningTokens *int64 `json:"reasoningTokens,omitempty"`
	// SessionSeconds is the billed session duration in seconds, reported by a
	// provider that bills realtime sessions by time. It is a session total,
	// absent from LastResponse and ResponseUsage.
	SessionSeconds *float64 `json:"sessionSeconds,omitempty"`
}

// SessionUsage is an idempotent snapshot for one gateway connection. Clients
// replace snapshots with the same SessionID and carry totals across automatic
// reconnects in one conversation. Missing reports are excluded from totals;
// this is observed model usage, not a billing statement or ASR/TTS accounting.
type SessionUsage struct {
	// Kind is "session.usage".
	Kind MessageKind `json:"kind"`
	// SessionID identifies the gateway connection that owns these totals.
	SessionID string `json:"sessionID"`
	// Provider identifies the generation provider.
	Provider string `json:"provider"`
	// Model identifies the generation model.
	Model string `json:"model"`
	// Totals sums all reported responses, including tool continuations.
	Totals TokenUsage `json:"totals"`
	// LastResponse contains the latest reported response counts, when available.
	LastResponse *TokenUsage `json:"lastResponse,omitzero"`
	// ResponseID identifies the response observed by this report. It is opaque
	// and unique across gateway connections. Empty means the provider did not
	// supply a reliable response association.
	ResponseID string `json:"responseID,omitempty"`
	// ResponseUsage contains counts for ResponseID in this report only. Unlike
	// LastResponse, it is never carried forward into context-only reports.
	ResponseUsage *TokenUsage `json:"responseUsage,omitzero"`
	// ContextTokens is the latest reported context size, never summed.
	ContextTokens *int64 `json:"contextTokens,omitempty"`
	// ContextWindow is the latest reported context capacity.
	ContextWindow *int64 `json:"contextWindow,omitempty"`
}

// Context carries provider-neutral text or instruction context.
type Context struct {
	// SystemInstruction is provider-neutral instruction text for the assistant.
	SystemInstruction string `json:"systemInstruction,omitempty"`
	// Text is additional conversational context for the session.
	Text string `json:"text,omitempty"`
}

// ContextUpdate is a client message that appends session context.
// Context is passive unless Generate explicitly requests an assistant response.
type ContextUpdate struct {
	// Generate requests a response to this service update, without recording user speech.
	Generate bool `json:"generate,omitzero"`
	// Kind must be "context.update".
	Kind MessageKind `json:"kind"`
	// Context contains the instructions or text to append.
	Context Context `json:"context"`
}

// UserMessage is a client message that appends completed user text and asks the assistant to respond.
type UserMessage struct {
	// Kind must be "user.message".
	Kind MessageKind `json:"kind"`
	// Text is the completed user utterance to send to the assistant.
	Text string `json:"text"`
}

// ToolDeclaration is a provider-neutral service tool declaration.
type ToolDeclaration struct {
	// Name is the tool name the assistant uses in tool.call messages.
	Name string `json:"name"`
	// Description explains when and how the assistant should use the tool.
	Description string `json:"description"`
	// Parameters is a JSON Schema object describing the tool arguments. When
	// present, it must declare "type": "object".
	Parameters jsontext.Value `json:"parameters"`
	// ReadOnly hints that the tool does not change state, like the MCP
	// readOnlyHint annotation. False means the tool may have side effects.
	ReadOnly bool `json:"readOnly,omitzero"`
	// Async requests that a call not block the reply: the assistant may keep
	// speaking, and end its turn, before the tool.result. That result then
	// starts a new reply. The gateway may cancel the call with tool.cancel,
	// and the assistant may call the tool again with revised arguments, so
	// set it only for a tool that tolerates both. It is a hint: a choice
	// whose model cannot run the call without blocking runs it as sync, and
	// some models never block on a call. False requests a sync call.
	Async bool `json:"async,omitzero"`
}

// ToolCall is a gateway message that asks the client to execute a tool.
type ToolCall struct {
	// Kind is "tool.call".
	Kind MessageKind `json:"kind"`
	// ID uniquely identifies this tool call for the matching tool.result.
	ID string `json:"id"`
	// Name is the requested tool name.
	Name string `json:"name"`
	// Args is the JSON argument object for the requested tool.
	Args jsontext.Value `json:"args"`
}

// ToolCancel is a gateway message that asks the client to stop executing a
// tool call whose tool.result the gateway has not received. The model will not
// read its result: the gateway discards a tool.result that answers it. A call
// that already had effects cannot be recalled.
type ToolCancel struct {
	// Kind is "tool.cancel".
	Kind MessageKind `json:"kind"`
	// ID is the tool.call ID to stop.
	ID string `json:"id"`
}

// ToolResult is a client message that returns a tool execution result.
type ToolResult struct {
	// Kind must be "tool.result".
	Kind MessageKind `json:"kind"`
	// ID matches the tool.call ID being answered.
	ID string `json:"id"`
	// Name is the tool name that produced the result.
	Name string `json:"name"`
	// Result is the JSON result returned to the assistant.
	Result jsontext.Value `json:"result"`
	// IgnoreNextMicrophoneTurn asks the RTC gateway to discard one detected
	// microphone utterance before sending audio to the backend. The client
	// keeps its microphone off while the assistant finishes the current reply.
	IgnoreNextMicrophoneTurn bool `json:"ignoreNextMicrophoneTurn,omitzero"`
}

// TurnCancel is a client message that cancels the current turn.
type TurnCancel struct {
	// Kind must be "turn.cancel".
	Kind MessageKind `json:"kind"`
	// Reason optionally explains why the current assistant turn was cancelled.
	Reason string `json:"reason,omitempty"`
}

// TranscriptDelta is a gateway message that streams transcript text.
// Each fragment appends to previously emitted text; it never replaces it.
type TranscriptDelta struct {
	// Kind is "transcript.delta".
	Kind MessageKind `json:"kind"`
	// Speaker identifies who produced this transcript text.
	Speaker Speaker `json:"speaker"`
	// Text is an incremental transcript fragment.
	Text string `json:"text"`
	// ResponseID is the opaque gateway-scoped response identity. Assistant
	// text and its usage share this value; user text and uncorrelated providers
	// omit it. Separate response IDs must not be merged into one transcript entry.
	ResponseID string `json:"responseID,omitempty"`
	// DraftID atomically replaces the matching user draft when this text commits.
	DraftID string `json:"draft_id,omitempty"`
}

// TranscriptDraft is an ephemeral full-text user hypothesis for one microphone
// utterance. Revisions replace text for ID. Empty Text clears only that ID.
// Drafts never enter conversation history, activity logs, or recovery context.
type TranscriptDraft struct {
	Kind MessageKind `json:"kind"`
	ID   string      `json:"id"`
	Text string      `json:"text"`
}

// AssistantTextDelta is a gateway message that streams assistant text.
// Each fragment appends to previously emitted text; it never replaces it.
type AssistantTextDelta struct {
	// Kind is "assistant.text.delta".
	Kind MessageKind `json:"kind"`
	// Text is an incremental assistant text fragment.
	Text string `json:"text"`
	// ResponseID is the opaque gateway-scoped response identity. Assistant
	// text and its usage share this value; user text and uncorrelated providers
	// omit it. Separate response IDs must not be merged into one transcript entry.
	ResponseID string `json:"responseID,omitempty"`
}

// ReasoningDelta is a gateway message that streams provider reasoning text.
//
// Reasoning is not speech and not a transcript statement. A client decides
// whether to display it, but must not speak it or replay it as recovery context.
// The gateway includes it in the session activity log.
type ReasoningDelta struct {
	// Kind is "reasoning.delta".
	Kind MessageKind `json:"kind"`
	// Text is an incremental reasoning fragment.
	Text string `json:"text"`
	// ResponseID is the opaque gateway-scoped response identity. Assistant
	// text and its usage share this value; user text and uncorrelated providers
	// omit it. Separate response IDs must not be merged into one transcript entry.
	ResponseID string `json:"responseID,omitempty"`
}

// SpeechStarted is a gateway message that reports speech output started.
type SpeechStarted struct {
	// Kind is "speech.started".
	Kind MessageKind `json:"kind"`
	// Speaker identifies whose speech output started.
	Speaker Speaker `json:"speaker"`
}

// SpeechEnded is a gateway message that reports speech output ended.
type SpeechEnded struct {
	// Kind is "speech.ended".
	Kind MessageKind `json:"kind"`
	// Speaker identifies whose speech output ended.
	Speaker Speaker `json:"speaker"`
}

// UserSpeechStarted is a gateway message that reports the start of user speech
// that the gateway's voice activity detection, or its realtime provider's,
// detected: the start of a new user turn.
//
// The gateway sends it in order with its other messages, before anything it
// sends in reply to that speech. A user transcript.delta gives no such order:
// a realtime provider transcribes user audio apart from its responses, so the
// transcript of the speech that caused a tool call can arrive after the tool
// call or the reply. Noise that the detection takes for speech also starts a
// turn, and the gateway sends none for user.message text or for sessions in
// which the client recognizes speech.
type UserSpeechStarted struct {
	// Kind is "user.speech.started".
	Kind MessageKind `json:"kind"`
}

// TurnStatus is a gateway message that reports work on the current turn.
//
// Backends that cannot observe their own progress never send it. Speech
// output and tool calls take display precedence over the reported state.
type TurnStatus struct {
	// Kind is "turn.status".
	Kind MessageKind `json:"kind"`
	// State is the gateway work in progress; idle ends the turn, including
	// one that produced no speech.
	State TurnState `json:"state"`
}

// Interrupted is a gateway message that reports that user speech, a
// turn.cancel, or the gateway abandoning the turn interrupted the assistant.
// The gateway abandons a turn when it replaces its model connection; it first
// sends tool.cancel for each discarded call the client has not answered.
// Other pending tool calls continue unless tool.cancel names them.
type Interrupted struct {
	// Kind is "interrupted".
	Kind MessageKind `json:"kind"`
	// Message optionally provides more detail about the interruption.
	Message string `json:"message,omitempty"`
}

// Error is a gateway message that reports an error.
type Error struct {
	// Kind is "error".
	Kind MessageKind `json:"kind"`
	// Message is a human-readable error description.
	Message string `json:"message"`
	// Recoverable reports whether the client may continue using the session.
	Recoverable bool `json:"recoverable"`
}
