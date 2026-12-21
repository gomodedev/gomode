# Voice RTC Bridge

`provider.go` bridges named provider backends to gateway sessions. Gemini Live
and OpenAI Realtime share session setup, ordered sends, playback and DTO
translation; provider-specific options stay behind `realtimeBridgeBackend`.

## Gemini Live Protocol

The gateway uses `github.com/maruel/genai/providers/gemini` through the shared
`RealtimeSession` contract. genai owns authentication, WebSocket setup,
keepalive, provider wire DTOs, PCM encoding and provider event decoding. Keep
those responsibilities out of this package; gateway code owns language and
voice selection, quiet microphone gating, playback and gateway DTO translation.

Connection is deferred until `session.setup`; only accepted provider setup may
signal gateway readiness. Host tool execution can outlive provider cancellation:
retain bounded exact ID/name cancellation history, consume known late results,
and handle genai's typed cancellation result for the receive/delivery race.
Do not suppress unknown-ID, wrong-name or transport errors. Passive context uses non-generating incomplete client
content through genai. Input is mono PCM16LE at the provider input rate; output is 24 kHz.

Before changing model-specific options, inspect the genai provider and its
pinned official `googleapis/go-genai` source checkout (`live.go`, `types.go`,
`live_converters.go`). The migration was verified with genai's source reference
`9cf04deac32f2418781170b3cd41c09abf060564`. Protocol tests belong in genai;
gateway tests exercise policy and DTO behavior through the provider client.

## Model upgrades

The Gemini Live model is required in the `model` key on its `[[realtime]]` entry.
The provider qualifies bare IDs with the `models/` prefix. A model bump is a setup-shape change, not just a
string change, so verify each rule below against primary sources and record
what was consulted.

The contributed config selects `gemini-4-live`: `gemini-live` sets
`effort = "minimal"` for the fast mode, and `gemini-live-thinking` sets
`effort = "low"`.

Sources, checked December 2026:

- <https://aistudio.google.com/docs/models/gemini-4-live> - model card.
- <https://aistudio.google.com/docs/live-api/thinking> - thinking levels, tool
  behavior and `interactionStatus`.
- <https://aistudio.google.com/docs/live-api/capabilities> - model comparison
  table and capability list.
- genai's `providers/gemini` scoreboard recordings of both modes.

Setup-shape rules for `gemini-4-live`:

- `thinkingLevel` `minimal`, the default, is the fast mode. `low`, `medium`
  and `high` reason in the background; `thinkingBudget` and `xhigh` are
  rejected. genai maps effort `off` to `minimal` on this model.
- Fast-mode declarations set `behavior: BLOCKING` for tools without `async`
  and `NON_BLOCKING` for `async` tools, whatever `readOnly` is; results carry
  no scheduling, so
  Gemini applies its `WHEN_IDLE` default. The thinking levels reject blocking
  calls, so genai declares `NON_BLOCKING` there for every tool; the model may
  speak filler before the call.
- In thinking mode, `turnComplete` does not mean the session is idle; genai
  ends a turn only once `interactionStatus` is `IDLE`.
- Do not send `enableAffectiveDialog` or `proactivity`. Affective dialogue was
  removed from the API, and proactive audio is permanently enabled with an
  explicit `proactive_audio: false` rejected.
- Pin `turnCoverage` to `TURN_INCLUDES_ONLY_ACTIVITY`. The model otherwise
  includes all video since the last turn, and the gateway sends no video.
- Keep the response modality at `AUDIO`; text reaches clients through output
  audio transcription.

New capabilities that this adapter does not use yet, recorded for future work:

- `SILENT` or `INTERRUPT` scheduling for background results, and a
  `willContinue` tool flow. Both need fields in the provider-neutral
  `ToolDeclaration` or `tool.result`.
- Proactive video (`proactive_video: true`), which needs video input.
- The 2,000+ voice library from `GET /v1beta/voices?type=prebuilt`.
- `interimInputTranscription`, low-latency text while the user is speaking.

Keep the configured model examples in `voicegateway/voice-choices.toml` covered by the
provider setup rules above.

## OpenAI Realtime Protocol

The `openai-realtime` backend uses `providers/openairesponses` through the shared
`RealtimeSession` contract. It uses server VAD and output transcription.
The config selects `gpt-realtime-2.1-mini` or `gpt-realtime-2.1` explicitly. OpenAI reports 24 kHz input; the bridge decodes
Opus at that negotiated rate, so `acceptMicPCM` receives native PCM with no
resampling. Input transcription stays disabled because it needs a separate
transcription model. An empty voice leaves the provider default. Read advertised
voice catalogs from genai's model scoreboards.
Sends share the same ordered gateway queue as Gemini. Tool results are batched
per provider response; the provider starts the continuation. Verify setup
options against `providers/openaibase` when changing transcription or turn
detection.

Test provider media against `internal/gptrealtimetest`. `OPENAI_API_KEY=... go test -v -tags smoke -run
TestSmokeGPTRealtimeProviderMedia ./voicegateway/voicertc/` runs a billed
session.

## GPT-Live Protocol

genai opens `gpt-live-*` conversation models over OpenAI's full-duplex
`/v1/live/sessions` (`providers/openaibase/live.go`). It rejects a turn mode,
languages, effort and truncation before dialing; setup drops each rejected
preference and retries. The session reports `genai.RealtimeTurnDuplex`, so
`acceptMicPCM` forwards every frame, silence included: the model's timeline
advances only as input audio arrives. It reports no `TurnEvents` and streams
silent output, so `assistantSpeechGate` derives assistant speech boundaries
from output audio. It sends no interruption or user speech start. Function tools
run on a Responses backend that genai declares; calls are never cancelled.
GPT-Live takes
at most 500 tokens per text append, so genai splits `context.update` text into
500-byte appends; the model reads them at about 170 to 240 tokens per second
of streamed audio, so a full 13,000-character context delays its reply by
about 20 seconds.

Test provider media against `internal/gptlivetest`, which fakes the session
and sideband endpoints. `OPENAI_API_KEY=... go test -v -tags smoke -run
TestSmokeGPTLiveProviderMedia ./voicegateway/voicertc/` runs a billed session;
its "voicertc: provider playback" debug lines calibrate `playback.go`.
`OPENAI_API_KEY=... go test -v -tags 'integration smoke' -run
TestSmokeGPTLiveBrowserMutedMicrophone ./voicegateway/voicertc/` runs a billed
Chromium session with a muted microphone; Chromium comes from `CHROME_BIN` or
PATH. `ProviderMediaSessionTest`'s `@ModelAcceptance` case runs a
billed Android session; its comment lists the fixture flag and instrumentation
arguments. Run key-gated tests under `env -u OPENAI_API_KEY` unless a billed
run is intended.

## Qwen-Audio-Live provider media

genai's `providers/alibaba/live_peer.go` answers the offer on the WebSocket that
then controls the session; `providers/alibaba/docs/WEBRTC.md` records Alibaba's
observed behavior and what a client can do on the data channel. The gateway has
no gateway-media path for this model.

Test it against `internal/qwenlivetest`. `DASHSCOPE_API_KEY_INTL=... go test -v
-tags smoke -run TestSmokeQwenLiveProviderMedia ./voicegateway/voicertc/` runs a
billed session, and `TestSmokeQwenLiveBrowserMutedMicrophone` with `-tags
'integration smoke'` runs one in Chromium.

## Gemini Live Interactions provider media

`provider.go` owns the relay and renegotiation; genai's
`providers/gemini/live_peer.go` owns Google's behavior. Test it against
`internal/geminilivetest`. `GEMINI_API_KEY=... go test -v -tags smoke -run
TestSmokeGeminiProviderMedia ./voicegateway/voicertc/` runs a billed session
over the relay, with a second connection; run it from a phone's mobile data
hotspot to cover carrier NAT. `ProviderMediaSessionTest`'s
`liveDuplexHearsSpeechAndAnswers` runs a billed Android session. Run
key-gated tests under `env -u GEMINI_API_KEY` unless a billed run is intended.

## MOSS-Live provider media

`provider.go` passes playback reports and relayed channels to genai's
`providers/moss/realtime_peer.go`, which owns MOSS's behavior;
`providers/moss/docs/WEBRTC.md` records it. `sessionLifetime` ends a session
before MOSS's limit of 60 minutes for one connection. Test it against
`internal/mosslivetest`. `MOSS_API_KEY=... go test -v -tags 'integration smoke'
-run TestSmokeMOSSBrowserProviderMedia ./voicegateway/voicertc/` runs three billed
sessions in Chromium. `ProviderMediaSessionTest`'s
`liveTurnOnlyProviderPlaysALongReplyAndYieldsToSpeech` runs a billed Android
session.

## MOSS-Live Protocol

The `moss` backend uses `providers/moss` through the shared `RealtimeSession`
contract. MOSS-Live is full duplex: the server always detects turns and sends
both transcripts, so the gateway requests no input transcription. Input is
16 kHz PCM16; genai's 24 kHz output default matches the RTP encoder.
genai owns setup acknowledgements, binary audio framing, tool-result
continuation and server playback acknowledgements. Voice IDs come from MOSS's
voice list; an empty voice keeps the server default. Connections end after 60
minutes without resumption, which ends the gateway session. genai declares a
tool with both `async` and `readOnly` `async_query`, an `async` tool with side
effects `async_effect`, and a sync `readOnly` tool `read_only`.
`MOSS_API_KEY=... go test -tags smoke -run TestSmokeMOSSBridgeSession
./voicegateway/voicertc/` runs live sync and async tool round trips
through the bridge.

## Native llama.cpp realtime

`realtime.go` owns manual turn scheduling and host tool batches over genai's
llama.cpp realtime client. genai owns all provider wire messages, setup
validation and managed runtime downloads/processes. Keep the native audio choice
separate from `localstack.go`'s ASR/LLM/TTS pipeline.
The common RTP owner schedules native speech boundaries against queued PCM;
generation completion must not end playback or introduce a backend clock.
Generated user text must follow any captured active microphone turn.

`realtime_audio.go` streams confirmed speech with bounded preroll. Preserve turn
boundaries across cancellation and tool waits; only a full correlated
host result batch releases the latter. Bound every pending queue and report
dropped microphone turns to the client. Never fabricate tool
results, silently discard microphone data, clear history, or equate generation
cancellation with completed tool side effects. Tests use event notifications
and barriers rather than scheduler delays.
