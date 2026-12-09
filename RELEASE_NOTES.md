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
  and starts voice, as the glasses' voice gesture does with Go Mode on screen. A locked phone asks to unlock
  first. With Settings open, the gesture asks to close them instead of saying voice is not ready.
- On Android, the glasses' voice gesture starts voice while Go Mode is in the background, including on a locked
  phone, when **Use glasses microphone for voice** is on and the gateway recognizes speech. Voice then hears
  only the glasses: Android keeps the phone microphone silenced and shows no microphone indicator. The glasses
  show the transcript and take nods, shakes, and mute; the same gesture ends the call, which also ends when
  the glasses' microphone stops. Nothing shows on the phone, and starting voice in Go Mode replaces the call.
  With the setting off, the gesture asks on the glasses to turn it on; with on-device recognition, or glasses
  without a microphone, it asks to tap Talk, or to open Go Mode when Android hides its notifications.
- Voice gateway activity logs record every session message except transcript drafts and WebRTC offers and
  answers, so a log replays the session. New records include `session.ready`, `turn.status`, `context.update`,
  speech events, and `session.usage`; their shape is unchanged.
- Voice gateway v2 `session.setup` accepts an optional `conversationID`: a client-generated identity that stays
  the same across the gateway sessions of one conversation, through transport recovery and model-session
  restarts. The Android app and the web client send it, so the activity logs of one conversation's gateway
  sessions can be joined. A setup without it still works.
- Android voice conversations with a gateway or local language model tell the model every saved server, not
  only the active one: an `Other servers:` line after `Active server:` lists up to ten others by name and ID.
  The model receives the new list when a server is renamed during a conversation; that update does not
  announce a server change. The native `list_servers` tool is gone: `switch_server` takes a `server_id` from
  that list, and its schema declares every saved server ID as an `enum`. Native settings no longer add or
  delete a service during a voice session, so the `enum` stays current for the whole conversation. Hosted MCP
  and frontend tools may now use the name `list_servers`.
- Android shows the Go Mode logo on connected glasses when a voice session starts, as it does when the glasses
  connect. Glasses without images type "Go Mode connected". It stays about two seconds, less when speech or tool
  content replaces it. When voice ends, the logo collapses like a picture tube switching off: into a line, then a
  dot. Glasses without images erase "Go Mode". With Android animations off, the glasses go blank at once.
- Even G2 glasses use less battery. While they report that nobody wears them, voice hears the phone's
  microphone and head gestures turn off the glasses' accelerometer and compass; both return when the glasses go
  back on.

- Android **Settings → Phone notifications** grants Go Mode notification access, after which Go Mode reads every app's
  notifications except the apps blocked under **Apps**; none are blocked by default. Go Mode keeps the active
  notifications of the apps it reads in memory only, never its own, and blocking an app drops its notifications. Apps
  installed outside an app store must first allow restricted settings: **App info → ⋮ → Allow restricted settings**.

- Connected glasses show each new notification of the apps not blocked under **Settings → Phone notifications**: the
  app's icon beside the app and title, then the text, cut to one screen, for twenty seconds. Glasses that show only
  text, such as Even G2 on its stock firmware, show a bullet in place of the icon, as do others when the app's icon
  does not load. An update shows again only when Android alerts for it, so progress and media updates do not. Up to
  three notifications that arrive together show in turn, oldest first. During a voice session the transcript and tool
  content keep the glasses; new notifications show after the session, unless they leave the shade first. Notifications
  posted while no glasses are connected, or already in the shade when their app is unblocked, do not show. **Settings
  → Display → Show notifications on glasses**, on by default, turns this off.

- Android voice reads the notifications of the apps not blocked under **Settings → Phone notifications** when asked,
  for example "Any new messages?": the eight newest, each with its app, title, and text, or the last three messages of
  a conversation with their senders. Reading leaves them on the phone. Ongoing notifications, such as media,
  navigation, and downloads, are left out. The model gets them only through this `read_notifications` tool, which a
  session does not get when it starts without notification access. The result marks the text as written by other apps,
  but a message can still try to steer the model, so block apps whose senders you don't trust; the setting says so
  beside **Apps**. Through a voice gateway, what the model reads is kept in the gateway's activity log for 90 days,
  like transcripts; on-device voice keeps it on the phone. Hosts: `read_notifications` and `dismiss_notification` are
  now reserved native tool names, like `hang_up`, `mute`, and `switch_server`; voice setup rejects an MCP server that
  lists a tool by either name, and the shell rejects a frontend tool registration that includes one.

- Android voice dismisses a notification when asked, for example "Clear the parcel notification", as swiping it
  away would, through the `dismiss_notification` tool, declared with `read_notifications`. It acts only on a
  notification the conversation has read and the user can swipe away, without a confirmation; otherwise the
  model hears why, such as that the notification already left the phone. Replying and marking as read are not
  supported.

- The voice gateway recognizes speech with Cohere Transcribe 2, in 14 languages. It sends each utterance once
  it ends and shows only the final transcript, with no drafts while the user speaks. The new
  **Cohere Transcribe 2** choice uses Cohere's hosted API through `provider = "cohere"`, with `model` set to
  `cohere-transcribe-2.0` or `cohere-transcribe-2.0-nano`. `COHERE_API_KEY` authenticates it, and the choice is
  hidden while that variable is empty. The new **Cohere Transcribe Nano 0.45B** choice runs the model locally on a
  CPU through the new `engine = "crispasr"`: with `server = "managed"`, the gateway installs the pinned CrispASR
  release and downloads the 504 MB model into its cache on first use. `model` selects
  `cohere-transcribe-2-nano-q8_0` or the 1.5 GB `cohere-transcribe-2-q5_k`, and a `server` URL selects a running
  CrispASR server that loaded that model. A customized `voice-choices.toml` gains neither choice; copy the
  `[[asr]]` entries from the embedded file to add them.
- A voice gateway `[[asr]]` entry with a genai `provider` whose scoreboard qualifies no live transcription
  session now transcribes each complete utterance once it ends, when the provider's client can: `cohere`,
  `groq` and `ollama`. Another provider without a live session fails to load, and the error lists the
  providers that work.
- KittenTTS accepts a `server` URL to use a running KittenTTS server that loaded the model.

## Fixes

- Android loads its settings when one saved setting can't be read, such as a voice setup that names a language
  model a release removed; that setting returns to its default.
- Android car contacts reuse the number of a removed server for the next server added, so 99 numbers are never
  used up by removed servers. The car's next contact sync picks up the change.
- Android no longer crashes when a call ends before its microphone service finishes starting.
- Android local-model voice no longer ends with "Voice ended because the service sign-in changed." when a
  service alert arrives while the model loads; the model answers the alert once the session connects.
- An Android car call with a local model no longer hangs up while it connects when the Go Mode app was still
  loading or unloading that model; the call connects once the model is ready.
- Android answers a dial to a Go Mode car number before Android's 5-second redirection deadline when Go Mode
  starts cold. A late answer showed Android's call redirection timeout dialog over the call. The wait for saved
  settings now counts from Android's request and leaves time to answer; settings that load later pass a server's
  number through to the phone, as before. Settings already loaded skip that wait, so a dial 4 to 5 seconds after
  Go Mode started, by opening it or by an earlier dial, reaches its server instead of the phone.
- Android on-device recognition retries once after 250 ms when the speech service reports itself busy
  (`Speech recognition error 8`), instead of ending voice. A second busy reply reports "Speech recognition is busy".
- Voice gateway text sessions accept messages sent as soon as `session.ready` arrives. A client that answered
  readiness at once with two messages, such as `context.update` then `user.message`, could end the session with
  "too many messages during local stack startup".
- Voice gateway conversations with a remote language model, such as Claude Haiku, no longer fail with
  `tool_use ids were found without tool_result blocks immediately after` when the user speaks while a tool
  runs. Until then, every later turn failed the same way. Speech or a `context.update` that arrives while tools
  run is answered after the last tool result, and the model answers once per batch of tool calls.

## Upgrading

- `voice-choices.toml` states where each stage runs in one `server` key, which replaces `remote` and
  `llamacppsrv` in `[[realtime]]`, `[[llm]]`, `[[asr]]` and `[[tts]]`. A file that still uses them fails to
  load. To upgrade a customized file:
  1. Rename each `remote = "<url>"` to `server = "<url>"`.
  2. Replace each `llamacppsrv = true` with `server = "managed"`.
  3. Add `server = "managed"` to each entry that ran a managed server because it had no `remote`: every
     `provider = "llamacpp"` `[[asr]]` and `[[tts]]` entry, and every `engine = "crispasr"`, `"nemospeech"`,
     `"vosk"` and `"kittentts"` entry. These engines and provider `llamacpp` now require `server`.
  4. Replace `engine = "cohere"`, from a pre-release build, with `provider = "cohere"`.
  5. Keep `context_size`, `slots`, `threads` and `cache_dir` only on entries with `server = "managed"`; they
     size the managed server and fail to load elsewhere. A `[[realtime]]` `slots` remains valid with a `server`
     URL, where it bounds the sessions the gateway reserves.

  Hosted providers keep their API when `server` is omitted and reject `server = "managed"`. Go hosts replace
  `ModelConfig.Remote`, `ASRConfig.Remote` and `TTSConfig.Remote` with `Server` of type
  `voicegateway.ModelServer`, and `ModelConfig.LlamaCPPServer` with `Server: voicegateway.ModelServerManaged`.
  The TOML schema package moved to `github.com/gomodedev/gomode/voicegateway/data/v2`; hosts that embed
  `WebRTC` import it from there, with the same keys.
- `voicegateway.TranscriptionSampleRate` takes a `*scoreboard.Score`; hosts that call it pass the score's address.
- The voice gateway no longer supports `engine = "whistle"`: upstream no longer publishes the Cactus Whistle
  engine. A `voice-choices.toml` with such an `[[asr]]` entry fails to load. Remove the entry and any `[[voice]]`
  `asr` reference to it, or point them at another recognizer, such as `engine = "nemospeech"` with
  `model = "parakeet-tdt"`, which also transcribes complete utterances in European languages.

## Documentation updates

- In `docs.gomode.dev/guide/android.md`, under Glasses, say that the glasses show the Go Mode logo when a voice
  session starts, for about two seconds or until the transcript or tool content replaces it, and that the logo
  collapses into a line, then a dot, when the session ends. Show `e2e/screenshots/glasses/voice.webp` there.
- In `docs.gomode.dev/guide/android.md`, describe **Settings → Voice → Server tools**: the two choices, and that
  **Declare all** restarts the model session on a server switch, seeded only with the model's `switch_server`
  handoff.
- In `docs.gomode.dev/guide/android.md`, under Glasses, say that the saved glasses stay linked and reconnect while
  Go Mode is in the background, with an ongoing notification that shows the link state and batteries and offers
  Disconnect. Connecting asks once, through Android's companion device dialog, to let Go Mode reconnect the
  glasses with Go Mode closed: after Android ends the app, after a restart, or when they come back in range,
  provided auto-connect is on. Declining keeps reconnection to when Go Mode opens. While a service is active and voice is off,
  the notification also offers Talk, which opens Go Mode and starts voice.
- In `docs.gomode.dev/guide/android.md`, under Glasses, say that the voice gesture starts voice with Go Mode in
  the background or the phone locked when **Use glasses microphone for voice** is on and the gateway
  recognizes speech: voice hears only the glasses, the glasses show the transcript, the same gesture ends it,
  and nothing shows on the phone. Otherwise the glasses say what to change: turn on the setting, or tap Talk.
- In `docs.gomode.dev/guide/android.md`, describe **Settings → Phone notifications**: **Allow notification access**
  opens Android's access page for Go Mode, after which Go Mode reads every app's notifications; **Apps** blocks the
  apps whose notifications Go Mode skips, none by default. For an install from outside an app store, Android first
  blocks the access page as a restricted setting: open **App info**, tap **⋮**, choose **Allow restricted settings**,
  then allow access. Add that voice reads the notifications of the apps not blocked when asked, leaving them on the
  phone and skipping ongoing ones, and that a message can try to steer the model, so block apps whose senders you
  don't trust. Say that through a voice gateway what the model reads is kept in the gateway's activity log for 90
  days, like transcripts, while on-device voice keeps it on the phone. Add that voice dismisses a notification it has
  read when asked, as a swipe would, and cannot reply or mark as read.
- In `docs.gomode.dev/guide/android.md`, under Glasses, say that connected glasses show each new notification of
  the apps not blocked for twenty seconds, up to three in turn, and hold them during a voice session until it ends.
  Say that Halo and Even G2 on Faceclaw firmware show the app's icon beside the app and title, and that other
  glasses show a bullet in its place. Show `e2e/screenshots/glasses/notification.webp` there. Describe
  **Settings → Display → Show notifications on glasses**, on by default.
- In `docs.gomode.dev/guide/voice.md`, list the Cohere Transcribe 2 recognition choices: hosted through
  `provider = "cohere"` with `COHERE_API_KEY`, and local through `engine = "crispasr"` with its two models, its
  download sizes, and a `server` URL for an operator-owned CrispASR server. Say that these and Parakeet TDT
  transcribe each utterance once it ends, without drafts, as do the groq and ollama providers, and remove the
  Whistle engine.
- In `docs.gomode.dev/guide/voice.md` and every `voice-choices.toml` example, replace `remote` and
  `llamacppsrv` with `server`: `"managed"` for a gateway-run engine or llama.cpp server, a URL for an
  operator-owned server or hosted endpoint override, omitted for a hosted provider's API. Say that
  `context_size`, `slots`, `threads` and `cache_dir` require `server = "managed"`.
