# Pending Go Mode release notes

## Fixes

- Android voice that runs speech on the phone and the language model on the voice gateway reacts at once when
  the gateway closes the session. A restart close (1001, 1011–1014) reconnects the call; another close ends it.
  Until then, Android noticed only on its next send or after a missed 30-second ping.
