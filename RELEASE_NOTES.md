# Pending Go Mode release notes

- Android no longer crashes when a call ends before its microphone service finishes starting.
- Android **Settings → Voice → Server tools** chooses how gateway and local-model conversations reach the
  active server's tools. **Discover on demand**, the default, keeps the catalog tools. **Declare all**
  declares the server's MCP and frontend tools by name, and a server switch restarts the model session
  on the same call and transcript.

## Documentation updates

- In `docs.gomode.dev/guide/android.md`, describe **Settings → Voice → Server tools**: the two choices, that the
  setting is hidden for the Whistle + Needle keyword engine, and that **Declare all** restarts the model session
  on a server switch.
