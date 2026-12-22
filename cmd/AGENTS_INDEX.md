# Go installable executables

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `voice-gateway/main.go`: Standalone voice gateway: bridges WebRTC voice sessions to the configured backend.
- `voice-gateway/main_test.go`: Tests standalone gateway request policy, restart watching and shutdown exit behavior.
- `voice-gateway/platform_unix.go`: Unix process output redirection and signal-based shutdown.
- `voice-gateway/platform_windows.go`: Windows process output redirection and graceful Task Scheduler shutdown.
- `voice-gateway/platform_windows_test.go`: Tests Windows shutdown requests pending at the restart handoff boundary.
- `voice-gateway/trace_integration_test.go`: Tests that the Go trace tool can read a trace after gateway startup fails.
