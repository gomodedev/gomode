# Pending Go Mode release notes

## Features

- The `com.fghbuild.gomode/display` extension adds the optional `textSize`: the em size in pixels of the
  client's own glasses text. Android declares 24 on Halo, 20 on stock Even G2, and 30 on Faceclaw Even G2. A
  server that draws text into glasses images sizes it from `textSize` so it reads like the client's text.
- Android **Settings** shows a back arrow at the top while a service is active; it saves pending edits and returns
  like system Back. The screen title reads **Settings**, and its explanatory text is shorter.
- Android and web voice settings no longer show "Applies to recognition, speech, and replies." under **Voice
  language**. The `voiceLanguageHint` message is gone from the web catalogs; a host that passes it in
  `messages` removes it.
- Voice gateway v2 serves `GET /api/voicegateway/v2/voice/info` on standalone and embedded gateways. Its
  optional `version` is the Go Mode module version the gateway runs: a release tag, a pseudo-version, or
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
  **Wake word**. Nobody has tried it on a pair yet: if the glasses report nothing, turn the wake word on in the
  Even app.
- On Faceclaw firmware, a double tap on Even G2 glasses that shows no Go Mode page, such as with the display
  asleep, brings Go Mode's page back and starts or ends voice, as a double tap on the page does. The stock
  dashboard no longer opens on that double tap; lifting the head still opens it. Nobody has tried it on a pair
  yet.
- Android voice picks its microphone by itself, and **Settings** drops **Use glasses microphone for voice**. A
  connected Bluetooth headset or speaker always wins: voice hears and speaks through it. Without one, voice
  hears worn glasses that have a microphone, and the phone otherwise. The voice panel's audio picker shows a
  glasses icon beside the phone, speaker, and Bluetooth routes during a call while worn glasses offer a
  microphone; picking it or a route overrides that choice until the call ends. While voice hears the glasses,
  replies and thinking music go silent, since their microphone has no echo cancellation; the rest of a reply
  speaks again once voice hears the phone. With gateway speech, the gateway still synthesizes and streams
  the muted replies, at the same cost as when they play. The transcript and the glasses still show the replies,
  and the connection chimes still play. A double tap with Go Mode in the background no longer asks to turn the
  setting on.

## Upgrading

- The Even G2 SDK's `G2GestureType` adds `WAKE_WORD`, which `G2Glasses.gestures` reports with a null source when
  the right arm reports the wake word, page or not. A host's exhaustive `when` over `G2GestureType` adds the
  branch. On Faceclaw firmware a session also holds g2flash's wake lease, which defers a double tap or head-up
  that wakes the glasses with no page open by 400 ms. The session claims a deferred double tap, reports it as a
  `DOUBLE_CLICK` with a null source, and brings its page back; a deferred head-up opens the stock dashboard
  400 ms late.

- `mcp.Registry.Tools` takes the request metadata: `Tools(ctx context.Context, meta *mcp.RequestMeta)`.
  tools/list passes the request's `_meta`, so a host can list a tool only for the client capabilities the
  request declares, such as glasses through `mcp.ClientDisplay`. Add the parameter to each registry.

- Even G2 glasses on Faceclaw firmware play the voice connection and disconnection chimes on their buzzer,
  with the phone's: two rising notes when voice starts listening, two falling notes when it ends. The Even G2
  SDK adds `G2Connection.play(tones)` and `G2Tone`; stock firmware drops the sounds.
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

## Fixes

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

## Documentation updates

- In `docs.gomode.dev/guide/android.md`, where it describes Even G2 gestures, add that "Hey Even" starts voice and
  never ends it, that stock firmware briefly shows its Even AI screen, and that the wake word may need turning
  on in the Even app, and that on Faceclaw firmware a double tap with the display asleep brings Go Mode back and
  toggles voice. Confirm on a pair before publishing.
- In `docs.gomode.dev/guide/android.md`, remove **Use glasses microphone for voice** and say that voice uses a
  connected Bluetooth headset first, then worn glasses with a microphone, then the phone; that the glasses
  icon in the voice panel's audio picker picks them during a call, for that call; and that replies show without
  speaking while voice hears the glasses.
