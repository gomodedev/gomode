# Service catalog: discovery, network monitor, alerts, model resources, credentials, voice tokens

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `CredentialedHTTPClient.kt`: Provides an HTTP client that keeps manually supplied service credentials on the original request.
- `DefaultNetworkMonitor.kt`: Tracks the default route this app can use, without requiring public Internet validation for local services.
- `LocalNetworkAccess.kt`: Tracks whether Android lets the app reach the local network: ACCESS_LOCAL_NETWORK on API 37 and later.
- `ModelContext.kt`: Joins server-owned model texts within budgets and bounds Unicode text; no envelopes reach the model.
- `ServiceCatalog.kt`: Owns retained-service discovery, background alerts, conversation-scoped context streams, and tool routing.
- `ServiceCatalogTools.kt`: Stable shell tools discover and dispatch the active service's tools without changing model declarations.
- `ServiceIcons.kt`: Keeps each service's icon, as its page declares it, for the notifications that name the service.
- `ServiceMonitor.kt`: Owns independent advertised model resources or background alerts with cancellable stream lifetimes.
- `ServiceNotificationPublisher.kt`: Reconciles native service alerts and creates source-specific, same-origin notification destinations.
- `ServiceResourceRead.kt`: Transports opaque public server context with private response ordering.
- `ServiceResources.kt`: Discovers server-advertised model resources and joins their known texts for the model.
- `ServiceRetry.kt`: Paces and logs the retries of one request to a service, such as its settings, MCP discovery, or a resource read.
- `ServiceSettings.kt`: Service discovery client, URL helpers, and compatibility checks for the Go Mode root settings document.
- `VoiceTokenClient.kt`: Fetches a host-issued scoped authorization block for standalone voice gateways.
