# Pending Go Mode release notes

## Features

- Even G2 glasses on the custom firmware fade in as Go Mode's first screen appears, and fade out when you disconnect
  them, instead of switching on and off at once.
- The Even G2 SDK reads and changes the settings the glasses store: `G2Glasses.settings` reports them, and
  `G2Connection.set` writes brightness, auto-brightness, head-up, screen position, silent mode, units, long presses, or
  the dominant hand. `G2Glasses.connect` takes `fadeMs` for the brightness fade.

## Fixes

- Even G2 glasses show Go Mode again within about a second of it restarting, such as after an update. Before, their
  first connection failed and took 6 to 10 seconds.
- A server address being typed in Settings is still there, unsaved, after a call, a notification, the screen lock, or
  voice started from the glasses closes Settings. Before, it was lost, or saved half-typed when voice started.
- The Android app waits up to 10 minutes between attempts to reach a server whose MCP endpoint answers 404, instead of
  30 seconds, and as long as a server's `Retry-After` asks. Reloading the page, Retry in Settings, a network change, and
  starting voice still try at once.
