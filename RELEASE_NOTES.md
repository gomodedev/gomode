# Pending Go Mode release notes

## Features

- MCP tools can offer interactive cards on Even G2 glasses. Android forwards supported swipes and head answers to the server that supplied the current card, using the tool call's conversation ID. Stock firmware supports swipes and nods. Faceclaw also supports shakes.
- The standalone gateway logs the input, source, and side received by `show_cards` at debug level for hardware testing.
- Generated clients send an `X-Request-ID` on each request. Operators can look up that value as `rid` in the access log.
- OAuth endpoints refuse parameters that are not valid UTF-8, and the voice gateway refuses client messages and model tool-call arguments that are not I-JSON (RFC 7493). Empty tool-call arguments reach clients as `{}`.

## Upgrading

- If the standalone voice gateway is on a different origin from your web app, upgrade the gateway to this release before deploying the new browser client. The client sends `X-Request-ID` and `Idempotency-Key`. Gateway v0.6.0 omits them from its CORS response, so the browser blocks voice requests.

## Documentation updates

- In `docs.gomode.dev/guide/host.md`, show how a server advertises `com.fghbuild.gomode/input`, checks the glasses' declared inputs, and returns a target with its tool result. Explain that input requests carry the originating tool call's `openai/session` when present. Use the gateway's `show_cards` tool as the example and show how to check its debug log for the received source and side. Confirm the gesture flow on hardware before illustrating it.
- In `guide/sdk.md`, document the request ID and the `Idempotency-Key` generated for writes. Callers still need to handle ambiguous write outcomes because the servers do not deduplicate these keys.
- In `docs.gomode.dev/guide/voice.md`, document the gateway-first upgrade for cross-origin browser voice. At release time, name the first published Go Mode gateway tag containing `8344f4c` in the guide and release body.
- In `docs.gomode.dev/guide/voice.md`, state that every voice protocol message is I-JSON (valid UTF-8, unique member names): the gateway refuses client messages that are not and never sends tool-call arguments that are not.
