# Service unit tests: catalog, monitor, network route, notifications, resources, settings, voice tokens

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `DefaultNetworkMonitorTest.kt`: Verifies default route changes, blocked access, local networks, registration cleanup, and retired callback isolation.
- `LocalNetworkHostTest.kt`: Tests which service hosts the local network hint may name: address literals and .local names, which need no
- `ServiceCatalogTest.kt`: Tests independent discovery, authority-bound conversation context, cancellation, and startup request budgets.
- `ServiceFixture.kt`: Reads the known test server's item fixture without imposing its shape on production clients.
- `ServiceIconsTest.kt`: Tests which icon a service's page leaves for its notifications, its size, and when it goes away.
- `ServiceMonitorTest.kt`: Tests advertised resource isolation, ordered reconciliation, stream recovery, and native alert ownership.
- `ServiceNotificationPublisherTest.kt`: Tests source-specific notification intents, same-origin destinations, and authoritative alert reconciliation.
- `ServiceResourcesTest.kt`: Verifies opaque server resource contents, private ordering, and bounded model outcomes.
- `ServiceRetryTest.kt`: Tests how the waits between attempts to reach a service grow and end early, and which failures log.
- `ServiceSettingsClientTest.kt`: Unit tests for Go Mode service settings fetching and compatibility validation.
- `VoiceTokenClientTest.kt`: Tests host-issued scoped voice token retrieval for standalone gateway sessions.
