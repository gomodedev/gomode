#!/usr/bin/env python3
"""Run all model-free Android tests with owned hosted and gateway fixtures.

Real model inference/transfers and documentation captures are excluded; run
@ModelAcceptance through Gradle. The script refuses a device holding model files
and fails a run whose logcat shows a local model load. Use
--module and --class for focused app or independent Telecom instrumentation, and
--ci for the subset that skips @LocalEmulatorOnly variants. --shard splits one
module's instrumentation across emulators, so CI runs it in parallel jobs. A run
starts once Android reports the screen awake and its keyguard dismissed. Without
--class, the debug app's locked-voice scenario runs last, outside
instrumentation, on a PIN-locked screen; it always removes the PIN, restores the
lock screen setting it found, and leaves the screen awake and unlocked. A failed run ends with one command
per module that reruns only its failed tests on the APKs it installed.
"""

import argparse
import contextlib
import dataclasses
import http.server
import json
import os
import pathlib
import re
import shlex
import signal
import subprocess
import sys
import tempfile
import threading
import time
from collections.abc import Iterator

from android_devices import (
    adb_path,
    claim_device,
    ensure_emulator_ipv4_route,
    lock_screen,
    print_failure,
    ready_device_serials,
    selected_device_serial,
    unlock_screen,
)
from android_sdk import find_sdkmanager

SETTINGS = {
    "service": "gomode-test",
    "serviceVersion": "1.0.0",
    "apiVersion": 1,
    "webShell": {
        "bridgeVersion": 3,
        "toolGroups": [
            {
                "name": "demo",
                "endpoint": "/api/mcp",
                "protocolVersion": "2026-07-28",
                "authRequired": False,
            }
        ],
        "voiceGateway": {"url": "/voice", "required": False, "authRequired": False},
    },
}

ROOT = pathlib.Path(__file__).resolve().parent.parent
PAGE = (ROOT / "e2e" / "hosted.html").read_bytes()
# The browser voice preview serves the same gateway choices, so documentation captures of both
# platforms show the same setup.
VOICE_CHOICES = (ROOT / "e2e" / "voice-preview" / "scene" / "voice-choices.json").read_bytes()


class FixtureHandler(http.server.BaseHTTPRequestHandler):
    # The advertised voice gateway: same origin under /voice, or a separate fixture server's absolute URL.
    gateway_url = "/voice"

    def do_POST(self) -> None:
        length = int(self.headers.get("Content-Length", "0"))
        try:
            request = json.loads(self.rfile.read(length))
        except json.JSONDecodeError:
            self.send_error(400, "Invalid JSON")
            return
        method = request.get("method")
        if method == "server/discover":
            result = {
                "resultType": "complete",
                "supportedVersions": ["2026-07-28"],
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "android-demo", "version": "1"},
                "instructions": "Demonstration host for Go Mode documentation captures.",
                "ttlMs": 60000,
                "cacheScope": "private",
            }
        elif method == "tools/list":
            result = {"resultType": "complete", "tools": [], "ttlMs": 60000, "cacheScope": "private"}
        else:
            result = {"resultType": "complete", "resources": [], "ttlMs": 60000, "cacheScope": "private"}
        body = json.dumps({"jsonrpc": "2.0", "id": request.get("id"), "result": result}).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        # Gateway routes answer under /voice for the same-origin gateway and at the root for a separate one.
        gateway_path = self.path.removeprefix("/voice")
        if self.path == "/.well-known/gomode.json":
            settings = {**SETTINGS, "webShell": {**SETTINGS["webShell"]}}
            settings["webShell"]["voiceGateway"] = {**SETTINGS["webShell"]["voiceGateway"], "url": self.gateway_url}
            body = json.dumps(settings).encode("utf-8")
            content_type = "application/json"
        elif gateway_path == "/api/voicegateway/v3/voice/choices":
            body = VOICE_CHOICES
            content_type = "application/json"
        elif gateway_path == "/api/voicegateway/v3/voice/info":
            # Settings show the gateway's URL with this version.
            body = b'{"version":"v0.7.1"}'
            content_type = "application/json"
        else:
            body = PAGE
            content_type = "text/html; charset=utf-8"

        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, format_string: str, *args: object) -> None:
        pass


APP_PACKAGE = "com.fghbuild.gomode"
APP_RUNNER = APP_PACKAGE + ".test/" + APP_PACKAGE + ".GoModeTestRunner"
TELECOM_PACKAGE = "com.fghbuild.gomode.dialfixture"
TELECOM_RUNNER = TELECOM_PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"
# The instrumentation sources of each --module that --class resolves simple class names against. Each
# test class lives in a file of its name, in the directory of its package.
TEST_SOURCES = {
    "app": ROOT / "android" / "gomode" / "src" / "androidTest" / "java",
    "telecom": ROOT / "android" / "dial-fixture" / "src" / "androidTest" / "java",
}
EXCLUDED = [APP_PACKAGE + ".DocumentationCapture", APP_PACKAGE + ".ModelAcceptance"]
RECORD_AUDIO = "android.permission.RECORD_AUDIO"
# The fixtures reach the host at 10.0.2.2, a local network address on the emulator's Wi-Fi, which API 37 blocks
# without this grant. Granted at install, the app never shows its request; see LocalNetworkPermission.kt.
ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
# Each instrumentation APK declares its own annotation; the runner rejects unknown classes.
APP_LOCAL_ONLY = APP_PACKAGE + ".LocalEmulatorOnly"
TELECOM_LOCAL_ONLY = TELECOM_PACKAGE + ".LocalEmulatorOnly"
# Each run writes to its own timestamped directory below this root, so a focused rerun keeps the
# evidence of the run it follows.
RESULTS_ROOT = ROOT / "android" / "gomode" / "build" / "outputs" / "model-free-tests"
# The slowest model-free test takes about 70s. AndroidJUnitRunner fails a test method past this
# limit with its stuck thread's stack and continues with the next test.
TEST_TIMEOUT_SECONDS = 300
# A hang outside the test method, such as in a rule, escapes the runner's timeout. Past this
# limit the script stops the instrumentation process and reports the running test.
WATCHDOG_SECONDS = TEST_TIMEOUT_SECONDS + 60
# How long the dial tests wait for a freshly booted device to finish its startup work, and the idle CPU share
# that ends the wait.
IDLE_TIMEOUT_SECONDS = 120
IDLE_CPU_FRACTION = 0.8
# DeviceVoiceSession logs this when the platform recognizer lacks the language. On the emulator only
# the controlled recognizer that ModelFreeSpeechRule installs has it.
SPEECH_LANGUAGE_FAILURE = re.compile(r"Voice ended: speech language \S+")
# The debug build's scenario of a glasses voice gesture on a locked phone; see its header.
LOCKED_VOICE_ACTIVITY = APP_PACKAGE + "/.glasses.LockedVoiceScenarioActivity"
LOCKED_VOICE_NAME = APP_PACKAGE + ".glasses.LockedVoiceScenarioActivity#lockedVoice"
LOCKED_VOICE_STEP = re.compile(r"GoModeLockedVoice: SCENARIO (ready|talking|passed|failed)$")
LOCKED_VOICE_PIN = "1234"
LOCKED_VOICE_TIMEOUT_SECONDS = 180
SILENCE_TIMEOUT_SECONDS = 10
# Where the app finds model weights; see selectedModelPaths in LocalLlmEngine.kt. Any file there
# lets a test that selects the local language model load real weights.
DEVICE_MODEL_DIRECTORY = "/data/local/tmp/llm"
APP_MODEL_DIRECTORIES = ("no_backup/models", "files/models")
# Logcat's default buffers, and the events buffer, whose wm_* lines record each Activity's pause, resume, and stop.
LOGCAT = ("logcat", "-b", "main,system,crash,events")
# Logcat lines of a LiteRT-LM model load; only LiteRtLmRunner records LocalModelLoad diagnostics.
MODEL_LOAD = re.compile(r"LocalModelLoad: local_load |liblitertlm_jni\.so|Initialized Google AI Edge LiteRT-LM")
# AndroidJUnitRunner's status codes for an error and a failure. The watchdog and the locked-voice
# scenario report theirs as a failure.
FAILED_STATUSES = (-1, -2)


@dataclasses.dataclass(frozen=True)
class DeniedPermission:
    """A suite whose cases each run in their own process with [permission] revoked; see denied_permission."""

    annotation: str
    permission: str
    refused: bool


# The microphone cases answer Android's prompt. The local network cases see the hint that a prior refusal leaves.
DENIED_PERMISSIONS = {
    "microphone": DeniedPermission(APP_PACKAGE + ".DeniedMicrophonePermission", RECORD_AUDIO, False),
    "local-network": DeniedPermission(APP_PACKAGE + ".DeniedLocalNetworkPermission", ACCESS_LOCAL_NETWORK, True),
}


@dataclasses.dataclass
class TestResult:
    name: str
    seconds: float
    status: int


@dataclasses.dataclass
class InstrumentationResult:
    passed: bool
    seconds: float
    tests: list[TestResult]
    # Discovered tests that did not report a result, such as those after an instrumentation crash.
    missing: list[str]


def qualify_test_classes(selection: str, sources: pathlib.Path) -> str:
    """Qualify each simple class name in the comma-separated CLASS[#METHOD] [selection].

    A name that contains a dot is already qualified and passes through unchanged. A simple name must
    match exactly one NAME.kt file under [sources]; its path gives the package.
    """
    qualified = []
    for item in selection.split(","):
        name, hash_sign, method = item.partition("#")
        if "." not in name:
            files = sorted(sources.rglob(name + ".kt"))
            if len(files) != 1:
                raise ValueError(f"--class {name} matches {len(files)} files named {name}.kt under {sources}")
            name = ".".join(files[0].relative_to(sources).with_suffix("").parts)
        qualified.append(name + hash_sign + method)
    return ",".join(qualified)


def shell(adb: str, serial: str, *arguments: str) -> str:
    return subprocess.run(
        [adb, "-s", serial, "shell", *arguments], capture_output=True, text=True, check=True
    ).stdout.strip()


def require_emulator(adb: str, serial: str) -> None:
    """Refuse unsupported devices before installs, forwarding, or permission changes."""
    if shell(adb, serial, "getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("Android tests require an emulator; device settings and APKs were not changed")
    if shell(adb, serial, "getprop", "ro.build.version.sdk") != "37":
        raise RuntimeError("Model-free speech fixtures require the stock API 37 emulator; device was not changed")
    if shell(adb, serial, "am", "get-current-user") != "0":
        raise RuntimeError("Android fixtures require the emulator's primary user; device was not changed")
    settings = shell(adb, serial, "dumpsys", "lock_settings")
    primary = re.search(r"(?ms)^  User 0\n(.*?)(?=^  User |\Z)", settings)
    credentials = re.findall(r"^\s+CredentialType: ([A-Z_]+)$", primary[1], re.MULTILINE) if primary else []
    if credentials != ["NONE"]:
        raise RuntimeError("Android tests require an emulator without a secure credential; device was not changed")


def require_no_models(adb: str, serial: str) -> None:
    """Refuse a device holding model files, which ordinary tests could load, before changing it."""
    found = [
        line
        for command in (
            ["find", DEVICE_MODEL_DIRECTORY, "-type", "f"],
            # Fails without output when the app is not installed.
            ["run-as", APP_PACKAGE, "find", *APP_MODEL_DIRECTORIES, "-type", "f"],
        )
        for line in subprocess.run(
            [adb, "-s", serial, "shell", *command], capture_output=True, text=True, check=False
        ).stdout.splitlines()
    ]
    if found:
        raise RuntimeError(
            f"Model-free tests refuse a device holding model files: {', '.join(found)}; "
            "remove them or use another emulator; device was not changed"
        )


def model_loads(results: pathlib.Path) -> list[str]:
    """Return the logcat lines in [results] that show a real local model load."""
    loads = []
    for path in sorted(results.glob("*logcat.log")):
        with path.open(errors="replace") as lines:
            loads.extend(f"{path.name}: {line.strip()}" for line in lines if MODEL_LOAD.search(line))
    return loads


def gradle(arguments: list[str], verbose: bool, environment: dict[str, str]) -> None:
    """Run Gradle in android/ with the checked SDK, adding [environment]."""
    sdk_script = pathlib.Path(__file__).with_name("android_sdk.py")
    subprocess.run([sys.executable, str(sdk_script), "check"], check=True)
    sdk = find_sdkmanager()
    if sdk is None:
        raise RuntimeError("Android SDK was not available after setup")
    gradle_env = {**os.environ, "ANDROID_HOME": sdk[1], "ANDROID_SDK_ROOT": sdk[1], **environment}
    log = "--console=plain" if verbose else "--quiet"
    # android/gradle.properties owns Gradle daemon idle timeout, configuration cache, and in-process Kotlin.
    subprocess.run(["./gradlew", *arguments, log], cwd=ROOT / "android", env=gradle_env, check=True)


def wait_for_idle_device(adb: str, serial: str) -> None:
    """Wait for the CPU to be mostly idle for three seconds, or report that it never was.

    Android reports a completed boot about 20 seconds before its startup work ends.
    """
    started = time.monotonic()
    previous: list[int] | None = None
    idle_samples = 0
    while time.monotonic() - started < IDLE_TIMEOUT_SECONDS:
        # user nice system idle iowait irq softirq steal; the guest fields after them repeat user and nice.
        ticks = [int(value) for value in shell(adb, serial, "head", "-n", "1", "/proc/stat").split()[1:9]]
        if previous is not None:
            spent = [now - before for now, before in zip(ticks, previous, strict=True)]
            idle_samples = idle_samples + 1 if spent[3] >= IDLE_CPU_FRACTION * sum(spent) else 0
            if idle_samples == 3:
                print(f"Device idle after {time.monotonic() - started:.1f}s", flush=True)
                return
        previous = ticks
        time.sleep(1)
    print(f"Device still busy after {IDLE_TIMEOUT_SECONDS}s; dial tests may miss Telecom's deadline", flush=True)


def prepare_apks(adb: str, serial: str, telecom: bool, verbose: bool, skip_build: bool) -> None:
    """Build unless skipped, then install each APK independently so completed installs survive retry."""
    modules = ["gomode", "dial-fixture"] if telecom else ["gomode"]
    apk_paths = [
        ROOT / "android" / path
        for module in modules
        for path in (
            f"{module}/build/outputs/apk/debug/{module}-debug.apk",
            f"{module}/build/outputs/apk/androidTest/debug/{module}-debug-androidTest.apk",
        )
    ]
    if skip_build:
        missing = [str(path) for path in apk_paths if not path.is_file()]
        if missing:
            raise RuntimeError(f"Missing prebuilt APKs for --skip-build: {', '.join(missing)}")
    else:
        tasks = [f":{module}:{task}" for module in modules for task in ("assembleDebug", "assembleDebugAndroidTest")]
        gradle(tasks, verbose, {"ANDROID_SERIAL": serial})
    for path in apk_paths:
        subprocess.run([adb, "-s", serial, "install", "-r", "-t", str(path)], check=True)
    # A reinstall keeps grants, but the locked-voice scenario's data clear drops them.
    shell(adb, serial, "pm", "grant", APP_PACKAGE, ACCESS_LOCAL_NETWORK)
    if telecom:
        # Telecom's fixed five-second redirection deadline includes cold app startup.
        output = shell(adb, serial, "cmd", "package", "compile", "-m", "speed", "-f", APP_PACKAGE)
        if output != "Success":
            raise RuntimeError(f"Could not compile the dial fixture APK: {output}")
        # A phone's first launch is never a dial: enabling dial-to-start requires opening the app. The first
        # launch after an install loads the app uncached, which alone took most of that deadline in CI.
        output = shell(adb, serial, "am", "start", "-W", "-n", APP_PACKAGE + "/.MainActivity")
        if "Status: ok" not in output:
            raise RuntimeError(f"Could not open the app before the dial tests: {output}")
        shell(adb, serial, "am", "force-stop", APP_PACKAGE)
        # Startup work after a boot slowed the first dial past that deadline in CI.
        wait_for_idle_device(adb, serial)


@contextlib.contextmanager
def hosted_fixture() -> Iterator[int]:
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FixtureHandler)
    worker = threading.Thread(target=server.serve_forever)
    worker.start()
    try:
        yield server.server_port
    finally:
        server.shutdown()
        worker.join()
        server.server_close()


def stop_fixture(process: subprocess.Popen[bytes]) -> None:
    if process.poll() is not None:
        return
    for sig in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(process.pid, sig)
        except ProcessLookupError:
            return
        try:
            process.wait(timeout=10)
            return
        except subprocess.TimeoutExpired:
            continue
    raise RuntimeError("Gateway fixture did not terminate")


@contextlib.contextmanager
def gateway_fixture(results: pathlib.Path, prebuilt: pathlib.Path | None) -> Iterator[tuple[int, int]]:
    """Yield the synthetic gateway's port and the production gateway's port, building the fixture unless prebuilt."""
    # A private bound-port announcement identifies our process; never probe a
    # guessed free port that another process could take before the server starts.
    with tempfile.TemporaryDirectory(prefix="gomode-gateway-fixture-") as directory:
        binary = prebuilt or pathlib.Path(directory) / "android-voice-fixture"
        if prebuilt is None:
            subprocess.run(
                ["go", "build", "-o", str(binary), "./internal/cmd/android-voice-fixture"], cwd=ROOT, check=True
            )
        log_path = results / f"{pathlib.Path(directory).name}.log"
        with log_path.open("wb") as output:
            process = subprocess.Popen(
                [str(binary), "-addr", "127.0.0.1:0", "-rtc-ip", "10.0.2.2"],
                cwd=ROOT,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
            try:
                deadline = time.monotonic() + 30
                ports: dict[str, int] = {}
                with log_path.open() as log:
                    while time.monotonic() < deadline:
                        line = log.readline()
                        match = re.search(r'msg=(listening|"production listening") addr=127\.0\.0\.1:([0-9]+)$', line)
                        if match:
                            ports[match[1]] = int(match[2])
                        if len(ports) == 2:
                            yield ports["listening"], ports['"production listening"']
                            return
                        if process.poll() is not None:
                            raise RuntimeError(f"Gateway fixture exited during startup; see {log_path}")
                        time.sleep(0.05)
                raise RuntimeError(f"Gateway fixture did not announce readiness; see {log_path}")
            finally:
                stop_fixture(process)


@contextlib.contextmanager
def forward_ports(adb: str, serial: str, ports: list[int]) -> Iterator[None]:
    with contextlib.ExitStack() as cleanup:
        for port in ports:
            reverse = f"tcp:{port}"
            subprocess.run([adb, "-s", serial, "reverse", reverse, reverse], stdout=subprocess.DEVNULL, check=True)
            cleanup.callback(subprocess.run, [adb, "-s", serial, "reverse", "--remove", reverse], check=True)
        yield


@contextlib.contextmanager
def denied_permission(adb: str, serial: str, permission: str, refused: bool) -> Iterator[None]:
    """Revoke [permission] outside instrumentation, where revocation is safe, then restore the grant it found.

    Without [refused], the app's next request prompts; with it, Android reports a prior refusal, so the app
    does not ask.
    """
    permissions = shell(adb, serial, "dumpsys", "package", APP_PACKAGE)
    match = re.search(re.escape(permission) + r": granted=(true|false), flags=\[([^]]*)\]", permissions)
    if match is None:
        raise RuntimeError(f"Could not read the app's {permission} permission")
    granted = match[1] == "true"
    original_flags = set(match[2].strip().split("|"))
    flags = [flag for flag in ("user-set", "user-fixed") if flag.upper().replace("-", "_") in original_flags]
    try:
        shell(adb, serial, "pm", "revoke", APP_PACKAGE, permission)
        shell(adb, serial, "pm", "clear-permission-flags", APP_PACKAGE, permission, "user-set", "user-fixed")
        if refused:
            shell(adb, serial, "pm", "set-permission-flags", APP_PACKAGE, permission, "user-set")
        yield
    finally:
        shell(adb, serial, "am", "force-stop", APP_PACKAGE)
        shell(adb, serial, "pm", "grant" if granted else "revoke", APP_PACKAGE, permission)
        shell(adb, serial, "pm", "clear-permission-flags", APP_PACKAGE, permission, "user-set", "user-fixed")
        if flags:
            shell(adb, serial, "pm", "set-permission-flags", APP_PACKAGE, permission, *flags)


def clear_device_external_files(adb: str, serial: str, target: str) -> None:
    """Remove stale test screenshots and dumps from the target app's external files directory."""
    external = f"/sdcard/Android/data/{target}/files"
    subprocess.run([adb, "-s", serial, "shell", "rm", "-rf", f"{external}/*"], capture_output=True, check=False)


def pull_device_external_files(adb: str, serial: str, target: str, destination: pathlib.Path) -> None:
    """Pull test-generated screenshots and hierarchy dumps on failure so CI uploads preserve them."""
    external = f"/sdcard/Android/data/{target}/files"
    listing = subprocess.run(
        [adb, "-s", serial, "shell", "find", external, "-type", "f"],
        capture_output=True,
        text=True,
        check=False,
    )
    if listing.returncode != 0 or not listing.stdout.strip():
        return
    destination.mkdir(parents=True, exist_ok=True)
    pull = subprocess.run(
        [adb, "-s", serial, "pull", f"{external}/.", str(destination)],
        capture_output=True,
        text=True,
        check=False,
    )
    if pull.returncode != 0:
        detail = (pull.stderr or pull.stdout).strip()
        print(f"Warning: could not pull device artifacts from {external}: {detail}", file=sys.stderr)


def instrument(
    adb: str,
    serial: str,
    results: pathlib.Path,
    name: str,
    runner: str,
    arguments: dict[str, str],
    discovery: bool,
) -> InstrumentationResult:
    command = [adb, "-s", serial, "shell", "am", "instrument", "-w", "-r"]
    command.extend(("-e", "timeout_msec", str(TEST_TIMEOUT_SECONDS * 1000)))
    for key, value in arguments.items():
        command.extend(("-e", key, value))
    if discovery:
        command.extend(("-e", "log", "true"))
    command.append(runner)
    started = time.monotonic()
    test_started = started
    current: dict[str, str] = {}
    tests: list[TestResult] = []
    summary = False
    failed = False
    completed = False
    target = runner.partition("/")[0].removesuffix(".test")
    # The running test's name and start, shared with the watchdog thread.
    lock = threading.Lock()
    running: tuple[str, float] | None = None
    timed_out: TestResult | None = None
    finished = threading.Event()

    def watchdog() -> None:
        nonlocal timed_out
        while not finished.wait(1):
            with lock:
                if running is None or time.monotonic() - running[1] < WATCHDOG_SECONDS:
                    continue
                timed_out = TestResult(running[0], time.monotonic() - running[1], -2)
            # Stopping the target ends its instrumentation, so am instrument exits.
            shell(adb, serial, "am", "force-stop", target)
            return

    with contextlib.ExitStack() as stack:
        log = stack.enter_context((results / f"{name}.log").open("w"))
        if not discovery:
            clear_device_external_files(adb, serial, target)
            # The ring buffer holds seconds of a loaded emulator; stream the whole run so a
            # failure in an early test keeps its evidence.
            shell(adb, serial, *LOGCAT, "-c")
            logcat = stack.enter_context((results / f"{name}-logcat.log").open("w"))
            reader = subprocess.Popen(
                [adb, "-s", serial, *LOGCAT, "-v", "threadtime"], stdout=logcat, stderr=subprocess.STDOUT
            )
            stack.callback(reader.wait)
            stack.callback(reader.terminate)
        process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        monitor = threading.Thread(target=watchdog, daemon=True)
        monitor.start()
        try:
            assert process.stdout is not None
            for line in process.stdout:
                log.write(line)
                log.flush()
                if not discovery and (
                    line.startswith("INSTRUMENTATION_STATUS: stack=")
                    or not line.startswith(("INSTRUMENTATION_STATUS:", "INSTRUMENTATION_STATUS_CODE:"))
                ):
                    print(line, end="", flush=True)
                match = re.match(r"INSTRUMENTATION_STATUS: (class|test)=(.*)", line)
                if match:
                    current[match[1]] = match[2].strip()
                code = re.match(r"INSTRUMENTATION_STATUS_CODE: (-?[0-9]+)", line)
                if code and "class" in current and "test" in current:
                    status = int(code[1])
                    if status == 1:
                        test_started = time.monotonic()
                        with lock:
                            running = (current["class"] + "#" + current["test"], test_started)
                    else:
                        with lock:
                            running = None
                        test = TestResult(
                            current["class"] + "#" + current["test"], time.monotonic() - test_started, status
                        )
                        tests.append(test)
                        current = {}
                        if not discovery:
                            print(f"TEST {test.seconds:.3f}s status={status} {test.name}", flush=True)
                summary |= re.fullmatch(r"OK \([0-9]+ tests?\)", line.strip()) is not None
                failed |= line.startswith(("FAILURES!!!", "INSTRUMENTATION_FAILED:", "INSTRUMENTATION_ABORTED:"))
                completed |= line.strip() == "INSTRUMENTATION_CODE: -1"
            status = process.wait()
        finally:
            finished.set()
            monitor.join()
            if process.poll() is None:
                # Cancelling adb alone leaves remote instrumentation running.
                try:
                    shell(adb, serial, "am", "force-stop", target)
                finally:
                    process.terminate()
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()
            if process.stdout is not None:
                process.stdout.close()
    if timed_out is not None:
        tests.append(timed_out)
        failed = True
        print(
            f"TIMEOUT {timed_out.seconds:.3f}s {timed_out.name}: stopped {target} after {WATCHDOG_SECONDS}s",
            file=sys.stderr,
            flush=True,
        )
    result = InstrumentationResult(
        status == 0 and summary and completed and not failed, time.monotonic() - started, tests, []
    )
    if not discovery and not result.passed:
        pull_device_external_files(adb, serial, target, results / f"{name}-device-files")
        explain_speech_language_failure(results / f"{name}-logcat.log")
        for test in tests:
            if test.status in FAILED_STATUSES:
                print_failure_diagnostics(results, name, test.name)
    return result


def print_failure_diagnostics(results: pathlib.Path, name: str, test: str) -> None:
    """Write [test]'s own logcat lines beside the run's logcat and name them with its screenshot and hierarchy.

    The slice runs from TestRunner's "started" line to its "finished" line, which follows the failure capture,
    or to the end of the log when the watchdog stopped the test.
    """
    owner, _, method = test.partition("#")
    runner_name = f"{method}({owner})"
    found = False
    sliced = results / f"{name}-failures" / f"{owner.rpartition('.')[2]}_{method}-logcat.log"
    sliced.parent.mkdir(parents=True, exist_ok=True)
    with (results / f"{name}-logcat.log").open(errors="replace") as lines, sliced.open("w") as out:
        for line in lines:
            if not found and f"TestRunner: started: {runner_name}" in line:
                found = True
            if found:
                out.write(line)
                if f"TestRunner: finished: {runner_name}" in line:
                    break
    if not found:
        sliced.unlink()
    # captureFailureDiagnostics names the capture after the test class's simple name and the method.
    capture = results / f"{name}-device-files" / "failure-diagnostics" / f"{owner.rpartition('.')[2]}_{method}"
    paths = [str(path) for path in (sliced, capture.with_suffix(".png"), capture.with_suffix(".xml")) if path.exists()]
    print(f"Diagnostics for {test}:", *(paths or ["none captured"]), sep="\n  ", file=sys.stderr, flush=True)


def explain_speech_language_failure(logcat: pathlib.Path) -> None:
    """Name the missing annotation when device speech stopped at its language check."""
    with logcat.open(errors="replace") as lines:
        match = next((m for line in lines if (m := SPEECH_LANGUAGE_FAILURE.search(line))), None)
    if match:
        print(
            f"Hint: {logcat} shows '{match[0]}'. A case that starts device speech on the emulator "
            "needs @ModelFreeSpeech and ModelFreeSpeechRule.",
            file=sys.stderr,
        )


def run_suite(
    adb: str,
    serial: str,
    results: pathlib.Path,
    name: str,
    runner: str,
    arguments: dict[str, str],
    denied: DeniedPermission | None,
) -> InstrumentationResult:
    discovered = instrument(adb, serial, results, name + "-discovery", runner, arguments, True)
    (results / f"{name}-discovery.json").write_text(json.dumps(dataclasses.asdict(discovered), indent=2) + "\n")
    if not discovered.passed:
        raise RuntimeError(f"Instrumentation discovery failed for {name}; see {results}")
    if not discovered.tests:
        print(f"{name}: no matching tests", flush=True)
        return discovered
    if denied is not None:
        # Each case starts from a revoked permission, so one case's grant cannot hide another's prompt.
        runs = []
        for test in discovered.tests:
            with denied_permission(adb, serial, denied.permission, denied.refused):
                # Name each case's logs, so later cases keep earlier evidence.
                case = f"{name}-{test.name.rpartition('.')[2]}"
                runs.append(instrument(adb, serial, results, case, runner, {**arguments, "class": test.name}, False))
        result = InstrumentationResult(
            all(run.passed for run in runs),
            sum(run.seconds for run in runs),
            [test for run in runs for test in run.tests],
            [],
        )
    else:
        result = instrument(adb, serial, results, name, runner, arguments, False)
    expected = {test.name for test in discovered.tests}
    actual = {test.name for test in result.tests}
    result.missing = sorted(expected - actual)
    complete = expected == actual and len(result.tests) == len(discovered.tests)
    print(
        f"{name}: {len(result.tests)}/{len(discovered.tests)} tests in {result.seconds:.2f}s; "
        f"passed={result.passed and complete}",
        flush=True,
    )
    if not complete:
        print(
            f"Missing tests: {result.missing}; unexpected tests: {sorted(actual - expected)}",
            file=sys.stderr,
        )
    result.passed &= complete
    (results / f"{name}.json").write_text(json.dumps(dataclasses.asdict(result), indent=2) + "\n")
    return result


@contextlib.contextmanager
def locked_screen(adb: str, serial: str) -> Iterator[None]:
    """Lock the screen behind a PIN, turned off, then restore the unlocked screen it found."""
    # Setting a PIN enables the lock screen and clearing it disables it, whatever it was before.
    disabled = shell(adb, serial, "locksettings", "get-disabled")
    if disabled not in ("true", "false"):
        raise RuntimeError(f"Could not read whether the lock screen is disabled: {disabled}")
    try:
        shell(adb, serial, "locksettings", "set-pin", LOCKED_VOICE_PIN)
        # The scenario reports ready once its activity stops, before the keyguard shows on a loaded host.
        lock_screen(adb, serial)
        yield
    finally:
        shell(adb, serial, "locksettings", "clear", "--old", LOCKED_VOICE_PIN)
        shell(adb, serial, "locksettings", "set-disabled", disabled)
        unlock_screen(adb, serial)


def locked_voice_check(adb: str, serial: str, results: pathlib.Path, step: str) -> None:
    """Check what only the host sees at [step]: a locked screen, and for a call, a silenced recorder."""
    uid = re.search(r"^\s*appId=([0-9]+)$", shell(adb, serial, "dumpsys", "package", APP_PACKAGE), re.MULTILINE)
    if uid is None:
        raise RuntimeError("Could not read the app's uid")
    window = shell(adb, serial, "dumpsys", "window")
    # At talking, Android silences the background call's phone recorder; see RtcStreamCapture.kt. It did so
    # about 3.4 s after the recorder started, which can be after the call reaches talking.
    deadline = time.monotonic() + SILENCE_TIMEOUT_SECONDS
    while True:
        audio = shell(adb, serial, "dumpsys", "audio")
        recorders = [line for line in audio.splitlines() if f"uid:{uid[1]} " in line and "silenced:" in line]
        silenced = bool(recorders) and all("silenced:true" in line for line in recorders)
        if step != "talking" or silenced or time.monotonic() >= deadline:
            break
        time.sleep(0.2)
    services = shell(adb, serial, "dumpsys", "activity", "services", APP_PACKAGE)
    processes = shell(adb, serial, "dumpsys", "activity", "processes", APP_PACKAGE)
    dumps = (("window", window), ("audio", audio), ("services", services), ("processes", processes))
    for name, text in dumps:
        (results / f"locked-voice-{step}-{name}.txt").write_text(text + "\n")
    if not re.search(r"isKeyguardShowing=true|mShowingLockscreen=true", window):
        raise RuntimeError(f"The keyguard does not show at {step}")
    # At ready, the scenario still holds the microphone service it took while visible, and checks it itself.
    if step != "ready" and "VoiceService" in services:
        raise RuntimeError(f"VoiceService runs at {step}")
    if step == "talking" and not silenced:
        raise RuntimeError(f"The call's phone recorder is not silenced: {recorders}")


def run_locked_voice(adb: str, serial: str, results: pathlib.Path, gateway: int) -> InstrumentationResult:
    """Run the debug build's locked-voice scenario outside instrumentation, which grants the microphone."""
    started = time.monotonic()
    logcat_path = results / "locked-voice-logcat.log"
    passed = False
    try:
        shell(adb, serial, "pm", "clear", APP_PACKAGE)
        for permission in ("BLUETOOTH_CONNECT", "POST_NOTIFICATIONS", "RECORD_AUDIO", "ACCESS_LOCAL_NETWORK"):
            shell(adb, serial, "pm", "grant", APP_PACKAGE, "android.permission." + permission)
        unlock_screen(adb, serial)
        shell(adb, serial, *LOGCAT, "-c")
        with (
            logcat_path.open("w") as logcat,
            subprocess.Popen(
                [adb, "-s", serial, *LOGCAT, "-v", "threadtime"], stdout=logcat, stderr=subprocess.STDOUT
            ) as reader,
        ):
            try:
                shell(
                    adb,
                    serial,
                    "am",
                    "start",
                    "-W",
                    "-n",
                    LOCKED_VOICE_ACTIVITY,
                    "--es",
                    "gatewayBaseUrl",
                    f"http://localhost:{gateway}",
                )
                with locked_screen(adb, serial):
                    done: set[str] = set()
                    deadline = time.monotonic() + LOCKED_VOICE_TIMEOUT_SECONDS
                    while time.monotonic() < deadline:
                        steps = [
                            match[1]
                            for line in logcat_path.read_text(errors="replace").splitlines()
                            if (match := LOCKED_VOICE_STEP.search(line))
                        ]
                        if "passed" in steps or "failed" in steps:
                            passed = "passed" in steps
                            break
                        for step in steps:
                            if step in done:
                                continue
                            done.add(step)
                            print(f"locked-voice: {step}", flush=True)
                            locked_voice_check(adb, serial, results, step)
                            shell(
                                adb,
                                serial,
                                "run-as",
                                APP_PACKAGE,
                                "sh",
                                "-c",
                                f"'mkdir -p files/locked-voice && touch files/locked-voice/{step}'",
                            )
                        time.sleep(0.5)
                    else:
                        print(f"locked-voice: timed out after {LOCKED_VOICE_TIMEOUT_SECONDS}s", file=sys.stderr)
            finally:
                reader.terminate()
    except (RuntimeError, subprocess.CalledProcessError) as error:
        print(f"locked-voice: {error}", file=sys.stderr, flush=True)
    finally:
        # The scenario saved a fixture service and settings; a clear leaves no trace for later runs.
        shell(adb, serial, "am", "force-stop", APP_PACKAGE)
        shell(adb, serial, "pm", "clear", APP_PACKAGE)
    seconds = time.monotonic() - started
    result = InstrumentationResult(passed, seconds, [TestResult(LOCKED_VOICE_NAME, seconds, 0 if passed else -2)], [])
    print(f"locked-voice: passed={passed} in {seconds:.2f}s; logcat: {logcat_path}", flush=True)
    (results / "locked-voice.json").write_text(json.dumps(dataclasses.asdict(result), indent=2) + "\n")
    return result


def failed_tests(result: InstrumentationResult) -> list[str]:
    """Return the tests in [result] that failed or never reported a result."""
    return [test.name for test in result.tests if test.status in FAILED_STATUSES] + result.missing


def rerun_commands(failed: dict[str, list[str]], ci: bool) -> list[str]:
    """Return one command per --module in [failed] that reruns only its tests on the installed APKs."""
    commands = []
    for module, tests in failed.items():
        if not tests:
            continue
        command = ["uv", "run", "--locked", "python", "scripts/android_e2e.py", "--module", module]
        if module != "locked-voice":
            # AndroidJUnitRunner's class argument takes a comma-separated list. Each suite keeps its
            # annotation filters, so a DENIED_PERMISSIONS case still runs in its own process.
            command.extend(("--class", ",".join(dict.fromkeys(tests))))
        if ci:
            command.append("--ci")
        command.append("--skip-build")
        commands.append(shlex.join(command))
    return commands


def new_results() -> pathlib.Path:
    """Create the directory that holds one run's logs and results, with the checkout's revision in revision.txt."""
    RESULTS_ROOT.mkdir(parents=True, exist_ok=True)
    results = pathlib.Path(tempfile.mkdtemp(prefix=time.strftime("%Y%m%d-%H%M%S-"), dir=RESULTS_ROOT))
    (results / "revision.txt").write_text(checkout_revision() + "\n")
    return results


def checkout_revision() -> str:
    """Return HEAD, suffixed with -dirty when tracked files differ from it, so a comparison names what it ran.

    With --skip-build, the installed APKs may predate it.
    """

    def git(*arguments: str) -> str:
        return subprocess.run(["git", *arguments], cwd=ROOT, capture_output=True, text=True, check=True).stdout.strip()

    return git("rev-parse", "HEAD") + ("-dirty" if git("status", "--porcelain", "--untracked-files=no") else "")


def run_capture_tests(port: int, arguments: dict[str, str], serial: str, gateway_port: int | None = None) -> int:
    """Run explicit documentation captures on their hosted fixture; the caller installs the APKs once."""
    adb = adb_path()
    results = new_results()
    with forward_ports(adb, serial, [port] if gateway_port is None else [port, gateway_port]):
        result = run_suite(
            adb, serial, results, "captures", APP_RUNNER, {"baseUrl": f"http://localhost:{port}", **arguments}, None
        )
        return 0 if result.passed and result.tests else 1


def shard(value: str) -> tuple[int, int]:
    """Parse INDEX/COUNT into AndroidJUnitRunner's zero-based shardIndex and numShards."""
    index, _, count = value.partition("/")
    try:
        parsed = int(index), int(count)
    except ValueError:
        raise argparse.ArgumentTypeError(f"expected INDEX/COUNT, got {value!r}") from None
    if not 0 <= parsed[0] < parsed[1]:
        raise argparse.ArgumentTypeError(f"expected 0 <= INDEX < COUNT, got {value!r}")
    return parsed


def exit_on_signal(signum: int, _frame: object) -> None:
    raise SystemExit(128 + signum)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--module",
        choices=("app", "locked-voice", "telecom"),
        help="run only one instrumentation APK, or the app's locked-voice scenario",
    )
    parser.add_argument(
        "--class",
        dest="test_class",
        metavar="CLASS[#METHOD]",
        help="focus a comma-separated list of classes or methods (app unless --module telecom); a simple "
        "class name resolves through the one file of that name in the module's instrumentation sources",
    )
    parser.add_argument("--ci", action="store_true", help="skip @LocalEmulatorOnly variants to fit slower CI runners")
    parser.add_argument("--skip-build", action="store_true", help="install existing APKs without invoking Gradle")
    parser.add_argument(
        "--gateway-fixture",
        type=pathlib.Path,
        metavar="PATH",
        help="run this prebuilt android-voice-fixture instead of building it",
    )
    parser.add_argument(
        "--shard",
        type=shard,
        metavar="INDEX/COUNT",
        help="run the zero-based INDEX of COUNT runner shards of --module app or telecom",
    )
    parser.add_argument("--verbose", action="store_true", help="log every Gradle task and its outcome")
    args = parser.parse_args()
    # The locked-voice scenario runs outside instrumentation, so every shard would repeat it.
    if args.shard and args.module not in ("app", "telecom"):
        parser.error("--shard requires --module app or --module telecom")
    module = args.module or ("app" if args.test_class else None)
    if args.test_class and module in TEST_SOURCES:
        try:
            args.test_class = qualify_test_classes(args.test_class, TEST_SOURCES[module])
        except ValueError as error:
            parser.error(str(error))
    adb = adb_path()
    if os.environ.get("ANDROID_SERIAL"):
        serial = selected_device_serial(adb)
    else:
        emulators = [serial for serial in ready_device_serials(adb) if serial.startswith("emulator-")]
        if len(emulators) != 1:
            raise RuntimeError(f"Expected one ready emulator, found {len(emulators)}; set ANDROID_SERIAL")
        serial = emulators[0]
    claim_device(serial)
    require_emulator(adb, serial)
    require_no_models(adb, serial)
    # A previous run or a person can leave the screen off or locked, which fails UI tests.
    unlock_screen(adb, serial)
    signal.signal(signal.SIGTERM, exit_on_signal)
    results_dir = new_results()
    started = time.monotonic()
    prepare_apks(adb, serial, module in (None, "telecom"), args.verbose, args.skip_build)
    selection = {"class": args.test_class} if args.test_class else {}
    if args.shard:
        # The runner hashes each test to one shard, in discovery and in the run alike.
        selection |= {"shardIndex": str(args.shard[0]), "numShards": str(args.shard[1])}
    app_excluded = [*EXCLUDED, APP_LOCAL_ONLY] if args.ci else EXCLUDED
    telecom_excluded = {"notAnnotation": TELECOM_LOCAL_ONLY} if args.ci else {}
    # Each suite's result, keyed by the --module that reruns it.
    results: list[tuple[str, InstrumentationResult]] = []
    with (
        hosted_fixture() as hosted,
        gateway_fixture(results_dir, args.gateway_fixture) as (gateway, production),
        forward_ports(adb, serial, [hosted, gateway, production]),
    ):
        if module in (None, "app"):
            ensure_emulator_ipv4_route(adb, serial, 2.0)
            arguments = {
                "baseUrl": f"http://localhost:{hosted}",
                "gatewayBaseUrl": f"http://localhost:{gateway}",
                "productionGatewayBaseUrl": f"http://localhost:{production}",
                **selection,
            }
            for name, denied in DENIED_PERMISSIONS.items():
                suite = run_suite(
                    adb,
                    serial,
                    results_dir,
                    f"app-{name}-denied",
                    APP_RUNNER,
                    {**arguments, "annotation": denied.annotation, "notAnnotation": ",".join(app_excluded)},
                    denied,
                )
                results.append(("app", suite))
                ensure_emulator_ipv4_route(adb, serial, 2.0)
            denied_annotations = [denied.annotation for denied in DENIED_PERMISSIONS.values()]
            app = run_suite(
                adb,
                serial,
                results_dir,
                "app",
                APP_RUNNER,
                {**arguments, "notAnnotation": ",".join([*app_excluded, *denied_annotations])},
                None,
            )
            results.append(("app", app))
        if module in (None, "telecom"):
            ensure_emulator_ipv4_route(adb, serial, 2.0)
            telecom = run_suite(
                adb,
                serial,
                results_dir,
                "telecom",
                TELECOM_RUNNER,
                {"baseUrl": f"http://localhost:{gateway}", **telecom_excluded, **selection},
                None,
            )
            results.append(("telecom", telecom))
        # Last: its app data clear also clears the roles and grants that the suites above set up.
        if module in (None, "locked-voice") and not args.test_class:
            ensure_emulator_ipv4_route(adb, serial, 2.0)
            results.append(("locked-voice", run_locked_voice(adb, serial, results_dir, gateway)))
    count = sum(len(result.tests) for _, result in results)
    loads = model_loads(results_dir)
    passed = all(result.passed for _, result in results) and count > 0 and not loads
    if not count:
        print("No model-free tests matched the selection.", file=sys.stderr)
    if loads:
        print("A model-free run loaded a local model:", *loads, sep="\n  ", file=sys.stderr)
    print(
        f"Android model-free run: {count} tests in {time.monotonic() - started:.2f}s; "
        f"passed={passed}; revision {(results_dir / 'revision.txt').read_text().strip()}; results: {results_dir}",
        flush=True,
    )
    failed: dict[str, list[str]] = {}
    for name, result in results:
        failed.setdefault(name, []).extend(failed_tests(result))
    commands = rerun_commands(failed, args.ci)
    if commands:
        print("Rerun the failed tests:", *commands, sep="\n  ", flush=True)
    return 0 if passed else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        print_failure(error)
        sys.exit(1)
