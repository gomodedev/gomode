# Pending Go Mode release notes

## Features

- MCP tools can offer interactive cards on Even G2 glasses. Android forwards supported swipes and head answers to the server that supplied the current card. Stock firmware supports swipes and nods. Faceclaw also supports shakes.
- Generated clients send an `X-Request-ID` on each request. Operators can look up that value as `rid` in the access log.

## Upgrading

- If the standalone voice gateway is on a different origin from your web app, upgrade the gateway to this release before deploying the new browser client. The client sends `X-Request-ID` and `Idempotency-Key`. Gateway v0.6.0 omits them from its CORS response, so the browser blocks voice requests.

## Documentation updates

- In `docs.gomode.dev/guide/host.md`, show how a server advertises `com.fghbuild.gomode/input`, checks the glasses' declared inputs, and returns a target with its tool result. Use the gateway's `show_cards` tool as the example. Confirm the gesture flow on hardware before illustrating it.
- In `guide/sdk.md`, document the request ID and the `Idempotency-Key` generated for writes. Callers still need to handle ambiguous write outcomes because the servers do not deduplicate these keys.
- In `docs.gomode.dev/guide/voice.md`, document the gateway-first upgrade for cross-origin browser voice. At release time, name the first published Go Mode gateway tag containing `8344f4c` in the guide and release body.
