# Shared test fixtures: HTTP responses, memory preferences, catalog routing, frontend preparation, models

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `EnglishFixtures.kt`: App text in English, for unit and instrumented tests to compare with what users read.
- `service/ServiceCatalogFixture.kt`: Routes catalog tool calls to the server each call names, for catalog routing tests.
- `testing/HttpResponses.kt`: Builds the HTTP responses that fake services and gateways answer with.
- `testing/MemoryPreferences.kt`: In-memory preferences DataStore shared by unit and instrumented tests.
- `ui/settings/SettingsEditsFixture.kt`: Settings drafts for tests that show SettingsScreen without a ServiceShellOwner, which holds them in the app.
- `ui/web/FrontendPreparationFixture.kt`: Signs pages in and completes their authenticated frontend preparation, for fixtures without a live frontend document.
- `voice/IdleRunner.kt`: A loaded local model runner that answers nothing, for tests that need an engine but no inference.
- `voice/LocalModelInstallationFixture.kt`: Supplies explicit model installation states, and a model owner without installed models, for voice fixtures.
