# Pending Go Mode release notes

## Fixes

- Even G2 glasses show Go Mode again within about a second of it restarting, such as after an update. Before, their
  first connection failed and took 6 to 10 seconds.
- A server address being typed in Settings is still there, unsaved, after a call, a notification, the screen lock, or
  voice started from the glasses closes Settings. Before, it was lost, or saved half-typed when voice started.
- The Android app waits up to 10 minutes between attempts to reach a server whose MCP endpoint answers 404, instead of
  30 seconds, and as long as a server's `Retry-After` asks. Reloading the page, Retry in Settings, a network change, and
  starting voice still try at once.
