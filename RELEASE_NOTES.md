# Pending Go Mode release notes

## Features

- MCP tools can offer interactive cards on Even G2 glasses. Android forwards supported swipes and head answers to the server that supplied the current card, using the tool call's conversation ID. Stock firmware supports swipes and nods. Faceclaw also supports shakes.
- Open Input Events to try Even G2 head gestures without starting voice. On Faceclaw, Go Mode recognizes slower shakes and uses sideways motion to distinguish them from nods.
- Go Mode uses a shorter nod window to avoid interpreting slower incidental head movement as yes.
- The standalone gateway logs the input, source, and side received by `show_cards` at debug level for hardware testing.
- The Go Mode input capability can declare identifiable input sources and their sides. Android declares `head` on stock and Faceclaw Even G2.
- Generated clients send an `X-Request-ID` on each request. Operators can look up that value as `rid` in the access log.
- OAuth endpoints refuse parameters that are not valid UTF-8, and the voice gateway refuses client messages and model tool-call arguments that are not I-JSON (RFC 7493). Empty tool-call arguments reach clients as `{}`.
- Every JSON API, SDK, MCP and OAuth endpoint, voice protocol message, and stored file uses `encoding/json/v2`. Go Mode now refuses JSON input whose member names differ in case from the contract, that repeats a member name, that holds invalid UTF-8, or that has data after the value. Empty lists and maps are sent as `[]` and `{}` instead of `null`; the generated TypeScript, Kotlin, and Swift types no longer accept `null` for them.
- Times in Go Mode's own contracts are a number of seconds with millisecond precision, such as `1700000000.123`: the voice service token's `exp`, the device login lookup's `created_at` and `expires_at`, and the generated OAuth SDK's `Token.Expiry`. OAuth and MCP fields keep the form their specifications define.
- The OAuth server reads its version 5 state file and saves it as version 6 with times as seconds. The IP-origin cache `ip-origins.json` now has a `version` field and stores times as seconds; the first start discards a cache from an earlier release and refetches the IP ranges. Voice activity log timestamps are now numbers of seconds.
- The standalone voice gateway writes new session audit logs to the `voice-gateway/audit` subdirectory of the user cache directory. Completed sessions produce `.jsonl.zst` archives. The gateway prunes audit files older than 90 days at startup and daily.

## Upgrading

- Existing standalone audit logs stay in the cache root. Use a Zstandard decoder before reading completed new logs as JSON Lines.
- Hosts that embed `voicertc.NewBridge` now get `.jsonl.zst` archives for completed sessions. The bridge removes recognized audit files older than 90 days from the supplied `activityLogDir`, including older uncompressed logs.
- If the standalone voice gateway is on a different origin from your web app, upgrade the gateway to this release before deploying the new browser client. The client sends `X-Request-ID` and `Idempotency-Key`. Gateway v0.6.0 omits them from its CORS response, so the browser blocks voice requests.
- Upgrade hosts that issue voice service tokens and the gateways that verify them together: a token's `exp` is now a number, so a gateway of one version rejects tokens of the other.
- Once the OAuth server saves its state as version 6, an earlier release cannot read it. Keep a copy of the state file if you might roll back.
- Go API changes: `oauth.Token.Expiry`, `gomode.ScopedTokenClaims.Expiry`, and `devicelogin.LookupResponse` times are `apidto.Time`, and `oauthserver.Store` holds `oauthserver/data/v6` records. Convert with `apidto.FromTime` and `AsTime`. MCP tool argument and result types reach `encoding/json/v2`: replace `time.Duration` fields, which it cannot encode, with `apidto.Duration`, and match JSON member names exactly.
- MCP tool argument and result types reach the model, which reads times as RFC 3339 text: use `time.Time` there, not `apidto.Time` or a number of seconds. `mcp.NewToolSpec` and `mcp.SchemaFor` panic on an `apidto.Time` field and describe an `apidto.Duration` as a number of seconds.
- Error responses of the discovery and voice gateway APIs use `apidto.ErrorResponse` and `apidto.Error` from `github.com/maruel/apisdkgen/apidto`; their JSON does not change. The voice gateway's `api.Error` and `api.ErrorResponse` are now aliases of `apidto.Error[api.ErrorCode]` and `apidto.ErrorResponse[api.ErrorCode]`, with the same fields; `api.WriteError` takes an `*api.Error`. `gomode.ErrorResponse`, `gomode.ErrorBody`, and the voice gateway's `api.ErrorDetails`, `api.Validatable`, `api.EmptyReq`, and `v2.VoiceRTCOfferReq.Validate`, which nothing called, are gone. In the generated discovery SDK, use `ErrorDetails` where you used `ErrorBody`. In both generated TypeScript SDKs, `ErrorResponse.details` values are `unknown` instead of `any`; narrow them before you read their members. The Swift clients now fill `ApiError.details`.
- Deploy the `@gomodedev/gomode` web package and the Go module of the same release: the device login approval reads times as numbers.
- The generated voice gateway TypeScript SDK types `ToolDeclaration.parameters`, `ToolResult.result`, and `ToolCall.args` as `unknown` instead of `any`. Narrow these values before you read their members. In the MCP TypeScript SDK, JSON value fields such as `JSONRPCResponse.result` and `ToolCallResult.structuredContent` are `unknown` instead of `unknown | null`; the wire format does not change.

## Documentation updates

- In `docs.gomode.dev/guide/android.md`, document how to connect Even G2 glasses and open Input Events to check swipes and head gestures on stock firmware and Faceclaw.
- In `docs.gomode.dev/guide/voice.md`, document the standalone gateway's audit directory, Zstandard archives, and 90-day retention.
- In `docs.gomode.dev/guide/host.md`, show how a server advertises `com.fghbuild.gomode/input`, checks the glasses' declared inputs, and returns a target with its tool result. Explain that input requests carry the originating tool call's `openai/session` when present. Use the gateway's `show_cards` tool and its debug log to show that nods and shakes report `source=head` with no side. Swipes on either temple of an Even G2 running Faceclaw/45 omit both fields because the scroll report has no source. Servers should handle those swipes by direction.
- In `docs.gomode.dev/guide/host.md`, document the optional `sources` array in the input capability. Each entry has a source kind and can list distinguishable sides. Android currently declares `head` without sides for Even G2. Explain that the capability describes identifiable sources and the input request carries the source and side of the actual gesture when available.
- In `guide/sdk.md`, document the request ID and the `Idempotency-Key` generated for writes. Callers still need to handle ambiguous write outcomes because the servers do not deduplicate these keys.
- In `docs.gomode.dev/guide/voice.md`, document the gateway-first upgrade for cross-origin browser voice. At release time, name the first published Go Mode gateway tag containing `8344f4c` in the guide and release body.
- In `docs.gomode.dev/guide/voice.md`, state that every voice protocol message is I-JSON (valid UTF-8, unique member names): the gateway refuses client messages that are not and never sends tool-call arguments that are not.
- In `docs.gomode.dev`, show times in Go Mode's own JSON contracts, such as the voice service token's `exp`, as a number of seconds with millisecond precision, and state that every Go Mode JSON endpoint refuses member names that differ in case or repeat.
