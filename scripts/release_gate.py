"""Release gate: builds the app, runs every offline device test on one device, and writes a summary.

    python scripts/release_gate.py            # shrunk release build, the one that counts
    python scripts/release_gate.py --debug    # debug build, quicker while working
    python scripts/release_gate.py --live     # also try real YouTube, reported but never blocking

The gate starts the project's own emulator (see CONTRIBUTING.md) when it isn't running, waits until it
has settled, and shuts it down again at the end, also after a failure or Ctrl+C. The emulator boots
while Gradle builds, but the tests wait for both. `--serial` uses another device, `--keep-emulator`
leaves a started emulator running, and `--stop-emulator` shuts that one down later.

The app and its test APK come from one Gradle run and are signed with the standard Android debug key.
The full gate always builds and installs both. A run with `--tests` skips what can't have changed. If
every file that goes into the build is the same as last time, it uses the last APKs. If only the device
tests changed, Gradle gets the last build's time again, because a new time is a new version and would
build the whole app again. An APK that is already on the device, byte for byte, isn't installed again.

All tests that can run together do, without moving animations, which are slow to draw on an emulator. The
ones that need animations follow. Then come the tests that need something in between: killing the
app during a tag write, a download, a conversion, and a copy into a chosen folder, Wi-Fi connecting while the app is not running and
after a restart of the emulator, installing the app again as an update, the app updating itself, and a
backup and restore. The last two leave a newer version or remove the app first, so they run on emulators only.

For the app's own updates, the gate makes two more APKs from the finished build: one with a higher version code,
and the same one signed with a throwaway key, which the app must refuse. They are removed from the device at the end.

No other app on the device is installed, changed, or removed. The test APK is removed at the end.

Each run writes `app/build/release-gate/<UTC time>/`: `summary.md` with the result of every test and
every skipped test with its reason, the raw output and device log of each part, and a screenshot and
log for each failure. The exit code is 0 only when every test that must pass did. If the emulator
itself dies, that is reported as an emulator failure and the device part starts again from the
beginning. Only the standard library is used. ANDROID_HOME and JAVA_HOME must be set.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
import zipfile
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "io.takasoft.tanukidownloader"
TEST_PACKAGE = f"{PACKAGE}.test"
RUNNER = f"{TEST_PACKAGE}/{PACKAGE}.EnglishTestRunner"  # It runs the app in English on any device.
ARTIFACTS = f"/sdcard/Android/data/{PACKAGE}/files/test-artifacts"
UPDATES = "/data/local/tmp/tanuki-update-test"  # Apps can read files here, but not in a folder adb makes in theirs.
LOCAL_TRANSPORT = "com.android.localtransport/.LocalTransport"
OUTPUT = ROOT / "app" / "build" / "release-gate"
WINDOWS = os.name == "nt"
# Every helper runs without its own window. Child programs share the hidden console, so none of them
# opens one either.
HIDDEN = {"creationflags": subprocess.CREATE_NO_WINDOW} if WINDOWS else {}
GROUP_LIMIT = 60 * 60
EMULATOR_RESTARTS = 2
VERSION_EPOCH = 1577836800  # The app's version code counts seconds from the start of 2020 (UTC).
DEVICE_TESTS = ROOT / "app" / "src" / "androidTest"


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

    def launch(self, avd: str) -> None:
        """Uses the device if it is there, or starts [avd] on the port in the serial without waiting for it."""
        if self.alive():
            if self.is_emulator:
                self.check_avd(avd)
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

    def check_avd(self, avd: str) -> None:
        running = self.run("emu", "avd", "name").splitlines()[0].strip()
        if running != avd:
            raise GateError(f"{self.serial} is running {running}, not {avd}. Pass --avd or --serial.")

    def start(self, avd: str) -> None:
        """Waits until the device from [launch] is ready, and starts it again if it is gone."""
        if self.emulator is None:
            if self.alive():
                self.check_sim()
                return
            self.launch(avd)
        started = time.time()
        while time.time() - started < 600:
            if self.emulator.poll() is not None:
                raise EmulatorDied(f"the emulator ended with code {self.emulator.returncode} while starting")
            if self.alive() and self.shell("getprop sys.boot_completed") == "1":
                say(f"Booted, after waiting for {time.time() - started:.0f} s")
                self.settle()
                self.check_sim()
                return
            time.sleep(2)
        raise EmulatorDied("the emulator did not start within 10 minutes")

    def check_sim(self) -> None:
        """
        On a busy computer, Android can give up on the emulator's modem while it boots. It then has no SIM card, and
        so no mobile data for the Wi-Fi tests, until it starts again.
        """

        def loaded(limit: float) -> bool:
            end = time.time() + limit
            while self.shell("getprop gsm.sim.state") != "LOADED":
                if time.time() > end:
                    return False
                time.sleep(2)
            return True

        if not self.is_emulator or loaded(20):
            return
        say("The emulator started without its SIM card, so Android starts again")
        self.restart()
        self.settle()
        if not loaded(60):
            say("There is still no SIM card, so tests that need mobile data will fail")

    def animations(self, on: bool) -> None:
        """
        Turns moving animations on or off, on an emulator only. It draws in software, so a progress bar that moves
        during a download takes so much CPU time that yt-dlp needs about twice as long.
        """
        if self.is_emulator:
            self.shell(f"settings put global animator_duration_scale {int(on)}")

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
        """Shuts down the emulator, but only one that [launch] started."""
        emulator, self.emulator = self.emulator, None
        if emulator is None or emulator.poll() is not None:
            return
        self.power_off()
        try:
            emulator.wait(timeout=30)
        except subprocess.TimeoutExpired:
            if WINDOWS:
                subprocess.run(["taskkill", "/PID", str(emulator.pid), "/T", "/F"], capture_output=True, **HIDDEN)
            else:
                os.killpg(emulator.pid, signal.SIGKILL)

    def power_off(self) -> bool:
        """
        Lets Android shut down by itself, so everything is written to its disk before the emulator ends. An
        emulator that is still starting or doesn't react is ended through its console. Returns whether it is gone.
        """

        def gone(seconds: float) -> bool:
            end = time.time() + seconds
            while time.time() < end:
                # The emulator holds this port for as long as it runs, also while Android isn't up.
                try:
                    socket.create_connection(("127.0.0.1", int(self.serial.removeprefix("emulator-"))), timeout=2).close()
                except OSError:
                    return True
                time.sleep(1)
            return False

        say(f"Shutting down {self.serial}")
        for command in ([["shell", "reboot", "-p"]] if self.alive() else []) + [["emu", "kill"]]:
            try:
                subprocess.run(self.adb + command, capture_output=True, timeout=30, **HIDDEN)
            except subprocess.TimeoutExpired:
                continue
            if gone(60):
                return True
        return False


@dataclass
class Build:
    kind: str
    commit: str
    version_name: str
    version_code: int
    app: Path
    test: Path
    origin: str


def describe_commit() -> str:
    return git("rev-parse", "HEAD") + (" with uncommitted changes" if git("status", "--porcelain") else "")


def file_hash(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def input_hashes(environment: dict[str, str]) -> dict[str, str]:
    """
    One hash of everything that goes into the app, and one of the device tests. They cover names and contents
    instead of dates, so they notice a deleted file and ignore a branch switch there and back. Unit tests and
    documents are left out, because they are in neither APK.
    """
    left_out = {ROOT / "app" / "build", ROOT / "app" / "src" / "test", DEVICE_TESTS,
                *(ROOT / "buildSrc" / name for name in ("build", ".gradle", ".kotlin"))}

    def files(folder: Path, skip: set[Path]) -> list[Path]:
        found = []
        for parent, folders, names in os.walk(folder):
            folders[:] = [name for name in folders if Path(parent, name) not in skip]
            found += [Path(parent, name) for name in names]
        return found

    gradle_home = Path(environment.get("GRADLE_USER_HOME") or Path.home() / ".gradle")
    app = [p for name in ("app", "buildSrc", "gradle") for p in files(ROOT / name, left_out)]
    app += [p for p in ROOT.iterdir() if p.is_file() and (p.suffix in (".kts", ".properties") or p.name.startswith("gradlew"))]
    app += [p for p in (gradle_home / "gradle.properties", gradle_home / "init.gradle", gradle_home / "init.gradle.kts",
                        Path(environment["TANUKI_STORE_FILE"]), Path(environment["JAVA_HOME"]) / "release") if p.is_file()]
    app += files(gradle_home / "init.d", set())
    settings = sorted((k, v) for k, v in environment.items()
                      if k.startswith(("ORG_GRADLE_PROJECT_", "TANUKI_")) or k in ("GRADLE_OPTS", "JAVA_OPTS", "ANDROID_HOME"))

    def combined(paths: list[Path], extra: str = "") -> str:
        lines = sorted(f"{p.relative_to(ROOT).as_posix() if p.is_relative_to(ROOT) else p} {file_hash(p)}" for p in paths)
        return hashlib.sha256("\n".join([extra, *lines]).encode()).hexdigest()

    return {"app": combined(app, repr(settings)), "tests": combined(files(DEVICE_TESTS, set()))}


def build(kind: str, abi: str, skip: bool, reuse: bool, out: Path) -> Build:
    """
    Builds both APKs and keeps copies of them. With [reuse], the last copies are used again if no input changed,
    and the app keeps its version if only the device tests changed. [skip] uses the last copies in any case.
    """
    name = kind.capitalize()
    # Any other Gradle build replaces the files in Gradle's own folder. Only the gate writes these copies, and
    # their hashes show that they are complete.
    copies = OUTPUT / "apks" / kind
    app_copy, test_copy, record = copies / "app.apk", copies / "test.apk", copies / "build.json"
    last = json.loads(record.read_text(encoding="utf-8")) if record.exists() else None
    if last and (last["abi"] != abi or not app_copy.exists() or not test_copy.exists()
                 or [file_hash(app_copy), file_hash(test_copy)] != last["apks"]):
        last = None

    def result(facts: dict, origin: str) -> Build:
        return Build(kind, facts["commit"], facts["version_name"], facts["version_code"], app_copy, test_copy, origin)

    if skip:
        if not last:
            raise GateError(f"There is no {kind} build for {abi} from the gate yet. Run without --skip-build.")
        return result(last, "the last build, because of --skip-build")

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
    inputs = input_hashes(environment)
    if reuse and last and last["inputs"] == inputs:
        say(f"Nothing changed since the last {kind} build, so its APKs are used again")
        return result(last, "the last build, because nothing changed")
    same_app = reuse and last is not None and last["inputs"]["app"] == inputs["app"]
    say(f"Building the {kind} app and its tests" + (". Only the tests changed, so the app keeps its version" if same_app else ""))
    commit = describe_commit()
    record.unlink(missing_ok=True)
    gradle = str(ROOT / ("gradlew.bat" if WINDOWS else "gradlew"))
    command = [gradle, "--console=plain", f"-Ptanuki.testBuildType={kind}", f"assemble{name}", f"assemble{name}AndroidTest"]
    if same_app:
        command.append(f"-Ptanuki.testBuildTime={VERSION_EPOCH + last['version_code']}")
    started = time.time()
    done = subprocess.run(command, cwd=ROOT, env=environment, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", **HIDDEN)
    (out / "gradle.txt").write_text(done.stdout, encoding="utf-8")
    if done.returncode:
        print("\n".join(done.stdout.splitlines()[-40:]))
        raise GateError("The build failed. See gradle.txt.")
    say(f"Built after {time.time() - started:.0f} s")

    # Gradle's own list names the files of this build. Older APKs can still be in the folder.
    outputs = ROOT / "app" / "build" / "outputs" / "apk"
    app_folder, test_folder = outputs / kind, outputs / "androidTest" / kind
    elements = json.loads((app_folder / "output-metadata.json").read_text(encoding="utf-8"))["elements"]
    app = next((e for e in elements if any(f["value"] == abi for f in e["filters"])), None)
    if app is None:
        raise GateError(f"The build has no APK for {abi}.")
    test = json.loads((test_folder / "output-metadata.json").read_text(encoding="utf-8"))["elements"][0]
    if app["versionName"] not in test["outputFile"]:
        raise GateError(f"{test['outputFile']} was not built together with {app['outputFile']}.")
    if same_app and app["versionCode"] != last["version_code"]:
        raise GateError(f"The app has version code {app['versionCode']} instead of {last['version_code']}.")
    copies.mkdir(parents=True, exist_ok=True)
    shutil.copy2(app_folder / app["outputFile"], app_copy)
    shutil.copy2(test_folder / test["outputFile"], test_copy)
    # If files changed during the build, nobody knows which version Gradle read, so the next run builds them again.
    after = input_hashes(environment)
    inputs = {part: value if after[part] == value else "changed during the build" for part, value in inputs.items()}
    facts = {"commit": commit, "abi": abi, "version_name": app["versionName"], "version_code": app["versionCode"],
             "inputs": inputs, "apks": [file_hash(app_copy), file_hash(test_copy)]}
    record.write_text(json.dumps(facts, indent=1), encoding="utf-8")
    return result(facts, "the app of the last build with new tests" if same_app else "new")


def make_updates(sdk: Path, app: Path, out: Path) -> list[Path]:
    """
    Makes the update that the app installs in the tests: [app] with a version code of one day later. The app's code
    is the same, so this takes seconds instead of another build. Returns it signed with the test key and with a new one.
    """
    tools = max((sdk / "build-tools").iterdir(), key=lambda p: [int(n) for n in re.findall(r"\d+", p.name)])
    java = Path(os.environ["JAVA_HOME"]) / "bin"
    suffix = ".exe" if WINDOWS else ""

    def run(*command: object) -> None:
        done = subprocess.run([str(c) for c in command], capture_output=True, text=True, errors="replace", **HIDDEN)
        if done.returncode:
            raise GateError(f"{Path(str(command[0])).name} failed: {(done.stdout + done.stderr).strip()[-500:]}")

    work = out / "updates"
    work.mkdir()
    changed, aligned, other_key = work / "changed.zip", work / "aligned.zip", work / "other.keystore"
    with zipfile.ZipFile(app) as source, zipfile.ZipFile(changed, "w") as target:
        for entry in source.infolist():
            data = source.read(entry)
            if entry.filename == "AndroidManifest.xml":
                data = with_later_version(data, 24 * 60 * 60)
            target.writestr(entry, data, compresslevel=1)
    run(tools / f"zipalign{suffix}", "-f", "-P", "16", "4", changed, aligned)
    run(java / f"keytool{suffix}", "-genkeypair", "-keystore", other_key, "-storepass", "android", "-keypass", "android", "-alias",
        "androiddebugkey", "-keyalg", "RSA", "-validity", "10000", "-dname", "CN=Someone Else")
    results = []
    for name, key in (("newer.apk", Path.home() / ".android" / "debug.keystore"), ("other-signer.apk", other_key)):
        run(java / f"java{suffix}", "-jar", tools / "lib" / "apksigner.jar", "sign", "--ks", key, "--ks-pass", "pass:android",
            "--ks-key-alias", "androiddebugkey", "--v4-signing-enabled", "false", "--out", work / name, aligned)
        results.append(work / name)
    for path in (changed, aligned, other_key):
        path.unlink()
    return results


def with_later_version(manifest: bytes, seconds: int) -> bytes:
    """An APK's binary manifest with a higher version code. Only its four bytes change."""
    version_code = 0x0101021B  # android.R.attr.versionCode
    result, names = bytearray(manifest), []
    at = struct.unpack_from("<H", result, 2)[0]
    while at < len(result):
        kind, header, size = struct.unpack_from("<HHI", result, at)
        if kind == 0x0180:  # The ids of the attribute names, in the order of the names.
            names = list(struct.unpack_from(f"<{(size - header) // 4}I", result, at + header))
        elif kind == 0x0102:  # The first element that starts is <manifest>.
            start, length, count = struct.unpack_from("<HHH", result, at + header + 8)
            for attribute in range(at + header + start, at + header + start + length * count, length):
                name = struct.unpack_from("<I", result, attribute + 4)[0]
                if name < len(names) and names[name] == version_code:
                    struct.pack_into("<I", result, attribute + 16, struct.unpack_from("<I", result, attribute + 16)[0] + seconds)
                    return bytes(result)
            break
        at += size
    raise GateError("The manifest has no version code.")


class Gate:
    def __init__(self, device: Device, build_: Build, out: Path, reuse: bool):
        self.device = device
        self.reuse = reuse
        self.build = build_
        self.out = out
        self.results: list[Result] = []
        self.live: list[Result] = []
        self.updates: list[Path] = []

    def install(self, apk: Path) -> None:
        # The app's own update leaves a newer version on the emulator, which only allows going back when asked to.
        downgrade = ["-d"] if self.device.is_emulator else []
        output = self.device.run("install", "-r", "-t", *downgrade, str(apk), timeout=600)
        if "Success" not in output:
            hint = " The installed copy has another signature. Remove it yourself if you don't need its data." \
                if "UPDATE_INCOMPATIBLE" in output else ""
            raise GateError(f"Could not install {apk.name}: {output.strip()[-300:]}{hint}")

    def has(self, package: str, apk: Path) -> bool:
        """Whether [package] is installed from exactly this file."""
        paths = re.findall(r"^package:(\S+)$", self.device.shell(f"pm path {package}"), re.MULTILINE)
        return len(paths) == 1 and self.device.shell(f"sha256sum {paths[0]}").partition(" ")[0] == file_hash(apk)

    def install_both(self) -> None:
        for package, apk in ((PACKAGE, self.build.app), (TEST_PACKAGE, self.build.test)):
            if self.reuse and self.has(package, apk):
                say(f"{package} is already installed from the same APK")
            else:
                self.install(apk)
        code = re.search(r"versionCode=(\d+)", self.device.shell(f"dumpsys package {PACKAGE}"))
        if code is None or int(code[1]) != self.build.version_code:
            raise GateError(f"The device has version code {code and code[1]}, not {self.build.version_code}.")

    def push_updates(self) -> None:
        self.updates = self.updates or make_updates(self.device.sdk, self.build.app, self.out)
        self.device.shell(f"mkdir -p {UPDATES}")
        for apk in self.updates:
            self.device.run("push", str(apk), f"{UPDATES}/{apk.name}")
        self.device.shell(f"chmod -R a+rX {UPDATES}")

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

    def together(self, part: str, arguments: dict[str, str]) -> None:
        """Runs tests in one go, and then those of them that need animations, in a process that starts with them on."""
        marker = f"{PACKAGE}.WithAnimations"
        without = ",".join(filter(None, [arguments.get("notAnnotation"), marker]))
        self.results += self.instrument(part, arguments | {"notAnnotation": without})
        self.device.animations(True)
        try:
            self.results += self.instrument(f"{part}-animated", arguments | {"annotation": marker})
        finally:
            self.device.animations(False)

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

    def folder_save(self) -> None:
        """What is left of a save into a folder from Android's picker, after the app was killed during it."""
        test = "KilledFolderSaveTest"
        if "No activity found" in self.device.shell("cmd package resolve-activity --brief -a android.intent.action.OPEN_DOCUMENT_TREE"):
            self.results.append(Result(f"{test}#anUnfinishedFileIsRemovedAfterTheAppWasKilled", "skipped", 0,
                                       "The device has no folder picker, see CONTRIBUTING.md"))
        else:
            self.killed(test, "killedFolderSave")

    def wifi_start(self) -> None:
        """Wi-Fi starts a waiting download after the app was killed, also after a restart and after metered Wi-Fi."""
        test, argument = "WifiStartKilledTest", "wifiStart"
        permission = f"{PACKAGE} android.permission.POST_NOTIFICATIONS"

        def unmeter() -> None:
            for network in self.device.shell("cmd netpolicy list wifi-networks true").splitlines():
                self.device.shell(f"cmd netpolicy set metered-network {network.rpartition(';')[0]} undefined")

        def connect() -> None:
            self.device.shell("svc wifi enable")

        def restart() -> None:
            self.device.restart()
            connect()

        def leave_metered() -> None:
            self.device.shell("svc wifi disable")
            time.sleep(15)
            unmeter()
            connect()

        for add, change in (("add", connect), ("add", restart), ("addOnMeteredWifi", leave_metered)):
            if change == restart and not self.device.is_emulator:
                self.results.append(Result(f"{test} [restart]", "skipped", 0, "it restarts the device, so it runs on emulators only"))
                continue
            try:
                # The test refuses the permission in Android's own dialog, which only comes up if nobody answered it.
                self.device.shell(f"pm revoke {permission}; pm clear-permission-flags {permission} user-set user-fixed")
                if not self.step(test, argument, add, crash_expected=True):
                    continue
                self.device.run("logcat", "-c")
                change()
                started = time.time()
                while time.time() - started < 120 and "Wi-Fi started" not in self.device.run("logcat", "-d", "-s", "TanukiDownloader"):
                    time.sleep(2)
                time.sleep(5)
                log = self.device.run("logcat", "-d", "-v", "threadtime")
                (self.out / f"wifi-start-{len(self.results)}.log").write_text(log, encoding="utf-8")
                self.step(test, argument, "verify")
            finally:
                unmeter()
                self.device.shell("svc wifi enable; content delete --uri content://telephony/carriers --where \"name='TanukiTest'\"")

    def self_update(self) -> bool:
        """The app updates itself, after it was killed during the first try. Returns whether it is the new version now."""
        test, argument = "SelfUpdateTest", "selfUpdate"
        if not self.device.is_emulator:
            self.results.append(Result(test, "skipped", 0, "it leaves a newer version, so it runs on emulators only"))
            return False
        # On a phone the user allows this in Android's settings, which the small emulator image doesn't have.
        self.device.shell(f"appops set {PACKAGE} REQUEST_INSTALL_PACKAGES allow")
        return self.step(test, argument, "kill", crash_expected=True) and \
            self.step(test, argument, "install", crash_expected=True) and self.step(test, argument, "verify")

    def persistence(self) -> None:
        """Settings and history after an update, and on an emulator also after the app's own one, and a backup and restore."""
        test, argument = "PersistenceAcrossInstallTest", "tanukiPersistence"
        if not self.step(test, argument, "seed"):
            return
        self.install(self.build.app)
        self.step(test, argument, "verifyUpdate")
        if self.self_update():
            self.step(test, argument, "verifyUpdate")
            # Android doesn't restore a backup of a newer version into an older one.
            self.install(self.build.app)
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
        self.push_updates()
        listed = self.instrument("list", {"log": "true"}, quiet=True)
        say(f"Running {len(listed)} tests, some of them in steps")
        self.together("together", {"notAnnotation": f"{PACKAGE}.LiveNetwork,{PACKAGE}.SeparateRun"})
        self.killed("KilledWriteTest", "killedWrite")
        self.killed("KilledDownloadTest", "killedDownload")
        self.killed("KilledConversionTest", "killedConversion")
        self.folder_save()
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
        if "Update" in tests or "PersistenceAcrossInstallTest" in tests:
            self.push_updates()
        steps = {"KilledFolderSaveTest": self.folder_save, "WifiStartKilledTest": self.wifi_start, "SelfUpdateTest": self.self_update,
                 "PersistenceAcrossInstallTest": self.persistence}
        for test, run in steps.items():
            if test in tests.split(","):
                run()
        tests = ",".join(t for t in tests.split(",") if t not in steps)
        if not tests:
            return
        names = ",".join(t if "." in t.split("#")[0] else f"{PACKAGE}.{t}" for t in tests.split(","))
        self.together("some", {"class": names})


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
             f"- APKs: {build_.origin}",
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


def stop_emulator(device: Device, avd: str) -> int:
    try:
        if not device.is_emulator:
            raise GateError(f"{device.serial} is not an emulator.")
        if not device.alive():
            say(f"{device.serial} is not running")
            return 0
        device.check_avd(avd)
        if not device.power_off():
            raise GateError(f"{device.serial} did not shut down.")
        return 0
    except (GateError, EmulatorDied) as error:
        say(f"Not stopped: {error}")
        return 2


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--debug", action="store_true", help="Test the debug build instead of the shrunk release build")
    parser.add_argument("--live", action="store_true", help="Also run the tests that use real YouTube")
    parser.add_argument("--avd", default="TanukiDownloader", help="The emulator to start (default: %(default)s)")
    parser.add_argument("--serial", default="emulator-5564", help="The device to use (default: %(default)s)")
    parser.add_argument("--tests", help="Only these tests, for example TagWriterDeviceTest. Not a full gate")
    parser.add_argument("--skip-build", action="store_true", help="Use the APKs from the gate's last build, whatever changed")
    parser.add_argument("--keep-emulator", action="store_true", help="Leave an emulator the gate started running")
    parser.add_argument("--stop-emulator", action="store_true", help="Only shut down an emulator that was left running")
    args = parser.parse_args()
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(encoding="utf-8", errors="replace")
    if not os.environ.get("ANDROID_HOME") or not os.environ.get("JAVA_HOME"):
        sys.exit("Set ANDROID_HOME to the Android SDK folder and JAVA_HOME to a JDK 17.")

    started = time.time()
    device = Device(Path(os.environ["ANDROID_HOME"]), args.serial)
    if args.stop_emulator:
        return stop_emulator(device, args.avd)
    out = OUTPUT / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out.mkdir(parents=True)
    deaths: list[str] = []
    try:
        # The emulator boots while Gradle builds. Its tests start after both, once its CPU use has settled.
        device.launch(args.avd)
        # Emulators here are x86_64.
        abi = "x86_64" if device.is_emulator else device.shell("getprop ro.product.cpu.abi")
        build_ = build("debug" if args.debug else "release", abi, args.skip_build, reuse=bool(args.tests), out=out)
        while True:
            gate = Gate(device, build_, out, reuse=bool(args.tests))
            try:
                device.start(args.avd)
                device_name = f"Android {device.shell('getprop ro.build.version.release')}, " \
                    f"{device.shell('getprop ro.product.name')}, {abi}"
                # Test images don't draw the screen unless asked, which would leave screenshots blank.
                if device.is_emulator:
                    device.shell("setprop debug.hwui.drawing_enabled 1")
                    device.animations(False)
                if args.tests:
                    gate.run_some(args.tests)
                else:
                    gate.run_all(args.live)
                device.run("uninstall", TEST_PACKAGE)
                device.shell(f"rm -rf {UPDATES}")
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
