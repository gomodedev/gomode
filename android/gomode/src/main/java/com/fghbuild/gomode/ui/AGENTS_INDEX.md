# Compose UI: app root, native settings, glasses screens, WebView shell, frontend preparation, theme

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `AppDetails.kt`: Opens Android's settings page for Go Mode, where the user changes permissions that Android no longer prompts for.
- `FailureDetails.kt`: States a service failure as an action and its cause, and discloses its raw detail collapsed for users who fix it.
- `GoModeApp.kt`: Root Compose surface coordinating service shells, permissions, timed voice startup, and recovery.
- `LabeledIconButton.kt`: An icon button whose name shows in a tooltip, for actions that an icon conveys without words.
- `LocalNetworkPermission.kt`: Asks once for local network access on Android 17 and later, as soon as a service is saved.
- `glasses/GlassesInputsScreen.kt`: Compose screen for trying glasses input: the latest gestures, mirrored on the glasses, a recording, and the sensors.
- `glasses/GlassesScreen.kt`: Compose glasses screen: scans for Halo and Even G2, connects, forgets, and sets auto-connect through GlassesOwner.
- `settings/CarContactsSetting.kt`: Imports the last-server and all saved-server Bluetooth contacts together.
- `settings/DeviceSpeakingVoiceSetting.kt`: Local speaking-voice dropdown: the engine default first, then installed voices of the voice language.
- `settings/DeviceSpeechRateSetting.kt`: Device speaking-speed dropdown with the web's speed steps and persistence errors.
- `settings/DialSetting.kt`: Offers explicit system call-redirection selection and reports its current prerequisites.
- `settings/ModelDownloadSetting.kt`: Shows local-model downloads, storage, confirmed deletion and load diagnostics in native settings.
- `settings/ModelLoadDiagnosticsSetting.kt`: Discloses persisted model-load timing, sampled memory and correlated Android exit diagnostics.
- `settings/NotificationsSetting.kt`: Shows notification access, opens Android's grant page, and picks the apps whose notifications Go Mode skips.
- `settings/ServiceStatus.kt`: Connection feedback that native settings show on one saved service.
- `settings/ServicesSetting.kt`: Saved services as cards that edit in place, with unique aliases and URLs and confirmed deletion.
- `settings/SettingsChipsScope.kt`: Wrapping filter chip setting with its label above, a leading check on the current chip, a hint, and its error.
- `settings/SettingsEdits.kt`: Owns native settings drafts, validation, and serialized autosave before navigation.
- `settings/SettingsGrid.kt`: Lays settings fields in equal columns at least 256 dp wide, like the web's auto-fill grid; narrow screens stack them.
- `settings/SettingsPickerMenu.kt`: Outlined dropdown setting with its label above, a checked current item, and the error it owns.
- `settings/SettingsScreen.kt`: Autosaved native service and voice settings with explicit service creation and Back navigation.
- `settings/SpeakingVoiceSetting.kt`: Gateway speaking-voice dropdown with the effective voice checked and persistence errors.
- `settings/VoiceSetupSetting.kt`: Native voice setup: all-in-one or separate stages in pipeline order, with per-control errors.
- `theme/Theme.kt`: Material theme for the Go Mode Android shell.
- `web/FrontendPreparation.kt`: Owns document-bound frontend preparation and authenticated native voice-lifetime publication.
- `web/FrontendVoiceTools.kt`: Origin-scoped frontend declarations and conversation-bound asynchronous WebView tool dispatch.
- `web/ServiceBearerStore.kt`: Holds hosted-service auth signals in memory for native requests to the active service origin.
- `web/ServiceShellOwner.kt`: Owns retained service pages, their catalog, and Settings' drafts across calls and Activity replacement.
- `web/ServiceShellSession.kt`: Owns saved-service authentication, navigation, page generations, bootstrap, load, and frontend tools.
- `web/WebMediaPermissions.kt`: Coordinates hosted camera and microphone access with Android runtime permissions.
- `web/WebShellScreen.kt`: WebView shell with host state, origin-scoped auth, and frontend voice tools.
