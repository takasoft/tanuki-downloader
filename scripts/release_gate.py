"""Release gate: builds the app, runs every offline device test on one device, and writes a summary.

    python scripts/release_gate.py            # shrunk release build, the one that counts
    python scripts/release_gate.py --debug    # debug build, quicker while working
    python scripts/release_gate.py --live     # also try real YouTube, reported but never blocking

The gate starts the project's own emulator (see CONTRIBUTING.md) when it isn't running, waits until it
has settled, and shuts it down again at the end, also after a failure or Ctrl+C. `--serial` uses
another device, and `--keep-emulator` leaves a started emulator running.

The app and its test APK come from one Gradle run and are signed with the standard Android debug key.
All tests that can run together do. Then come the tests that need something in between: killing the
app during a tag write, a download, and a conversion, Wi-Fi connecting while the app is not running and
after a restart of the emulator, installing the app again as an update, and a
backup and restore. Restoring removes the app first, so that part runs on emulators only.

No other app on the device is installed, changed, or removed. The test APK is removed at the end.

Each run writes `app/build/release-gate/<UTC time>/`: `summary.md` with the result of every test and
every skipped test with its reason, the raw output and device log of each part, and a screenshot and
log for each failure. The exit code is 0 only when every test that must pass did. If the emulator
itself dies, that is reported as an emulator failure and the device part starts again from the
beginning. Only the standard library is used. ANDROID_HOME and JAVA_HOME must be set.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "io.takasoft.tanukidownloader"
TEST_PACKAGE = f"{PACKAGE}.test"
RUNNER = f"{TEST_PACKAGE}/androidx.test.runner.AndroidJUnitRunner"
ARTIFACTS = f"/sdcard/Android/data/{PACKAGE}/files/test-artifacts"
LOCAL_TRANSPORT = "com.android.localtransport/.LocalTransport"
OUTPUT = ROOT / "app" / "build" / "release-gate"
WINDOWS = os.name == "nt"
# Every helper runs without its own window. Child programs share the hidden console, so none of them
# opens one either.
HIDDEN = {"creationflags": subprocess.CREATE_NO_WINDOW} if WINDOWS else {}
GROUP_LIMIT = 60 * 60
EMULATOR_RESTARTS = 2


class GateError(Exception):
    """The gate can't go on, for a reason that is not a test failure."""


class EmulatorDied(Exception):
    """The emulator stopped answering, so results so far say nothing about the app."""


@dataclass
class Result:
    name: str
    outcome: str  # passed, failed, or skipped
    seconds: float = 0
    message: str = ""
    files: list[str] = field(default_factory=list)


def say(text: str) -> None:
    print(f"[{datetime.now():%H:%M:%S}] {text}", flush=True)


def git(*arguments: str) -> str:
    return subprocess.run(["git", *arguments], cwd=ROOT, check=True, capture_output=True, text=True, **HIDDEN).stdout.strip()


class Device:
    """One device, always addressed by its serial."""

    def __init__(self, sdk: Path, serial: str):
        self.sdk = sdk
        self.serial = serial
        self.is_emulator = serial.startswith("emulator-")
        self.emulator: subprocess.Popen | None = None
        self.adb = [str(sdk / "platform-tools" / ("adb.exe" if WINDOWS else "adb")), "-s", serial]

    def run(self, *arguments: str, timeout: float = 300) -> str:
        try:
            result = subprocess.run(self.adb + list(arguments), capture_output=True, text=True, encoding="utf-8",
                                    errors="replace", timeout=timeout, **HIDDEN)
        except subprocess.TimeoutExpired:
            raise EmulatorDied(f"adb {arguments[0]} did not answer for {timeout:.0f} s") from None
        if result.returncode and not self.alive():
            raise EmulatorDied(f"the device was gone after adb {arguments[0]}")
        return result.stdout + result.stderr

    def shell(self, command: str, timeout: float = 300) -> str:
        return self.run("shell", command, timeout=timeout).strip()

    def alive(self) -> bool:
        if self.emulator is not None and self.emulator.poll() is not None:
            return False
        try:
            state = subprocess.run(self.adb + ["get-state"], capture_output=True, text=True, timeout=30, **HIDDEN)
        except subprocess.TimeoutExpired:
            return False
        return state.stdout.strip() == "device"

    def start(self, avd: str) -> None:
        """Uses the device if it is there, or starts [avd] on the port in the serial."""
        if self.alive():
            if self.is_emulator:
                running = self.run("emu", "avd", "name").splitlines()[0].strip()
                if running != avd:
                    raise GateError(f"{self.serial} is running {running}, not {avd}. Pass --avd or --serial.")
            say(f"Using {self.serial}, which was already running. It stays running.")
            return
        if not self.is_emulator:
            raise GateError(f"{self.serial} is not connected.")
        program = str(self.sdk / "emulator" / ("emulator.exe" if WINDOWS else "emulator"))
        avds = subprocess.run([program, "-list-avds"], capture_output=True, text=True, **HIDDEN).stdout.split()
        if avd not in avds:
            raise GateError(f"There is no emulator named {avd}. CONTRIBUTING.md shows how to create it.")
        say(f"Starting {avd} on {self.serial}")
        # Its own process group, so Ctrl+C reaches the gate first and the emulator is shut down in order.
        options = {"creationflags": subprocess.CREATE_NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP} if WINDOWS \
            else {"start_new_session": True}
        self.emulator = subprocess.Popen(
            [program, "-avd", avd, "-port", self.serial.removeprefix("emulator-"), "-no-window", "-no-audio",
             "-no-boot-anim", "-no-snapshot", "-gpu", "swiftshader_indirect", "-memory", "4096", "-cores", "4"],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, **options)
        started = time.time()
        while time.time() - started < 600:
            if self.emulator.poll() is not None:
                raise EmulatorDied(f"the emulator ended with code {self.emulator.returncode} while starting")
            if self.alive() and self.shell("getprop sys.boot_completed") == "1":
                say(f"Booted after {time.time() - started:.0f} s")
                self.settle()
                return
            time.sleep(2)
        raise EmulatorDied("the emulator did not start within 10 minutes")

    def restart(self) -> None:
        """Restarts Android and waits until it is up again."""
        say(f"Restarting {self.serial}")
        subprocess.run(self.adb + ["reboot"], capture_output=True, timeout=60, **HIDDEN)
        time.sleep(10)
        started = time.time()
        while time.time() - started < 300:
            try:
                if self.alive() and self.shell("getprop sys.boot_completed", timeout=30) == "1":
                    self.shell("setprop debug.hwui.drawing_enabled 1")
                    return
            except EmulatorDied:
                pass  # It answers for a moment and goes away again while it starts.
            time.sleep(2)
        raise EmulatorDied("the device did not come back after a restart")

    def settle(self, limit: float = 300) -> None:
        """Waits until Android's work after a boot is done: 15 seconds in a row under 20% CPU use."""

        def ticks() -> tuple[int, int]:
            values = [int(v) for v in self.shell("head -1 /proc/stat").split()[1:9]]
            return sum(values), values[3] + values[4]

        started = time.time()
        quiet = 0
        before = ticks()
        while quiet < 3 and time.time() - started < limit:
            time.sleep(5)
            now = ticks()
            busy = 1 - (now[1] - before[1]) / max(1, now[0] - before[0])
            quiet = quiet + 1 if busy < 0.2 else 0
            before = now
        say(f"CPU use settled after {time.time() - started:.0f} s" if quiet == 3
            else f"CPU use did not settle within {limit:.0f} s, going on")

    def stop(self) -> None:
        """Shuts down the emulator, but only one that [start] started."""
        emulator, self.emulator = self.emulator, None
        if emulator is None or emulator.poll() is not None:
            return
        say(f"Shutting down {self.serial}")
        try:
            subprocess.run(self.adb + ["emu", "kill"], capture_output=True, timeout=30, **HIDDEN)
            emulator.wait(timeout=60)
        except subprocess.TimeoutExpired:
            if WINDOWS:
                subprocess.run(["taskkill", "/PID", str(emulator.pid), "/T", "/F"], capture_output=True, **HIDDEN)
            else:
                os.killpg(emulator.pid, signal.SIGKILL)


@dataclass
class Build:
    kind: str
    commit: str
    version_name: str
    version_code: int
    app: Path
    test: Path


def describe_commit() -> str:
    return git("rev-parse", "HEAD") + (" with uncommitted changes" if git("status", "--porcelain") else "")


def build(kind: str, abi: str, skip: bool, out: Path) -> Build:
    """Builds both APKs, or finds the last ones, and makes sure that they belong together."""
    name = kind.capitalize()
    built = OUTPUT / f"built-{kind}.json"
    if not skip:
        say(f"Building the {kind} app and its tests")
        debug_key = Path.home() / ".android" / "debug.keystore"
        if not debug_key.exists():
            debug_key.parent.mkdir(exist_ok=True)
            keytool = Path(os.environ["JAVA_HOME"]) / "bin" / ("keytool.exe" if WINDOWS else "keytool")
            subprocess.run([str(keytool), "-genkeypair", "-keystore", str(debug_key), "-storepass", "android",
                            "-keypass", "android", "-alias", "androiddebugkey", "-keyalg", "RSA", "-validity", "10000",
                            "-dname", "CN=Android Debug,O=Android,C=US"], check=True, capture_output=True, **HIDDEN)
        # Test builds never use a real release key, even when one is set up on this computer.
        environment = os.environ | {"TANUKI_STORE_FILE": str(debug_key), "TANUKI_STORE_PASSWORD": "android",
                                    "TANUKI_KEY_ALIAS": "androiddebugkey", "TANUKI_KEY_PASSWORD": "android"}
        commit = describe_commit()
        built.unlink(missing_ok=True)
        gradle = str(ROOT / ("gradlew.bat" if WINDOWS else "gradlew"))
        result = subprocess.run([gradle, "--console=plain", f"-Ptanuki.testBuildType={kind}", f"assemble{name}",
                                 f"assemble{name}AndroidTest"], cwd=ROOT, env=environment, stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8",
                                errors="replace", **HIDDEN)
        (out / "gradle.txt").write_text(result.stdout, encoding="utf-8")
        if result.returncode:
            print("\n".join(result.stdout.splitlines()[-40:]))
            raise GateError("The build failed. See gradle.txt.")
        built.write_text(json.dumps({"commit": commit}), encoding="utf-8")
    if not built.exists():
        raise GateError(f"There is no {kind} build from the gate yet. Run without --skip-build.")

    # Gradle's own list names the files of the last build. Older APKs can still be in the folder.
    outputs = ROOT / "app" / "build" / "outputs" / "apk"
    app_folder, test_folder = outputs / kind, outputs / "androidTest" / kind
    elements = json.loads((app_folder / "output-metadata.json").read_text(encoding="utf-8"))["elements"]
    app = next((e for e in elements if any(f["value"] == abi for f in e["filters"])), None)
    if app is None:
        raise GateError(f"The build has no APK for {abi}.")
    test = json.loads((test_folder / "output-metadata.json").read_text(encoding="utf-8"))["elements"][0]
    if app["versionName"] not in test["outputFile"]:
        raise GateError(f"{test['outputFile']} was not built together with {app['outputFile']}.")
    commit = json.loads(built.read_text(encoding="utf-8"))["commit"]
    # Another build during the run would replace the files, so the gate installs its own copies.
    copies = OUTPUT / "apks"
    copies.mkdir(exist_ok=True)
    app_copy = shutil.copy2(app_folder / app["outputFile"], copies / "app.apk")
    test_copy = shutil.copy2(test_folder / test["outputFile"], copies / "test.apk")
    return Build(kind, commit, app["versionName"], app["versionCode"], Path(app_copy), Path(test_copy))


class Gate:
    def __init__(self, device: Device, build_: Build, out: Path):
        self.device = device
        self.build = build_
        self.out = out
        self.results: list[Result] = []
        self.live: list[Result] = []

    def install(self, apk: Path) -> None:
        output = self.device.run("install", "-r", "-t", str(apk), timeout=600)
        if "Success" not in output:
            hint = " The installed copy has another signature. Remove it yourself if you don't need its data." \
                if "UPDATE_INCOMPATIBLE" in output else ""
            raise GateError(f"Could not install {apk.name}: {output.strip()[-300:]}{hint}")

    def install_both(self) -> None:
        self.install(self.build.app)
        self.install(self.build.test)
        code = re.search(r"versionCode=(\d+)", self.device.shell(f"dumpsys package {PACKAGE}"))
        if code is None or int(code[1]) != self.build.version_code:
            raise GateError(f"The device has version code {code and code[1]}, not {self.build.version_code}.")

    def instrument(self, part: str, arguments: dict[str, str], label: str = "", crash_expected: bool = False,
                   quiet: bool = False) -> list[Result]:
        """Runs tests and returns their results. [label] is added to the names of tests that run in steps."""
        self.device.shell(f"rm -rf {ARTIFACTS}")
        command = ["shell", "am", "instrument", "-w", "-r"]
        for key, value in arguments.items():
            command += ["-e", key, value]
        self.device.run("logcat", "-c")
        log_path = self.out / f"{part}.log"
        results: list[Result] = []
        lines: list[str] = []
        with log_path.open("wb") as log:
            logcat = subprocess.Popen(self.device.adb + ["logcat", "-v", "threadtime"], stdout=log,
                                      stderr=subprocess.DEVNULL, **HIDDEN)
            process = subprocess.Popen(self.device.adb + command + [RUNNER], stdout=subprocess.PIPE,
                                       stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", **HIDDEN)
            limit = threading.Timer(GROUP_LIMIT, process.kill)
            limit.start()
            try:
                status: dict[str, str] = {}
                key = None
                started = time.time()
                running = None
                for line in process.stdout:
                    line = line.rstrip("\r\n")
                    lines.append(line)
                    if line.startswith("INSTRUMENTATION_STATUS: "):
                        key, _, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
                        status[key] = value
                    elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
                        code = int(line.rsplit(" ", 1)[1])
                        name = f"{status.get('class', '?').removeprefix(PACKAGE + '.')}#{status.get('test', '?')}{label}"
                        if code == 1:
                            running, started = name, time.time()
                        else:
                            outcome = {0: "passed", -3: "skipped", -4: "skipped"}.get(code, "failed")
                            message = status.get("stack", "").strip()
                            if outcome == "skipped":
                                message = message.splitlines()[0].partition(": ")[2] if message else "marked as ignored"
                            results.append(Result(name, outcome, time.time() - started, message))
                            running = None
                            if not quiet:
                                say(f"  {outcome:7} {name} ({time.time() - started:.1f} s)")
                        status, key = {}, None
                    elif line.startswith("INSTRUMENTATION_"):
                        key = None
                    elif key:
                        status[key] += "\n" + line
                process.wait()
            finally:
                limit.cancel()
                process.kill()
                logcat.kill()
                logcat.wait()
        text = "\n".join(lines)
        (self.out / f"{part}.txt").write_text(text, encoding="utf-8")
        finished = re.search(r"^(OK \(|FAILURES!!!)", text, re.MULTILINE) is not None
        if not self.device.alive():
            raise EmulatorDied(f"the device was gone during {part}")
        if crash_expected:
            if "Process crashed" in text and not results:
                return []
            return [Result(running or f"{part}", "failed", 0, "The app was not killed as planned.\n" + text[-1500:])]
        if not finished:
            results.append(Result(running or part, "failed", time.time() - started,
                                  "The app crashed or the run was cut off.\n" + text[-1500:]))
        self.collect(part, log_path, results)
        return results

    def collect(self, part: str, log_path: Path, results: list[Result]) -> None:
        """Puts a screenshot and the device log of each failed test into `failures`."""
        failed = [r for r in results if r.outcome == "failed"]
        if not failed:
            return
        folder = self.out / "failures"
        folder.mkdir(exist_ok=True)
        self.device.run("pull", f"{ARTIFACTS}/.", str(folder))
        log = log_path.read_text(encoding="utf-8", errors="replace").splitlines()
        for result in failed:
            test, _, method = re.sub(r" \[.*", "", result.name).partition("#")
            name = f"{test}.{method}" if method else part
            marks = [i for i, line in enumerate(log) if "TestRunner: " in line and f"{method}({PACKAGE}.{test})" in line]
            section = log[marks[0]:marks[-1] + 1] if len(marks) > 1 else log[marks[0]:] if marks else log
            (folder / f"{name}.log").write_text("\n".join(section), encoding="utf-8")
            if not (folder / f"{name}.png").exists():
                # The app died before the test could take one, so this shows the device afterwards.
                shot = subprocess.run(self.device.adb + ["exec-out", "screencap", "-p"], capture_output=True, **HIDDEN)
                (folder / f"{name}.png").write_bytes(shot.stdout)
            result.files = sorted(f"failures/{f.name}" for f in folder.glob(f"{name}.*"))

    def step(self, test: str, argument: str, step: str, crash_expected: bool = False) -> bool:
        """Runs one step of a test that has something in between. Returns whether it worked."""
        results = self.instrument(f"{test}-{step}", {"class": f"{PACKAGE}.{test}", argument: step},
                                  label=f" [{step}]", crash_expected=crash_expected)
        if not results and not crash_expected:
            results = [Result(f"{test} [{step}]", "failed", 0, "The step did not run.")]
        self.results += results
        return all(r.outcome == "passed" for r in results)

    def killed(self, test: str, argument: str) -> None:
        if self.step(test, argument, "kill", crash_expected=True):
            self.step(test, argument, "verify")

    def wifi_start(self) -> None:
        """Wi-Fi starts a waiting download after the app was killed, and after the phone was restarted."""
        test, argument = "WifiStartKilledTest", "wifiStart"
        permission = f"{PACKAGE} android.permission.POST_NOTIFICATIONS"

        def reconnect() -> None:
            self.device.shell("svc wifi disable")
            time.sleep(15)
            self.device.shell("svc wifi enable")

        for add, connect in (("add", lambda: self.device.shell("svc wifi enable")), ("addOnWifi", reconnect),
                             ("addOnWifi", self.device.restart)):
            if connect == self.device.restart and not self.device.is_emulator:
                self.results.append(Result(f"{test} [restart]", "skipped", 0, "it restarts the device, so it runs on emulators only"))
                continue
            try:
                # The test refuses the permission in Android's own dialog, which only comes up if nobody answered it.
                self.device.shell(f"pm revoke {permission}; pm clear-permission-flags {permission} user-set user-fixed")
                if not self.step(test, argument, add, crash_expected=True):
                    continue
                self.device.run("logcat", "-c")
                connect()
                started = time.time()
                while time.time() - started < 120 and "Wi-Fi started" not in self.device.run("logcat", "-d", "-s", "TanukiDownloader"):
                    time.sleep(2)
                time.sleep(5)
                log = self.device.run("logcat", "-d", "-v", "threadtime")
                (self.out / f"wifi-start-{len(self.results)}.log").write_text(log, encoding="utf-8")
                self.step(test, argument, "verify")
            finally:
                self.device.shell("svc wifi enable; content delete --uri content://telephony/carriers --where \"name='TanukiTest'\"")

    def persistence(self) -> None:
        """Settings and history after an update, and on an emulator also after a backup and restore."""
        test, argument = "PersistenceAcrossInstallTest", "tanukiPersistence"
        if not self.step(test, argument, "seed"):
            return
        self.install(self.build.app)
        self.step(test, argument, "verifyUpdate")
        restore = f"{test}#settingsAndHistorySurvive [verifyRestore]"
        if not self.device.is_emulator:
            self.results.append(Result(restore, "skipped", 0, "it removes the app first, so it runs on emulators only"))
        else:
            enabled = "enabled" in self.device.shell("bmgr enabled")
            transports = self.device.shell("bmgr list transports").splitlines()
            transport = next((t.strip(" *") for t in transports if t.strip().startswith("*")), None)
            self.device.shell(f"bmgr transport {LOCAL_TRANSPORT}; bmgr enable true")
            try:
                backup = self.device.shell(f"bmgr backupnow {PACKAGE}")
                if f"Package {PACKAGE} with result: Success" not in backup:
                    self.results.append(Result(restore, "failed", 0, f"Android could not back up the app:\n{backup}"))
                    return
                self.step(test, argument, "removeSong")
                self.device.run("uninstall", PACKAGE)
                self.install_both()
                token = re.search(r"^\s*(\w+) :", self.device.shell("bmgr list sets"), re.MULTILINE)
                self.device.shell(f"bmgr restore {token[1] if token else 1} {PACKAGE}")
                self.step(test, argument, "verifyRestore")
                self.device.shell(f"bmgr wipe {LOCAL_TRANSPORT} {PACKAGE}")
            finally:
                self.device.shell(f"bmgr enable {str(enabled).lower()}" + (f"; bmgr transport {transport}" if transport else ""))
        self.step(test, argument, "clean")

    def run_all(self, live: bool) -> None:
        self.install_both()
        listed = self.instrument("list", {"log": "true"}, quiet=True)
        say(f"Running {len(listed)} tests, some of them in steps")
        self.results += self.instrument(
            "together", {"notAnnotation": f"{PACKAGE}.LiveNetwork,{PACKAGE}.SeparateRun"})
        self.killed("KilledWriteTest", "killedWrite")
        self.killed("KilledDownloadTest", "killedDownload")
        self.killed("KilledConversionTest", "killedConversion")
        self.wifi_start()
        self.persistence()
        if live:
            say("Real YouTube, which never fails the gate")
            self.live = self.instrument("live", {"annotation": f"{PACKAGE}.LiveNetwork", "live": "true"})
        # A test must not go missing unnoticed, so every listed one needs a result or a reason.
        known = {re.sub(r" \[.*", "", r.name) for r in self.results + self.live}
        for test in listed:
            if test.name not in known:
                if test.name.startswith("Live"):
                    self.results.append(Result(test.name, "skipped", 0, "it needs real YouTube, run with --live"))
                else:
                    self.results.append(Result(test.name, "failed", 0, "The test never ran."))

    def run_some(self, tests: str) -> None:
        self.install_both()
        if "WifiStartKilledTest" in tests.split(","):
            self.wifi_start()
            tests = ",".join(t for t in tests.split(",") if t != "WifiStartKilledTest")
            if not tests:
                return
        names = ",".join(t if "." in t.split("#")[0] else f"{PACKAGE}.{t}" for t in tests.split(","))
        self.results += self.instrument("some", {"class": names})


def write_summary(out: Path, gate: Gate, partial: bool, deaths: list[str], minutes: float, device_name: str) -> bool:
    def of(outcome: str) -> list[Result]:
        return [r for r in gate.results if r.outcome == outcome]

    build_ = gate.build
    passed = bool(of("passed")) and not of("failed")
    title = ("Passed" if passed else "FAILED") + (" (only the chosen tests, not a full gate)" if partial else "")
    # Some tests run in steps. Each step has its own result, but the test counts once.
    tests = {re.sub(r" \[.*", "", r.name) for r in gate.results}
    failed = {re.sub(r" \[.*", "", r.name) for r in of("failed")}
    skipped = {re.sub(r" \[.*", "", r.name) for r in of("skipped")} - failed - \
        {re.sub(r" \[.*", "", r.name) for r in of("passed")}

    def reason(message: str) -> str:
        found = message.splitlines()
        return next((line for line in found if "ERROR:" in line), found[0] if found else "")

    lines = [f"# Release gate: {title}", "",
             f"- Build: {build_.kind}, version {build_.version_name} (code {build_.version_code})",
             f"- Commit: {build_.commit}", f"- Device: {device_name}",
             f"- Result: {len(tests - failed - skipped)} tests passed, {len(failed)} failed, {len(skipped)} skipped "
             f"in {minutes:.1f} minutes",
             *[f"- Emulator failure, so the device part started again: {d}" for d in deaths], ""]
    if of("failed"):
        lines += ["## Failures", ""]
        for r in of("failed"):
            lines += [f"### {r.name}", "", "```text", *r.message.splitlines()[:25], "```", "",
                      *[f"- [{f}]({f})" for f in r.files], ""]
    lines += ["## Skipped", "", *([f"- {r.name}: {r.message}" for r in of("skipped")] or ["None."]), ""]
    if gate.live:
        lines += ["## Real YouTube (does not count)", "",
                  *[f"- {r.outcome}: {r.name}" + (f": {reason(r.message)}" if r.message else "") for r in gate.live], ""]
    lines += ["## Every test", "", "| Test | Result | Seconds |", "| --- | --- | --- |",
              *[f"| {r.name} | {r.outcome} | {r.seconds:.1f} |" for r in gate.results], ""]
    (out / "summary.md").write_text("\n".join(lines), encoding="utf-8")
    print("\n" + "\n".join(lines[: lines.index("## Every test")]))
    print(f"Summary: {out / 'summary.md'}")
    return passed


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--debug", action="store_true", help="Test the debug build instead of the shrunk release build")
    parser.add_argument("--live", action="store_true", help="Also run the tests that use real YouTube")
    parser.add_argument("--avd", default="TanukiDownloader", help="The emulator to start (default: %(default)s)")
    parser.add_argument("--serial", default="emulator-5564", help="The device to use (default: %(default)s)")
    parser.add_argument("--tests", help="Only these tests, for example TagWriterDeviceTest. Not a full gate")
    parser.add_argument("--skip-build", action="store_true", help="Use the APKs from the gate's last build")
    parser.add_argument("--keep-emulator", action="store_true", help="Leave an emulator the gate started running")
    args = parser.parse_args()
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(encoding="utf-8", errors="replace")
    if not os.environ.get("ANDROID_HOME") or not os.environ.get("JAVA_HOME"):
        sys.exit("Set ANDROID_HOME to the Android SDK folder and JAVA_HOME to a JDK 17.")

    started = time.time()
    out = OUTPUT / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out.mkdir(parents=True)
    device = Device(Path(os.environ["ANDROID_HOME"]), args.serial)
    deaths: list[str] = []
    try:
        # Build before the emulator starts, so they don't compete for the CPU. Emulators here are x86_64.
        abi = "x86_64" if device.is_emulator else device.shell("getprop ro.product.cpu.abi")
        build_ = build("debug" if args.debug else "release", abi, args.skip_build, out)
        while True:
            gate = Gate(device, build_, out)
            try:
                device.start(args.avd)
                device_name = f"Android {device.shell('getprop ro.build.version.release')}, " \
                    f"{device.shell('getprop ro.product.name')}, {abi}"
                # Test images don't draw the screen unless asked, which would leave screenshots blank.
                if device.is_emulator:
                    device.shell("setprop debug.hwui.drawing_enabled 1")
                if args.tests:
                    gate.run_some(args.tests)
                else:
                    gate.run_all(args.live)
                device.run("uninstall", TEST_PACKAGE)
                break
            except EmulatorDied as death:
                deaths.append(str(death))
                say(f"EMULATOR FAILURE, not a test failure: {death}")
                device.stop()
                if not device.is_emulator or len(deaths) > EMULATOR_RESTARTS:
                    raise GateError(f"The device failed {len(deaths)} times, so there is no result.") from None
                say("Starting the device part again from the beginning")
        passed = write_summary(out, gate, bool(args.tests), deaths, (time.time() - started) / 60, device_name)
        return 0 if passed else 1
    except GateError as error:
        say(f"No result: {error}")
        return 2
    finally:
        if args.keep_emulator:
            say(f"{args.serial} is left as it is")
        else:
            device.stop()


if __name__ == "__main__":
    sys.exit(main())
