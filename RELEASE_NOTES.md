# Pending Go Mode release notes

## Features

- `DeviceLoginDisplay` shows a QR code of the verification address with the device code. A phone camera opens
  the approval page with the code filled in and checked; the approver still taps **Approve sign-in**. The QR
  code draws dark on light in every theme; `--device-login-qr-color` and `--device-login-qr-background`
  override it. The default `instructions` message mentions the QR code, the new `qrCode` message names it for
  assistive technology, and the approval `warning` reads "Never approve a code or link sent by someone else."
- The device login start response adds `verification_uri_complete`: `Host.VerificationURL` with a `user_code`
  query parameter, as in RFC 8628. `DeviceLoginApproval` reads that parameter and formats and checks the code
  on mount, then removes it from the address in place, so a remount or reload does not fill it in again.
- `DeviceLoginApproval` shows "Signed in as {name}." and a **Use another account** button above the code.
  After a QR scan or a typed code, **Use another account** returns from sign-in with the code still filled in;
  after a refusal it returns with code entry empty.
- When the server refuses the approving session, `DeviceLoginApproval` clears the code, keeps the page, and
  shows "Your account or request changed. Check the code again." with focus on code entry. This covers a 401 on
  the code check or on **Approve sign-in**, and a request token from another session. A code from the QR
  address is not filled in again.
- When the server answers that device login is disabled, `DeviceLoginDisplay` offers no **Create a new code**
  and `DeviceLoginApproval` removes code entry and **Try again**: the answer is final.
- `@gomodedev/gomode/web/DeviceLoginMessages/fr`, `/de`, and `/es` export `deviceLoginMessages`, complete
  device login catalogs; `defaultDeviceLoginMessages` is the English one.
- Android voice ends when its last hands-free device goes, instead of moving to the phone's speaker: the Bluetooth
  voice device disconnects, or the glasses come off or disconnect, even for a moment. With both connected, losing
  one moves voice to the other. Voice stays on the phone when you picked a phone route in the audio picker.
  A car call whose car disconnects before voice connects ends too.
- Android voice counts hearing aids that use Android's hearing aid audio (ASHA) as a Bluetooth voice device: voice
  prefers them to the glasses' microphone and ends when they disconnect.
- The Android voice toolbar's audio picker offers worn glasses' microphone with an eyeglasses icon, before a call
  and during one. A pick holds until the next call ends, which returns voice to the automatic choice: the
  glasses unless a Bluetooth voice device is connected. When the routes do not fit beside the other controls,
  they collapse into one button that shows the selected route and opens a menu of all of them, so the toolbar
  no longer overflows.
- Voice gateways offer **MOSS-Live**, MOSI's full-duplex voice model `moss-live-1.1`, as the `moss-live`
  realtime choice. Set `MOSS_API_KEY`; without it, standalone gateways hide the choice. A copied
  `voice-choices.toml` adds the `[[realtime]]` entry with `provider = "moss"` to offer it.
- Voice gateways offer **GPT-Live**, OpenAI's full-duplex `gpt-live-1.2`, as the `gpt-live` realtime
  choice, and Google's `gemini-live-1` as `gemini-live-1`. GPT-Live decides when to speak; the gateway
  infers its speech start and end from its output audio, and reports its billed session time. Its tools run on a
  separately billed `gpt-6-luna` backend. It reads server context updates slowly: 13 KB delayed a reply by
  about 20 seconds. A copied `voice-choices.toml` adds the `[[realtime]]` entries to
  offer them.
- The `gemini-live` and `gemini-live-thinking` realtime choices are labeled **Gemini 4 Live** and **Gemini 4
  Live Thinking**, naming their model beside Gemini Live 1. Their ids, and saved selections, are unchanged.
- Voice instructions name the session language in English and apply it to both sides of the conversation:
  the last line reads "The user speaks Canadian French. Reply in Canadian French." for `fr-CA`, where it read
  "Speak in fr-CA.". This holds for every gateway model and for Android's on-device models, which name it as
  "French (Canada)". Host instructions are unchanged and still precede the language line. Realtime choices also
  pass the session language to the model's own reply language setting where genai supports one: MOSS-Live
  now replies in the session language, as `en` for `en-US`, instead of picking one; a language MOSS does not
  offer keeps its own choice. Gemini Live gets it as its voice's language and accent; its reply language
  follows the instruction line, as does OpenAI Realtime's.
- The `com.fghbuild.gomode/display` extension adds the optional `textSize`: the em size in pixels of the
  client's own glasses text. Android declares 24 on Halo, 20 on stock Even G2, and 30 on Faceclaw Even G2. A
  server that draws text into glasses images sizes it from `textSize` so it reads like the client's text.
- Android **Settings** shows a back arrow at the top while a service is active; it saves pending edits and returns
  like system Back. The screen title reads **Settings**, and its explanatory text is shorter.
- Android and web voice settings no longer show "Applies to recognition, speech, and replies." under **Voice
  language**. The `voiceLanguageHint` message is gone from the web catalogs; a host that passes it in
  `messages` removes it.
- Voice gateways serve `GET /api/voicegateway/v3/voice/info`, and standalone gateways also serve it under v2.
  Its optional `version` is the Go Mode module version the gateway runs: a release tag, a pseudo-version, or
  `(devel)`. Clients display it verbatim. Hosts that list gateway routes in their own middleware add this one
  beside `/voice/choices`.
- Android and web voice settings end the **Voice** section with **Voice gateway**: the gateway's URL and its
  version, such as `https://voice.example · v0.7.1`. The URL shows even when the gateway fails; a gateway
  without the info route shows the URL alone. The web catalogs add the `voiceGateway` message. On Android
  the line follows **Server tools**, as on web.
- Web `VoiceSettings` renders `tabAction`, such as the overlay's Close button, at the inline end of the
  **Voice** heading, at the panel's top right, instead of in the setup row.
- The Android **Glasses** screen drops the Auto-connect explanation and the Even G2 arm addresses, whose serial
  already names them. While a scan runs, a spinner shows beside **Devices** in place of "No Halo or Even G2 found."
- When voice starts, Android glasses keep the Go Mode logo up until the session listens. Before, the logo left
  after 1.5 s and the glasses went blank while voice connected. While it waits, a bright arc orbits the dimmed
  ring on glasses that draw images, and dots fill a line under the greeting on stock Even G2. With Android
  animations off, the logo stays still.
- When voice ends, Android glasses show the Go Mode logo for 0.8 s before it collapses; on stock Even G2 the
  name stays as long before it is erased. Before, the collapse started at once and the logo was barely visible.
- During voice, Android glasses keep a live phone notification in view: the newest ongoing navigation
  notification, or one Android 16 promotes as a Live Update, takes the top row of the voice screen with its
  title and text, updated as the app changes them, until it goes away or voice ends. The conversation fits
  the rows below it. It follows **Show notifications on glasses**; other notifications still wait for the end
  of voice.
- Android captures Go Mode's own notifications like any other app's: its service alerts show on glasses
  and `read_notifications` lists them. Block Go Mode under **Settings → Notifications** to skip them.
- During Android voice, phone notifications posted since the conversation began reach the model as a silent
  context update, as MCP resource updates do: the newest three clearable ones, framed as written by other apps.
  The model mentions them when the user asks, without a `read_notifications` call; it still reads before it
  dismisses. A voice gateway's activity log keeps them for 90 days, and **Settings → Notifications** now says
  the gateway logs the notifications voice sees.
- During voice, Android glasses show the conversation so far above one status line in the phone's words:
  **Listening…**, **Muted**, **Transcribing…**, **Thinking…**, **Calling tool: …**, or **Speaking…**, or the
  phone's reconnecting status while voice reconnects. New lines append at the bottom and the oldest leave at the
  top; before, the glasses showed only the newest question and its reply. With the transcript setting off, the
  status line shows alone. Tool content still replaces both, and a status change leaves a notice on the glasses up.
  Halo and Even G2 on Faceclaw firmware draw this screen as one image with an icon before the status: a
  microphone, a struck microphone while muted, subtitles, a head, a wrench, a speaker, or circling arrows while
  reconnecting. On Halo its rows fill the circle like Halo's text pages, so it shows as many lines. A status too
  long for its row, such as **Calling tool: …** on Halo, wraps onto a second row and the conversation gives up
  one row. Stock Even G2 keeps the text screen.
- While glasses are connected, Android voice no longer opens the transcript panel when a session starts; the
  glasses show the conversation. Tap the subtitles button to show the transcript on the phone.
- Halo and Even G2 on Faceclaw firmware show the phone's time as HH:MM on the voice screen, whatever format or
  language the phone uses: at the lower right on Even G2, and below the status line at the bottom of Halo's
  circle. It turns with each minute while the voice screen shows; a blank display stays blank.
- Saying "Hey Even" to Even G2 glasses starts Android voice, as a double tap does; it never ends voice or a car
  call. The glasses detect the wake word themselves and report it to Go Mode. On Faceclaw firmware Go Mode also
  holds the firmware's wake lease, so the wake word no longer opens the stock Even AI screen; on stock firmware
  that screen opens and Go Mode's page returns after it closes. The Android **Input events** screen lists
  **Wake word**. On a pair on Faceclaw firmware, the wake word started voice with Go Mode open or in the
  background and showed no Even AI screen; said during a call, it reached Go Mode not at all. If the glasses
  report nothing, turn the wake word on in the Even app.
- While a Bluetooth headset or a car is connected and the phone is locked or its screen is off, "Hey Even" or a
  double tap on Even G2 glasses with Go Mode in the background starts Android voice in a call, where the
  glasses used to say to open Go Mode or tap **Talk**. The phone wakes to Go Mode's call screen above the lock
  screen, replies play on the headset, and a hang-up on the headset or car, or the glasses' end gesture, ends
  it. On an unlocked phone in use, a call notification shows instead; tap it within 5 seconds to start voice.
  It needs neither **Dial from your car** nor the call redirection role. Without a Bluetooth device, the
  glasses still show their notice when voice cannot hear them. The notification channel that opens the call
  screen is renamed **Call screen**, from **Car calls**.
- On Faceclaw firmware, a double tap on Even G2 glasses that shows nothing starts or ends voice, as a double
  tap on Go Mode's page does, and the stock dashboard no longer opens. While Go Mode is linked, its page stays
  open with nothing drawn, so on a pair the double tap reached it directly. Should the glasses show no Go Mode
  page, the double tap brings it back; lifting the head then still opens the dashboard.
- Android voice picks its microphone by itself, and **Settings** drops **Use glasses microphone for voice**. A
  connected Bluetooth headset or speaker always wins: voice hears and speaks through it. Without one, voice
  hears worn glasses that have a microphone, and the phone otherwise. Even G2 glasses report that they are off
  a few seconds after they come off, even with their temples open. The voice panel's audio picker shows a
  glasses icon beside the phone, speaker, and Bluetooth routes during a call while worn glasses offer a
  microphone; picking it or a route overrides that choice until the call ends. While voice hears the glasses,
  replies and thinking music go silent, since their microphone has no echo cancellation; the rest of a reply
  speaks again once voice hears the phone. With gateway speech, the gateway still synthesizes and streams
  the muted replies, at the same cost as when they play. The transcript and the glasses still show the replies,
  and the connection chimes still play. A double tap with Go Mode in the background no longer asks to turn the
  setting on.
- Voice gateway v3 lets a client run tools without holding the reply. A `ToolDeclaration` takes two hints,
  both false by default. `readOnly` states that the tool does not change state, like MCP `readOnlyHint`.
  `async` asks that the call not hold the reply: the model may keep speaking and end its turn first, and the
  late `tool.result` starts a new reply. Gemini Live declares `async` tools `NON_BLOCKING`, and its other
  calls hold the reply. Gemini Live Thinking declares every tool `NON_BLOCKING`, so none of its calls holds
  the reply. MOSS-Live declares a tool with both hints `async_query`, an `async` tool with side effects
  `async_effect`, and a sync `readOnly` tool `read_only`. Other choices hold the reply for every call. When
  the model cancels a pending call, the gateway sends `tool.cancel` with the call's `id`; it drops a
  `tool.result` that still arrives for it. `interrupted` drops `source`: it means user speech, `turn.cancel`,
  or a model connection the gateway replaced, after a `tool.cancel` for each discarded call the client has not
  answered. When Gemini Live moves a session to a new connection without loss, pending `async` calls keep
  running, unless the model issued them together with a sync call, and their late `tool.result` reaches the
  new connection with no `tool.cancel`; after a lossy move, or for a sync call and the calls issued with it,
  the gateway sends `tool.cancel` as before. v3 is served at `/api/voicegateway/v3/voice/`. The SDKs add
  `@gomodedev/gomode/sdk/voicegateway/v3/*`, Kotlin `com.fghbuild.voicegateway.sdk.v3`, and Swift
  `VoiceGatewaySDKV3`.
- Voice gateway v3 runs each session, text or gateway media, on one control WebSocket. A browser takes
  a single-use ticket from `POST /api/voicegateway/v3/voice/session/ticket` with the `transport` and, on a
  standalone gateway, the service authorization, then opens `GET /api/voicegateway/v3/voice/session/browser`
  with the subprotocols `gomode.session.v3` and `gomode.ticket.<ticket>`. A native client opens
  `GET /api/voicegateway/v3/voice/session?transport=webrtc|text&choiceID=…` with the subprotocol
  `gomode.session.v3`; a standalone gateway takes its service authorization from the headers
  `Authorization: Bearer <token>`, `X-Service-Kind`, `X-Service-Instance`, and `X-Service-Origin`, and only
  the same service subject resumes its session. Android uses this route for every session. For gateway media,
  the gateway answers `session.setup` with `peer.plan`: the plan's `id`, `remote` `gateway`, and the ICE
  servers. The client adds its microphone track, offers once ICE gathering completes with `peer.offer`, and
  applies the gateway's `peer.answer`, which already requests the model's microphone rate as Opus
  `maxplaybackrate`. `session.ready` follows once the model is ready and media connects; the browser keeps its
  microphone off until then. When the gateway's end of the media fails, it sends a new `peer.plan`, and the
  client replaces its peer connection. The gateway holds any model message, such as a `tool.call`, until
  `session.ready`. These messages replace `POST /voice/rtc/offer`, the data channel, `rtc.offer`,
  `rtc.answer`, `SessionSetup.renegotiation`, and the diagnostics and close routes.
- A v3 control WebSocket survives a network change. `session.ready` carries a secret `resumeToken`. When the
  connection drops after it, the gateway keeps the session, its model connection, and its media peer for 30
  seconds. The client takes a new ticket, opens a new control WebSocket, and sends `session.resume` with the
  token and the count of gateway messages it received. The gateway answers `session.resumed` with a new token
  and the count of client messages it received, sends again the messages the client missed, and the client
  sends again the ones the gateway missed. The browser resumes a dropped control WebSocket, and moves to a new
  one on a network change, without restarting the conversation; when resume fails, it starts a new session as
  before. Android does the same, and moves to a new control WebSocket when its default network changes. Android
  keeps the microphone off until `session.ready`; when gateway media fails after it, Android waits 20 seconds
  for the gateway's new `peer.plan` before it starts a new session. A client's close with status 1000 or 1001 ends the session at once. The gateway closes with 1000
  when the session ends, and with 1001 when it shuts down, after which the browser starts a new session.
- Web voice ignores a transport it does not know in the gateway's choices, instead of rejecting the catalog.
- Voice gateways can stream a GPT-Live or gpt-realtime choice's audio straight between the client and OpenAI.
  Set `media = "provider"` on the `[[realtime]]` entry with `provider = "openai"` and a `gpt-live-*` or
  `gpt-realtime-*` conversation model; the gateway rejects it for other OpenAI models. The key stays in the gateway. The v3 choice then carries `media`
  `provider`, and v2 `/choices` omits it. The gateway answers `session.setup` with a `peer.plan` whose
  `remote` is `provider` and whose `dataChannels` lists the channels the client creates before its offer;
  the client adds its microphone, plays the remote audio, and offers once. The gateway posts the offer to
  OpenAI and returns its answer in `peer.answer`. OpenAI cannot renegotiate, so a failed provider peer
  ends the session. Web and Android open these choices and ignore a choice whose `media` they do not know.
- Voice gateways stream a Gemini Live Duplex choice's audio straight between the client and Google: the
  `gemini-live-duplex` realtime choice runs `gemini-live-duplex-1` with `media = "provider"`. A copied
  `voice-choices.toml` adds the `[[realtime]]` entry to offer it. The model takes speech only, no typed text.
  Google has no server control connection, so the client relays the provider's data channel through the
  control WebSocket: a `peer.plan` data channel with `relay: true` makes the client send each message it
  receives on a channel with that label, including the one Google opens itself, as `peer.data` with `label`,
  `data`, and `binary` for a binary message whose `data` is base64; it writes each `peer.data` from the
  gateway as text on its channel, holding those that arrive while no channel is open. `peer.data` counts in
  the resume sequence and may precede `session.ready`. When Google moves the media, the gateway sends a new
  `peer.plan` and the conversation continues on the client's new peer connection. The gateway's startup
  check of a provider-media choice no longer creates a provider session.
- Voice gateways can stream **Qwen-Audio-Live** audio, Alibaba's full-duplex `qwen-audio-3.1-live`, straight
  between the client and Alibaba. The `qwen-audio-live` entry of the default `voice-choices.toml` is commented
  out: copy the file and uncomment it, with `DASHSCOPE_API_KEY_INTL` set, or `DASHSCOPE_API_KEY_CN` set
  without `DASHSCOPE_API_KEY_US`, which is used first. Alibaba's US region does not serve the model. Alibaba
  bills the whole session, silence included; `sessionSeconds` reports it. The model may answer a
  `context.update`, and may ignore typed text, without an error. A client can answer a pending tool call on
  the provider's data channel, but cannot change the gateway's instructions or tools. The model may still obey
  a user who asks it to ignore its instructions, so do not rely on them to withhold anything.
- Voice gateways can stream **MOSS-Live** audio straight between the client and MOSI, over MOSI's TURN servers.
  Uncomment `media = "provider"` on the `moss-live` entry of a copied `voice-choices.toml`; the web and Android
  clients of this release support it. On Android it needs a network that lets UDP through: the app does not trust
  the certificate of MOSI's TURN over TLS. MOSI cuts its speech by what the client played, so the gateway passes it the
  `peer.playback` reports, and counts speech that the client muted as heard. The gateway's limit of 30 minutes per
  session ends it before MOSI's limit of 60 minutes per connection. When the account has too many
  concurrent MOSS connections, the session fails at once with an error that says so.
- The gateway closes a session once its provider ended it, or once a provider-media session lost its provider,
  after the error that says so. It stayed open until the client closed it.
- `peer.plan` carries what a provider's WebRTC endpoint requires. An ICE server may be a TURN server with
  `username` and `credential`; both are secret, serve that plan only, and never enter the gateway's logs.
  `relayOnly` restricts the client to TURN candidates. A data channel may set `negotiatedID`, which may be 0,
  `unordered` and `maxRetransmits`. A plan lists the provider's ICE servers instead of the gateway's
  `stunServers` when the provider has any.
- During provider media, web and Android send `peer.playback` every 100 ms while the control WebSocket is
  open: the receiver's five jitter buffer counters, its audio energy and duration, and whether output is
  audible. Reports stay outside the resume sequence: neither side counts them, and a resume replays none.
  The gateway derives `speech.started` and `speech.ended` from them. On `turn.cancel` during speech
  from a provider that cannot cancel, such as GPT-Live or Qwen-Audio-Live, it sends `peer.output` with `muted: true`, and unmuted
  once the audio goes quiet; the clients mute and unmute the remote audio accordingly. For gpt-realtime it
  cancels the reply at OpenAI instead, which drops the audio not yet played, and sends no `peer.output`. When
  the provider reports an interruption, `speech.ended` and one `interrupted` follow at once.
- Session usage carries `sessionSeconds`, the billed session time of providers that bill by time: GPT-Live,
  Gemini Live Duplex, MOSS-Live and Qwen-Audio-Live. Web and Android voice usage panels show it as
  **Session time** in minutes and seconds, such as `30:34`.
- `session.close` ends a v3 session with its final usage: the gateway ends the provider session, sends the last
  `session.usage`, then closes the control WebSocket with status 1000. A client keeps its peer connection and
  relays `peer.data` until then; one that closes the WebSocket itself loses the final usage. Web and Android
  voice stop the microphone and playback at once when a session ends, then wait up to 5 seconds for it.
- Web and Android voice speak gateway v3. They declare an MCP tool `readOnly` and `async` when its annotations
  set `readOnlyHint: true`; every other tool, including native and frontend tools, stays sync. Android gateway
  voice in **Discover on demand** adds `query_service_tool`, declared `readOnly` and `async`: it calls only an
  MCP tool whose annotations set `readOnlyHint: true` and refuses any other with an error that names
  `dispatch_service_tool`, which stays sync for every tool. `discover_service` adds `call_with` to each MCP
  tool, naming which of the two calls it. On `tool.cancel`, the client stops the named call and sends no
  result: an MCP call closes its HTTP response stream, which MCP's Streamable HTTP transport defines as
  cancellation, and a frontend tool sees its abort signal or `cancelGoModeVoiceTool`. `McpClient`'s
  `mcpClient.callTool` takes an optional `AbortSignal` as its fourth argument.
- `mcp.ToolSpec.Validate` checks a tool before a host advertises it: its schemas, as `ValidateToolSchema` does,
  and that a tool that is not read-only sets `DestructiveHint`. MCP reads a missing `destructiveHint` as `true`;
  requiring it keeps each tool's choice explicit. Call it for every tool at startup.
- `voicegateway.EmbeddedRoutes` yields each route `NewEmbeddedHandler` serves, with its `ServeMux` pattern and
  whether it authenticates its own ticket. A host that registers gateway routes one by one, to apply its own
  authentication or rate limits, iterates it instead of listing the routes and follows added and removed routes
  without an edit. `NewEmbeddedHandler` takes an `EmbeddedAuth` that
  binds browser tickets and native sessions to the host's authenticated identity and restores it on ticket
  redemption; single-user gateways and tests pass `voicegateway.SingleUser{}`.
- `@gomodedev/gomode/web/VoicePlaywright` exports `fakeBrowserSpeech`, `scriptTextGateway`, and
  `installFakeVoiceTransport` for host Playwright suites so hosts do not duplicate the v3 control WebSocket
  handshake.
- `voicegateway.TokenIssuer` (`NewScopedTokenIssuer`, `NewOAuthTokenIssuer`, `ParseScopedSigningKey`,
  `ValidateExternalOrigins`) mints and serves short-lived external voice gateway authorizations for hosts.
- `voicegateway.AdmissionServer` (`NewAdmissionServer`, `DefaultAdmissionConfig`, `SessionLifetime`,
  `UnboundLifetime`) wraps an embedded `voicegateway.Server` with per-user and global session caps, session
  start rate limits, session replacement, TTL, and host login-session revocation. It admits each control
  WebSocket as one session of its `SessionStart.Owner`.
- `@gomodedev/gomode/web/BrowserVoiceManifest` exports `fetchVoiceAuthorization` and `secureVoiceOrigin` so
  hosts validate external voice token responses and issuer origins consistently without leaking error bodies.
- Android keeps at most 3 server pages live: the shown page, the active server's, and the most recently shown.
  It keeps 1 on a low-RAM device or when Android reports low memory. Android's `TRIM_MEMORY_BACKGROUND`
  releases every page not shown; after `TRIM_MEMORY_UI_HIDDEN`, each hidden page is released about a minute
  after it was hidden, once Chromium has frozen it. A released server keeps its cookies, its sign-in, and its
  frontend tools: a frontend tool call rebuilds its page in the background, as does a call to a frozen hidden
  page, and runs once the page registers its tools. The server's MCP connection stays open unless the rebuilt
  page signs in to another account, sends a bearer, or changes its cookies. Opening a released server loads its page fresh, so its in-page state, such as scroll position or an
  unsaved form, is gone. Starting voice no longer reloads a released page. Settings no longer offers "Load page"
  for a released or never-loaded server; selecting the server loads its page.
- An MCP server can show a widget beside the glasses clock: up to 4 items, each a PNG icon and a short text such
  as a count. A host lists the resource `gomode://widget` (`application/json`) and serves
  `{"items": [{"icon": "data:image/png;base64,…", "text": "3"}]}`; it notifies `notifications/resources/updated`
  for that URI on each change, and stops listing it to withdraw the widget. `gomode.WidgetResourceURI` documents
  the contract and `gomode.Widget.Validate` its bounds: an icon is a PNG of at most 4096 bytes and 64 pixels a
  side, a text at most 8 code points on one line. Android draws the widget of the server the voice session talks
  to on Halo and Even G2 on Faceclaw firmware, left of the clock: each icon scaled to the clock's height in its
  own colours, then its text at the clock's size. Items the row cannot hold drop from the end; on Even G2 the
  widget takes only the room the status words leave. An empty, absent, or malformed widget shows nothing, and the
  model never sees it. On Halo the clock now sits right below the status row, where the circle is wider; the
  clock and the widget centre together there, which holds one short item, such as an icon and a count.
- The Android app targets Android 17 (API 37). On Android 17, Go Mode asks for **Nearby devices** access as
  soon as a service is saved, while Go Mode is open and unlocked and no car call runs; after a refusal it does
  not ask again. Android blocks a connection that leaves through Wi-Fi or Ethernet to the local network
  without it, unless a VPN such as a Tailscale subnet router carries that subnet; on a Pixel, a user who
  allowed Go Mode to connect to glasses got access with no prompt. A refusal shows nothing by itself. While
  access is off and the phone has a network, a page or voice settings load that got no response, from a host
  that resolves to a private, link-local, or IPv6 unique local address, has a `.local` name, or does not
  resolve within 2 seconds, adds the line "Allow Nearby devices to reach this service on your local
  network."; Go Mode resolves the host only after such a failure. A loopback, Tailscale (100.64.0.0/10), or
  public address, a service that answered, and a certificate or other non-network error get no such line; a
  LAN address that a VPN routes still gets it. A car call and the glasses' voice gesture follow the same rule
  while they load the service's page, and a voice gateway that fails to connect gets the line by its own
  host's address; a failure placing the call, selecting the service or reading its saved settings, at the
  microphone, or at the speech language never does. The shell's card then replaces the service's own error
  page. On the shell's card, each service card in **Settings**, and the voice panel's car call problem, the
  line opens the app's settings with **Allow Nearby devices** underlined, except above the lock screen, where
  it is plain text, as on the locked call screen; the glasses show "Voice is not ready; allow Nearby
  devices".
  Granting it reloads the services that failed.
  Android 13 to 16 behave as before.
- Android states a service failure as one short cause instead of the raw error: "Can't reach the service.",
  "The service answered with an error.", "This service does not work with this version of Go Mode.", "The
  service address is not valid.", "No network connection.", or "The service's certificate is not trusted.", and
  the page stopping, an account change, an outdated Android System WebView, or a service without voice. The
  shell's recovery card, each service card in **Settings**, and the **Voice** section use the same words. A
  collapsed **Details** control under the cause shows the raw error, such as the address, port, and timeout, and
  copies it. **Retry** shows only where a retry can succeed: not for a missing network, which Go Mode waits for,
  an incompatible service, an invalid address, a certificate problem, or an outdated WebView. The recovery card
  and the service card state the same failure: the page's when it failed, else the voice settings'. A page whose
  load failed hides behind the card, so WebView's "Webpage not available" page no longer shows. The card says
  "Voice is unavailable until the service reconnects." only for a failure that a retry or the network's return
  can clear, else "Voice is unavailable.". Until Go Mode has fetched the service's settings, the **Voice** section
  says its choices load once Go Mode reaches the service, or "Voice choices are unavailable." while the service's
  card states a failure that waiting cannot clear, and loads them from that fetch; a gateway catalog this version
  cannot use reads as incompatible. A service card states the cause on its status line in place of its
  readiness, and the page's spinner stops behind the recovery card once the card states a failure.
- With several services saved, each service card in Android **Settings** has a radio button that makes it the
  active service, also during a voice session. It replaces the **Active** label. The recovery card that replaces
  the voice bar on a failed service keeps the bar's **Next server** button.
- The Android app follows the phone's language, or its per-app language in Android settings, in English, French,
  German, and Spanish, with the web catalogs' wording. It words each failure as the action that failed, then its
  cause: "Could not open the service. The server is unreachable." The cause comes from the failure's type, HTTP
  status, server error code, and Retry-After, as on the web; a server's or gateway's own text shows only under
  **Details**. Voice reconnects show "Waiting for network…" while the phone is offline.
- Browser notifications close when their page becomes visible, and a hidden page shows none while another page of
  the same origin is visible, once the host calls `notifications.followPage()`. An alert carries a `body`, and
  selecting it runs its `open` callback, so a host can show the alert's subject.
- On Android, a service alert's title is the host's own, as in a browser. The server's name moved from the start
  of the title to the notification's header, beside the app name. Voice named the server twice; it names it once.
- Android words failures like `@gomodedev/gomode/web/Errors`. **Details** reads "CODE: message" for a server
  error, or "HTTP <status>" for a body outside the error model, then "Request ID: <id>" in the app's language,
  and "<exception class>: <message>" for an unexpected failure, which used to show nothing. A `Retry-After` wait
  reads "Try again in 2 minutes." instead of "Try again in 120 s.". A 413 reads "The request is too large for
  the server.", and a missing network "The phone is offline." instead of "Check your connection.". A voice
  gateway's HTTP error keeps the gateway's code, message, and request ID: "Voice connection failed. Sign in
  again." with **Details** "UNAUTHORIZED: …", where the internal text read "Voice authorization failed (HTTP
  401).". Recovering a conversation retries a 408, 429, or 5xx answer from the gateway or the host's voice token
  endpoint and stops on any other status. A token endpoint's 5xx used to end the call, and device speech used to
  retry a gateway's 401, 403, or 404. A `Retry-After` date in the past reads "Try again in 1 second.".

## Upgrading

- `notifications.notify` takes a `BrowserAlert`: replace `notify(id, title, tag, options)` with
  `notify(id, { title, body, tag, open }, options)`, with `null` for no `body` or `open`. It dismisses the
  notification shown under `id` even when it shows no new one. Call `notifications.followPage()` once per page and
  the function it returns on sign-out, in place of host code that dismisses notifications.
- Device login serves version 1 of its wire API at fixed paths: `devicelogin.StartPath`, `PollPath`,
  `LookupPath`, and `ApprovePath`, under `/api/devicelogin/v1/`. Register each with `"POST "` and the matching
  `Server` method in place of host-chosen paths, and exempt `PollPath`, not a host path, from response
  compression. The web components post to these paths: drop the `endpoints` option and prop.
- `DeviceLoginApproval` takes `account` (the signed-in account's name, shown as is),
  `onChangeAccount(userCode)`, `headers`, and `onAuthenticationRequired`, all required. Drop `verifyApprover`: the
  server alone guards the approving account. `headers` must name the session the page rendered, and `Host.Identify` must refuse a
  request from another session; the lookup's CSRF token binds the `Identify` subject. The component calls
  `onAuthenticationRequired` once for each refusal of the approving session: a 401 on lookup or approve, or
  `csrf_failed`. Re-read the identity in place and never reload the page. While still signed in, keep the
  approval mounted and pass the new account in `account` and the new session in `headers`; when signed out,
  show sign-in. The component reads `user_code` itself in place of `userCode` and must render inside the
  host's `@solidjs/router` router. Keep `user_code` through the sign-in redirect so it is in the address when
  the approval mounts; the component replaces the history entry to remove it, keeping other query
  parameters. `onChangeAccount` receives the code in code entry, or `null` when it is empty: put a non-null
  code in the sign-in return address as `user_code`. Remove the host's own account line and account button.
- `DeviceLoginMessages` drops `login` and `DeviceLoginFailureKind` drops `"login"`: a refused session uses
  `changed`. Delete `login` from host catalogs.
- `DeviceLoginRecoveryMessages` and the `recoveryMessages` prop merge into `DeviceLoginMessages` and `messages`,
  which add `account(name)` and `changeAccount`. Pass a `DeviceLoginMessages/<locale>` catalog in place of
  host translations.
- The web package depends on `uqr`. A Vite host that rewrites Go Mode module IDs to the
  `node_modules/@gomodedev/gomode` link resolves Go Mode's own imports from the package's real directory, so
  pnpm's isolated layout finds `uqr` without a direct host dependency.

- On first start, `oauthserver.NewServer` saves a version 5 OAuth state file as version 6; a downgrade to a
  release before v0.7.0 can no longer read it. When the save fails, the server logs `migrate oauth state` and
  serves the converted state. Android rewrites settings saved before v0.4.0 (`VOICE_MODE`,
  `ON_DEVICE_VOICE_ENGINE`, `VOICE_CHOICES`, and the former LFM model names) to the current keys on first start;
  a downgrade to a release before v0.4.0 can no longer read them. When the rewrite fails, Android logs it and
  reads the former settings as saved.
- Building Go Mode now requires Go 1.27.5 or later. Upgrade the Go toolchain on hosts that disable automatic toolchain downloads.
- Voice gateway v2 and v3 negotiate JSON on `GET /voice/info` and `GET /voice/choices` under their versioned
  prefixes, and on the ticket routes: v2 `POST /voice/text/ticket` and v3 `POST /voice/session/ticket`. Custom
  HTTP clients should send `Accept: application/json` or allow JSON with a wildcard. Send ticket bodies as
  JSON with `Content-Type: application/json`. Missing headers default to JSON. The gateway returns JSON errors
  with HTTP 406 for an unacceptable response type and 415 for an unsupported ticket body media type. On
  standalone gateways, the ticket body must first authenticate the service and match the request origin.
  Existing SDK defaults work with these routes.
- Android Go Mode requires each host to sign its page in with cookies, which `gomodeAuth`'s `authChanged`
  reports as a settled identity. A `bearerToken` still supplements it for MCP and voice requests, but a host
  that signs in with a bearer alone is not supported: Android may release a hidden server's page and rebuild
  it later, and only cookies sign the rebuilt page in. A host that switches accounts without changing its
  cookies must still send `authChanging`, or Android keeps the previous account's MCP session.
- The Even G2 SDK's `G2ArmLink` adds `setAudioNotifications(enabled)`, and `G2GattConnector` opens each link
  with the audio characteristic's notifications off. `G2Glasses` turns them on before each microphone start
  and off once nobody listens. A host's own `G2ArmLink` implements it: an arm without the audio
  characteristic ignores it.
- The Even G2 SDK's `G2ArmLink.audio` carries `G2AudioNotification`s, each packet's `value` with the
  `System.nanoTime()` of its delivery in `receivedNanos`, in place of bare packets. A host's own
  `G2ArmConnector` wraps each audio notification it reads. `G2Glasses` reads and decodes the microphone on
  its new `decoding` dispatcher, `Dispatchers.Default` unless the host names one, instead of its scope: on a
  main-thread scope, packets waited up to 414 ms. The log line that ends a microphone stream adds the gaps
  between packets longer than two packets, the longest one, and the longest wait from delivery to decoding.
- The Even G2 SDK's `G2GestureType` adds `WAKE_WORD`, which `G2Glasses.gestures` reports with a null source when
  the right arm reports the wake word, page or not. A host's exhaustive `when` over `G2GestureType` adds the
  branch. On Faceclaw firmware a session also holds g2flash's wake lease, which defers a double tap or head-up
  that wakes the glasses with no page open by 400 ms. The session claims a deferred double tap, reports it as a
  `DOUBLE_CLICK` with a null source, and brings its page back; a deferred head-up opens the stock dashboard
  400 ms late.
- Voice gateway v2 stays served beside v3 until two release tags contain v3, and not before 2026-12-22. A v2
  client keeps its behavior: its tools run as `sync`, and a cancelled call still arrives as `interrupted` with
  `source` `tool`, now once per cancelled call the client has not answered. When the gateway replaces its model
  connection mid-turn, a further `interrupted` with `source` `user` follows. To move a client to v3, switch the
  route prefix and the SDK import to v3, and open sessions on the control WebSocket; set `readOnly` on tools without side effects and
  `async` only on tools that tolerate cancellation and repeated calls; stop a call on `tool.cancel`; and stop
  reading `interrupted.source`.
- `voicegateway.NewEmbeddedHandler` and `EmbeddedRoutes` serve only voice gateway v3; every
  `/api/voicegateway/v2/` route of an embedded gateway answers 404. The standalone gateway,
  `voicegateway.NewHandler`, still serves v2 and v3. `voicegateway.Route` drops `Version`. Hosts that list
  gateway routes in their own middleware drop their v2 routes, or iterate `EmbeddedRoutes`. Clients of an
  embedded gateway that speak v2, such as Android APKs from v0.7.1 or earlier, fail voice until updated.
- `voicegateway.NewAdmissionServer(log, server, cfg, lifetime)` drops its `EmbeddedAuth` argument: each
  session belongs to its `SessionStart.Owner`. It panics on a nil server or a non-positive `AdmissionConfig`
  field, which it formerly replaced with the default; start from `DefaultAdmissionConfig`.
  `AdmissionConfig.OffersPerUserPerMinute` and `OffersGlobalPerMinute` become `StartsPerUserPerMinute` and
  `StartsGlobalPerMinute`. `AdmissionServer` no
  longer implements the v2 `MediaBridge`, `DiagnosticMediaBridge`, `STUNServerProvider`, or
  `TextSessionServer`, and `ErrLoginInactive`, `AdmissionLimitError`, and `AdmissionServer.HasOwner` are gone.
  `voicertc.Bridge` drops `SetOnSessionClosed` and `HasSession`, which only `AdmissionServer` called.
- Web and Android voice need a gateway that serves v3. Upgrade a separate voice gateway to this release
  before, or with, the hosts and apps that use it: a gateway from v0.7.1 or earlier serves only v2, and voice
  fails to connect to it.
- The v3 `/voice/text/ticket` and `/voice/text/browser` routes are gone, and v3 `VoiceTextTicketReq` and
  `VoiceTextTicketResp` became `VoiceSessionTicketReq`, which adds the required `transport`, and
  `VoiceSessionTicketResp`. Browser clients use the control WebSocket routes. Hosts that list gateway routes in
  their own middleware add `/api/voicegateway/v3/voice/session/browser` and `/session/ticket`, and pass
  WebSocket upgrades on the first. `voicegateway.EmbeddedRoutes` lists them.
- `voicegateway.NewHandler(log, issuers, server)` and `voicegateway.NewEmbeddedHandler(log, server, auth)` take one
  `voicegateway.Server` in place of the media bridge, session server, and text session server; pass the
  `voicertc.Bridge` (and an `EmbeddedAuth`, or `voicegateway.SingleUser{}`, for embedded handlers). `Server.VoiceChoices` is the v3 `/voice/choices` response as is: the handler no longer
  merges per-transport catalogs or invents a "Default" choice. `MediaBridgeProvider`, `SessionServer`,
  `ChoiceMediaBridge`, `ChoiceTextSessionServer`, and `VoiceChoiceProvider` are gone. `NewHandler`'s v2 routes
  use the v2 method sets the server also implements. `MediaBridge` holds `HandleChoiceOffer` and `Close`, and
  `TextSessionServer` holds `ServeTextChoice`; without one, its routes reply 503. Without
  `DiagnosticMediaBridge`, the diagnostics route replies 200 with the structured "voice bridge unavailable"
  diagnostics. Without `STUNServerProvider`, v2 `/voice/choices` lists no STUN servers. `voicertc.Bridge` drops
  `HandleOffer` and `ServeTextSession`; call `HandleChoiceOffer` or `ServeTextChoice` with an empty choice ID.
- v3 drops `POST /voice/rtc/offer`, `POST /voice/rtc/{sessionID}/diagnostics`, `POST /voice/rtc/{sessionID}`,
  `GET /voice/text`, the WebRTC data channel, `rtc.offer`, `rtc.answer`, `SessionSetup.renegotiation`, and the
  `VoiceRTCOfferReq`, `VoiceRTCAnswerResp`, and diagnostics types; v2 keeps them. v3 `/voice/choices` drops
  `stunServers`; WebRTC clients take their ICE servers from `peer.plan`. v2 `/voice/choices` still lists them
  when the server implements the new `voicegateway.STUNServerProvider`, as `voicertc.Bridge` does. Native clients open
  `GET /api/voicegateway/v3/voice/session`. Hosts that list gateway routes in their own middleware add it,
  pass WebSocket upgrades on it, and drop the removed v3 routes; `voicegateway.EmbeddedRoutes` lists it.
- `voicegateway.ModelConfig.NewProvider` takes no genai options: a Go host that passes some constructs the
  provider with genai instead.
- Go hosts that implement `voicegateway.Server` import
  `voicegateway/api/v3` instead of `voicegateway/api/v2`. The handler binds each route's version to the
  session's context; a host bridge reads it with `api.ProtocolVersionFromContext`. Hosts that list gateway
  routes in their own middleware add the `/api/voicegateway/v3/voice/` routes beside the v2 ones.
- Voice gateway activity logs record each message as sent on the wire, with the session's version in
  `protocol`: `v3` sessions log `v3` records beside the `v2` records of v2 sessions.

- `mcp.ToolAnnotations.DestructiveHint` and `OpenWorldHint` are `*bool`. MCP treats an absent hint as true, and
  tools/list dropped a false value, so a tool that set them false still read as destructive and open-world. A
  host writes `new(false)` where it wrote `false` and `new(true)` where it wrote `true`; an unset hint stays absent.
- `mcp.Registry.Tools` takes the request metadata: `Tools(ctx context.Context, meta *mcp.RequestMeta)`.
  tools/list passes the request's `_meta`, so a host can list a tool only for the client capabilities the
  request declares, such as glasses through `mcp.ClientDisplay`. Add the parameter to each registry.

- Even G2 glasses on Faceclaw firmware play the voice connection and disconnection chimes on their buzzer,
  and the phone stays silent: two rising notes when voice starts listening, two falling notes when it ends. The Even G2
  SDK adds `G2Connection.play(tones)` and `G2Tone`; stock firmware drops the sounds.
- Android and the browser split each voice chime: the first note plays as soon as a start or hang-up arrives,
  such as a glasses gesture, a car dial, or the hang-up button, and the second once voice is listening or has
  fully ended, so the pause between them varies. Voice has fully ended once Telecom ended the call on Android,
  and once the browser closed its control WebSocket. A hang-up while voice is still starting now chimes too.
- With speech **Off**, Android still plays the voice connection and disconnection chimes; it plays no speech
  or thinking music. Before, it played no chimes either.
- The Even G2 SDK's `G2Glasses.connect()` returns the session's `G2Connection`, which owns that session's
  `state`, `play(tones)`, and `close()`. They replace `G2Glasses.state`, `G2Glasses.play()`, and
  `G2Glasses.disconnect()`; `G2State.Idle` is gone. A connection keeps its own state: a later `connect()`
  or `close()` ends it with `G2CloseCause.Stopped`, and closing a replaced connection leaves the newer
  session running. Before, `disconnect()` stopped whichever session ran. Keep the connection that `connect()`
  returns, read its `state`, and play and close through it.

- The voice gateway no longer sends a model provider's API key when a redirect leaves the scheme, host, or port
  of the request. If a model's `server` is an `http://` URL that redirects to `https://`, set the `https://` URL.

- Browser voice words every problem in the host's catalog: what failed, then its cause from the failure's
  type, HTTP status, server error code, or `Retry-After` wait, such as "Could not load voice choices. Check
  your connection." A voice gateway's own error text, a server's error code and message, and a local
  exception's text show under a collapsed **Details**. Make these changes:
  - Drop `setupFailed` from `BrowserVoiceShell` and `failureMessage` from `fetchVoiceAuthorization`. The
    `setupFailed` and `authorizationFailed` messages in `VoiceMessages` replace them, and the cause follows
    them. A host that overrides those keys replaces the action sentence, which must state only the action:
    "Unable to authorize voice. Try again." would read "Unable to authorize voice. Try again. Check your
    connection." Drop the override or reword it, such as "Could not authorize voice."
  - `VoiceMessages` adds the shared causes (`errorNetwork`, `errorRateLimitedFor`, and the other `error*` keys)
    and one sentence per voice problem, such as `choicesFailed` and `gatewayReported`; `connectionFailed`,
    `reasoningSaveFailed`, and `usageSaveFailed` end with a period. A host whose own catalog spreads Go Mode's
    `@gomodedev/gomode/web/VoiceMessages/fr`, `/de`, or `/es` gets them; a host with its own translations adds
    them.
  - `@gomodedev/gomode/web/ErrorMessages` exports the English `defaultErrorMessages`, and `/web/ErrorMessages/fr`,
    `/de`, and `/es` export `errorMessages`; like the voice catalogs, they load without the voice runtime.
    `@gomodedev/gomode/web/Errors` exports the error model below. `McpHttpError` is gone: an MCP HTTP failure is
    a `ResponseError`, which keeps `status`, `code`, `details`, `retryAfter`, and `requestId`.

- Browser voice words each connection step in the host's catalog, also without a `messages` prop, and shows the
  step browser speech is in: "Setting up browser speech…" no longer reads "Setting up WebRTC…". A voice
  gateway's own startup text, such as which models it loads, shows under "Waiting for server…". The reconnect
  line no longer names its trigger, such as an ICE state; offline, it reads "Waiting for network…" from the new
  `waitingForNetwork` message. `VoiceState.connectStatus` is a `VoiceConnectStatus`, a catalog `key` with the
  gateway's `detail`, and `connectPhase` is gone. A host whose catalog spreads Go Mode's gets the message; a host
  with its own translations adds it.

- `@gomodedev/gomode/web/Errors` is the one error model for Go Mode and its hosts. It recognizes any apisdkgen
  `APIError` by its fields, so a host's SDK errors classify without an adapter, and it words every failure
  "<Action>. <Cause>." with collapsed technical details: the server's code and message and the request ID, the
  HTTP status of a body that is not the error model, or a remote's text. An unexpected local Error shows
  "Name: message" under the collapsed details, so a secret in a library's message becomes visible there. A 429
  reads "Too many requests. Try again in 2 minutes." in the catalog's language, a lost connection while the
  browser is offline reads "The browser is offline.", and a 413 reads "The request is too large for the
  server." Browser voice discovery, voice authorization, the voice gateway, and MCP keep the server's code,
  message, and request ID in the details at every status. To adopt it in a host:
  - `describeError(error, classify)` takes an `ErrorClassifier` for the host's own Error classes, or `null`. A
    classifier returns `describeStatement(sentence, detail)` for a cause the host already worded, such as a
    translated client-side check, `describeCause(cause, detail)` for a generic one, or `null`.
  - `errorMessage(action, description, messages, codeCause)` returns `{ text, details }`. `action` is the
    translated action sentence, such as "Could not save.". `codeCause` returns the host's sentence for a
    server error code, reading its `details` and `retryAfterSeconds`, or `null` to fall back to the generic
    cause of the HTTP status.
  - Throw `CauseError` for a cause already worded for users; its message becomes the cause, with no classifier.
  - Send requests through `fetchServer(input, init)`, also as a generated client's `fetchFn`. It rejects with
    `NetworkRequestError` when the connection fails, at request time or while the body streams, so a lost
    connection reads as one rather than as an unexpected `TypeError`. `NetworkRequestError` moved from
    `/web/NetworkChanges` to `/web/Errors`.
  - For a route outside a generated client, throw `await responseError(response)`. Its `ResponseError` reads the
    error model, `Retry-After`, and `X-Request-ID` like an SDK call, and drops any other body. `isAPIError(error)`
    recognizes it and any SDK's `APIError`; use it where the host checks `instanceof APIError`.
  - Create each generated client with `validatedClient(createApiClient, fetchServer)`. Since apisdkgen v0.5.3 a
    client rejects a successful answer that fails its validation with a plain `TypeError`; through
    `validatedClient` it reads "The server sent an unexpected answer." instead of an unexpected error. The
    scopes that the client's methods return, such as `org(id)` and `ws(id)`, are validated too: delete any
    hand-written re-wrapping of them, such as `{ ...validatedClient(...), org: (id) => validatedClient(...) }`.
    A live-update stream's `onError` receives an `InvalidResponseError` for an event that fails validation or
    is not JSON, and an exception that the host's own handler throws unchanged; open streams through the
    validated client and drop any classification of their errors by type.
  - Node code, such as Playwright tests and fixtures, imports `/web/Errors` and `/web/ErrorMessages` from the
    package as compiled modules: their `node` export condition points to `web/dist`, while browsers and
    `--conditions=browser` test runners keep the source. Replace a helper's `TypeError` and `SyntaxError`
    branches with `validatedClient(createApiClient, fetchFn)` and `instanceof InvalidResponseError`.
  - `retryAfterSeconds(value)` reads a `Retry-After` value as whole seconds, at least 1, and
    `formatWait(seconds, locale)` words a wait in its largest whole unit.
  - Show `details` collapsed under `text` with `<ErrorDetails details={message.details} messages={catalog} />`
    from `@gomodedev/gomode/web/ErrorDetails`, which labels it with the catalog's `errorDetails`, cuts it at 2000
    characters, and renders nothing without details. It takes the full width of a wrapping flex row; its label is
    24 px tall on every pointer. Restyle it through `--error-details-color`, `--error-details-font-size`,
    `--error-details-focus`, and the `--error-details-text-*` properties `color`, `font-size`, `background`,
    `border`, `radius`, `padding`, and `max-height`; they default to Go Mode's `--color-*` tokens. Delete a host's
    own copy of the disclosure.
  - Spread `defaultErrorMessages` or `/web/ErrorMessages/fr`, `/de`, or `/es` for the generic causes;
    `errorLocale` sets the language of the wait.
- `DeviceLoginDisplay` and `DeviceLoginApproval` word a throttled wait in its largest unit: "Wait 10 minutes"
  instead of "Wait 600 seconds". `DeviceLoginMessages` adds `locale`, the catalog's language tag, and
  `throttled` and `approvalThrottled` take the worded wait, such as "10 minutes", or `null` without one. A host
  that spreads Go Mode's `DeviceLoginMessages/fr`, `/de`, or `/es` gets them; a host with its own catalog adds
  `locale` and rewords both functions.

## Fixes

- On Android 17, voice with the phone's speech recognition no longer sometimes restarts its connection while it
  starts, which added about a second. Registering the call made the network look new to Go Mode.
- MCP `tools/call` responses no longer drop sibling fields from `content[0].text` when a multi-field structured
  output includes a `"result"`, `"error"`, or `"content"` string field: only single-field text wrappers
  (`TextOutput`, `ErrorOutput`, `{"content": "..."}`) and `{"title": "...", "content": "..."}` unwrap to plain
  text, while multi-field objects serialize as full JSON so MCP clients that ignore `structuredContent` still
  receive every field.
- During voice, the clock on Android glasses no longer stays a minute behind when the minute turns while an
  image is being sent.
- An Android service whose notification or context stream fails now shows the cause beside **Reconnecting** in
  Settings and tells it to the voice model, and returns to **Ready** once the service answers again. A service
  with nothing to read stayed **Reconnecting** until Go Mode restarted.
- Open browser voice settings leave the host half the viewport: they scroll from 4rem short of half its height
  instead of from 55% of it below the toolbar, which left a laptop-height host, such as 1280×800, a strip of its
  page above the panel.
- The Android service editor rejects an address whose port is outside 1 to 65535, such as
  `http://10.0.2.2:99999`, which crashed Go Mode once the service became active. Its error reads "Enter a valid
  http:// or https:// address." Such an address that an earlier build saved no longer crashes Go Mode at launch:
  its service states "The service address is not valid." without loading its page, and Settings keeps the address
  to edit or delete.
- An Android car call to Go Mode on a locked phone no longer crashes the app when the screen sleeps. Retitling
  the call notification no longer asks Android to grant the microphone again. When Android refuses it, the call
  screen asks again each time it resumes, and a voice session that Android still refuses ends with "Android
  refused the microphone while Go Mode was not on screen"; a car call shows "Microphone unavailable."
- An Android car call to Go Mode starts on a phone showing its screensaver, such as one charging in the car.
  A full-screen call notification on the new **Car calls** channel opens the call screen over the lock screen
  and screensaver; Go Mode now declares `USE_FULL_SCREEN_INTENT`. A call screen that does not start within
  5 s ends the call, where the car stayed connected to silence for 10 s.
- An Android car call to Go Mode no longer stays hidden behind an empty phone app screen. When the phone app was
  not running, it could open its own call screen after Go Mode's, for the dial that Go Mode had already taken
  over. Go Mode now returns to the front once, within 8 s of the dial, unless the user left it or a phone call
  rings. It also returns, and turns the display on, when the phone app covered it before the display was on.
  Android can block the return when Go Mode was already open: it allows it only within 10 s after Go Mode's
  screen was created, and not after the user went home since. Tap the call's notification then.
- An Android car call connects faster and stays on the car's audio. Go Mode registers its call right after it answers
  Telecom, before the call screen opens, so Bluetooth accepts the car's call audio: Bluetooth refused it, the
  car could report a failed Bluetooth connection, and Android's audio blocked for up to 3.5 s. On a Pixel 11 Pro,
  voice was ready about 2 s after a warm dial, from 4-6 s. The start and connected chimes wait, at most 5 s,
  until Android routes the call's audio, so they no longer play from the phone while it moves to the car. A car
  audio teardown during startup no longer ends the call as a hang-up.
- An Android car call starts sooner. Go Mode loads the service page while Telecom accepts the call, instead of
  after it. It sends its MCP `server/discover` and `tools/list` requests together, then its voice choices and
  voice token requests together. Voice setup reuses the service manifest that the page's startup already
  fetched. On a Pixel 11 Pro on Wi-Fi, a cold dial connected 1.7 s after Telecom answered, from 2.4 s. It
  makes 3 fewer sequential requests, which should save more on a cellular connection.
- An Alibaba realtime choice accepts `DASHSCOPE_API_KEY_INTL`, `DASHSCOPE_API_KEY_US` or
  `DASHSCOPE_API_KEY_CN`, as other Alibaba choices do. It required `DASHSCOPE_API_KEY`.
- Android car dialing can start voice from a cold process without loading WebView before answering Telecom.
  After the replacement call starts, saving a server selection uses the voice startup deadline.
- On Android, signing out or switching accounts on one server's page now also signs out every saved server on
  the same host, whatever its port. Cookies ignore the port, so those servers already shared the account, but
  only servers with the same port noticed the change.
- On Android, a server page's first sign-in connects its MCP session once. It connected twice, and the first
  connection was dropped, which delayed the server's tools.
- OpenAI Realtime voice lists no longer mark `alloy` as the default voice. Like Gemini Live, they leave the
  default to the provider, so Android's voice setting shows **Provider default**.
- Even G2 glasses stop sending microphone audio to the phone between voice sessions. Their left arm kept
  streaming 20 packets a second after the microphone's off, across sessions, which kept the radio busy; Go
  Mode now turns the arms' audio notifications on only while voice listens.
- Android voice starts about 5 s sooner with several saved servers. Startup waited for each server page to
  publish its context, and a page hidden for a minute never did, since Android's WebView freezes it. Startup now
  waits only for pages on screen; a hidden page publishes its context when it next runs.
- Even G2 glasses that show "Setup your glasses using the Even Realities app" show Go Mode. Each connection
  now ends the glasses' setup tutorial, as the Even Realities app does; before, the glasses ignored Go Mode's
  page while it ran, and Go Mode reconnected over and over.
- The Android **Glasses** screen offers **Retry now** beside glasses that wait to reconnect, and a scan's row
  for them reads **Retry**. Before, the row's **Connect** stayed disabled and the wait lasted up to a minute.
- Even G2 glasses connected right after a disconnection keep their connection. The previous connection's
  teardown ended the new session, so the glasses stopped showing anything while Go Mode still reported them
  connected.
- Android plays the voice connection chime once Telecom has the call active. It played as the call became
  active, while Android switched the audio mode and route, and was often not heard.
- Voice on a native llama.cpp realtime backend connects when the client asks for reasoning output. Setup failed
  with `unsupported llama.cpp realtime option genai.ReasoningOutput`; the session now connects without reasoning,
  which that backend does not produce. OpenAI Realtime had the same failure. genai is pinned past v0.12.1 for
  the fix.
- Android voice that runs speech on the phone and the language model on the voice gateway reacts at once when
  the gateway closes the session. A restart close (1001, 1011–1014) reconnects the call; another close ends it.
  Until then, Android noticed only on its next send or after a missed 30-second ping.
- Android **Declare all** keeps the `switch_server` handoff when the model switches to a server that is still
  loading. The handoff now waits for the first model session that declares the server's tools; before, the
  interim session without them consumed it, and the session that followed started without context.
- Android **Declare all** tells the wearer when a server that the model switches to does not become ready. The
  interim model session hears that the server is still loading. After 15 seconds, the phone and the glasses list
  **<server> is not ready. Voice continues without its tools.**, and the current model session hears the
  handoff once. Before, the wearer heard nothing and the handoff never reached a session.
- The GitHub and OpenAI IP ranges of `allow_origins` refresh every 24 hours while the server runs. They loaded only at
  startup, so a server rejected ranges published after it started. A failed download, including one that returns HTTP
  403, keeps the previous ranges and is retried after 1 minute, then at growing intervals up to 1 hour.
- The server starts without waiting for these downloads. It uses the cached ranges whatever their age; without a cache,
  it rejects these origins until the first download completes, usually within seconds.
- A voice gateway request to a model provider fails at once when the provider's `Retry-After` exceeds the
  60-second retry budget or the request deadline. It slept first, then failed.
- An Android voice call opens its microphone and speaker again when Android could not start them or stopped them,
  such as when its audio server restarts. The call stayed connected, but heard nothing. It shows its reconnecting
  status meanwhile, and ends with "Microphone capture failed." or "Voice playback failed." when they keep failing.

## Documentation updates

- In `docs.gomode.dev/guide/host.md`, where it describes sign-in, say to give each Go Mode server its own
  hostname: Android Go Mode servers on one host share cookies whatever their port, so signing out of one signs
  out the others.
- In `docs.gomode.dev/guide/host.md`, **Add tools and voice**: set `annotations.readOnlyHint` on a tool that
  changes nothing. Gateway voice then calls it in the background: the model may keep speaking, and a call it
  cancels closes its MCP request. Android **Declare all** declares such a tool `readOnly` and `async`;
  **Discover on demand** calls it through `query_service_tool`, and `discover_service` lists it with
  `call_with` set to `query_service_tool`. Other tools, and every tool of an on-device model, hold the reply.
- In `docs.gomode.dev/guide/android.md`, where it describes Even G2 gestures, add that "Hey Even" starts voice and
  never ends it, that stock firmware briefly shows its Even AI screen, and that the wake word may need turning
  on in the Even app, and that on Faceclaw firmware a double tap on blank glasses toggles voice. A pair on
  Faceclaw firmware confirmed all but the stock Even AI screen; hold that sentence until a pair on stock
  firmware shows it.
- In `docs.gomode.dev/guide/android.md`, where it describes Even G2 gestures, add that while a Bluetooth headset
  or car is connected and Go Mode is in the background, "Hey Even" or a double tap starts voice in a call: on a
  locked phone or one whose screen is off, the call screen opens above the lock screen and replies play on the
  headset; on an unlocked phone in use, tap the call notification. Without a headset, voice in the background
  hears the glasses and needs gateway recognition.
- In `docs.gomode.dev/guide/android.md`, remove **Use glasses microphone for voice** and say that voice uses a
  connected Bluetooth headset first, then worn glasses with a microphone, then the phone; that Even G2 glasses
  count as taken off a few seconds after removal, even with their temples open; that the glasses
  icon in the voice panel's audio picker picks them during a call, for that call; that replies show without
  speaking while voice hears the glasses; and that voice ends once the Bluetooth device has disconnected and
  the glasses are off or disconnected, unless you picked a phone route.
- In `docs.gomode.dev/guide/voice.md`, **Discovery**: change the route to `GET /api/voicegateway/v3/voice/choices`.
- In `docs.gomode.dev/guide/voice.md`, **External gateway authentication**: change the ticket route to
  `POST /api/voicegateway/v3/voice/session/ticket` with the session's `transport`, and state that
  `/api/voicegateway/v3/voice/session/browser` takes the `gomode.session.v3` subprotocol and carries every
  session, with gateway media negotiated by `peer.plan`, `peer.offer`, and `peer.answer`, and that a dropped
  connection resumes with `session.resume` within 30 seconds. Add that native clients open
  `GET /api/voicegateway/v3/voice/session?transport=…&choiceID=…` with the `gomode.session.v3` subprotocol and
  the service authorization in `Authorization`, `X-Service-Kind`, `X-Service-Instance`, and `X-Service-Origin`.
- In `docs.gomode.dev/guide/voice.md`, add **Tool calls** after **Audio and text modes**: a `ToolDeclaration`
  takes two hints, both false by default. `readOnly` states that the tool does not change state. `async` asks
  that the call not hold the reply: the model may keep speaking and end its turn, and the late `tool.result`
  starts a new reply. Set `async` only on a tool that tolerates cancellation and repeated calls. Gemini Live
  honors `async`; Gemini Live Thinking never holds the reply, whatever `async` is; MOSS-Live honors `async`;
  other choices hold the reply for every call. On `tool.cancel`, the client stops the named call; the gateway
  drops a result that still arrives. `interrupted` reports user speech, `turn.cancel`, or a model connection
  the gateway replaced; pending calls continue unless `tool.cancel` names them. When Gemini Live replaces its
  connection without loss, pending `async` calls keep running, unless the model issued them together with a
  sync call, and their results reach the new connection.
- In `docs.gomode.dev/guide/voice.md`, add **Upgrade to** the first release tag that contains v3, beside
  **Upgrade to v0.7.0**: hosts that embed the gateway serve only v3; the standalone gateway serves v2 until two
  release tags contain v3, and not before 2026-12-22. To move
  a client, switch the route prefix to `/api/voicegateway/v3/voice/` and the SDK import to v3, open sessions
  on the control WebSocket with the `gomode.session.v3` subprotocol; handle `tool.cancel`; and stop reading
  `interrupted.source`, which v3 removes.
- In `docs.gomode.dev/guide/voice.md`, change the closing line to the generated v3 API reference.
- In `docs.gomode.dev/guide/voice.md`, under the configuration of realtime choices, document `media = "provider"`
  for `gpt-live-*`, `gpt-realtime-*`, `gemini-live-duplex-*`, `qwen-audio-3.1-live` and `moss-live-*` choices:
  audio flows between the client and the provider, the key stays in the gateway, clients report playback with
  `peer.playback`, and the usage shows the billed
  session time, or tokens for `gpt-realtime-*`. A client ends a session with `session.close` and relays
  `peer.data` until the gateway closes the WebSocket, or the last usage is lost. Qwen-Audio-Live may answer context updates and ignore typed
  text. Gemini Live Duplex takes speech only, and its clients relay Google's data channel with
  `peer.data`. MOSS-Live runs over MOSI's TURN servers, and its clients relay MOSI's three data channels the
  same way; the Android app needs a network that lets UDP through.
- In `docs.gomode.dev/guide/voice.md`, **Audio and text modes**, in the paragraph on common voice instructions:
  the instructions end with the session language named in English, as the user's language and the reply
  language, after the MCP server instructions. Realtime models that have their own language settings also
  receive it: MOSS-Live as its reply language when MOSS offers that language, Gemini Live as its voice's
  language and accent and its input transcription hint.
- [Host guide](https://docs.gomode.dev/guide/host): add a "Widget beside the glasses clock" section next to
  "Alerts". A host lists `gomode://widget` (`application/json`) in `resources/list` and serves
  `{"items": [{"icon": "data:image/png;base64,…", "text": "3"}]}`: up to 4 items, each a PNG icon of at most
  4096 bytes and 64 pixels a side in standard padded base64, and a text of at most 8 code points on one line.
  It sends `notifications/resources/updated` for the URI on each change, and stops listing the URI to withdraw
  the widget. The model never sees it. Link to
  [`gomode.WidgetResourceURI`](https://pkg.go.dev/github.com/gomodedev/gomode#WidgetResourceURI) for the
  contract and `gomode.Widget.Validate` for the bounds.
- In `docs.gomode.dev/guide/android.md`, where it lists the permissions Go Mode asks for, add that on Android 17
  it asks once for Nearby devices access after the first service is saved, that a service on the phone's
  Wi-Fi or Ethernet network needs it unless a VPN routes that network, and that a failure to reach a local
  network address while it is off says so, with a link to the app's settings.
- In `docs.gomode.dev/guide/android.md`, where it describes Settings and service failures, add that each service
  card's radio button selects the active service, that a failure shows a short cause with its raw error under
  **Details**, and that Retry shows only where a retry can succeed.
- In `docs.gomode.dev/guide/android.md`, where it describes **Dial from your car**, add that the phone app can
  cover a call that Go Mode answers, when Go Mode was already open and the phone app was not running. Voice
  goes on; tap the call's notification to return to Go Mode.
