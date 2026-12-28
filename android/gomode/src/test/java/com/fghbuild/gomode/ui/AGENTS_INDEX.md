# UI unit tests: app recovery, settings, WebView shell sessions, frontend voice tools, media permissions

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `GoModeAppTest.kt`: Unit tests for Go Mode shell recovery and voice account changes.
- `LocalNetworkPermissionTest.kt`: Tests that the shell asks for local network access once a service is saved, only where it may, and never
- `PendingMicrophoneVoiceStartTest.kt`: Verifies timed microphone permission starts cannot authorize unprepared or replacement frontend identities.
- `ShellRecoveryStripTest.kt`: Tests the shell's recovery card: Details disclosure, the voice line by cause, the local network hint, and the server switch.
- `glasses/GlassesAssociationOfferTest.kt`: Tests the glasses screen's offer to restore a missing companion association.
- `settings/DialSettingTest.kt`: Tests dial-to-start prerequisites, role selection, and role loss without Android's dialogs.
- `settings/NotificationsSettingTest.kt`: Tests the notification setting: access state on resume, Android's grant pages, and the app blocklist.
- `settings/SettingsEditsTest.kt`: Tests native settings autosave validation, explicit creation, active-session guards, and failed-write recovery.
- `web/FrontendPreparationTest.kt`: Verifies document and identity challenges revoke delayed frontend preparation.
- `web/FrontendVoiceToolsTest.kt`: Tests native frontend voice dispatch, page ownership, and session cancellation.
- `web/HostedWebViewShadows.kt`: Robolectric WebView shadows that advertise the page-isolation features hosted service pages require.
- `web/LocalNetworkSuspectsTest.kt`: Tests which services ServiceShellOwner marks for the local network hint, and the host a voice call's gateway
- `web/ServiceBearerStoreTest.kt`: Tests active-service and WebView-origin checks for in-memory auth messages.
- `web/ServiceShellOwnerTest.kt`: Verifies bounded page and manifest recovery across startup failures and route changes, and live-page retention.
- `web/ServiceShellSessionTest.kt`: Tests saved-service shell state ownership, replacement generations, and closed-entry authorization.
- `web/WebMediaPermissionsTest.kt`: Tests runtime permission prompting and page ownership for hosted camera and microphone access.
- `web/WebShellScreenTest.kt`: Unit tests for Go Mode WebView recovery and new-window routing helpers.
