# Go Mode

Standalone Go Mode contracts, MCP and OAuth transports, generated SDKs, browser
integration, and Android shell. Host repositories own product APIs, auth policy,
content, and MCP tool/resource semantics. Keep the root Go package free of heavy
voice gateway dependencies and host imports.

Read the narrower guides before editing `mcp/`, `oauth/`, `android/gomode/`,
`android/evenG2/`, `android/halo/`, or `voicegateway/voicertc/`. The MCP guide
requires checking the current protocol draft before protocol changes.

Document contracts and internals in comments beside the owning source. `docs/`
holds implementation plans, unbuilt designs, and research notes.

Use `make fix`, `make verify`, and `make test` after changes.
`make fix` also regenerates SDKs after DTO or route changes, and each data/vN
`schema.json` after persisted type changes; it fails on a change that breaks
data written by the previous release tag. `make android-test` builds
the Android app and SDKs, compiles instrumented tests, and runs build-dependent
lint, unit tests, and coverage.

`verify` runs static checks, including Android ktlint for changed Android, SDK,
or build inputs. `test` runs tests and includes Android builds,
build-dependent Android lint, unit tests, and coverage for those inputs. Pre-push
runs only `make verify`. `make android-lint` and `make android-test` run their
Android checks unconditionally. CI runs `make android-lint android-test`.

Run `go test -tags=integration -run '^TestIntegration' ./...` for Go tests
that invoke toolchains, generate RSA keys, or exercise paced WebRTC media.
The Chromium cases use `CHROME_BIN` or `chromium` on PATH.

Automatic Android checks in `fix`, `verify`, and `test` compare against upstream
locally or `ANDROID_CHECK_BASE` when supplied. Without a usable base they run
unconditionally. The platform-neutral CI job sets `ANDROID_CHECKS=false` because
the dedicated Android job runs the explicit checks.
Gradle runs with `--quiet`. `ANDROID_VERBOSE=true` makes Gradle in `fix`,
`verify`, `test`, `build`, and the `android-*` targets log each task and its
outcome; set it for logs kept as gate evidence.

Mandatory: Run `make git-hooks` to install git hooks before making any change.

Android changes MUST run applicable instrumented tests on an emulator, in addition
to `make android-lint android-test`. If no emulator or AVD is present, provision
and start one with `make android-start-emulator`, then run the tests. An absent emulator, system
image, or connected device is NOT a reason to skip Android tests. Use
`make android-e2e` for all model-free app, gateway, and independent Telecom tests.
Use `uv run --locked python scripts/android_e2e.py --class <Class[#method]>` for focused app coverage,
adding `--module telecom` for the independent fixture APK. Real model inference
and large transfers require explicit acceptance-test selection and opt-in arguments.

The TypeScript package `@gomodedev/gomode` exports source for Solid/Vite hosts.
Keep `web/src` host neutral and configure its MCP endpoint in each host.

## Release notes and live documentation

The default branch of the sibling `docs.gomode.dev` repo deploys immediately.
When changing user-visible behavior or a host contract, update [RELEASE_NOTES.md](RELEASE_NOTES.md)
in the same change. Write the outcome for someone upgrading, including any action they need to take.
Under `## Documentation updates`, name the guide page and record the edits and assets it needs.
Corrections for released behavior can go straight to the site.

Choose the version and run `go tool release preview vX.Y.Z` to review the upstream
commit, public notes, expected downloads and queued guide edits. Dispatch the reviewed
commit with `go tool release start vX.Y.Z --commit <previewed-sha>`.
The workflow waits for successful `ci.yml` push CI on the reviewed commit and builds
the six checksummed voice gateway archives from a local child that clears the pending
notes. The publisher pushes that child and publishes the release and tag on it.
If the default branch moves before the cleanup push, preview its new tip and start again.
If publication fails after the push, rerun the failed publish job in the same Actions run
to reuse its downloads. Once the release is available, recover the queued guide edits from
the tag's parent with `git show 'vX.Y.Z^:RELEASE_NOTES.md'` and merge them.

## Versioned Contracts

Every wire API and serialized format has a version. Wire APIs are HTTP routes,
WebSocket and data-channel messages, native bridge calls, MCP extensions,
tokens, and SDK types. Serialized formats are the files, logs, caches, Android
storage, and browser storage that Go Mode writes. A route path, file path,
subprotocol, or `version` field holds the version; a format without one is
version 1. MCP and OAuth carry their specification's version; version only Go
Mode extensions to them. Go symbols that hosts import follow module tags.

A breaking change ships as version N+1 beside version N:

- Breaking: remove or rename a field, route, or enum value; change a type,
  unit, or meaning; make an optional field required; reject input that
  version N accepts. Adding an optional field or a route, or changing a
  default, is not breaking.
- Copy the vN package to vN+1 and change the copy. At tag `v0.6.0`, `voicegateway/api/v2`
  beside `api/v1`, with `voicegateway/compat.go` and
  `voicegateway/voicertc/compat.go`, is the reference.
- Use the vN types directly. Do not declare type, constant, or variable
  aliases or forwarding wrappers for them; saving churn does not justify an
  alias.
- Move clients and writers to vN+1. Serve and read vN through an adapter over
  the current implementation.
- Mark each vN declaration and adapter with
  `TODO(YYYY-MM-DD): delete vN once this date has passed and two release tags contain vN+1.`
  The date is the commit date plus 7 days. Count tags with
  `git fetch --tags origin && git tag --contains <commit that added vN+1>`.
- When both conditions hold, delete vN with its adapter, tests, and
  generated SDK.

## Python tools

Run Python tools and repository scripts with `uv run --locked`.
Run `uv lock` after changing Python dependencies.

<!-- BEGIN FILE INDEX -->
## File Index

Autogenerated from first-line comments. Run scripts/update_agents_file_index.py to refresh.

- `.github/AGENTS.md`: GitHub CI workflows
- `.golangci.yml`: Static Go analysis and formatting for the standalone Go Mode repository.
- `Makefile`: Build and verification targets for the standalone Go Mode contracts and shell.
- `README.md`: Go Mode
- `RELEASE_NOTES.md`: Pending Go Mode release notes
- `android/AGENTS.md`: Android Shell
- `android/evenG2/AGENTS.md`: Even G2 SDK
- `android/gomode/AGENTS.md`: Go Mode Android App
- `android/halo/AGENTS.md`: Halo SDK
- `autoupdate/AGENTS.md`: Auto-update Go server package
- `cmd/AGENTS.md`: Go installable executables
- `context.go`: Defines private conversation resource ordering and invalidation routing independently of model content.
- `contrib/AGENTS.md`: Installation support files
- `devicelogin/AGENTS.md`: Pairs an unauthenticated browser with an explicitly approving signed-in user
- `discovery.go`: Package gomode defines Go Mode service discovery and voice token contracts.
- `display.go`: Defines the display extension through which a Go Mode client declares its connected glasses to MCP servers.
- `docs/NATIVE_LOGIN.md`: Native Login Handoff
- `docs/PLAN_ANDROID_VOICE_FIXTURE.md`: Android voice sessions are covered on the production path
- `docs/PLAN_GOMODE.md`: Go Mode voice proven on real hosts, cars, and local runtimes
- `docs/PLAN_NATIVE_LOGIN.md`: Go Mode users sign in with any provider through their browser
- `docs/local-voice-gateway.md`: Local voice gateway: models and the macOS path
- `dto.go`: Go Mode service discovery DTOs shared with generated SDKs.
- `e2e/AGENTS.md`: end to end tests
- `eslint.config.js`: Linting rules for Go Mode browser TypeScript and Solid components.
- `examples/tasks/SKILL.md`: Tasks Skill
- `handler.go`: Discovery manifest HTTP handler for Go Mode hosts.
- `http_test.go`: Tests for Go Mode discovery validation and settings handlers.
- `httpserver/AGENTS.md`: Reusable Go http server
- `input.go`: Defines the input extension that sends the wearer's yes, no, and swipes to the server whose glasses content shows.
- `input_test.go`: Tests for the input extension's targets and client capability settings.
- `internal/AGENTS.md`: Internal Go packages
- `internal/gatewayfrontend/AGENTS.md`: Standalone gateway browser application and its Go server
- `mcp/AGENTS.md`: MCP server, client, DTO and specification
- `oauth/AGENTS.md`: OAuth 2.0 Package
- `pnpm-workspace.yaml`: Workspace package configuration and approved build dependencies.
- `pyproject.toml`: Python development environment and tool configuration.
- `scripts/AGENTS.md`: Various utility scripts
- `sdk.go`: SDK generation specification for the Go Mode service discovery API.
- `sdk/AGENTS.md`: SDKs
- `sse/AGENTS.md`: HTTP SSE Go server
- `token.go`: Voice token contract for Go Mode hosts and voice gateways.
- `token_test.go`: Tests for voice gateway scoped service tokens.
- `voicegateway/AGENTS.md`: Go embeddable voice gateway
- `web/AGENTS.md`: Embeddable web component
<!-- END FILE INDEX -->
