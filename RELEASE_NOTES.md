# Pending Go Mode release notes

## Features

- Even G2 glasses on the custom firmware fade in as Go Mode's first screen appears, and fade out when you disconnect
  them, instead of switching on and off at once. A blank display disconnects without the wait.
- When voice connects quickly, Even G2 glasses on the custom firmware show "Listening…" around the Go Mode logo at
  once while the logo finishes. Before, "Listening…" cut the logo off.
- On Halo and on Even G2 glasses with the custom firmware, the Go Mode logo fades out instead of vanishing, and its
  animations aim for 10 frames per second. These Even G2 glasses drew 3 to 4 before.
- The Even G2 SDK reads and changes the settings the glasses store: `G2Glasses.settings` reports them, and
  `G2Connection.set` writes brightness, auto-brightness, head-up, screen position, silent mode, units, long presses, or
  the dominant hand. `G2Glasses.connect` takes `fadeMs` for the brightness fade.
- Messages in the Android app, the browser voice controls, and the device sign-in page are shorter in every language.
  In the Android app, icons replace words where one is clear: a crossed-out microphone when its access is off, and
  Scan, Connect, and Retry for glasses. Hold an icon to read its name. **Dial from your car** and **Phone
  notifications** are switches; the first asks for the microphone when it needs it.
- Notifications from a server show its icon: its alerts, the voice notification, and the call alert. The icon is the
  largest of the page's favicon and its `apple-touch-icon` from the server's own address. Android's WebView does not
  report an SVG favicon, so a server whose icon is only SVG needs one of the two in PNG.
- The voice gateway and the Android app now tell voice models, including the on-device one, to write numbers as digits,
  such as "15", and not to end replies with prompts such as "Please let me know if you need anything else".
  They also tell them to do exactly what you say and, while you brainstorm, to collect the details and act only once you
  say so.

## Fixes

- During a call, the Android app and the glasses name the service's tool that runs, such as `tasks_list`. Before, they
  showed `dispatch_service_tool` or `query_service_tool` for each one.
- A call dialed from the car while Android denies Go Mode the microphone opens Go Mode, which says so. Before, the call
  just ended.
- The alert of a call started from the glasses no longer replaces the glasses' own notification.
- When voice cannot start from the glasses while Go Mode is closed, they ask to open Go Mode on the phone. Before, they
  asked to tap Talk in a "Go Mode notification", which Android shows under the glasses' name.
- Voice over WebRTC no longer sometimes fails to connect to a voice gateway on a host with several IPv4 addresses, such
  as one that runs Docker or a VPN. The gateway now listens on its UDP port on each address that it advertises, instead
  of on `0.0.0.0`.
- After you ask voice to mute for one turn, the gateway ignores that whole turn on a poor connection. Before, when the
  microphone audio stalled or was lost for a fraction of a second in the middle of it, the model heard the rest.
- The voice gateway no longer splits what you say into two turns when it falls behind by a third of a second itself.
  It treated microphone audio that had already arrived as silence.
- When the phone cannot recognize the speech language, the Android app points to **Recognition** in Settings. Before, it
  named "Cloud voice" and a "voice mode", which Settings no longer has.
- Even G2 glasses show Go Mode again within about a second of it restarting, such as after an update. Before, their
  first connection failed and took 6 to 10 seconds.
- A server address being typed in Settings is still there, unsaved, after a call, a notification, the screen lock, or
  voice started from the glasses closes Settings. Before, it was lost, or saved half-typed when voice started.
- The Android app waits up to 10 minutes between attempts to reach a server whose MCP endpoint answers 404, and any
  failing server while the app is closed or the screen is off and voice is not connected, instead of 30 seconds. An
  alert from a server that was down can therefore arrive up to 10 minutes after it returns. A server's `Retry-After` is
  honored. Opening Go Mode, starting voice, reloading the page, Retry in Settings, and a network change try at once.
- The Android app offers Retry for a server whose certificate is not trusted or whose version does not work with Go
  Mode, so that fixing the server no longer needs a restart of the app.
- TalkBack announces the local network permission link as a button.
- Hosted pages still see voice as connected after Go Mode opens during voice started from the glasses. Before,
  `nativeVoiceConnected` turned false.
- Tapping the Go Mode icon no longer opens a second copy of the app over one that a notification or a call opened, nor
  does tapping the glasses, voice, or model download notification while a file picker is open. With two copies, voice
  started from the glasses placed two calls at once and failed.
- A voice choice whose `provider` is `dsh` no longer uploads DeepSeek Harness's session log to DeepSeek. The log held the
  conversation and facts about the gateway's host, and went with each request to DeepSeek's official API.

## Documentation updates

- In `docs.gomode.dev/guide/android.md`:
  - "Dial from your car", step 2: turn on **Dial from your car**, then allow microphone access when Android asks. The
    switch replaces the **Enable dial-to-start** button.
  - "Notifications": the **Phone notifications** switch opens Android's page, which changes the access.
  - "Glasses": Scan, Stop scan, Connect, and Retry are icons. Name each with its icon.
  - Rename **Show assistant reasoning** to **Assistant reasoning**, **Show usage stats** to **Usage stats**, **Show
    transcript on glasses** to **Transcript on glasses**, **Show notifications on glasses** to **Notifications on
    glasses**, **Show service on lock screen** to **Service on lock screen**, and **Not loaded yet** to **Not loaded**.
