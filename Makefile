# Build and verification targets for the standalone Go Mode contracts and shell.
.DEFAULT_GOAL := help
.PHONY: android-e2e android-e2e-apks android-e2e-ci android-lint android-push android-sdk android-start-emulator android-stop-emulator android-test benchmark build custom-gcl fix frontend-build git-hooks help lint-variants screenshots-update test test-smoke upgrade verify

ANDROID_LINT_TASKS := \
	:dial-fixture:ktlintCheck \
	:even-g2-sdk:ktlintCheck \
	:gomode:ktlintCheck \
	:halo-sdk:ktlintCheck

# Android lint needs compiled classes, so keep it with build-dependent checks.
ANDROID_TEST_TASKS := \
	:dial-fixture:assembleDebug \
	:dial-fixture:assembleDebugAndroidTest \
	:dial-fixture:lintDebug \
	:even-g2-sdk:assembleDebug \
	:even-g2-sdk:assembleDebugAndroidTest \
	:even-g2-sdk:createDebugUnitTestCoverageReport \
	:even-g2-sdk:lintDebug \
	:even-g2-sdk:testDebugUnitTest \
	:gomode:assembleDebug \
	:gomode:assembleDebugAndroidTest \
	:gomode:createDebugUnitTestCoverageReport \
	:gomode:lintDebug \
	:gomode:testDebugUnitTest \
	:gomode-sdk:assemble \
	:halo-sdk:assembleDebug \
	:halo-sdk:assembleDebugAndroidTest \
	:halo-sdk:createDebugUnitTestCoverageReport \
	:halo-sdk:lintDebug \
	:halo-sdk:testDebugUnitTest \
	:mcp-sdk:assemble \
	:oauth-sdk:assemble \
	:voicegateway-sdk:assemble

# The app and Telecom fixture APKs that android-e2e-ci installs.
ANDROID_E2E_APK_TASKS := \
	:dial-fixture:assembleDebug \
	:dial-fixture:assembleDebugAndroidTest \
	:gomode:assembleDebug \
	:gomode:assembleDebugAndroidTest

# Arguments of scripts/android_e2e.py that select one CI job's tests, such as
# '--module app --shard 0/2'; empty runs every model-free suite.
ANDROID_E2E_SELECTION ?=

# The build make android-push installs: release, or debug for Chrome DevTools on its pages.
ANDROID_PUSH_BUILD ?= release
ifeq ($(ANDROID_PUSH_BUILD),release)
ANDROID_PUSH_TASK := assembleRelease
else ifeq ($(ANDROID_PUSH_BUILD),debug)
ANDROID_PUSH_TASK := assembleDebug
else
$(error ANDROID_PUSH_BUILD must be release or debug)
endif

# ANDROID_VERBOSE=true replaces Gradle's --quiet with a plain log of every task
# and its outcome, so gate logs show which Android checks ran.
ANDROID_VERBOSE ?= false
ifeq ($(ANDROID_VERBOSE),true)
GRADLE_LOG_ARGS := --console=plain
E2E_LOG_ARGS := --verbose
else ifeq ($(ANDROID_VERBOSE),false)
GRADLE_LOG_ARGS := --quiet
E2E_LOG_ARGS :=
else
$(error ANDROID_VERBOSE must be true or false)
endif

node_modules/.modules.yaml: package.json pnpm-lock.yaml pnpm-workspace.yaml
	@pnpm install --frozen-lockfile --silent
	@touch $@

# The custom golangci-lint binary embeds the idiomcheck, methodfilecheck and
# commentcheck module plugins. Cache it by build inputs rather than mtime:
# golangci-lint builds it in a fresh temporary module each time.
custom-gcl:
	@set -eu; \
	version=$$(go list -m -f '{{.Version}}' github.com/golangci/golangci-lint/v2); \
	config=$$(sha256sum .custom-gcl.yml | cut -d' ' -f1); \
	key=$$(printf '%s\n' "$$config" "$$version" "$$(go env GOVERSION)" | sha256sum | cut -d' ' -f1); \
	if [ -x custom-gcl ] && [ -f .custom-gcl.sha ] && [ "$$key" = "$$(cat .custom-gcl.sha)" ]; then exit 0; fi; \
	go tool golangci-lint custom --version "$$version"; \
	printf '%s\n' "$$key" > .custom-gcl.sha

help:
	@echo 'Go Mode - standalone contracts and shell'
	@echo ''
	@echo 'Available targets:'
	@printf '  %-27s - %s\n' 'make fix' 'Format code and regenerate SDKs, frontend assets, and file indexes'
	@printf '  %-27s - %s\n' 'make verify' 'Check Go, browser, Python, shell, and changed Android inputs'
	@printf '  %-27s - %s\n' 'make lint-variants' 'Lint the _windows.go files that verify skips (CI runs it)'
	@printf '  %-27s - %s\n' 'make test' 'Run Go, browser, and changed Android builds and tests'
	@printf '  %-27s - %s\n' 'make test-smoke' 'Run local model voice smoke tests (slow, downloads models)'
	@printf '  %-27s - %s\n' 'make benchmark' 'Run Go benchmarks'
	@printf '  %-27s - %s\n' 'make build' 'Build Go packages and Android app and SDKs'
	@printf '  %-27s - %s\n' 'make android-lint' 'Run ktlint on Android Kotlin sources'
	@printf '  %-27s - %s\n' 'make android-test' 'Run Android builds, platform lint, unit tests, and coverage'
	@printf '  %-27s - %s\n' 'make android-e2e' 'Run all model-free app, gateway, and Telecom emulator tests'
	@printf '  %-27s - %s\n' 'make android-push' 'Build and install Go Mode on connected devices'
	@printf '  %-27s - %s\n' 'make android-start-emulator' 'Provision, start, or reuse the Android emulator'
	@printf '  %-27s - %s\n' 'make android-stop-emulator' 'Stop the Android emulator'
	@printf '  %-27s - %s\n' 'make screenshots-update' 'Capture and publish repeatable web and Android scenes'
	@printf '  %-27s - %s\n' 'make git-hooks' 'Install versioned Git hooks'
	@printf '  %-27s - %s\n' 'make upgrade' 'Upgrade Go and pnpm dependencies'
	@echo ''
	@echo 'Set ANDROID_VERBOSE=true to log each Gradle task and its outcome.'

fix: custom-gcl node_modules/.modules.yaml
	@pnpm exec node scripts/css_module_types.mjs --source-path web/src --write
	@pnpm exec node scripts/css_module_types.mjs --source-path internal/gatewayfrontend/src --write
	@go tool golangci-lint fmt
	@# The plugin fixes only within a file; the standalone fixer also moves code
	@# across files. It runs the version .custom-gcl.yml pins.
	@go run github.com/maruel/methodfilecheck/cmd/methodfilecheck@$$(awk '/maruel\/methodfilecheck$$/ {getline; print $$2}' .custom-gcl.yml) -fix ./...
	@./custom-gcl run --show-stats=false --fix ./...
	@# gen-sdk copies Go doc comments, which the Go fixers above rewrite.
	@go run ./internal/cmd/gen-sdk
	@pnpm exec eslint e2e/tour e2e/voice-preview/*.js e2e/voice-preview/*.tsx internal/gatewayfrontend/src scripts/*.mjs web/src web/tests --fix
	@pnpm exec prettier --write --log-level warn .github/workflows e2e/tour e2e/voice-preview eslint.config.js internal/gatewayfrontend/index.html internal/gatewayfrontend/src internal/gatewayfrontend/tsconfig.json package.json scripts/*.mjs web/src web/tests
	@uv run --locked ruff check --quiet --fix scripts
	@uv run --locked ruff format scripts >/dev/null
	@files=$$(git ls-files '*.sh' 'scripts/hooks/*'); [ -z "$$files" ] || go tool shfmt -w $$files
	@./scripts/android-checks.sh \
		:dial-fixture:ktlintFormat \
		:even-g2-sdk:ktlintFormat \
		:gomode:ktlintFormat \
		:halo-sdk:ktlintFormat \
		$(GRADLE_LOG_ARGS)
	@pnpm exec node scripts/build_frontend.mjs --write
	@uv run --locked python scripts/update_agents_file_index.py

verify: custom-gcl node_modules/.modules.yaml
	@./scripts/run-concurrently.sh sdk,workflows,release-notes,go,format,lint,ts,frontend,python,shell,misc,android \
		'go run ./internal/cmd/gen-sdk -check' \
		'go run github.com/rhysd/actionlint/cmd/actionlint@v1.7.12' \
		'go tool release check' \
		'go mod tidy -diff && ./custom-gcl config verify && ./custom-gcl run ./...' \
		'pnpm exec prettier --check --log-level warn .github/workflows e2e/tour e2e/voice-preview eslint.config.js internal/gatewayfrontend/index.html internal/gatewayfrontend/src internal/gatewayfrontend/tsconfig.json package.json scripts/*.mjs web/src web/tests' \
		'pnpm exec eslint --max-warnings 0 e2e/tour e2e/voice-preview/*.js e2e/voice-preview/*.tsx internal/gatewayfrontend/src scripts/*.mjs web/src web/tests' \
		'pnpm exec node scripts/css_module_types.mjs --source-path web/src && pnpm exec node scripts/css_module_types.mjs --source-path internal/gatewayfrontend/src && pnpm exec tsc --noEmit -p internal/gatewayfrontend/tsconfig.json && pnpm exec tsc --noEmit -p e2e/tour/tsconfig.json' \
		'pnpm exec node scripts/build_frontend.mjs' \
		'uv run --locked ruff check --quiet scripts && uv run --locked ruff format --check --quiet scripts && uv run --locked python scripts/generate_thinking_score.py --check' \
		'files=$$(git ls-files "*.sh" "scripts/hooks/*"); [ -z "$$files" ] || go tool shfmt -d $$files' \
		'uv run --locked python scripts/lint_binaries.py && uv run --locked python scripts/lint_android_tests.py && uv run --locked python scripts/update_agents_file_index.py --check && git diff --check' \
		'./scripts/android-checks.sh $(ANDROID_LINT_TASKS) $(GRADLE_LOG_ARGS)'

# verify and fix lint the Go code as built for Linux. This pass lints the
# _windows.go files. It stays out of verify to keep it fast; CI runs it after
# verify.
#
# TODO: ./... skips testdata, so no pass lints the real program in
# autoupdate/testdata/restart/main.go, which version_integration_test.go copies
# into a fixture module and builds. Lint that path explicitly in verify, fix,
# and this target, and fix its findings.
lint-variants: custom-gcl
	@GOOS=windows ./custom-gcl run ./...

git-hooks:
	@./scripts/install-git-hooks.sh

test: node_modules/.modules.yaml
	@./scripts/run-concurrently.sh go,browser-scripts,browser \
		'go test ./...' \
		'pnpm exec node --test --test-reporter=./scripts/quiet-test-reporter.mjs scripts/browser_integration.test.mjs scripts/build_frontend.test.mjs scripts/css_module_types.test.mjs scripts/voice_preview.test.mjs' \
		'NODE_OPTIONS=--no-experimental-webstorage pnpm exec tsx --test --conditions=browser --test-force-exit --test-reporter=./scripts/quiet-test-reporter.mjs --import ./web/tests/setup-dom.ts "internal/gatewayfrontend/src/**/*.test.tsx" "web/src/**/*.test.ts" "web/src/**/*.test.tsx"'
	@./scripts/android-checks.sh $(ANDROID_TEST_TASKS) $(GRADLE_LOG_ARGS)

frontend-build: node_modules/.modules.yaml
	@pnpm exec node scripts/css_module_types.mjs --source-path web/src --write
	@pnpm exec node scripts/css_module_types.mjs --source-path internal/gatewayfrontend/src --write
	@pnpm exec node scripts/build_frontend.mjs --write

build: android-sdk node_modules/.modules.yaml frontend-build
	@pnpm exec node scripts/css_module_types.mjs --source-path web/src
	@go build ./...
	@cd ./android && ./gradlew :even-g2-sdk:assembleDebug :gomode:assembleDebug :halo-sdk:assembleDebug :gomode-sdk:assemble :mcp-sdk:assemble :oauth-sdk:assemble :voicegateway-sdk:assemble $(GRADLE_LOG_ARGS)

# Benchmarks exercise the Go request paths; the browser package has no benchmark suite.
benchmark:
	@go test ./... -run '^$$' -bench . -benchmem

# Slow: starts local ASR, LLM, and TTS models and sends spoken audio through
# the voice gateway over WebRTC. The smoke build tag keeps it out of make test.
test-smoke:
	@go test -tags=smoke -run '^TestSmoke' -v -timeout 30m ./voicegateway/voicertc/

upgrade:
	@go get -u ./...
	@go mod tidy
	@pnpm update --latest
	@cd ./android && ./gradlew dependencyUpdates -Drevision=release

android-lint: android-sdk
	@cd ./android && ./gradlew $(ANDROID_LINT_TASKS) $(GRADLE_LOG_ARGS)

android-test: android-sdk
	@cd ./android && ./gradlew $(ANDROID_TEST_TASKS) $(GRADLE_LOG_ARGS)

# Installs the Android SDK packages required by the app build.
android-sdk:
	@uv run --locked python scripts/android_sdk.py check

# Slow: provisions the system image and test AVD when missing, then starts or
# reuses the headless Go Mode test emulator.
android-start-emulator:
	@uv run --locked python scripts/android_start_emulator.py --auto-reuse

android-stop-emulator:
	@uv run --locked python scripts/android_stop_emulator.py

# Builds, installs, and launches the app on a connected device. ANDROID_PUSH_BUILD=debug installs the debug
# build in place of the release one, keeping the app's data, with its WebView pages open to Chrome DevTools.
android-push: android-sdk
	@cd ./android && ./gradlew :gomode:$(ANDROID_PUSH_TASK) $(GRADLE_LOG_ARGS)
	@uv run --locked python scripts/android_push.py $(ANDROID_PUSH_BUILD)

# Slow: runs all model-free app and independent Telecom tests on an emulator.
android-e2e:
	@uv run --locked python scripts/android_start_emulator.py --auto-reuse
	@uv run --locked python scripts/android_e2e.py $(E2E_LOG_ARGS)

# The gateway fixture that android-e2e-apks builds for android-e2e-ci.
ANDROID_E2E_GATEWAY := android/build/android-voice-fixture

# Builds the APKs and gateway fixture that android-e2e-ci uses, so CI builds them once for its test shards.
android-e2e-apks: android-sdk
	@go build -o $(ANDROID_E2E_GATEWAY) ./internal/cmd/android-voice-fixture
	@cd ./android && ./gradlew $(ANDROID_E2E_APK_TASKS) $(GRADLE_LOG_ARGS)

# Slow: runs the CI subset of model-free emulator tests in ANDROID_E2E_SELECTION,
# reusing the APKs and gateway fixture built by make android-e2e-apks.
android-e2e-ci:
	@uv run --locked python scripts/android_start_emulator.py --auto-reuse
	@uv run --locked python scripts/android_e2e.py --ci --skip-build --gateway-fixture $(ANDROID_E2E_GATEWAY) $(ANDROID_E2E_SELECTION) $(E2E_LOG_ARGS)

# Slow: renders the browser voice preview once, and the real app on the emulator
# twice with matching passes, and publishes lossless WebP files.
screenshots-update: android-sdk node_modules/.modules.yaml
	@uv run --locked python scripts/web_screenshots.py
	@uv run --locked python scripts/android_start_emulator.py --auto-reuse
	@uv run --locked python scripts/android_screenshots.py
