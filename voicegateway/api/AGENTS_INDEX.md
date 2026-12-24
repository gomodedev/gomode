# Voice gateway API: v2 and v3 routes, DTOs, WebSocket and data-channel protocols, errors, SDK specs

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `dto.go`: Voice gateway API errors: ErrorCode values, JSON error responses, WriteJSON, WriteError
- `protocol.go`: Voice gateway versions and WebSocket subprotocols shared by HTTP and media transports.
- `protocol_test.go`: Tests text subprotocol matching for the published gateway contracts.
- `v2/protocol.go`: Data-channel protocol types for voice gateway WebRTC sessions.
- `v2/routes.go`: Voice gateway API route declarations used by the SDK generator.
- `v2/sdk.go`: SDK generation specification for the voice gateway API.
- `v2/types.go`: Exported request and response types for the voice gateway API.
- `v2/types_test.go`: Unit tests for voice gateway API v2 DTO and route declarations.
- `v3/protocol.go`: Session protocol types for the voice gateway control WebSocket.
- `v3/routes.go`: Voice gateway API route declarations used by the SDK generator.
- `v3/sdk.go`: SDK generation specification for the voice gateway API.
- `v3/types.go`: Exported request and response types for the voice gateway API.
- `v3/types_test.go`: Unit tests for voice gateway API v3 DTO and route declarations.
