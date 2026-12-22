# Internal Go packages

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `cmd/android-voice-fixture/main.go`: Serves a local Go Mode service and voice gateway for Android instrumented tests.
- `cmd/android-voice-fixture/main_test.go`: Tests the Android voice fixture service and gateway.
- `cmd/android-voice-fixture/production.go`: Serves the production voice gateway over fake model endpoints for Android emulator tests.
- `cmd/android-voice-fixture/provider.go`: Fakes or reaches GPT-Live, Gemini and MOSS-Live for the production gateway's provider-media choices; records what clients send.
- `cmd/android-voice-fixture/rtc.go`: Provides real Opus WebRTC media and transport observations for Android voice acceptance tests.
- `cmd/android-voice-fixture/rtc_test.go`: Tests the fixture's estimate of the tone a microphone transmits.
- `cmd/gen-sdk/main.go`: gen-sdk CLI: TypeScript, Kotlin, Swift SDK generation, API.md reference, data/vN schema.json
- `cmd/voice-eval/main.go`: voice-eval CLI: live LLM voice tool-mode comparison, scenarios, repeats, token prices, Markdown report
- `cmd/voice-eval/main_test.go`: Tests the eval matrix over a fake language model and the report's cells and runs.
- `cmd/voice-eval/report.go`: Writes the Markdown report of the runs: each cell's mean and spread over its repeats, then each run.
- `gatewayfrontend/AGENTS_INDEX.md`: Standalone gateway browser application and its Go server
- `geminilivetest/geminilivetest.go`: Fake Gemini Live Interactions: WebRTC signaling, Pion legs, events data channel, test server
- `gptlivetest/gptlivetest.go`: Fake OpenAI GPT-Live: /v1/live/sessions, Pion peer, sideband attach, test server
- `gptrealtimetest/gptrealtimetest.go`: Fake OpenAI Realtime: /v1/realtime/calls, Pion peer, sideband, hangup, test server
- `mosslivetest/mosslivetest.go`: Fake MOSS-Live: WebRTC grants, TURN relay candidates, three data channels, test server
- `pairing/pairing.go`: Device-code pairing: Flow states, polling, slow_down, decision reservation, secrets, user codes
- `pairing/pairing_test.go`: Tests shared pairing decisions, audit reservations, expiry, polling cadence, and credential generation.
- `qwenlivetest/qwenlivetest.go`: Fake Qwen-Audio-Live: control WebSocket /api-ws/v1/live, session.update offer, Pion peer
- `rsatest/rsatest.go`: Test fixtures: embedded RSA private key PEM for signing and verification
- `rtctest/peer.go`: Fake provider side of a client's peer connection.
- `rtctest/rtctest.go`: Test helpers: fake provider WebRTC media, Pion API, Opus silence and tone Voice, transport redirect
- `rtctest/rtctest_test.go`: Tests that rtctest peers gather IPv4 loopback host candidates for local TURN relays.
- `testlog/testlog.go`: Test helpers: per-test slog logger writing to test output
- `voiceeval/gateway_test.go`: Plays each recording's scenario through the production text gateway over a language model scripted from the recording.
- `voiceeval/measure.go`: Measures one conversation from the gateway activity logs of its sessions against its scenario's checks.
- `voiceeval/measure_test.go`: Tests measuring conversations against their scenario's checks from gateway records.
- `voiceeval/replay_test.go`: Replays each internal/voicetest recording through the eval client and compares its frames, as Android's replay does.
- `voiceeval/service.go`: Prepares a saved server's MCP endpoint and calls it, as Android's service catalog does for a participant.
- `voiceeval/tools.go`: Declares the native and catalog voice tools as Android does and answers the model's calls to them.
- `voiceeval/voiceeval.go`: Voice eval client: gateway text session WebSocket, saved servers, tool declarations, MCP tool calls
- `voiceeval/voiceeval_test.go`: Tests the server context and the tool declarations of a conversation, as Android's are.
- `voicegatewaytest/voicegatewaytest.go`: Test doubles: FakeServer for voicegateway.Server, ServeSession, VoiceChoices
- `voicetest/scenario.go`: Decodes voice eval scenarios and their recordings, and serves a scenario's services over discovery and MCP.
- `voicetest/scenario_test.go`: Tests scenario decoding, the checked-in recordings' references to their scenarios, and the service fixture server.
- `voicetest/voicetest.go`: Test fixtures: recorded voice gateway text session JSONL, gateway replies by message kind
