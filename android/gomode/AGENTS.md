# Go Mode Android App

Go Mode is a Kotlin/Compose Android app with package `com.fghbuild.gomode`.
It is a thin native shell around backend-hosted mobile web frontends.

Read `../AGENTS.md` first for shared Android rules. Shell contracts live in the
header comments of their owning source files; [AGENTS_INDEX.md](AGENTS_INDEX.md) locates them.

## Product Boundary

Native code owns service bootstrap, WebView hosting, bridge compatibility,
permissions, notifications, voice, Telecom calls, settings, and the glasses Go Mode
supports, Brilliant Halo and Even Realities G2. The
backend-hosted web frontend owns product UI: keep product lists, detail views,
diffs, processes, and widgets there. Add a native capability only when the
WebView shell needs it.

Go Mode app code and tests must not depend on a host's domain APIs or SDK
types, perform product operations, or assert host-specific routes. Treat
each hosted web app as opaque behind the WebView.

## Rules

- Package/application ID is `com.fghbuild.gomode`; do not reuse host package
  names, DataStore names, notification channels, deep-link schemes, or test
  package names.
- Keep service identity explicit. Settings should be keyed by service type and
  service instance, not only by URL.
- Load backend-hosted web frontends; do not bundle frontend assets into the APK.
- Do not link Go Mode against host API clients, host SDKs, domain DTOs,
  routes, or other product concepts.
- Do not proxy host product API calls through a JavaScript bridge.
- Keep the JavaScript bridge narrow, versioned, and capability-oriented.
- Android back handling must account for SPA route ownership, not only
  `WebView.canGoBack()`.
- Platform WebViews need real Android resource IDs for instrumented tests.

## Instrumented Testing

`make android-e2e` supplies both generic hosted and controlled gateway fixtures.
`android_e2e.py --module app` runs only app instrumentation. The default runner
requires an emulator without an existing secure credential and refuses unsupported
devices before mutation. Without `--class`, it last runs the debug build's locked-voice scenario
(`LockedVoiceScenarioActivity`) outside instrumentation, which would grant the
microphone; `--module locked-voice` runs it alone. It sets a PIN, always
removes it, restores the lock screen setting it found, and clears the app's
data. Each run first waits until Android reports the screen awake and unlocked.
A failed run ends with one command per module that reruns only its failed
tests on the installed APKs.

Ordinary tests need no inclusion annotation. Mark real inference or large model
transfers with `@ModelAcceptance` and documentation captures with
`@DocumentationCapture`; these are excluded even from focused model-free runs.
Run expensive acceptance explicitly through `connectedDebugAndroidTest` with its
class and opt-in arguments. Tests of controlled inference, model controls, and
bounded storage remain ordinary, and never load a model: `GoModeTestRunner` fails
an ordinary test that creates the real engine, so one that needs an engine sets a
controlled one on `GoModeApplication.localLlmEngines`. `android_e2e.py` refuses a
device holding model files and fails a run whose logcat shows a load. Mark
microphone-prompt cases with `@DeniedMicrophonePermission`; `android_e2e.py`
resets prompt state outside the app process before each case, runs each case in
its own process, and restores the prior microphone grant. The setup grants
`ACCESS_LOCAL_NETWORK` at install, since the fixtures reach the host at
`10.0.2.2`; mark a case that needs it refused with
`@DeniedLocalNetworkPermission`, which runs the same way.
Use `@ModelFreeSpeech` with `ModelFreeSpeechRule` when a case needs the controlled
platform recognizer. No downloaded speech or language models are required.
`ShellNotifications` posts through `cmd notification post`, which cannot set
ongoing, a category, or promotion; cover those with Robolectric and real
`Notification` objects.

CI runs `make android-e2e-ci`, which reuses the APKs and gateway fixture built by `make android-e2e-apks`
and skips `@LocalEmulatorOnly` cases; each instrumentation APK declares its own
copy. CI keeps one emulator case per mechanism. Mark a new case `@LocalEmulatorOnly` when it repeats a covered
mechanism in another state, waits on a real production deadline, or measures
device performance. `make android-e2e` still runs every model-free case.
The `GlassesAnimationCaptureTest` unit test records the glasses animations on
fake Faceclaw Even G2 glasses to `build/glasses-animations/`, so an animation
change can be checked without an emulator; `make screenshots-update` publishes
them to `e2e/screenshots/glasses/`. Add a scene there with each new glasses
animation. It records frames, not the panel's brightness, so `G2FadeTest` covers
the connect and disconnect fade.
Put Compose tests that need no real WebView, audio, Telecom, or system UI under
`src/test` with Robolectric; use `@GraphicsMode(NATIVE)` when they measure text.
Create their rule with `LoadTolerantComposeRule()`, whose waits tolerate a starved host.
Instrumented Compose waits pass `GOMODE_DEFAULT_TIMEOUT_MS` or a longer deadline.
When a unit test's `runTest` or `LoadTolerantComposeRule` wait times out, its standard error in
`build/test-results/testDebugUnitTest/` lists every live coroutine and where it suspended.

## Checks

The root `AGENTS.md` owns the required checks. A change to networking, SSE, service
monitoring, WebView loading, settings, host-mode behavior, or native shell routing
also adds focused Robolectric tests.
