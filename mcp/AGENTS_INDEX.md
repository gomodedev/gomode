# MCP server, client, DTO and specification

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `AGENTS.md`: MCP server, client, DTO and specification
- `compat.go`: Supports MCP protocol revisions before 2026-07-28 for initialize-based clients.
- `compat_ext_test.go`: Tests for the released Streamable HTTP protocol handler.
- `compat_sessions.go`: Owns authenticated pre-2026-07-28 MCP sessions and subscription startup.
- `compat_sessions_test.go`: Tests released MCP session ownership, expiry, and setup authorization.
- `compat_stream_test.go`: Tests released MCP resource subscriptions over authenticated HTTP/SSE sessions.
- `compat_test.go`: Tests for the released Streamable HTTP protocol handler.
- `docs/draft-schema.ts`: Processed copy of the upstream Model Context Protocol draft TypeScript schema.
- `mcp.go`: MCP Streamable HTTP endpoint: Handler, JSON-RPC, Registry interfaces, subscriptions, Skills extension, DTOs
- `mcp_test.go`: MCP protocol, caller metadata, and subscription behavior tests.
- `mcptest/registry.go`: Test doubles: FakeRegistry for mcp Registry and SubscriptionRegistry
- `sdk.go`: SDK generation specification for the MCP API.
- `sdktypes/RequestMeta.kt`: MCP request metadata preserves typed fields and arbitrary extension keys.
- `sdktypes/RequestMeta.swift`: MCP request metadata preserves typed fields and arbitrary extension keys.
- `sdktypes/RequestMeta.ts`: MCP request metadata preserves typed fields and arbitrary extension keys.
