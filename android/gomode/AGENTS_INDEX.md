# Go Mode Android App

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `AGENTS.md`: Go Mode Android App
- `src/androidTest/java/com/fghbuild/gomode/AGENTS_INDEX.md`: Instrumented tests: WebView shell, frontend bridge, service catalog, glasses, models, voice, screenshots
- `src/debug/java/com/fghbuild/gomode/glasses/LockedVoiceScenarioActivity.kt`: Drives the glasses voice gesture on a locked phone outside instrumentation, for scripts/android_e2e.py.
- `src/debug/java/com/fghbuild/gomode/voice/CarDialLaunchProbeActivity.kt`: Measures microphone foreground eligibility above keyguard without exposing hosted content or capturing audio.
- `src/debug/java/com/fghbuild/gomode/voice/CarDialLaunchProbeService.kt`: Reproduces Android's lack of pending-dial cancellation notification in an isolated debug prototype.
- `src/main/java/com/fghbuild/gomode/GoModeApplication.kt`: Keeps native shell owners across Activity replacement without initializing unused owners during shutdown.
- `src/main/java/com/fghbuild/gomode/MainActivity.kt`: Hosts the ordinary shell, authorized car calls, the glasses notification's Talk, and notification navigation.
- `src/main/java/com/fghbuild/gomode/data/GlassesDevice.kt`: The glasses Go Mode connects to: a Halo by address, or an Even G2 pair by both arms.
- `src/main/java/com/fghbuild/gomode/data/SettingsRepository.kt`: Persisted Go Mode service-instance settings backed by DataStore preferences.
- `src/main/java/com/fghbuild/gomode/errors/Errors.kt`: Classifies a failure from its type, HTTP status, server error code, and Retry-After, never from its message.
- `src/main/java/com/fghbuild/gomode/errors/UserText.kt`: Text for the user that resolves against the current locale where it renders, so state never holds a language.
- `src/main/java/com/fghbuild/gomode/glasses/AGENTS_INDEX.md`: Smart glasses: Even G2 and Halo displays, gestures, sensors, notifications, voice screen, companion
- `src/main/java/com/fghbuild/gomode/notifications/NotificationCaptureService.kt`: Notification listener that feeds every unblocked app's notifications to the application's in-memory store.
- `src/main/java/com/fghbuild/gomode/notifications/PhoneNotifications.kt`: Holds the active notifications of every unblocked app, in memory only, while notification access lasts.
- `src/main/java/com/fghbuild/gomode/service/AGENTS_INDEX.md`: Service catalog: discovery, network monitor, alerts, model resources, credentials, voice tokens
- `src/main/java/com/fghbuild/gomode/ui/AGENTS_INDEX.md`: Compose UI: app root, native settings, glasses screens, WebView shell, frontend preparation, theme
- `src/main/java/com/fghbuild/gomode/voice/AGENTS_INDEX.md`: Voice sessions, gateway control, device speech, local LLM models, car dialing, tools, microphone, audio cues
- `src/test/java/com/fghbuild/gomode/CoroutineDumpConfigurer.kt`: Lets a Robolectric test's runTest timeout print every live coroutine and where it suspended.
- `src/test/java/com/fghbuild/gomode/EnglishText.kt`: Resolves UserText in the unit tests' default English resources, for assertions on what users read.
- `src/test/java/com/fghbuild/gomode/LoadTolerantComposeRule.kt`: Robolectric Compose rule whose wall-time waits tolerate a starved host.
- `src/test/java/com/fghbuild/gomode/ModelDownloadUiTest.kt`: Exercises model download controls, recovery and active-voice guards with controlled installation state.
- `src/test/java/com/fghbuild/gomode/VoiceChoicesSettingsTest.kt`: Exercises the gateway voice setup: discovery, each stage combination, the on-device constraint, and errors.
- `src/test/java/com/fghbuild/gomode/VoiceSettingsTest.kt`: Compose tests for the voice setup without a gateway, language, display toggles, and the active-session guard.
- `src/test/java/com/fghbuild/gomode/data/SettingsRepositoryTest.kt`: Unit tests for Go Mode service-instance settings.
- `src/test/java/com/fghbuild/gomode/errors/ErrorsTest.kt`: Tests that describeError classifies each failure family by type, status, code, and Retry-After, never by message.
- `src/test/java/com/fghbuild/gomode/glasses/AGENTS_INDEX.md`: Glasses unit tests: Even G2 and Halo, owner, transcript, voice image, logo, head gestures, notifications
- `src/test/java/com/fghbuild/gomode/notifications/PhoneNotificationsTest.kt`: Tests the notification store: the blocklist, its bound, and the order of posts, updates, and removals.
- `src/test/java/com/fghbuild/gomode/notifications/StatusBarNotifications.kt`: Builds the StatusBarNotification Android would deliver for another app's post, for Robolectric tests.
- `src/test/java/com/fghbuild/gomode/service/AGENTS_INDEX.md`: Service unit tests: catalog, monitor, network route, notifications, resources, settings, voice tokens
- `src/test/java/com/fghbuild/gomode/ui/AGENTS_INDEX.md`: UI unit tests: app recovery, settings, WebView shell sessions, frontend voice tools, media permissions
- `src/test/java/com/fghbuild/gomode/voice/AGENTS_INDEX.md`: Voice unit tests: sessions, car dialing, device speech, local models, MCP, microphone, WebRTC, tools
- `src/testFixtures/java/com/fghbuild/gomode/AGENTS_INDEX.md`: Shared test fixtures: HTTP responses, memory preferences, catalog routing, frontend preparation, models
