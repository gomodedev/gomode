# Pending Go Mode release notes

## Features

- Android **Settings** shows a back arrow at the top while a service is active; it saves pending edits and returns
  like system Back. The screen title reads **Settings**, and its explanatory text is shorter.
- Android and web voice settings no longer show "Applies to recognition, speech, and replies." under **Voice
  language**. The `voiceLanguageHint` message is gone from the web catalogs; a host that passes it in
  `messages` removes it.

## Fixes

- Android voice that runs speech on the phone and the language model on the voice gateway reacts at once when
  the gateway closes the session. A restart close (1001, 1011–1014) reconnects the call; another close ends it.
  Until then, Android noticed only on its next send or after a missed 30-second ping.
- Android **Declare all** keeps the `switch_server` handoff when the model switches to a server that is still
  loading. The handoff now waits for the first model session that declares the server's tools; before, the
  interim session without them consumed it, and the session that followed started without context.
