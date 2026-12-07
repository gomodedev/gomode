# Pending Go Mode release notes

## Features

- Android keeps connected glasses linked while Go Mode is in the background. A glasses notification shows the
  link state and the batteries, and its Disconnect action ends the link.
- Android reconnects the saved glasses without opening Go Mode: after Android ends the app, after a restart, and
  when the glasses come back in range. Connecting glasses from Go Mode's glasses screen asks once to let Go Mode
  manage them (Android's companion device dialog); existing users see it on their next connect. Auto-connect must
  be on. If the dialog is declined, the glasses reconnect only when Go Mode opens, and the glasses screen says
  why. Forgetting the glasses, or connecting others, removes the permission.
- Android **Settings → Voice → Server tools** chooses how gateway and local-model conversations reach the
  active server's tools. **Discover on demand**, the default, keeps the catalog tools. **Declare all**
  declares the server's MCP and frontend tools by name, and a server switch restarts the model session
  on the same call and transcript. The new session does not see the earlier conversation; it receives only
  the `handoff` text, up to 2,000 characters, that the model passes to `switch_server`.
- Android notifications for voice calls, glasses, model downloads, and service alerts show the Go Mode icon.
- The voice gateway's **Gemini Live** and **Gemini Live Thinking** choices use `gemini-4-live`. **Gemini Live**
  uses its minimal thinking level and **Gemini Live Thinking** its low level. Prices are unchanged. A customized
  `voice-choices.toml` keeps its models; to upgrade, set `model = "gemini-4-live"` with `effort = "minimal"`, or
  `effort = "low"` for a thinking choice.
- The Android glasses notification offers **Talk** while a service is active and voice is off: it opens Go Mode
  and starts voice, as the glasses' voice gesture does with Go Mode on screen. With Go Mode in the background,
  that gesture now tells you on the glasses to tap Talk, or to open Go Mode when Android hides its
  notifications, since Android lets only an app on screen or a notification tap start the microphone. A locked
  phone asks to unlock first. With Settings open, the gesture asks to close them instead of saying voice is not
  ready.
- Voice gateway activity logs record every session message except transcript drafts and WebRTC offers and
  answers, so a log replays the session. New records include `session.ready`, `turn.status`, `context.update`,
  speech events, and `session.usage`; their shape is unchanged.
- Voice gateway v2 `session.setup` accepts an optional `conversationID`: a client-generated identity that stays
  the same across the gateway sessions of one conversation, through transport recovery and model-session
  restarts. The Android app and the web client send it, so the activity logs of one conversation's gateway
  sessions can be joined. A setup without it still works.
- Android voice conversations with a gateway or local language model tell the model every saved server, not
  only the active one: an `Other servers:` line after `Active server:` lists up to ten others by name and ID.
  The model receives the new list when a server is renamed, added, or removed during a conversation; that
  update does not announce a server change. The native `list_servers` tool is gone: `switch_server` takes a
  `server_id` from that list, and its schema declares every saved server ID as an `enum`. Each model session
  declares the IDs saved when it starts; a server added mid-session enters the `enum` at the next model session,
  and a `server_id` that is no longer saved returns an error. Hosted MCP and frontend tools may now use the name
  `list_servers`.
- Android shows the Go Mode logo on connected glasses when a voice session starts, as it does when the glasses
  connect. Glasses without images type "Go Mode connected". It stays about two seconds, less when speech or tool
  content replaces it.
- Even G2 glasses use less battery. While they report that nobody wears them, voice hears the phone's
  microphone and head gestures turn off the glasses' accelerometer and compass; both return when the glasses go
  back on.

## Fixes

- Android no longer crashes when a call ends before its microphone service finishes starting.
- Android on-device recognition retries once after 250 ms when the speech service reports itself busy
  (`Speech recognition error 8`), instead of ending voice. A second busy reply reports "Speech recognition is busy".
- Voice gateway text sessions accept messages sent as soon as `session.ready` arrives. A client that answered
  readiness at once with two messages, such as `context.update` then `user.message`, could end the session with
  "too many messages during local stack startup".

## Documentation updates

- In `docs.gomode.dev/guide/android.md`, under Glasses, say that the glasses show the Go Mode logo when a voice
  session starts, for about two seconds or until the transcript or tool content replaces it.
- In `docs.gomode.dev/guide/android.md`, describe **Settings → Voice → Server tools**: the two choices, that the
  setting is hidden for the Whistle + Needle keyword engine, and that **Declare all** restarts the model session
  on a server switch, seeded only with the model's `switch_server` handoff.
- In `docs.gomode.dev/guide/android.md`, under Glasses, say that the saved glasses stay linked and reconnect while
  Go Mode is in the background, with an ongoing notification that shows the link state and batteries and offers
  Disconnect. Connecting asks once, through Android's companion device dialog, to let Go Mode reconnect the
  glasses with Go Mode closed: after Android ends the app, after a restart, or when they come back in range,
  provided auto-connect is on. Declining keeps reconnection to when Go Mode opens. While a service is active and voice is off,
  the notification also offers Talk, which opens Go Mode and starts voice; with Go Mode in the background, the
  glasses' voice gesture asks to tap it.
