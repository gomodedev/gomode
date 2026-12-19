# Go Mode Android App

Go Mode is a Kotlin/Compose Android app with package `com.fghbuild.gomode`.
It is a thin native shell around backend-hosted mobile web frontends.

Read `../AGENTS.md` first for shared Android rules. Shell contracts live in the
header comments of their owning source files; the File Index below locates them.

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

`make android-test` compiles the app and instrumented tests; compilation does not
replace running them. Run the applicable instrumented tests on an emulator after
Android changes. If none is installed or running, use `make android-start-emulator`
to provision and start the stock AVD. Lack of an emulator is not a reason to skip
these tests. `make android-e2e` runs every model-free app test and the independent
Telecom fixture APK, supplying both generic hosted and controlled gateway fixtures.
Focus a class or method with
`uv run --locked python scripts/android_e2e.py --class <Class[#method]>`; add
`--module telecom` for the independent Telecom APK, or use `--module app` to run
only app instrumentation. The default runner requires an emulator without an
existing secure credential and refuses unsupported devices before mutation.
Without `--class`, it last runs the debug build's locked-voice scenario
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
its own process, and restores the prior microphone grant.
Use `@ModelFreeSpeech` with `ModelFreeSpeechRule` when a case needs the controlled
platform recognizer. No downloaded speech or language models are required.
`ShellNotifications` posts through `cmd notification post`, which cannot set
ongoing, a category, or promotion; cover those with Robolectric and real
`Notification` objects.

CI runs `make android-e2e-ci`, which reuses the APKs built by `make android-test`
and skips `@LocalEmulatorOnly` cases; each instrumentation APK declares its own
copy. CI keeps one emulator case per mechanism. Mark a new case `@LocalEmulatorOnly` when it repeats a covered
mechanism in another state, waits on a real production deadline, or measures
device performance. `make android-e2e` still runs every model-free case.
The `GlassesAnimationCaptureTest` unit test records the glasses animations on
fake Faceclaw Even G2 glasses to `build/glasses-animations/`, so an animation
change can be checked without an emulator; `make screenshots-update` publishes
them to `e2e/screenshots/glasses/`. Add a scene there with each new glasses
animation.
Put Compose tests that need no real WebView, audio, Telecom, or system UI under
`src/test` with Robolectric; use `@GraphicsMode(NATIVE)` when they measure text.
When a unit test's `runTest` times out, its standard error in
`build/test-results/testDebugUnitTest/` lists every live coroutine and where it suspended.

## Checks

| Change | Required validation |
| --- | --- |
| Any Go Mode Android change | `make android-lint android-test` and applicable emulator instrumented tests |
| Networking, SSE, service monitoring, WebView loading, settings, host-mode behavior, or native shell routing | Focused Robolectric tests, `make android-lint android-test`, and emulator instrumented coverage |

<!-- BEGIN FILE INDEX -->
## File Index

Autogenerated from first-line comments. Run scripts/update_agents_file_index.py to refresh.

- `src/androidTest/java/com/fghbuild/gomode/BackgroundModelTransferAcceptanceTest.kt`: Opt-in acceptance exercises actual background transfers, notification cancellation, and external process restart.
- `src/androidTest/java/com/fghbuild/gomode/ConcurrentServiceCatalogTest.kt`: Emulator coverage for concurrent service streams, native alerts, and retained-page tool routing.
- `src/androidTest/java/com/fghbuild/gomode/DeniedMicrophonePermission.kt`: Runs each microphone-prompt scenario from a revoked permission in its own instrumentation process.
- `src/androidTest/java/com/fghbuild/gomode/DiscardedPageRebuildTest.kt`: With Go Mode in the background, a frontend tool call rebuilds a discarded page that runs unattached and muted.
- `src/androidTest/java/com/fghbuild/gomode/DocumentationCapture.kt`: Identifies documentation captures that require explicit screenshot-runner setup.
- `src/androidTest/java/com/fghbuild/gomode/DocumentationVoiceFixture.kt`: Serves the demo frontend with a controlled WebRTC voice gateway so documentation captures show a live call.
- `src/androidTest/java/com/fghbuild/gomode/FrontendPreparationBridgeTest.kt`: Exercises authenticated preparation across actual WebView documents, identities, and subframes.
- `src/androidTest/java/com/fghbuild/gomode/FrontendPreparationFixture.kt`: Publishes the bridge-v3 preparation contract for generic instrumented hosted frontends.
- `src/androidTest/java/com/fghbuild/gomode/FrontendToolInvocationBridgeTest.kt`: Exercises conversation-bound frontend completion and cancellation through real WebView messages.
- `src/androidTest/java/com/fghbuild/gomode/GoModeDocumentationScreenshotsTest.kt`: Captures native service, voice settings and pickers, glasses over fake transports, and a demo frontend idle and in a call.
- `src/androidTest/java/com/fghbuild/gomode/GoModeE2eSetupTest.kt`: Verifies device refusal precedes keyboard, persisted settings, and Activity setup.
- `src/androidTest/java/com/fghbuild/gomode/GoModeE2eTestBase.kt`: Shared prelaunch validation, settings setup, and hosted WebView e2e helpers.
- `src/androidTest/java/com/fghbuild/gomode/GoModeTestRunner.kt`: Runs instrumented tests with a local model engine that fails every test not marked @ModelAcceptance.
- `src/androidTest/java/com/fghbuild/gomode/LivePageCapTest.kt`: With more saved servers than the live-page cap, Go Mode keeps the cap, trims to the shown page, and runs every server's tools.
- `src/androidTest/java/com/fghbuild/gomode/LocalEmulatorOnly.kt`: Marks emulator variants and platform characterizations that only full local runs execute.
- `src/androidTest/java/com/fghbuild/gomode/ModelAcceptance.kt`: Excludes real model inference and large model transfers from ordinary emulator runs.
- `src/androidTest/java/com/fghbuild/gomode/ModelStorageTest.kt`: Exercises installed-size display and real background deletion of a loaded model using bounded app-owned fixtures.
- `src/androidTest/java/com/fghbuild/gomode/PublicModelDownloadAcceptanceTest.kt`: Opt-in acceptance downloads the public LFM3 artifact through native settings and Activity recreation.
- `src/androidTest/java/com/fghbuild/gomode/RetainedWebViewsTest.kt`: Emulator regressions for retained hidden-page authentication, frontend tools, focus, and prompt ownership.
- `src/androidTest/java/com/fghbuild/gomode/ServiceNotificationNavigationTest.kt`: Exercises real notification intents through cold and warm shell launches against opaque hosted routes.
- `src/androidTest/java/com/fghbuild/gomode/SpeakingVoiceLanguageTest.kt`: Exercises the gateway speaking-voice pickers of a realtime model and a synthesis model on a device.
- `src/androidTest/java/com/fghbuild/gomode/SystemUiRule.kt`: Restores the notification and quick-settings shade before and after tests, including assertion failures.
- `src/androidTest/java/com/fghbuild/gomode/SystemUiRuleTest.kt`: Proves system shades are reset before tests and after a deliberately failing notification interaction.
- `src/androidTest/java/com/fghbuild/gomode/ThinkingMusicPreviewTest.kt`: Exercises the thinking-music preview against real audio playback and focus loss.
- `src/androidTest/java/com/fghbuild/gomode/WebShellSmokeTest.kt`: Instrumented smoke coverage for the Go Mode WebView shell.
- `src/androidTest/java/com/fghbuild/gomode/glasses/BackgroundConnectTest.kt`: Characterizes the platform Bluetooth stack: background connections to absent glasses outlast its direct-connection deadline.
- `src/androidTest/java/com/fghbuild/gomode/glasses/BackgroundGlassesLinkTest.kt`: A fake Even G2 link outlives its Activity with a foreground service whose notification's Disconnect action ends it.
- `src/androidTest/java/com/fghbuild/gomode/glasses/GlassesInputEventsTest.kt`: Exercises head gestures and microphone recording on Input Events with fake Even G2 glasses.
- `src/androidTest/java/com/fghbuild/gomode/glasses/GlassesPairingTest.kt`: Pairs fake Even G2 and Halo glasses from settings on one glasses screen, switching kinds, through the real owner.
- `src/androidTest/java/com/fghbuild/gomode/glasses/GlassesScreenTest.kt`: Glasses screen from native settings: scan, auto-connect, retry, and Halo and Even G2 links outliving their Activity.
- `src/androidTest/java/com/fghbuild/gomode/glasses/GlassesTalkTest.kt`: With Go Mode finished, Talk in a fake Even G2 link's notification, tapped in the shade, starts a voice session.
- `src/androidTest/java/com/fghbuild/gomode/glasses/PhoneNotificationsOnGlassesTest.kt`: Unblocked shell notifications show on fake Even G2 glasses while the setting is on, with a bullet or icon.
- `src/androidTest/java/com/fghbuild/gomode/glasses/ScanningFakeHalo.kt`: A fake Halo transport whose scan reports one Halo, since the emulator has no glasses to scan.
- `src/androidTest/java/com/fghbuild/gomode/notifications/NotificationCaptureTest.kt`: Grants notification access through the shell and checks capture follows the app blocklist and the grant.
- `src/androidTest/java/com/fghbuild/gomode/notifications/ShellNotifications.kt`: Posts and cancels notifications as com.android.shell, and grants Go Mode's notification listener, for emulator tests.
- `src/androidTest/java/com/fghbuild/gomode/service/ServiceResourcesContextTest.kt`: Exercises opaque server model context and native resource ownership through actual MCP reads.
- `src/androidTest/java/com/fghbuild/gomode/voice/CarCallerContactTest.kt`: Exercises batch car-contact import through Android's real Contacts app.
- `src/androidTest/java/com/fghbuild/gomode/voice/CarDialServerSwitchTest.kt`: Exercises car-owned conversations across services, live item focus withdrawal, and frontend tools.
- `src/androidTest/java/com/fghbuild/gomode/voice/ControlledLocalConversationTest.kt`: Controlled-inference emulator tests for one local conversation across retained servers and preparation focus changes.
- `src/androidTest/java/com/fghbuild/gomode/voice/ControlledRtcGateway.kt`: Controlled local WebRTC gateway for continuity tests using the production Android control WebSocket.
- `src/androidTest/java/com/fghbuild/gomode/voice/GatewayAuthorizationTest.kt`: Emulator regressions for conversation authorization scoped to resolved MCP endpoints across page and catalog replacement.
- `src/androidTest/java/com/fghbuild/gomode/voice/GatewaySessionIntegrationTest.kt`: Exercises real WebRTC and text gateway sessions, network recovery, and Telecom with controlled server responses.
- `src/androidTest/java/com/fghbuild/gomode/voice/GlassesGestureNoticeTest.kt`: Checks the notices fake Even G2 glasses show: why a gesture's action cannot act, and voice errors.
- `src/androidTest/java/com/fghbuild/gomode/voice/GlassesVoiceTranscriptTest.kt`: Voice over WebRTC with fake Halo and Even G2 glasses: the voice screen and tool content on them, and their gestures.
- `src/androidTest/java/com/fghbuild/gomode/voice/Lfm3ModelAcceptanceTest.kt`: Exercises the custom LFM3 bundle with real tool calls, conversation reset and long-context retrieval.
- `src/androidTest/java/com/fghbuild/gomode/voice/LocalToolValidationTest.kt`: Verifies JSON Schema resources, reference resolution, and exact numeric validation on Android.
- `src/androidTest/java/com/fghbuild/gomode/voice/MicrophoneAudioSourceTest.kt`: Exercises real microphone PCM delivery across playback, recognition restart, and mute cleanup.
- `src/androidTest/java/com/fghbuild/gomode/voice/MixedSpeechSessionTest.kt`: Exercises WebRTC sessions whose recognition and speech run on different sides, and async tool cancellation.
- `src/androidTest/java/com/fghbuild/gomode/voice/ModelFreeSpeechRule.kt`: Owns a fresh, temporary platform recognizer and restores the test APK's microphone permission.
- `src/androidTest/java/com/fghbuild/gomode/voice/ModelFreeSpeechRuleTest.kt`: Verifies temporary speech setup restores permission even when the test fails.
- `src/androidTest/java/com/fghbuild/gomode/voice/NotificationsVoiceToolTest.kt`: A WebRTC call through the controlled gateway reads shell notifications with only access granted, and dismisses one.
- `src/androidTest/java/com/fghbuild/gomode/voice/ProviderMediaSessionTest.kt`: A provider-media choice streams Android's WebRTC peer to fake or opted-in real GPT-Live: playback, muting, tools.
- `src/androidTest/java/com/fghbuild/gomode/voice/ServerVoiceSwitchTest.kt`: Exercises one gateway conversation across retained services, focus changes, and identity readiness.
- `src/androidTest/java/com/fghbuild/gomode/voice/SpeechTextFilterSessionTest.kt`: Exercises streamed speech filtering and raw transcripts on an emulator with controlled device speech.
- `src/androidTest/java/com/fghbuild/gomode/voice/SyntheticToneStream.kt`: A generated voice audio stream: real-time 10 ms frames of 16 kHz PCM, silent until a test sounds its tone.
- `src/androidTest/java/com/fghbuild/gomode/voice/TelecomAudioSelectionTest.kt`: Emulator coverage for pre-call Telecom audio selection and route retention after hang-up.
- `src/androidTest/java/com/fghbuild/gomode/voice/ThinkingEarconTest.kt`: Exercises live piano performance, pending-start cancellation, worker drainage, and rapid replacement.
- `src/androidTest/java/com/fghbuild/gomode/voice/VoiceAudioSourceSessionTest.kt`: Drives device recognition and the WebRTC microphone track from synthetic PCM and fake glasses, switching mid-call.
- `src/androidTest/java/com/fghbuild/gomode/voice/VoicePanelTest.kt`: Compose UI tests for Go Mode voice controls, activity, and transcript layout.
- `src/debug/java/com/fghbuild/gomode/glasses/LockedVoiceScenarioActivity.kt`: Drives the glasses voice gesture on a locked phone outside instrumentation, for scripts/android_e2e.py.
- `src/debug/java/com/fghbuild/gomode/voice/CarDialLaunchProbeActivity.kt`: Measures microphone foreground eligibility above keyguard without exposing hosted content or capturing audio.
- `src/debug/java/com/fghbuild/gomode/voice/CarDialLaunchProbeService.kt`: Reproduces Android's lack of pending-dial cancellation notification in an isolated debug prototype.
- `src/main/java/com/fghbuild/gomode/GoModeApplication.kt`: Keeps native shell owners across Activity replacement without initializing unused owners during shutdown.
- `src/main/java/com/fghbuild/gomode/MainActivity.kt`: Hosts the ordinary shell, authorized car calls, the glasses notification's Talk, and notification navigation.
- `src/main/java/com/fghbuild/gomode/data/GlassesDevice.kt`: The glasses Go Mode connects to: a Halo by address, or an Even G2 pair by both arms.
- `src/main/java/com/fghbuild/gomode/data/SettingsRepository.kt`: Persisted Go Mode service-instance settings backed by DataStore preferences.
- `src/main/java/com/fghbuild/gomode/glasses/EvenG2Glasses.kt`: Even G2's GlassesDisplay: a stock firmware text container, or the whole panel, images, and buzzer on Faceclaw firmware.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesAction.kt`: The shell actions that glasses gestures trigger, and the one map from each model's gestures to them.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesBattery.kt`: The batteries connected glasses report: the glasses' and the charging case's level and whether it charges.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesCompanion.kt`: The saved glasses' companion device association, through which Android wakes Go Mode when they come back.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesCompanionService.kt`: Android binds it when the saved glasses come back; it starts the glasses owner, which reconnects them.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesDisplay.kt`: Host-neutral contract for showing text and images on one pair of glasses, its gestures, microphone, and sensors.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesImageLayout.kt`: Sizes the images Go Mode draws for glasses: their box and text size, white text, and white icons.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesInput.kt`: The glasses input Go Mode lists for the wearer: gestures, head nods and shakes, and system events, with where each came from.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesLogo.kt`: Animates the Go Mode logo on glasses: a ring closing on a check, an arc orbiting while voice connects, a collapse.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesNotifications.kt`: Shows each new notification of the apps the user does not block on connected glasses, and pins a live one during voice.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesOwner.kt`: Owns the one pair of glasses across Activities: scanning, the saved device, auto-connect, reconnection, frames, input.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesRecording.kt`: Records a few seconds of a glasses microphone to a WAV file, so the owner can hear whether it is intelligible.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesSensors.kt`: The sensors connected glasses report and their latest readings: worn, head, accelerometer, light, and compass.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesService.kt`: Foreground service that holds the process while a glasses link runs; its notification offers Talk and Disconnect.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesTranscript.kt`: Picks the voice conversation lines and status line that fit on glasses and feeds them while a session runs.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesVoiceImage.kt`: Draws the voice screen on glasses that draw images: the conversation above a status row of an icon and its words.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesVoiceMicrophone.kt`: Offers the worn glasses' microphone to voice, and reports whether a Bluetooth headset or speaker is connected.
- `src/main/java/com/fghbuild/gomode/glasses/GlassesWidget.kt`: Checks a server's gomode://widget against the bounds of widget.go and decodes its icons for the voice image.
- `src/main/java/com/fghbuild/gomode/glasses/HaloGlasses.kt`: Halo's GlassesDisplay: Go Mode's Lua app draws text and image pages rasterized on the phone and reports presses.
- `src/main/java/com/fghbuild/gomode/glasses/HeadGestures.kt`: Turns glasses motion into head gestures: a nod says yes, a shake says no.
- `src/main/java/com/fghbuild/gomode/notifications/NotificationCaptureService.kt`: Notification listener that feeds every unblocked app's notifications to the application's in-memory store.
- `src/main/java/com/fghbuild/gomode/notifications/PhoneNotifications.kt`: Holds the active notifications of every unblocked app, in memory only, while notification access lasts.
- `src/main/java/com/fghbuild/gomode/service/CredentialedHTTPClient.kt`: Provides an HTTP client that keeps manually supplied service credentials on the original request.
- `src/main/java/com/fghbuild/gomode/service/DefaultNetworkMonitor.kt`: Tracks the default route this app can use, without requiring public Internet validation for local services.
- `src/main/java/com/fghbuild/gomode/service/ModelContext.kt`: Joins server-owned model texts within budgets and bounds Unicode text; no envelopes reach the model.
- `src/main/java/com/fghbuild/gomode/service/ServiceCatalog.kt`: Owns retained-service discovery, background alerts, conversation-scoped context streams, and tool routing.
- `src/main/java/com/fghbuild/gomode/service/ServiceCatalogTools.kt`: Stable shell tools discover and dispatch the active service's tools without changing model declarations.
- `src/main/java/com/fghbuild/gomode/service/ServiceMonitor.kt`: Owns independent advertised model resources or background alerts with cancellable stream lifetimes.
- `src/main/java/com/fghbuild/gomode/service/ServiceNotificationPublisher.kt`: Reconciles native service alerts and creates source-specific, same-origin notification destinations.
- `src/main/java/com/fghbuild/gomode/service/ServiceResourceRead.kt`: Transports opaque public server context with private response ordering.
- `src/main/java/com/fghbuild/gomode/service/ServiceResources.kt`: Discovers server-advertised model resources and joins their known texts for the model.
- `src/main/java/com/fghbuild/gomode/service/ServiceSettings.kt`: Service discovery client, URL helpers, and compatibility checks for the Go Mode root settings document.
- `src/main/java/com/fghbuild/gomode/service/VoiceTokenClient.kt`: Fetches a host-issued scoped authorization block for standalone voice gateways.
- `src/main/java/com/fghbuild/gomode/ui/GoModeApp.kt`: Root Compose surface coordinating service shells, permissions, timed voice startup, and recovery.
- `src/main/java/com/fghbuild/gomode/ui/glasses/GlassesInputsScreen.kt`: Compose screen for trying glasses input: the latest gestures, mirrored on the glasses, a recording, and the sensors.
- `src/main/java/com/fghbuild/gomode/ui/glasses/GlassesScreen.kt`: Compose glasses screen: scans for Halo and Even G2, connects, forgets, and sets auto-connect through GlassesOwner.
- `src/main/java/com/fghbuild/gomode/ui/settings/CarCallerIDSetting.kt`: Imports the last-server and all saved-server Bluetooth contacts together.
- `src/main/java/com/fghbuild/gomode/ui/settings/CarDialSetting.kt`: Offers explicit system call-redirection selection and reports its current prerequisites.
- `src/main/java/com/fghbuild/gomode/ui/settings/DeviceSpeakingVoiceSetting.kt`: Local speaking-voice dropdown: the engine default first, then installed voices of the voice language.
- `src/main/java/com/fghbuild/gomode/ui/settings/DeviceSpeechRateSetting.kt`: Device speaking-speed dropdown with the web's speed steps and persistence errors.
- `src/main/java/com/fghbuild/gomode/ui/settings/ModelDownloadSetting.kt`: Shows local-model downloads, storage, confirmed deletion and load diagnostics in native settings.
- `src/main/java/com/fghbuild/gomode/ui/settings/ModelLoadDiagnosticsSetting.kt`: Discloses persisted model-load timing, sampled memory and correlated Android exit diagnostics.
- `src/main/java/com/fghbuild/gomode/ui/settings/NotificationsSetting.kt`: Shows notification access, opens Android's grant page, and picks the apps whose notifications Go Mode skips.
- `src/main/java/com/fghbuild/gomode/ui/settings/ServiceStatus.kt`: Connection feedback that native settings show on one saved service.
- `src/main/java/com/fghbuild/gomode/ui/settings/ServicesSetting.kt`: Saved services as cards that edit in place, with unique aliases and URLs and confirmed deletion.
- `src/main/java/com/fghbuild/gomode/ui/settings/SettingsChipsScope.kt`: Wrapping filter chip setting with its label above, a leading check on the current chip, a hint, and its error.
- `src/main/java/com/fghbuild/gomode/ui/settings/SettingsEdits.kt`: Owns native settings drafts, validation, and serialized autosave before navigation.
- `src/main/java/com/fghbuild/gomode/ui/settings/SettingsGrid.kt`: Lays settings fields in equal columns at least 256 dp wide, like the web's auto-fill grid; narrow screens stack them.
- `src/main/java/com/fghbuild/gomode/ui/settings/SettingsPickerMenu.kt`: Outlined dropdown setting with its label above, a checked current item, and the error it owns.
- `src/main/java/com/fghbuild/gomode/ui/settings/SettingsScreen.kt`: Autosaved native service and voice settings with explicit service creation and Back navigation.
- `src/main/java/com/fghbuild/gomode/ui/settings/SpeakingVoiceSetting.kt`: Gateway speaking-voice dropdown with the effective voice checked and persistence errors.
- `src/main/java/com/fghbuild/gomode/ui/settings/VoiceSetupSetting.kt`: Native voice setup: all-in-one or separate stages in pipeline order, with per-control errors.
- `src/main/java/com/fghbuild/gomode/ui/theme/Theme.kt`: Material theme for the Go Mode Android shell.
- `src/main/java/com/fghbuild/gomode/ui/web/FrontendPreparation.kt`: Owns document-bound frontend preparation and authenticated native voice-lifetime publication.
- `src/main/java/com/fghbuild/gomode/ui/web/FrontendVoiceTools.kt`: Origin-scoped frontend declarations and conversation-bound asynchronous WebView tool dispatch.
- `src/main/java/com/fghbuild/gomode/ui/web/ServiceBearerStore.kt`: Holds hosted-service auth signals in memory for native requests to the active service origin.
- `src/main/java/com/fghbuild/gomode/ui/web/ServiceShellOwner.kt`: Owns retained service pages and their catalog across calls and Activity replacement.
- `src/main/java/com/fghbuild/gomode/ui/web/ServiceShellSession.kt`: Owns saved-service authentication, navigation, page generations, bootstrap, load, and frontend tools.
- `src/main/java/com/fghbuild/gomode/ui/web/WebMediaPermissions.kt`: Coordinates hosted camera and microphone access with Android runtime permissions.
- `src/main/java/com/fghbuild/gomode/ui/web/WebShellScreen.kt`: WebView shell with host state, origin-scoped auth, and frontend voice tools.
- `src/main/java/com/fghbuild/gomode/voice/CarCallerID.kt`: Stable Bluetooth call identifiers and display formatting for car contacts.
- `src/main/java/com/fghbuild/gomode/voice/CarContactsProvider.kt`: Shares only exported car contact cards with Android's contact importer.
- `src/main/java/com/fghbuild/gomode/voice/CarDialRedirectionService.kt`: Starts native voice for exact server or last-server dials when the user enables call redirection.
- `src/main/java/com/fghbuild/gomode/voice/CarDialVoiceOwner.kt`: Owns system-dial requests, native startup, live voice context, and call lifetime across Activity replacement.
- `src/main/java/com/fghbuild/gomode/voice/ControlChannel.kt`: The native end of a voice gateway control WebSocket: counts messages and resumes a dropped connection.
- `src/main/java/com/fghbuild/gomode/voice/ConversationVoiceSession.kt`: Joins a voice session to its VoiceConversation: attempts, tool dispatch, pending context, and teardown.
- `src/main/java/com/fghbuild/gomode/voice/DeviceSpeech.kt`: On-device speech recognition and synthesis for client-owned voice stages.
- `src/main/java/com/fghbuild/gomode/voice/DeviceSpeechTurns.kt`: Device speech parts shared by text and WebRTC sessions: streamed synthesis, thinking music, and recognition drafts.
- `src/main/java/com/fghbuild/gomode/voice/DeviceVoiceSession.kt`: Owns device speech and routes text turns to the selected local engine or voice gateway.
- `src/main/java/com/fghbuild/gomode/voice/GatewayVoiceChoices.kt`: Discovers gateway voice choices, explains gateway HTTP failures, and resolves the saved setup.
- `src/main/java/com/fghbuild/gomode/voice/GlassesVoiceOwner.kt`: Starts voice from the glasses' voice gesture while no Go Mode Activity is started, including on a locked phone.
- `src/main/java/com/fghbuild/gomode/voice/HuggingFaceModelRelease.kt`: Resolves a published Hugging Face file once and retains its immutable download pin across worker retries.
- `src/main/java/com/fghbuild/gomode/voice/Lfm3Reply.kt`: Parses LFM3 XML tool calls before any generated text reaches speech or tool dispatch.
- `src/main/java/com/fghbuild/gomode/voice/LocalEngineTurn.kt`: Turn input, session context, and usage that LocalLlmEngine exchanges with its owners.
- `src/main/java/com/fghbuild/gomode/voice/LocalLlmEngine.kt`: Local Gemma and LFM3 conversations with validated tools and serialized native inference.
- `src/main/java/com/fghbuild/gomode/voice/LocalModelDownloads.kt`: Observes model downloads, storage and deletion, serializing file access across worker replacement.
- `src/main/java/com/fghbuild/gomode/voice/LocalModelLoadDiagnostics.kt`: Persists bounded load-stage memory samples and correlates interrupted loads with Android process exits.
- `src/main/java/com/fghbuild/gomode/voice/LocalModelOwner.kt`: Owns local model preparation and drained replacement across activity and voice lifetimes.
- `src/main/java/com/fghbuild/gomode/voice/McpClient.kt`: MCP transport sends private request metadata and keeps decoder diagnostics out of model-visible errors.
- `src/main/java/com/fghbuild/gomode/voice/MicrophoneAudioSource.kt`: Owns continuous recognizer PCM from the selected voice source and its bounded delivery.
- `src/main/java/com/fghbuild/gomode/voice/MicrophoneDucking.kt`: Reduces outgoing microphone amplitude during assistant speech without disabling interruptions.
- `src/main/java/com/fghbuild/gomode/voice/MicrophoneLevel.kt`: Converts captured PCM and WebRTC RMS into a consistent, speech-sensitive microphone meter.
- `src/main/java/com/fghbuild/gomode/voice/ModelArtifact.kt`: Defines verified model artifacts and their public Hugging Face release URLs.
- `src/main/java/com/fghbuild/gomode/voice/ModelDownloadFormat.kt`: Formats model download sizes and percentages for native UI and notifications.
- `src/main/java/com/fghbuild/gomode/voice/ModelDownloadWorker.kt`: Installs local models in durable foreground work with bounded progress and resumable network recovery.
- `src/main/java/com/fghbuild/gomode/voice/ModelInstaller.kt`: Streams and resumes pinned model artifacts, publishing files only after size and SHA-256 verification.
- `src/main/java/com/fghbuild/gomode/voice/NativeVoiceTools.kt`: Native voice tool declarations and dispatch for call control, saved server selection, and phone notifications.
- `src/main/java/com/fghbuild/gomode/voice/NotificationTools.kt`: Voice tools that read the unblocked apps' notifications and dismiss one when asked, and their context section.
- `src/main/java/com/fghbuild/gomode/voice/PlaybackReport.kt`: Reads the remote audio's playout counters from WebRTC stats into the peer.playback report of a provider peer.
- `src/main/java/com/fghbuild/gomode/voice/RtcStreamCapture.kt`: Transmits a selected voice audio stream on the WebRTC microphone track in place of the phone microphone.
- `src/main/java/com/fghbuild/gomode/voice/ServiceMcp.kt`: Prepares a service's MCP tools independently of its voice gateway configuration.
- `src/main/java/com/fghbuild/gomode/voice/SpeechLanguage.kt`: Checks and downloads the selected on-device speech language without opening the microphone.
- `src/main/java/com/fghbuild/gomode/voice/SpeechLanguageRecovery.kt`: Explains selected speech-language readiness and offers explicit installation and settings actions.
- `src/main/java/com/fghbuild/gomode/voice/SpeechTextFilter.kt`: Removes the supported Markdown subset from streamed text for client-owned speech.
- `src/main/java/com/fghbuild/gomode/voice/TelecomCallController.kt`: Android Telecom self-managed call controller.
- `src/main/java/com/fghbuild/gomode/voice/ThinkingEarcon.kt`: Streams the shared piano score while a voice turn is thinking.
- `src/main/java/com/fghbuild/gomode/voice/ThinkingPiano.kt`: Synthesizes the shared piano score with bounded voices, pedal release, and warm feedback echoes.
- `src/main/java/com/fghbuild/gomode/voice/ThinkingScore.kt`: Loads the shared note score and piano timbre used by native and browser thinking audio.
- `src/main/java/com/fghbuild/gomode/voice/ToolCallValidator.kt`: Validates native tool arguments against advertised JSON Schemas without changing values or fetching references.
- `src/main/java/com/fghbuild/gomode/voice/VoiceAudioSource.kt`: The PCM source voice hears: the phone microphone by default, or a stream such as glasses' microphones.
- `src/main/java/com/fghbuild/gomode/voice/VoiceCallController.kt`: Android Telecom self-managed call boundary for a voice session.
- `src/main/java/com/fghbuild/gomode/voice/VoiceChime.kt`: Plays native voice-mode start and end notes, each as its event happens, on the glasses' buzzer or the phone.
- `src/main/java/com/fghbuild/gomode/voice/VoiceConversation.kt`: Owns voice conversation identities, scoped context streams, and gateway authorization.
- `src/main/java/com/fghbuild/gomode/voice/VoiceErrors.kt`: Fixed voice failure messages and the description of an unexpected failure.
- `src/main/java/com/fghbuild/gomode/voice/VoiceIssueList.kt`: Renders voice problems as one line or a bulleted list beside one X that clears them all.
- `src/main/java/com/fghbuild/gomode/voice/VoiceIssues.kt`: Owns the Android voice problem list: one entry per source key, raised and resolved by its source.
- `src/main/java/com/fghbuild/gomode/voice/VoiceOverlay.kt`: Full-width bottom shell panel composable: settings, voice controls, status, and transcript display.
- `src/main/java/com/fghbuild/gomode/voice/VoiceService.kt`: Foreground service that keeps voice active while using the microphone.
- `src/main/java/com/fghbuild/gomode/voice/VoiceSession.kt`: Manages Go Mode voice gateway sessions via WebRTC, service MCP tools, and Android audio routing.
- `src/main/java/com/fghbuild/gomode/voice/VoiceSessionController.kt`: Shared voice controller and buffering of service context changes and actionable alerts.
- `src/main/java/com/fghbuild/gomode/voice/VoiceSetup.kt`: Resolves the active service into gateway endpoints, authorization, MCP tools, and voice context.
- `src/main/java/com/fghbuild/gomode/voice/VoiceStartupTiming.kt`: Tracks monotonic stages and progress-aware readiness budgets for native voice startup.
- `src/main/java/com/fghbuild/gomode/voice/VoiceTextFlow.kt`: Flows baseline-aligned voice usage metrics after the final line of text.
- `src/main/java/com/fghbuild/gomode/voice/VoiceUsage.kt`: Carries gateway usage snapshots across automatic reconnects in one conversation.
- `src/test/java/com/fghbuild/gomode/CoroutineDumpConfigurer.kt`: Lets a Robolectric test's runTest timeout print every live coroutine and where it suspended.
- `src/test/java/com/fghbuild/gomode/ModelDownloadUiTest.kt`: Exercises model download controls, recovery and active-voice guards with controlled installation state.
- `src/test/java/com/fghbuild/gomode/VoiceChoicesSettingsTest.kt`: Exercises the gateway voice setup: discovery, each stage combination, the on-device constraint, and errors.
- `src/test/java/com/fghbuild/gomode/VoiceSettingsTest.kt`: Compose tests for the voice setup without a gateway, language, display toggles, and the active-session guard.
- `src/test/java/com/fghbuild/gomode/data/SettingsRepositoryTest.kt`: Unit tests for Go Mode service-instance settings.
- `src/test/java/com/fghbuild/gomode/glasses/AnimatedWebp.kt`: Writes an animated lossless WebP from frames that Bitmap.compress encodes, since Android encodes only still WebP.
- `src/test/java/com/fghbuild/gomode/glasses/EvenG2GlassesTest.kt`: Tests EvenG2Glasses against fake G2 firmware: the display each firmware gets, and the GlassesException each close cause becomes.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesAnimationCaptureTest.kt`: Records Go Mode's glasses animations on fake Faceclaw Even G2 glasses as animated WebP in build/glasses-animations.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesCompanionTest.kt`: Tests the glasses' companion association: asked on connect, waking the owner for the saved glasses only, and removal.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesDisplayTest.kt`: Tests fitImage: an image larger than the display shrinks to fit with its aspect ratio; one that fits stays as it is.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesLogoTest.kt`: Tests the logo's frames: the greeting's ring over the name or typed text, the farewell's collapse or erasure.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesNotificationsTest.kt`: Tests phone notifications on fake glasses: what shows, when, in which order, above what, how, and the setting.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesOwnerTest.kt`: Tests the app-scoped glasses owner against fake Halo and Even G2 transports: connect, reconnect, failures, switching.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesRecordingTest.kt`: Recordings of a glasses microphone: a WAV file of the requested length, or of what came before the audio stopped.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesServiceTest.kt`: Tests that the glasses foreground service runs while a link runs, and its notification's Talk and Disconnect.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesTranscriptTest.kt`: Tests glasses transcript lines, held tool content, its scrolled screens and server inputs, frames, and clearing.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesVoiceImageTest.kt`: Tests the voice image on Halo and Faceclaw: the status and its wrap, the clock, the conversation's scroll, circles.
- `src/test/java/com/fghbuild/gomode/glasses/GlassesVoiceMicrophoneTest.kt`: Tests that voice hears fake Even G2 glasses unless a Bluetooth headset is connected, and the phone after they drop.
- `src/test/java/com/fghbuild/gomode/glasses/HaloEmulatorRenderingTest.kt`: Runs Go Mode's Halo app once after a stop in the Brilliant Halo Lua emulator: it draws text and images, and reports presses.
- `src/test/java/com/fghbuild/gomode/glasses/HeadGestureDetectorTest.kt`: Tests nods and shakes in readings recorded on a pair and in synthetic ones: glances, drift, debounce.
- `src/test/java/com/fghbuild/gomode/notifications/PhoneNotificationsTest.kt`: Tests the notification store: the blocklist, its bound, and the order of posts, updates, and removals.
- `src/test/java/com/fghbuild/gomode/notifications/StatusBarNotifications.kt`: Builds the StatusBarNotification Android would deliver for another app's post, for Robolectric tests.
- `src/test/java/com/fghbuild/gomode/service/DefaultNetworkMonitorTest.kt`: Verifies default route changes, blocked access, local networks, registration cleanup, and retired callback isolation.
- `src/test/java/com/fghbuild/gomode/service/ServiceCatalogTest.kt`: Tests independent discovery, authority-bound conversation context, cancellation, and startup request budgets.
- `src/test/java/com/fghbuild/gomode/service/ServiceFixture.kt`: Reads the known test server's item fixture without imposing its shape on production clients.
- `src/test/java/com/fghbuild/gomode/service/ServiceMonitorTest.kt`: Tests advertised resource isolation, ordered reconciliation, stream recovery, and native alert ownership.
- `src/test/java/com/fghbuild/gomode/service/ServiceNotificationPublisherTest.kt`: Tests source-specific notification intents, same-origin destinations, and authoritative alert reconciliation.
- `src/test/java/com/fghbuild/gomode/service/ServiceResourcesTest.kt`: Verifies opaque server resource contents, private ordering, and bounded model outcomes.
- `src/test/java/com/fghbuild/gomode/service/ServiceSettingsClientTest.kt`: Unit tests for Go Mode service settings fetching and compatibility validation.
- `src/test/java/com/fghbuild/gomode/service/VoiceTokenClientTest.kt`: Tests host-issued scoped voice token retrieval for standalone gateway sessions.
- `src/test/java/com/fghbuild/gomode/ui/GoModeAppTest.kt`: Unit tests for Go Mode shell recovery and voice account changes.
- `src/test/java/com/fghbuild/gomode/ui/PendingMicrophoneVoiceStartTest.kt`: Verifies timed microphone permission starts cannot authorize unprepared or replacement frontend identities.
- `src/test/java/com/fghbuild/gomode/ui/settings/CarDialSettingTest.kt`: Tests dial-to-start prerequisites, role selection, and role loss without Android's dialogs.
- `src/test/java/com/fghbuild/gomode/ui/settings/NotificationsSettingTest.kt`: Tests the notification setting: access state on resume, Android's grant pages, and the app blocklist.
- `src/test/java/com/fghbuild/gomode/ui/settings/SettingsEditsTest.kt`: Tests native settings autosave validation, explicit creation, active-session guards, and failed-write recovery.
- `src/test/java/com/fghbuild/gomode/ui/web/FrontendPreparationTest.kt`: Verifies document and identity challenges revoke delayed frontend preparation.
- `src/test/java/com/fghbuild/gomode/ui/web/FrontendVoiceToolsTest.kt`: Tests native frontend voice dispatch, page ownership, and session cancellation.
- `src/test/java/com/fghbuild/gomode/ui/web/HostedWebViewShadows.kt`: Robolectric WebView shadows that advertise the page-isolation features hosted service pages require.
- `src/test/java/com/fghbuild/gomode/ui/web/ServiceBearerStoreTest.kt`: Tests active-service and WebView-origin checks for in-memory auth messages.
- `src/test/java/com/fghbuild/gomode/ui/web/ServiceShellOwnerTest.kt`: Verifies bounded page and manifest recovery across startup failures and route changes, and live-page retention.
- `src/test/java/com/fghbuild/gomode/ui/web/ServiceShellSessionTest.kt`: Tests saved-service shell state ownership, replacement generations, and closed-entry authorization.
- `src/test/java/com/fghbuild/gomode/ui/web/WebMediaPermissionsTest.kt`: Tests runtime permission prompting and page ownership for hosted camera and microphone access.
- `src/test/java/com/fghbuild/gomode/ui/web/WebShellScreenTest.kt`: Unit tests for Go Mode WebView recovery and new-window routing helpers.
- `src/test/java/com/fghbuild/gomode/voice/CarCallerIDTest.kt`: Tests reserved car contact numbers and Android HFP address sanitization.
- `src/test/java/com/fghbuild/gomode/voice/CarDialRedirectionServiceTest.kt`: Verifies cold local settings get a bounded redirection budget and service destruction cancels the wait.
- `src/test/java/com/fghbuild/gomode/voice/CarDialRedirectionTest.kt`: Verifies exact caller-identifier matching without converting ordinary dialing into Go Mode calls.
- `src/test/java/com/fghbuild/gomode/voice/CarDialVoiceOwnerTest.kt`: Tests bounded dial authority, duplicate suppression, Activity replacement, role revocation, and startup deadlines.
- `src/test/java/com/fghbuild/gomode/voice/ControlChannelTest.kt`: Tests the control WebSocket channel: its upgrade request, resume, replay, and the close codes that end it.
- `src/test/java/com/fghbuild/gomode/voice/DeviceSpeechTest.kt`: Tests Android recognition partial-result requests, revisions, callback isolation, and the saved local voice.
- `src/test/java/com/fghbuild/gomode/voice/DeviceVoiceSessionTest.kt`: Unit tests for the on-device text voice session state machine and helpers.
- `src/test/java/com/fghbuild/gomode/voice/GlassesVoiceOwnerTest.kt`: Tests which glasses voice gestures start background voice, which leave the shell, and the notices of the rest.
- `src/test/java/com/fghbuild/gomode/voice/HuggingFaceModelReleaseTest.kt`: Verifies immutable Hugging Face release discovery, retry pinning, and rejected or cancelled metadata requests.
- `src/test/java/com/fghbuild/gomode/voice/Lfm3ReplyTest.kt`: Tests XML argument types, malformed-call rejection, and speech isolation for LFM3.
- `src/test/java/com/fghbuild/gomode/voice/LocalLlmEngineTest.kt`: Tests native LiteRT tool declarations, manual tool-result rounds, and local model lifecycle.
- `src/test/java/com/fghbuild/gomode/voice/LocalModelDownloadsTest.kt`: Verifies immediate cancellation cannot be overtaken by a delayed download submission.
- `src/test/java/com/fghbuild/gomode/voice/LocalModelLoadDiagnosticsTest.kt`: Verifies durable model-load stages, failure privacy and time/PID-correlated Android exit recovery.
- `src/test/java/com/fghbuild/gomode/voice/LocalModelOwnerTest.kt`: Tests startup prefill reuse, invalidation, retry, and drained single-owner native replacement.
- `src/test/java/com/fghbuild/gomode/voice/McpClientTest.kt`: Tests native MCP requests, tool result normalization, and SSE configuration.
- `src/test/java/com/fghbuild/gomode/voice/MicrophoneAudioSourceTest.kt`: Tests bounded PCM delivery during recognition stalls, utterance restarts, and voice source switches.
- `src/test/java/com/fghbuild/gomode/voice/MicrophoneDuckingTest.kt`: Verifies continuous microphone gain ramps across PCM chunks, reversals, and sample-rate changes.
- `src/test/java/com/fghbuild/gomode/voice/MicrophoneLevelTest.kt`: Tests quiet-speech visibility, signed capture samples, and WebRTC silence and remote-audio exclusion.
- `src/test/java/com/fghbuild/gomode/voice/ModelDownloadFormatTest.kt`: Verifies download precision across small transfers, unit boundaries and locales.
- `src/test/java/com/fghbuild/gomode/voice/ModelDownloadWorkerTest.kt`: Exercises foreground worker platform refusal and cancellation cleanup ordering.
- `src/test/java/com/fghbuild/gomode/voice/ModelInstallerTest.kt`: Tests integrity, HTTP range recovery, and cancellation drainage using bounded model fixtures.
- `src/test/java/com/fghbuild/gomode/voice/ModelWorkManagerFixture.kt`: Owns and drains WorkManager's test executor before closing its in-memory database.
- `src/test/java/com/fghbuild/gomode/voice/NativeVoiceToolsTest.kt`: Tests native tool availability, call control, server selection, arguments, and schema compatibility.
- `src/test/java/com/fghbuild/gomode/voice/NotificationToolsTest.kt`: Tests the notification tools: what reads list, their bounds, IDs, conversations, framing, and dismissals.
- `src/test/java/com/fghbuild/gomode/voice/PendingVoiceContextTest.kt`: Tests alert retention, size limits, and explicit native model wake-up.
- `src/test/java/com/fghbuild/gomode/voice/PlaybackReportTest.kt`: Tests that peer.playback carries the inbound audio's counters and waits until libwebrtc reports all of them.
- `src/test/java/com/fghbuild/gomode/voice/RtcStreamCaptureTest.kt`: Tests the stream sent in place of the WebRTC capture: resampling, its jitter buffer, and its latency bound.
- `src/test/java/com/fghbuild/gomode/voice/ShadowTransactionalTelecomManager.kt`: Accepts transactional Telecom calls, which Robolectric lacks, and records call-control requests and callbacks.
- `src/test/java/com/fghbuild/gomode/voice/SpeechLanguageTest.kt`: Tests language readiness, model-download outcomes, and cancellation against Android speech APIs.
- `src/test/java/com/fghbuild/gomode/voice/SpeechTextFilterTest.kt`: Tests shared speech-filter goldens, chunk independence, bounded streaming, and turn resets.
- `src/test/java/com/fghbuild/gomode/voice/TelecomCallControllerTest.kt`: Tests Telecom call disconnect callbacks and starting-endpoint fallback.
- `src/test/java/com/fghbuild/gomode/voice/TestHttp.kt`: Answers HTTP calls in test time: on the test scheduler, with no socket and no OkHttp thread.
- `src/test/java/com/fghbuild/gomode/voice/ThinkingEarconTest.kt`: Tests piano score continuity, bounded levels, loop playback, and chunk-independent synthesis.
- `src/test/java/com/fghbuild/gomode/voice/ToolCallValidatorTest.kt`: Tests advertised tool-schema constraints, exact numbers, dialects, and fail-closed schema preparation.
- `src/test/java/com/fghbuild/gomode/voice/VoiceAudioFocusTest.kt`: Tests voice session audio focus policy and callback wiring.
- `src/test/java/com/fghbuild/gomode/voice/VoiceAudioSourceTest.kt`: Tests that voice hears the offered stream unless Bluetooth or the call's pick overrides it; readers follow.
- `src/test/java/com/fghbuild/gomode/voice/VoiceChimeTest.kt`: Tests native voice-mode chime notes, their order, session lifecycle transitions, and stopping them with their owner.
- `src/test/java/com/fghbuild/gomode/voice/VoiceChoicesTest.kt`: Tests gateway setup resolution with the web rules, credential boundaries, withdrawn selections, and setup ownership.
- `src/test/java/com/fghbuild/gomode/voice/VoiceConversationTest.kt`: Tests gateway sponsorship, setup/recovery pinning, and synchronous multi-server identity admission.
- `src/test/java/com/fghbuild/gomode/voice/VoiceForegroundLeaseTest.kt`: Verifies disposing idle or superseded controllers cannot release another native surface's foreground call.
- `src/test/java/com/fghbuild/gomode/voice/VoiceIssueListTest.kt`: Compose tests for the voice panel's problem list: one line, bullets per key, resolution, and one X.
- `src/test/java/com/fghbuild/gomode/voice/VoiceOverlayTest.kt`: Unit tests for the Go Mode voice overlay status line and audio device icons.
- `src/test/java/com/fghbuild/gomode/voice/VoicePanelTranscriptTest.kt`: Compose tests for when the voice panel opens its transcript: on session start, unless glasses show it.
- `src/test/java/com/fghbuild/gomode/voice/VoiceRecording.kt`: Decodes and writes the voice eval recordings that internal/voicetest owns; its package comment defines the format.
- `src/test/java/com/fghbuild/gomode/voice/VoiceRecordingReplayTest.kt`: Replays each internal/voicetest recording through DeviceVoiceSession's text gateway path and compares its frames.
- `src/test/java/com/fghbuild/gomode/voice/VoiceScenario.kt`: Decodes the voice eval scenarios that internal/voicetest owns; its package comment defines the format.
- `src/test/java/com/fghbuild/gomode/voice/VoiceScenarioTest.kt`: Tests that the Android decoder reads every checked-in voice eval scenario and rejects what Go rejects.
- `src/test/java/com/fghbuild/gomode/voice/VoiceSessionControllerTest.kt`: Tests how a service sign-in change ends voice for active and idle sessions.
- `src/test/java/com/fghbuild/gomode/voice/VoiceSessionLifecycleTest.kt`: Tests voice startup failure attribution and rejection of callbacks from disconnected attempts.
- `src/test/java/com/fghbuild/gomode/voice/VoiceSessionTest.kt`: Unit tests for Go Mode voice session diagnostics and service URL resolution.
- `src/test/java/com/fghbuild/gomode/voice/VoiceStartupTimingTest.kt`: Verifies elapsed stage attribution, overall budgets, and sealed startup outcomes with controlled monotonic time.
- `src/test/java/com/fghbuild/gomode/voice/VoiceTranscriptTest.kt`: Unit tests for transcript entry merging across reasoning and spoken text.
- `src/test/java/com/fghbuild/gomode/voice/VoiceUsageTest.kt`: Tests idempotent usage snapshots, reconnect accounting and unknown metrics.
- `src/testFixtures/java/com/fghbuild/gomode/service/ServiceCatalogFixture.kt`: Routes catalog tool calls to the server each call names, for catalog routing tests.
- `src/testFixtures/java/com/fghbuild/gomode/testing/HttpResponses.kt`: Builds the HTTP responses that fake services and gateways answer with.
- `src/testFixtures/java/com/fghbuild/gomode/testing/MemoryPreferences.kt`: In-memory preferences DataStore shared by unit and instrumented tests.
- `src/testFixtures/java/com/fghbuild/gomode/ui/web/FrontendPreparationFixture.kt`: Signs pages in and completes their authenticated frontend preparation, for fixtures without a live frontend document.
- `src/testFixtures/java/com/fghbuild/gomode/voice/IdleRunner.kt`: A loaded local model runner that answers nothing, for tests that need an engine but no inference.
- `src/testFixtures/java/com/fghbuild/gomode/voice/LocalModelInstallationFixture.kt`: Supplies explicit model installation states, and a model owner without installed models, for voice fixtures.
<!-- END FILE INDEX -->
