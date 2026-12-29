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
`schema.json` after persisted type changes. `make android-test` builds
the Android app and SDKs, compiles instrumented tests, and runs build-dependent
lint, unit tests, and coverage.

`verify` runs static checks, including Android ktlint for changed Android, SDK,
or build inputs. `test` runs tests and includes Android builds,
build-dependent Android lint, unit tests, and coverage for those inputs. Pre-push
runs only `make verify`. `verify` lints Go as built for Linux; after a change to
a `_windows.go` file, also run `make lint-variants`, which CI runs after
`make verify`. `make android-lint` and `make android-test` run their
Android checks unconditionally. CI runs `make android-lint android-test`.

Run `go test -tags=integration -run '^TestIntegration' ./...` for Go tests
that invoke toolchains, generate RSA keys, or exercise paced WebRTC media.
The Chromium cases use `CHROME_BIN` or `chromium` on PATH.

Automatic Android checks in `fix`, `verify`, and `test` compare against upstream
locally or `ANDROID_CHECK_BASE` when supplied. Without a usable base they run
unconditionally. The platform-neutral CI job sets `ANDROID_CHECKS=false` because
CI calls the Android workflow when Android inputs change. Push CI compares with
the prior published release reachable from the tested commit, and PR CI compares
with the PR base. Use the Android workflow's manual dispatch to run it on demand.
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
A change confined to unit test sources (`src/test`) replaces `make test`, these
Android targets, and emulator tests with
`./gradlew :<module>:testDebugUnitTest --tests <Class>` from `android/` for each
changed class; `make fix` and `make verify` still apply. CI runs the full suite.
Host memory is scarce: run `make android-stop-emulator` once the emulator has no
further use. Keep it running between consecutive runs or when another run is
expected soon.

The TypeScript package `@gomodedev/gomode` exports source for Solid/Vite hosts.
Keep `web/src` host neutral and configure its MCP endpoint in each host.

## UI text

In the Android app and the browser UI, convey meaning with a Material Design icon whenever one is
unambiguous, and keep its accessible name. Use visible text only where an icon would be ambiguous,
in the strict minimum of words: a label or fragment is enough, and a full sentence is not required.
Word a failed action as a failure, such as "Could not save settings" and not "Settings not saved".
Keep the words that state a consequence, the cause that a control beside the text fixes, or a
recovery step that no control beside the text offers. Apply the same brevity to every translation.

## Release notes and live documentation

When changing user-visible behavior or a host contract, record the outcome and any upgrade steps
in [RELEASE_NOTES.md](RELEASE_NOTES.md) in the same change. Edits to `docs.gomode.dev` go live
immediately, so queue guide edits for unreleased behavior by page under `## Documentation updates`.

## Contract Changes

Wire APIs change in place. Wire APIs are HTTP routes, WebSocket and data-channel
messages, native bridge calls, MCP extensions, tokens, and SDK types. A change
keeps the version that a route path or `version` field holds, except a version
that a client checks for an exact match, such as a WebSocket subprotocol,
`bridgeVersion`, or `apiVersion`: bump it on a break and serve only the new
one, so an older client refuses cleanly. MCP and OAuth carry their
specification's version. Go symbols that hosts import follow module tags.

- Change the contract, its server, its clients, and the generated SDKs in the
  same change. Do not add vN+1 beside vN, an adapter for an older client, or a
  `TODO(YYYY-MM-DD): delete vN` marker. A client on an older build fails until
  it reloads or updates.
- `make fix` and `make verify` reject an SDK change that breaks the API version
  released in the most recent tag reachable from `HEAD`. To accept the break,
  set `AcceptBreaks` in the `SDKAPI` of the owning `sdk.go`, such as
  `mcp/sdk.go`. `go doc github.com/maruel/apisdkgen/apispec.AcceptedBreaks`
  describes its fields.

Persisted data stays readable across releases. Persisted data is the files,
logs, caches, Android storage, and browser storage that a released Go Mode
wrote. A file path or `version` field holds its version; a format without one is
version 1.

- Breaking: remove or rename a field or enum value; change a type, unit, or
  meaning; make an optional field required; reject data that version N accepts.
  Adding an optional field or changing a default is not breaking and keeps vN.
- A breaking change copies the `data/vN` package to `data/vN+1` and changes the
  copy. Use the vN types directly; do not declare aliases or forwarding wrappers
  for them.
- Each `data/vN` package declares its persisted root types as `Storage` in
  `schema.go`. `make fix` regenerates `schema.json` beside it; it and
  `make verify` reject a change that stops the reader from accepting data
  written by the previous release tag. JSON readers and writers use
  `encoding/json/v2`.
- Writers move to vN+1 in the same change. Readers convert vN to the current
  types through an adapter. A file that its owner saves whole migrates on open:
  read vN, then save vN+1.
- A cache that its reader rebuilds on a version mismatch replaces its package
  instead of adding vN+1.
- Delete vN, with its adapter and tests, once the first release tag that
  writes vN+1 is more than 90 days old. Find that tag with
  `git fetch --tags origin && git tag --contains <commit that moved writers to vN+1> --sort=creatordate | head -1`
  and its date with `git log -1 --format=%cs <tag>`. Mark each vN declaration
  and adapter with this undated marker:
  `TODO: delete vN once the first release tag that writes vN+1 is more than 90 days old.`
- Data that nothing rewrites keeps its vN reader with no marker.

## Node.js tools

Run Node.js tools with `pnpm exec`, such as `pnpm exec tsc`. It uses the version that `devEngines` in `package.json`
pins; `npx` refuses to run under any other.

## Python tools

Run Python tools and repository scripts with `uv run --locked`.
Run `uv lock` after changing Python dependencies.

## File index

[AGENTS_INDEX.md](AGENTS_INDEX.md) maps source files to their topics; nested
`AGENTS_INDEX.md` files cover large subdirectories. Read it to choose which files to open
before you list directories or search the repository.
