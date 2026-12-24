# Go embeddable voice gateway

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `admission.go`: Reusable per-user and global session admission, rate limiting, and lifetime enforcement for embedded voice gateways.
- `admission_test.go`: Tests for embedded voice session admission, rate limits, replacement, and lifetime enforcement.
- `api/AGENTS_INDEX.md`: Voice gateway API: v2 and v3 routes, DTOs, WebSocket and data-channel protocols, errors, SDK specs
- `compat.go`: Serves the v2 offer, diagnostics, close, text and choices routes through the v2 method sets of a Server.
- `config.go`: Reusable voice declarations, resolved pipelines, and standalone gateway settings.
- `config_test.go`: Tests for voice gateway configuration validation.
- `data/v2/config.go`: Voice gateway config v2: config.toml, voice-choices.toml, WebRTC, STUN, realtime, LLM, ASR, TTS
- `data/v2/schema.go`: Storage schema specification for config.toml and voice-choices.toml.
- `http.go`: HTTP handlers for the voice gateway API.
- `http_test.go`: Tests for the voice gateway API HTTP handlers.
- `oauth_http_test.go`: Tests OAuth access-token authorization for standalone voice gateway offers.
- `policy/policy.go`: Voice instruction policy: embedded instructions.txt, output language rendering
- `policy/policy_test.go`: Tests session instruction layout: server instructions before the language, with no residual placeholders.
- `realtime.go`: Realtime audio pipeline configuration and native llama.cpp runtime bounds.
- `realtime_test.go`: Tests realtime pipeline defaults and native runtime bounds.
- `text_test.go`: Tests for the text voice session HTTP route.
- `token_issuer.go`: External voice gateway token minting and origin validation for Go Mode hosts.
- `token_issuer_test.go`: Tests for external voice gateway token minting and origin validation.
- `voice-choices.toml`: Voice choices and stages for the voice gateway.
- `voicertc/AGENTS_INDEX.md`: WebRTC voice bridge: control WebSocket, activity log, local ASR/LLM/TTS stack, realtime providers, Opus, UPnP
