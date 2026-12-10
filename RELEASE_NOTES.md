# Pending Go Mode release notes

## Features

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
- When voice starts, Android glasses keep the Go Mode logo up until the session listens, then say
  **Listening…** while unmuted until the first words show, whether or not the transcript setting is on.
  Before, the logo left after 1.5 s and the glasses went blank while voice connected.
- Android captures Go Mode's own notifications like any other app's: its service alerts show on glasses
  and `read_notifications` lists them. Block Go Mode under **Settings → Notifications** to skip them.

## Fixes

- Android voice that runs speech on the phone and the language model on the voice gateway reacts at once when
  the gateway closes the session. A restart close (1001, 1011–1014) reconnects the call; another close ends it.
  Until then, Android noticed only on its next send or after a missed 30-second ping.
- Android **Declare all** keeps the `switch_server` handoff when the model switches to a server that is still
  loading. The handoff now waits for the first model session that declares the server's tools; before, the
  interim session without them consumed it, and the session that followed started without context.
