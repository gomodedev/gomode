# Web test doubles: DOM setup, browser speech, Web Audio, voice sessions, chips, deferred responses

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `browser-integration.tsx`: Exercises the public browser integration as a production-bundled, host-neutral consumer.
- `browser-speech.ts`: Browser speech platform doubles shared by speech and voice-session tests.
- `chips.ts`: Reads and picks filter chips, the radio groups that settings render for model choices.
- `context-sink.ts`: Adapts a monitor's context sink to one (text, generate) callback, as the model receives updates.
- `deferred.ts`: Gates asynchronous responses so ownership and cancellation tests control completion explicitly.
- `expect.ts`: Shared test facade: vitest's standalone expect/spy packages plus node:test fake timers,
- `microphone-audio.ts`: Web Audio doubles expose capture sample windows, activation, retired graphs, and chime notes to voice tests.
- `setup-dom.ts`: Installs jsdom globals, the Solid TSX transform, and asset stubs before tests run.
- `thinking-audio.ts`: Shared Web Audio doubles for piano scheduling and preview lifecycle tests.
- `voice-session.ts`: Builds voice sessions for tests, so a constructor change touches only this file.
