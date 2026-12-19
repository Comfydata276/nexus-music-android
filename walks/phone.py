"""The phone driver for walks: the app on the emulator that walks/emulator started, pressed
and read through adb (as root: the walk's emulator is a Google APIs image).

Made from X15's phone.py and x6.py's Phone (experiments/x15), the best of the 48 copies the
acceptance runs left. Read three ways:

- the screen (uiautomator's tree: text and content descriptions, as TalkBack reads them);
- the app's own files: its copy of the library (`library/copy.bin`, read as LibraryCopy.kt
  writes it: a checked file whose stamp says how many songs the server had), its settings;
- Android's own record of whether the app's player is started (`dumpsys audio`): a release
  build has no tee of its sound.

    python3 walks/phone.py labels | tap <words> | library | sounding
"""
import json
import os
import re
import struct
import subprocess
import time
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path

APP = "org.medianexus.music"
DATA = f"/data/user/0/{APP}"


class PhoneError(RuntimeError):
    pass


class Phone:
    def __init__(self, slice_=None, port=None):
        self.slice = slice_ or os.environ.get("NEXUS_SLICE", "walk")
        self.port = int(port or os.environ.get("NEXUS_EMU_PORT", "5566"))
        self.container = f"nexus-emu-{self.slice}-phone"
        self.steps = []
        # RECAP-A1: the app opens the yearly recap notice (Later / Accept) by itself once a run for
        # an account that has not accepted it, as a fresh server's made-up people have not. Wherever
        # a walk meets it (signing in, `clear_notices`, a tap or a label looked for, `home`):
        # "later" (the default) presses Later, so the account stays as it was, not accepted;
        # "accept" presses Accept, then Done, for a walk that wants the account accepted; "leave"
        # touches nothing, for a walk about the notice. Set here, or by sign_in/clear_notices.
        # A2 (a server that takes recap choices): the notice has Read what is recorded, Switch off
        # and OK, and no Later. "later" presses nothing and closes it with Back, which sends
        # nothing (the account stays not told; the notice is back at the next start); "accept" or
        # "ok" presses OK (on); "off" presses Switch off; "leave" touches nothing.
        self.recap = "later"
        # The kit's faults (walks/run --break): asked before every press, hook(kind, what)
        # returns None (press it), "drop" (a press that never arrives) or, for typing, other
        # text. Each press it touches is written in the steps, so the evidence says so.
        self.hook = None

    def hooked(self, kind, what):
        said = self.hook(kind, what) if self.hook else None
        if said is not None:
            self.note(f"(fault) {kind} {what!r}: " + ("dropped" if said == "drop" else f"typed as {said!r}"))
        return said

    # -- adb ------------------------------------------------------------------------------
    def adb(self, *args, data=None, timeout=60, check=True):
        result = subprocess.run(["docker", "exec", "-i", self.container, "adb", "-s", f"emulator-{self.port}",
                                 *map(str, args)], input=data, capture_output=True, timeout=timeout)
        if check and result.returncode:
            # The arguments may carry a fixture password: name only the command.
            raise PhoneError(f"adb {args[0]} {args[1] if len(args) > 1 and args[0] == 'shell' else ''} failed: "
                             f"{result.stderr.decode(errors='replace')[-200:]}")
        return result.stdout

    def sh(self, command, timeout=60, check=False):
        return self.adb("shell", command, timeout=timeout, check=check).decode(errors="replace").replace("\r", "")

    def running(self):
        out = subprocess.run(["docker", "inspect", "-f", "{{.State.Running}}", self.container],
                             capture_output=True, text=True).stdout.strip()
        return out == "true"

    # -- the app --------------------------------------------------------------------------
    def install(self, apk):
        """Installs this exact APK afresh (its data wiped) and checks what is installed is it."""
        import hashlib
        expected = hashlib.sha256(open(apk, "rb").read()).hexdigest()
        self.sh(f"pm uninstall {APP}")
        subprocess.run(["docker", "exec", "-i", self.container, "sh", "-c", "cat > /tmp/walk.apk"],
                       stdin=open(apk, "rb"), check=True)
        out = subprocess.run(["docker", "exec", self.container, "adb", "-s", f"emulator-{self.port}",
                              "install", "-r", "-g", "/tmp/walk.apk"], capture_output=True, text=True)
        if "Success" not in out.stdout:
            raise PhoneError(f"the APK did not install: {out.stdout[-200:]} {out.stderr[-200:]}")
        installed = self.sh(f"pm path {APP}").strip().removeprefix("package:")
        if self.sh(f"sha256sum {installed}").split()[:1] != [expected]:
            raise PhoneError("what is installed is not the APK given")
        self.sh(f"pm grant {APP} android.permission.POST_NOTIFICATIONS")
        return expected

    def version(self):
        found = re.search(r"versionName=(\S+)", self.sh(f"dumpsys package {APP} | grep versionName"))
        return found[1] if found else None

    def wake(self):
        if "mWakefulness=Awake" not in self.sh("dumpsys power | grep mWakefulness="):
            self.sh("input keyevent KEYCODE_WAKEUP")
            time.sleep(.5)
        self.sh("wm dismiss-keyguard")

    def launch(self):
        self.wake()
        self.sh(f"am start --user current -W -n {APP}/.MainActivity")

    def stop_app(self):
        self.sh(f"am force-stop --user current {APP}")

    # -- the screen -----------------------------------------------------------------------
    def tree(self, windows=False):
        """The screen's accessibility tree; with `windows`, every window's (a sheet opening over
        the app has been missed by the plain dump for many seconds)."""
        for attempt in range(4):
            try:
                self.sh(f"uiautomator dump {'--windows ' if windows else ''}/sdcard/walk-screen.xml", timeout=30, check=True)
                return ET.fromstring(self.adb("exec-out", "cat", "/sdcard/walk-screen.xml"))
            except (PhoneError, ET.ParseError, subprocess.TimeoutExpired):
                if attempt == 3:
                    raise
                time.sleep(.5)

    def nodes(self, windows=False):
        return list(self.tree(windows).iter("node"))

    def labels(self, nodes=None):
        return [label for node in (nodes if nodes is not None else self.nodes())
                for label in (node.get("text"), node.get("content-desc")) if label]

    @staticmethod
    def point(node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        return (left + right) // 2, (top + bottom) // 2

    def find(self, label, timeout=10, contains=False, nodes=None):
        """The first node whose text or description is `label` (or holds it), or None. Not found
        under the recap notice opened by itself: Later, and looked for again (`recap`)."""
        end = time.monotonic() + timeout
        while True:
            seen = nodes if nodes is not None else self.nodes()
            for node in seen:
                for value in (node.get("text") or "", node.get("content-desc") or ""):
                    if (label in value) if contains else (value == label):
                        return node
            if nodes is None and self.recap_answer(self.labels(seen)):
                continue
            if nodes is not None or time.monotonic() > end:
                return None
            time.sleep(.4)

    def has(self, label, contains=False):
        return self.find(label, 0, contains) is not None

    @staticmethod
    def recap_up(screen):
        """The yearly recap notice with Later and Accept (the sign-in notice has OK), or A2's with
        Switch off and OK under "Your yearly recap"."""
        return ("Later" in screen and "Accept" in screen and any("records" in line for line in screen)) \
            or Phone.recap_choice_up(screen)

    @staticmethod
    def recap_choice_up(screen):
        """A2's yearly recap notice: Read what is recorded, Switch off and OK (no Later)."""
        return "Your yearly recap" in screen and "Switch off" in screen and "OK" in screen

    def recap_answer(self, screen):
        """The recap notice, if it is up, answered as `recap` says; True if it was."""
        if self.recap not in ("later", "accept", "ok", "off") or not self.recap_up(screen):
            return False
        if self.recap_choice_up(screen):
            if self.recap == "later":
                self.note("the yearly recap notice (A2): Back, nothing pressed")
                self.back()
            elif self.recap == "off":
                self.note("the yearly recap notice (A2): Switch off (the walk asked for it)")
                self.tap("Switch off")
            else:
                self.note("the yearly recap notice (A2): OK (the walk asked for it)")
                self.tap("OK")
            end = time.monotonic() + 20
            while self.recap_choice_up(self.labels()):
                if time.monotonic() > end:
                    raise PhoneError("the A2 recap notice did not go: " + " | ".join(self.labels()[:8]))
                time.sleep(.5)
            return True
        if self.recap in ("ok", "off"):
            return False
        if self.recap == "later":
            self.note("the yearly recap notice: Later")
            self.tap("Later")
        else:
            self.note("the yearly recap notice: Accept, then Done (the walk asked for it)")
            self.tap("Accept")
            end = time.monotonic() + 20
            while "Done" not in (screen := self.labels()):
                if time.monotonic() > end:
                    raise PhoneError("Accept on the recap notice did not end in Done: " + " | ".join(screen[:8]))
                time.sleep(.5)
            self.tap("Done")
        time.sleep(.8)
        return True

    def note(self, what):
        self.steps.append((time.time(), what))

    def tap(self, label, timeout=10, contains=False):
        node = self.find(label, timeout, contains)
        if node is None:
            raise PhoneError(f"nothing on the phone's screen called {label!r}")
        self.tap_xy(*self.point(node), what=label)

    def tap_xy(self, x, y, what=""):
        if self.hooked("tap", what) == "drop":
            return
        self.note(f"tap {x},{y} {what}")
        self.sh(f"input tap {x} {y}")

    # -- touches with set spacing (P70: presses in a row) --------------------------------
    def _touchscreen(self):
        """(device, x scale, y scale) of the emulator's main touchscreen: its ABS_MT range
        against the screen's pixels, read once. The emulator lists a multi-touch device for
        each of its possible displays; the main screen's is `virtio_input_multi_touch_1` (or
        the only one, unnumbered)."""
        if getattr(self, "_touch", None):
            return self._touch
        screens, device, name = {}, None, ""
        for line in self.sh("getevent -pl").splitlines():
            added = re.match(r"add device \d+: (\S+)", line)
            if added:
                device, name = added[1], ""
            named = re.match(r'\s*name:\s*"(.*)"', line)
            if named:
                name = named[1]
            axis = re.search(r"(ABS_MT_POSITION_[XY])\s*:.*max (\d+)", line)
            if axis and device:
                screens.setdefault(device, {"name": name})[axis[1]] = int(axis[2])
        screens = {d: r for d, r in screens.items() if "ABS_MT_POSITION_X" in r and "ABS_MT_POSITION_Y" in r}
        if not screens:
            raise PhoneError("no multi-touch screen among the input devices")
        main = [d for d, r in screens.items() if re.fullmatch(r"virtio_input_multi_touch(_1)?", r["name"])]
        device = main[0] if main else sorted(screens)[0]
        ranges = screens[device]
        size = re.findall(r"(\d+)x(\d+)", self.sh("wm size"))[-1]
        width, height = int(size[0]), int(size[1])
        self._touch = (device, (ranges["ABS_MT_POSITION_X"] + 1) / width, (ranges["ABS_MT_POSITION_Y"] + 1) / height)
        return self._touch

    # A tap holds its finger down this long (a finger's shortest tap is longer; this keeps two
    # taps 60 ms apart possible).
    TAP_HOLD_MS = 20

    def _tapper(self):
        """The walks' tapper (walks/tapper/tapper.c) built with the NDK for the emulator, once
        per source, and put on the phone. Returns its path there."""
        if getattr(self, "_tapper_at", None):
            return self._tapper_at
        import glob
        import hashlib
        source = Path(__file__).resolve().parent / "tapper" / "tapper.c"
        digest = hashlib.sha256(source.read_bytes()).hexdigest()[:12]
        built = Path(os.environ.get("NEXUS_ANDROID_CACHE", Path.home() / ".cache/nexus-music-android")) / "walks/bin" / f"tapper-{digest}"
        if not built.exists():
            sdk = os.environ.get("ANDROID_HOME") or str(Path.home() / ".cache/nexus-music-android/sdk")
            compilers = sorted(glob.glob(f"{sdk}/ndk/*/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android3*-clang"))
            if not compilers:
                raise PhoneError(f"no NDK under {sdk} to build the tapper with")
            built.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run([compilers[-1], "-O2", "-static", "-s", "-o", str(built) + ".part", str(source)], check=True)
            os.replace(str(built) + ".part", built)
        there = "/data/local/tmp/nexus-tapper"
        self.adb("shell", f"cat > {there} && chmod 755 {there}", data=built.read_bytes())
        self._tapper_at = there
        return there

    def touches(self, presses):
        """Touches written straight to the phone's input device by the walks' tapper, one
        process keeping the waits (a shell forks for every step, ~20 ms each here): each
        finger going down or up is one prepared run of input events written at once.
        `presses` is a list of steps: ("down", x, y) puts a finger down, ("up",) lifts it,
        ("tap", x, y) is a down and an up `TAP_HOLD_MS` later, ("wait", ms) waits before the
        next. Returns {"down1": ms, "down2": ms, ...}: the device's clock as each finger's
        events were written."""
        import struct
        device, sx, sy = self._touchscreen()
        tapper = self._tapper()

        def events(*triples):
            # struct input_event on a 64-bit device: the time (ignored on writing), type, code, value.
            return b"".join(struct.pack("<qqHHi", 0, 0, t, c, v) for t, c, v in triples)

        ids = getattr(self, "_touch_ids", 0)
        runs, downs, wait = [], {}, 0.0   # runs: (ms to wait before it, events)
        for step in presses:
            if step[0] in ("down", "tap"):
                ids += 1
                runs.append((wait, events((3, 47, 0), (3, 57, ids % 65535), (3, 53, int(step[1] * sx)),
                                          (3, 54, int(step[2] * sy)), (3, 58, 64), (1, 330, 1), (0, 0, 0))))
                downs[f"down{len(downs) + 1}"] = len(runs)
                wait = float(self.TAP_HOLD_MS) if step[0] == "tap" else 0.0
            if step[0] in ("up", "tap"):
                runs.append((wait, events((3, 47, 0), (3, 58, 0), (3, 57, -1), (1, 330, 0), (0, 0, 0))))
                wait = 0.0
            elif step[0] == "wait":
                wait += float(step[1])
        self._touch_ids = ids
        args = [tapper, device]
        for index, (before, blob) in enumerate(runs, 1):
            self.adb("shell", f"cat > /data/local/tmp/nexus-touch-{index}", data=blob)
            if index > 1:
                args.append(f"{before:.3f}")
            args.append(f"/data/local/tmp/nexus-touch-{index}")
        self.note(f"touches {presses}")
        said = self.sh(" ".join(args), timeout=120)
        written = {}
        for line in said.splitlines():
            parts = line.split()
            if len(parts) == 2 and parts[0].isdigit() and parts[1].isdigit():
                written[int(parts[0])] = int(parts[1]) / 1e6
        if len(written) != len(runs):
            raise PhoneError(f"the tapper wrote {len(written)} of {len(runs)} runs: {said.strip()[-200:]}")
        return {name: written[index] for name, index in downs.items()}

    def taps_apart(self, first, second, gap_ms):
        """Two taps whose fingers go down `gap_ms` apart (measured on the device): each a
        (x, y). Returns the spacing measured between the two downs, in ms."""
        marks = self.touches([("tap", *first), ("wait", gap_ms - self.TAP_HOLD_MS), ("tap", *second)])
        spacing = marks["down2"] - marks["down1"]
        return spacing

    def key(self, name):
        if self.hooked("key", name) == "drop":
            return
        self.note(f"key {name}")
        self.sh(f"input keyevent {name}")

    def back(self):
        self.key("KEYCODE_BACK")
        time.sleep(.6)

    def type(self, text, secret=False):
        said = self.hooked("type", "(a fixture password)" if secret else text)
        if said == "drop":
            return
        text = text if said is None else said
        self.sh("input text " + "'" + text.replace("'", "'\\''").replace(" ", "%s") + "'")

    def shot(self, path):
        data = self.adb("exec-out", "screencap", "-p", check=False)
        if data:
            open(path, "wb").write(data)
        return path

    # -- signing in -----------------------------------------------------------------------
    def sign_in(self, origin, email, password, timeout=60, recap=None):
        """The Nexus sign-in form: address, email, password, then Sign in. Clears each field
        first (after a sign-out they are still filled). Returns when Home is drawn, or with
        `recap` "leave" when the recap notice is up over it. `recap`, if given, sets the
        driver's answer to the recap notice from here on (see __init__)."""
        if recap is not None:
            self.recap = recap
        self.launch()
        end = time.monotonic() + 30
        while time.monotonic() < end:
            screen = self.labels()
            if "Home" in screen and "Sign in" not in screen:
                return
            if self.recap_up(screen):
                if not self.recap_answer(screen):
                    return   # signed in, the notice left up for the walk
            elif "Close app" in screen:
                self.tap("Close app")
            elif "Nexus server" in screen or "Sign in" in screen:
                break
            time.sleep(.5)
        for index, value in enumerate((origin, email, password)):
            # Read afresh each time: the keyboard moves the form while it is open.
            fields = sorted((n for n in self.nodes() if n.get("class") == "android.widget.EditText"),
                            key=lambda n: self.point(n)[1])
            if len(fields) != 3:
                raise PhoneError(f"the sign-in screen has {len(fields)} fields, not 3: {self.labels()[:12]}")
            self.tap_xy(*self.point(fields[index]), what="a sign-in field")
            time.sleep(.8)
            self.sh("input keycombination 113 29")   # Ctrl+A
            self.sh("input keyevent KEYCODE_DEL")
            self.type(value, secret=index == 2)
            time.sleep(.3)
            self.key("KEYCODE_BACK")   # closes the keyboard
            time.sleep(.5)
        self.tap("Sign in")
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            screen = self.labels()
            if "OK" in screen and any("records" in line for line in screen) and not self.recap_choice_up(screen):
                self.tap("OK")   # the sign-in notice of what the server records (not A2's recap notice)
            elif self.recap_up(screen):
                if not self.recap_answer(screen):
                    return   # signed in, the notice left up for the walk
            elif "Allow" in screen:
                self.tap("Allow")
            elif "Home" in screen:
                return
            time.sleep(.6)
        raise PhoneError("sign-in did not reach Home: " + " | ".join(self.labels()[:15]))

    def clear_notices(self, recap=None):
        """Taps away the server's notices of what it records, if one is up: the sign-in notice's
        OK; the recap notice as `recap` says (sets it from here on, as sign_in does)."""
        if recap is not None:
            self.recap = recap
        for _ in range(3):
            screen = self.labels()
            if not any("records" in line for line in screen) and not self.recap_choice_up(screen):
                return
            if self.recap_up(screen):
                if not self.recap_answer(screen):
                    return
                continue
            for button in ("OK",):
                if button in screen:
                    self.tap(button)
                    time.sleep(.8)
                    break
            else:
                return

    # -- the app's files ------------------------------------------------------------------
    def library_copy(self):
        """(songs stamped, complete) of the app's copy of the library: the count the server
        had when the copy was taken, from a whole and checked `copy.bin`; None if there is none.
        A fetch still going (`fetching/` there) or an unsettled stamp (-1) is not complete."""
        found = self.sh(f"find {DATA}/cache -path '*/library/copy.bin' 2>/dev/null").split()
        if not found:
            return None
        data = self.adb("exec-out", "cat", found[0], check=False)
        if len(data) < 32:
            return None
        body, tail = data[:-4], data[-4:]
        if zlib.crc32(body) != struct.unpack(">I", tail)[0]:
            return None
        magic, version, kind = struct.unpack(">iii", body[:12])
        if magic != 0x4E584C43 or kind != 1:
            return None
        count = struct.unpack(">q", body[12:20])[0]
        fetching = self.sh(f"ls {os.path.dirname(found[0])}/fetching 2>/dev/null").strip()
        return count, count >= 0 and not fetching

    def settings(self):
        try:
            return json.loads(self.adb("exec-out", "cat", f"{DATA}/files/settings.json", check=False))
        except ValueError:
            return {}

    # -- sound ----------------------------------------------------------------------------
    def sounding(self):
        """Android's record that this app's media player is started right now."""
        out = self.sh("dumpsys audio | grep -E 'AudioPlaybackConfiguration.*state:started' | grep -c usage=USAGE_MEDIA")
        try:
            return int(out.strip().splitlines()[-1]) > 0
        except (ValueError, IndexError):
            return False


    # -- what a person does ---------------------------------------------------------------
    def home(self):
        """Back to a tab's top: Now Playing, any sheet and the keyboard closed."""
        for _ in range(5):
            screen = self.labels()
            if "mInputShown=true" in self.sh("dumpsys input_method | grep mInputShown"):
                self.back()
            elif "Close sheet" in screen:
                self.back()
            elif "Close Now Playing" in screen:
                self.tap("Close Now Playing")
                time.sleep(.8)
            elif "Settings" in screen and "Appearance" in screen and "Back" in screen:
                self.back()          # a pushed page of its own: Settings
            elif self.recap_answer(screen):
                pass
            else:
                return screen
        return self.labels()

    # The mini player: found by its own Play/Pause button (at the right, just above the tabs),
    # and read as what sits on that button's row. Following another device it shows
    # "<title> • <artist>" and "Playing on <device>"; playing here, the title and artist apart.
    NOT_TITLES = {"Devices", "Pause", "Play", "Home", "Search", "Library", "Add to Liked songs",
                  "Remove from Liked songs"}

    def mini_nodes(self, nodes=None):
        nodes = nodes if nodes is not None else self.nodes()
        buttons = [n for n in nodes if (n.get("content-desc") or n.get("text")) in ("Pause", "Play")
                   and n.get("bounds") and self.point(n)[0] > 700 and self.point(n)[1] > 1700]
        if not buttons:
            return []
        row = max(self.point(n)[1] for n in buttons)
        # Words and descriptions both: following, "Playing on Porch" is a description (the
        # written word beside the device icon is only "Porch").
        return [(n, label) for n in nodes if n.get("bounds") and abs(self.point(n)[1] - row) <= 75
                for label in (n.get("text"), n.get("content-desc")) if label]

    def mini(self):
        """(title, button, device line) of the mini player; Nones if there is none."""
        nodes = self.nodes()
        band = self.mini_nodes(nodes)
        line = next((t for _, t in band if t.startswith("Playing on ")), None)
        titles = [t.split(" • ")[0] for _, t in band if not t.startswith("Playing on ")
                  and t not in self.NOT_TITLES and t not in ARTISTS and t not in (line or "")]
        screen = self.labels(nodes)
        button = "Pause" if "Pause" in screen else ("Play" if "Play" in screen else None)
        return (titles[0] if titles else None), button, line

    def open_now_playing(self):
        if self.has("Close Now Playing"):
            return
        self.home()
        band = self.mini_nodes()
        line = next((t for _, t in band if t.startswith("Playing on ")), "")
        band = [(n, t) for n, t in band if not t.startswith("Playing on ") and t not in self.NOT_TITLES and t not in line]
        if not band:
            raise PhoneError("no mini player to open: " + " | ".join(self.labels()[-10:]))
        self.tap_xy(*self.point(band[0][0]), what="the mini player")
        if self.find("Close Now Playing", 8) is None:
            raise PhoneError("Now Playing did not open")

    def device_button(self, nodes=None):
        """Now Playing's device button, at the left of the row that holds Queue: (node, label).
        Its label is the device it plays on ("Porch") or "Devices" when it plays here. Read
        from that row only, since the mini player's own "Playing on" line can sit in the
        screen's tree under Now Playing and say something older."""
        nodes = nodes if nodes is not None else self.nodes()
        queue = next((n for n in nodes if n.get("content-desc") == "Queue" and n.get("bounds")), None)
        if queue is None:
            return None, None
        row = self.point(queue)[1]
        near = [n for n in nodes if n.get("bounds") and abs(self.point(n)[1] - row) <= 45
                and self.point(n)[0] < 500 and (n.get("text") or n.get("content-desc"))]
        # A written name ("Porch") says more than the icon's description ("Devices").
        for key in ("text", "content-desc"):
            for n in near:
                label = (n.get(key) or "").strip()
                if label and label != "Shuffle":
                    return n, label
        return None, None

    def now_playing(self):
        """Title, button and device line on Now Playing (opening it if need be)."""
        self.open_now_playing()
        nodes = self.nodes()
        screen = self.labels(nodes)
        title = next((line[len("More options for "):] for line in screen
                      if line.startswith("More options for ")), None)
        button = "Pause" if "Pause" in screen else ("Play" if "Play" in screen else None)
        _, label = self.device_button(nodes)
        if label is None or label == "Devices":
            line = None
        else:
            line = label if label.startswith("Playing on ") else f"Playing on {label}"
        return dict(title=title, button=button, line=line)

    def devices(self):
        """Opens the list of devices from Now Playing's device button."""
        self.open_now_playing()
        node = until_found(lambda nodes: self.device_button(nodes)[0], self.nodes, 8)
        if node is None:
            raise PhoneError("no device button on Now Playing: " + " | ".join(self.labels()[-12:]))
        self.tap_xy(*self.point(node), what="the list of devices")
        if self.find("Play on", 8) is None:
            raise PhoneError("the list of devices did not open")
        return self.labels()

    def play_on(self, name):
        """Picks a row of the list of devices: "This phone" or a device's name."""
        self.devices()
        node = next((n for n in self.nodes() if (n.get("text") or "") == name
                     or (n.get("content-desc") or "").startswith(name + ".")), None)
        if node is None:
            raise PhoneError(f"no row {name!r} in the list of devices: {self.labels()}")
        self.tap_xy(*self.point(node), what=f"device row {name}")

    def search(self, words):
        self.home()
        self.tap("Search")
        field = self.find("Artists, albums or songs", 8)
        for _ in range(3):
            # The Search tab can come back on a page opened from it earlier (an album):
            # Back to the field, as a person would.
            if field is not None:
                break
            self.key("KEYCODE_BACK")
            field = self.find("Artists, albums or songs", 4)
        if field is None:
            raise PhoneError("no search field")
        self.tap_xy(*self.point(field), what="the search field")
        time.sleep(.6)
        self.sh("input keycombination 113 29")
        self.key("KEYCODE_DEL")
        self.type(words)
        time.sleep(2)
        self.key("KEYCODE_BACK")   # the keyboard
        time.sleep(.8)
        return self.labels()

    def open_album(self, album):
        """Finds the album by search and opens its page."""
        self.search(album)
        cards = [n for n in self.nodes() if (n.get("text") or "") == album and self.point(n)[1] > 300]
        if not cards:
            raise PhoneError(f"no album {album!r} in the search results")
        self.tap_xy(*self.point(cards[-1]), what=f"album {album}")
        if self.find("Play " + album, 8) is None:
            raise PhoneError(f"the album page of {album} did not open")

    def download_album(self, album):
        """The album's page (by search), then its Download button. Returns once the button is
        pressed; the downloads' record says when the songs are on the phone."""
        self.open_album(album)
        if self.find("Download", 6) is None:
            raise PhoneError(f"no Download on the album page of {album}: {self.labels()[:20]}")
        self.tap("Download")
        time.sleep(1)

    def tap_result(self, title):
        """Taps a result row below the search field (the field itself holds the words typed)."""
        node = next((n for n in self.nodes() if (n.get("text") or "") == title and self.point(n)[1] > 300), None)
        if node is None:
            raise PhoneError(f"no result {title!r}: {self.labels()[:20]}")
        self.tap_xy(*self.point(node), what=f"result {title}")

    def song_menu(self, title, item):
        """A song's menu (on the screen shown), then one of its items."""
        self.tap("More options for " + title)
        self.tap(item, 6)

    # -- more of the app, for the linking checks -------------------------------------------
    def session(self):
        """The phone's own player as Android's media session reports it: title, state
        ("playing", "paused", ...) and position in seconds. Read even with the screen off."""
        dump = self.sh("dumpsys media_session")
        mine = dump[dump.find(f"package={APP}"):] if f"package={APP}" in dump else ""
        state = re.search(r"state=PlaybackState \{state=([A-Z_]+)\(\d+\), position=(-?\d+)", mine)
        meta = re.search(r"metadata: size=\d+, description=([^,\n]*)", mine)
        return dict(title=meta.group(1).strip() if meta else None,
                    state=state.group(1).lower() if state else None,
                    position=int(state.group(2)) / 1000 if state else None)

    def seek(self, fraction):
        """Taps Now Playing's seek bar at `fraction` of its length."""
        self.open_now_playing()
        bar = self.find("Seek", 4)
        if bar is None:
            raise PhoneError("no seek bar on Now Playing")
        left, top, right, bottom = map(int, re.findall(r"\d+", bar.get("bounds")))
        self.tap_xy(int(left + (right - left) * fraction), (top + bottom) // 2, what=f"Seek {fraction:.0%}")

    def library_tab(self, tab):
        """Library, then one of its tabs (Songs, Albums, Artists...)."""
        self.home()
        self.tap("Library")
        self.tap(tab, 6)
        time.sleep(1)

    def tap_row(self, title, seconds=8):
        """Taps a list row by its title (below the top bar), scrolling down to find it."""
        end = time.monotonic() + seconds
        while True:
            node = next((n for n in self.nodes() if (n.get("text") or "") == title and 300 < self.point(n)[1] < 1800), None)
            if node is not None:
                self.tap_xy(*self.point(node), what=f"row {title}")
                return
            if time.monotonic() > end:
                raise PhoneError(f"no row {title!r}: {self.labels()[:20]}")
            self.sh("input swipe 540 1500 540 900 300")
            time.sleep(.6)

    def settings_tab(self, tab):
        self.home()
        self.tap("Home")
        self.tap("Settings", 6)
        self.tap(tab, 6)
        time.sleep(1)

    def set_offline(self, on):
        """Settings, Storage, Offline mode switched to `on` (left as it is if it already is)."""
        self.set_switch("Offline mode", on)

    def set_wifi_only(self, on):
        """Settings, Storage, "Download on Wi-Fi only" switched to `on` (it is on from the start;
        the walk's emulator is on mobile data, where downloads would wait)."""
        self.set_switch("Download on Wi-Fi only", on)

    def set_switch(self, title, on, tab="Storage"):
        """A switch on a Settings tab, found by its title, set to `on` and read back."""
        self.settings_tab(tab)
        for attempt in range(2):
            nodes = self.nodes()
            label = self.find(title, 0, nodes=nodes)
            if label is None and attempt == 0:
                self.sh("input swipe 540 1500 540 900 300")
                time.sleep(.6)
                continue
            switches = [n for n in nodes if n.get("checkable") == "true" and n.get("bounds")]
            if label is None or not switches:
                raise PhoneError(f"no {title} switch")
            # The switch has no words of its own: the one level with its title, or just below.
            node = min(switches, key=lambda n: abs(self.point(n)[1] - self.point(label)[1] - 60))
            if (node.get("checked") == "true") != on:
                self.tap_xy(*self.point(node), what=f"{title} {'on' if on else 'off'}")
            break
        time.sleep(1)
        self.home()

    def sign_out(self):
        """Settings, Account, Sign out, and its confirmation ("Sign out of this phone?")."""
        self.settings_tab("Account")
        self.tap("Sign out", 6)
        if self.find("Sign out of this phone?", 6) is None:
            raise PhoneError("no confirmation after Sign out: " + " | ".join(self.labels()[:8]))
        buttons = [n for n in self.nodes() if (n.get("text") or "") == "Sign out"]
        self.tap_xy(*self.point(buttons[-1]), what="Sign out (confirm)")
        if self.find("Sign in to Nexus Music", 15) is None:
            raise PhoneError("signing out did not lead to the sign-in screen")

    def screen_off(self):
        self.note("screen off")
        self.sh("input keyevent KEYCODE_SLEEP")

    def screen_on(self):
        self.note("screen on")
        self.wake()

    def open_stats(self):
        self.home()
        self.tap("Library")
        self.tap("Your stats", 8)


def until_found(pick, read, seconds):
    """`pick(read())` until it finds something, for up to `seconds`."""
    end = time.monotonic() + seconds
    while True:
        found = pick(read())
        if found is not None or time.monotonic() > end:
            return found
        time.sleep(.4)


# The walk library's artists (the Windows repository's walks/kit/library.py).
ARTISTS = ("Slow Signal", "Marrow Lane Ensemble", "Juniper Static")


if __name__ == "__main__":
    import sys
    phone = Phone()
    what, *rest = sys.argv[1:] or ["labels"]
    if what == "labels":
        print("\n".join(phone.labels()))
    elif what == "tap":
        phone.tap(rest[0])
    elif what == "library":
        print(phone.library_copy())
    elif what == "sounding":
        print(phone.sounding())
    elif what == "shot":
        print(phone.shot(rest[0]))
