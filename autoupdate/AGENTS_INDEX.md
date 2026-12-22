# Auto-update Go server package

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `archive.go`: Bounded release archive readers extract only the exact executable member.
- `archive_test.go`: Tests exact executable extraction and corrupt or ambiguous archive rejection.
- `autoupdate.go`: Self-updater: GitHub stable releases, Config, Updater, latest version check, install, restart
- `autoupdate_test.go`: Tests serialized HTTPS release installation and preparation failure preservation.
- `platform_integration_test.go`: Exercises a running image swap and replacement-process handoff on each native OS.
- `platform_test.go`: Tests that a failed executable replacement preserves the running image.
- `platform_unix.go`: Unix executable replacement and process handoff after graceful shutdown.
- `platform_windows.go`: Windows running-image replacement and process handoff after graceful shutdown.
- `schedule.go`: Local-time maintenance schedules shared by applications and release updates.
- `schedule_test.go`: Tests local maintenance scheduling across calendar and daylight-saving boundaries.
- `version.go`: Release identity and stable-update eligibility from Go build metadata.
- `version_integration_test.go`: Builds binaries to test tagged, dirty, development and pseudo-version identities.
- `version_test.go`: Tests stable release eligibility and development build identities.
