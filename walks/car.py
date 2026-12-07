"""The car for walks: the car probe (tools/carprobe), a separate app that connects to this app's
media service the way Android Auto does, driven step by step by the Windows repository's walk
kit (its `walks/kit/checks/car.py`). What the car was given (every list, every load of a folder
it keeps open, search results) comes back as data, with the phone's own clock on each line.

The probe is installed as a trusted caller, as Android Auto is (notification access), and it
answers for Android Auto's car-connection provider, so the app can be told a car is there:
`connected(True)` is what a phone plugged into a car reports.

    python3 walks/car.py <probe apk> <steps>     (e.g. "titles:root;titles:home")
"""
import json
import shlex
import subprocess
import threading
import time
from dataclasses import dataclass, field

APP = "org.medianexus.music"
PROBE = "org.medianexus.carprobe"


class CarError(RuntimeError):
    pass


@dataclass
class Trip:
    """What one probe run saw. Times are the phone's clock (ms since boot, as /proc/uptime)."""
    text: str
    connected_at: int = None        # when the car was connected
    connect_ms: int = None          # how long connecting took
    loads: list = field(default_factory=list)      # (at, n, folder, [rows] or None) of watched folders
    found: list = field(default_factory=list)      # (at, ms, [rows] or None) of each search
    opened: list = field(default_factory=list)     # (at, id or None, [rows] or None) of each open
    chose: list = field(default_factory=list)      # (at, id or None)
    titles: dict = field(default_factory=dict)     # folder -> [rows] (titles:<folder>)
    steps: list = field(default_factory=list)      # (at, step, rest of the line: playing=... now=...)
    marks: list = field(default_factory=list)      # (at, label)
    queue: list = field(default_factory=list)      # the last queueall: titles in play order

    @property
    def failed(self):
        """The probe's own failures (it could not connect, say), as words; "" if none."""
        return "; ".join(line.strip() for line in self.text.splitlines()
                         if line.startswith("FAIL ") or "stopped early" in line)


def rows(raw):
    return None if raw.startswith("error") else json.loads(raw)


def parse(text):
    trip = Trip(text)
    folder = None
    for line in text.splitlines():
        parts = line.split(" ")
        head = parts[0]
        try:
            if head == "CONNECT":
                trip.connected_at, trip.connect_ms = int(parts[1]), int(parts[2].split("=")[1])
            elif head == "LOAD":
                trip.loads.append((int(parts[1]), int(parts[2]), parts[3], rows(" ".join(parts[4:]))))
            elif head == "FOUND":
                trip.found.append((int(parts[1]), int(parts[2].split("=")[1]), rows(" ".join(parts[3:]))))
            elif head == "OPENED":
                ident = None if parts[2] == "none" else parts[2]
                trip.opened.append((int(parts[1]), ident, rows(" ".join(parts[3:])) if ident else None))
            elif head == "CHOSE":
                trip.chose.append((int(parts[1]), None if parts[2] == "none" else parts[2]))
            elif head == "MARK":
                trip.marks.append((int(parts[1]), " ".join(parts[2:])))
            elif head == "STEP" and len(parts) > 2 and parts[1] == "titles":
                folder = parts[2]
                trip.titles[folder] = []
            elif head == "STEP" and len(parts) > 2 and parts[1] == "queueall":
                trip.queue = []
                folder = None
            elif head == "STEP" and parts[1].isdigit():
                trip.steps.append((int(parts[1]), parts[2], " ".join(parts[3:])))
            elif line.startswith("ITEM ") and folder is not None:
                _, title, subtitle, flags, ident = (line.split("\t") + [""] * 5)[:5]
                trip.titles[folder].append(dict(id=ident, title=title, subtitle=subtitle,
                                                plays="plays" in flags, opens="opens" in flags))
            elif line.startswith("QITEM "):
                trip.queue.append(line.split("\t", 1)[1])
        except (IndexError, ValueError):
            continue
    return trip


class Car:
    """The car probe on the walk's emulator (walks/phone.py's Phone gives the adb)."""

    def __init__(self, phone, apk):
        self.phone, self.apk = phone, apk
        # The walk kit's faults (walks/run --break): asked before each step, hook(kind, step)
        # returns None (as it is), "drop" (a step that never reaches the app) or another step.
        self.hook = None

    def note(self, what):
        self.phone.note(f"car: {what}")

    def install(self):
        """The probe installed (kept if the same), trusted as Android Auto is, and told no car
        is connected yet."""
        container = self.phone.container
        subprocess.run(["docker", "exec", "-i", container, "sh", "-c", "cat > /tmp/carprobe.apk"],
                       stdin=open(self.apk, "rb"), check=True)
        out = subprocess.run(["docker", "exec", container, "adb", "-s", f"emulator-{self.phone.port}",
                              "install", "-r", "-t", "-g", "/tmp/carprobe.apk"], capture_output=True, text=True)
        if "Success" not in out.stdout:
            raise CarError(f"the car probe did not install: {out.stdout[-200:]} {out.stderr[-200:]}")
        # (Right after an install the grant is now and then not taken: asked again for a while.)
        for _ in range(20):
            self.phone.sh(f"cmd notification allow_listener {PROBE}/{PROBE}.Listener 0")
            if PROBE in self.phone.sh("settings get secure enabled_notification_listeners"):
                break
            time.sleep(.5)
        else:
            raise CarError("the car probe was not given notification access (it would not be trusted as a car)")
        self.connected(False)

    def connected(self, on):
        """What Android Auto's car-connection provider answers: projecting (2) or none (0)."""
        self.note(f"the car {'plugged in' if on else 'unplugged'} (car connection {2 if on else 0})")
        self.phone.sh(f"content call --uri content://androidx.car.app.connection --method set --arg {2 if on else 0}")

    def clock(self):
        """The phone's clock in ms (elapsedRealtime: /proc/uptime)."""
        return int(float(self.phone.sh("cat /proc/uptime").split()[0]) * 1000)

    def _command(self, steps, limit_ms):
        kept = []
        for step in steps:
            said = self.hook(step.split(":", 1)[0], step) if self.hook else None
            if said == "drop":
                self.note(f"(fault) step {step!r}: dropped")
                continue
            if said is not None:
                self.note(f"(fault) step {step!r}: sent as {said!r}")
                step = said
            kept.append(step)
        self.note("steps " + "; ".join(kept))
        args = ["am", "instrument", "-w", "-e", "target", APP, "-e", "mode", "steps", "-e", "limit_ms", str(limit_ms),
                "-e", "steps", ";".join(kept), f"{PROBE}/.Probe"]
        return ["docker", "exec", "-i", self.phone.container, "adb", "-s", f"emulator-{self.phone.port}", "shell",
                " ".join(shlex.quote(a) for a in args)]

    def run(self, steps, timeout=300, limit_ms=15000):
        """Connects as a car, does `steps` in order (the probe's steps mode), and returns what
        it saw (a Trip)."""
        out = subprocess.run(self._command(steps, limit_ms), capture_output=True, text=True, timeout=timeout)
        return parse(out.stdout.replace("\r", "") + out.stderr)

    def start(self, steps, timeout=400, limit_ms=15000):
        """The same in the background, for steps that hold the car connected while the walk
        does something else; `.wait()` gives the Trip."""
        child = subprocess.Popen(self._command(steps, limit_ms), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                 text=True)
        box = {}

        def read():
            box["text"] = child.communicate(timeout=timeout)[0]
        reader = threading.Thread(target=read, daemon=True)
        reader.start()

        class Running:
            @staticmethod
            def wait():
                reader.join(timeout + 5)
                if "text" not in box:
                    child.kill()
                    raise CarError(f"the car probe did not finish within {timeout} s")
                return parse(box["text"].replace("\r", ""))
        return Running()


def app_running(phone):
    return bool(phone.sh(f"pidof {APP}").strip())


def wakefulness(phone):
    line = phone.sh("dumpsys power | grep -m1 mWakefulness=").strip()
    return line.split("=", 1)[1] if "=" in line else line


if __name__ == "__main__":
    import sys
    sys.path.insert(0, __file__.rsplit("/", 1)[0])
    from phone import Phone
    car = Car(Phone(), sys.argv[1])
    trip = car.run(sys.argv[2].split(";"))
    print(trip.text)
