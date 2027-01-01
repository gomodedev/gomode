# end to end tests

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `tour/android.ts`: Drives the Go Mode app on an emulator through adb: taps native controls, types, and reaches the hosted pages.
- `tour/compositor.ts`: Composes the product tour: a timeline of phone screens with captions and tap marks, rendered frame by frame.
- `tour/demo.ts`: Fills the caic and mddb demo servers with the tour's tasks and launch plan.
- `tour/gateway.ts`: Puts demo services behind one scripted voice gateway: the tour speaks for both sides, and the app calls real tools.
- `tour/story.ts`: Plays the product tour in the Go Mode app and renders it: one call checks on a coding agent in caic, then edits a page in mddb.
- `voice-preview/README.md`: Voice controls share two rows across Android and web
- `voice-preview/entry.tsx`: Render the production browser voice overlay with a controlled conversation.
- `voice-preview/microphone-denied.js`: Force a denied microphone permission for the voice preview documentation capture.
