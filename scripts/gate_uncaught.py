#!/usr/bin/env python3
"""Observe a completed phone run. Only gate-observe may publish the staged files."""
import codecs
from collections import Counter
import hashlib
import os
import re
import stat
import sys

# JNI deliberately prints only the location, never the panic payload. Resolve
# that location against the gated source and require a passing XML witness in
# the same attempt. Never excuse a whole file or even a second identical hook.
PROBES = {
    ("org.medianexus.music.core.CoreTest",
     "a panic in the library is an exception here without the panic's own words, and the next call works"):
        ("lib.rs", "stop", 'call(env, input, |given: String| -> Result<(), String> { panic!("{given}") })'),
    ("org.medianexus.music.core.CoreHttpTest",
     "a panic in the library while it holds an answer is the one exception, and the answer is let go"):
        ("requests.rs", "wireProbe", '"panic" => panic!("the probe was asked to, holding an answer"),'),
}


def probe_sites(run, report):
    """Match a unique statement inside the named JNI function. Drift fails visibly."""
    sites = {}
    folder = os.path.join(run, "bin")
    if not os.path.lexists(folder) or not stat.S_ISDIR(os.lstat(folder).st_mode):
        return sites
    for case, (filename, function, statement) in PROBES.items():
        path = os.path.join(folder, filename)
        if not os.path.lexists(path):
            continue
        source = b"".join(report.chunks(path, 256 << 10)).decode()
        signature = f'pub extern "system" fn Java_org_medianexus_music_core_Core_{function}<'
        inside = False
        matches = []
        for number, line in enumerate(source.split("\n"), 1):
            if line.startswith(signature):
                inside = True
            elif line.startswith("}"):
                inside = False
            elif inside and line.strip() == statement:
                matches.append(f"src/{filename}:{number}:{line.index('panic!') + 1}")
        if len(matches) == 1:
            sites[case] = matches[0]
    return sites


THREAD = re.compile(r'Exception in thread "(.*?)"\s+([\w.$]+)(?=:|\s|$)')
VM_ERROR = re.compile(r"(?:java\.lang\.)?(OutOfMemoryError|StackOverflowError)(?=:|$)")
LOGCAT = re.compile(r"^(?:(?:\d{4}-)?\d\d-\d\d \d\d:\d\d:\d\d\.\d+\s+\d+\s+\d+\s+)?"
                    r"(?:[EF][ /])?(?:AndroidRuntime|ActivityManager|libc)(?:\(\s*\d+\))?\s*:\s*")
FATAL = re.compile(r"FATAL EXCEPTION:\s*\S|Fatal signal \d+ \([A-Z]+\)|"
                   r"# A fatal error has been detected by the Java Runtime Environment")
ANR = re.compile(r"ANR in \S|Application Not Responding: \S|Input dispatching timed out \(")
COROUTINE = re.compile(r"(?:kotlinx\.coroutines\.CoroutinesInternalError: |Fatal exception in coroutines machinery|"
                       r"Uncaught (?:coroutine exception|exception in coroutine)\b|"
                       r"java\.lang\.RuntimeException: Exception while trying to handle coroutine exception)")
PANIC = re.compile(r"""thread ['"].*['"](?: \(\d+\))? panicked at\b|nexus-core: panicked\b""")
TYPES = {"java.lang." + t for t in ("OutOfMemoryError", "StackOverflowError", "InterruptedException",
                                   "IllegalStateException", "RuntimeException", "AssertionError",
                                   "NullPointerException", "IllegalArgumentException", "Error", "Exception")}


def anonymous(prefix, value):
    return prefix + "-" + hashlib.sha256(value.encode()).hexdigest()[:12]


def worker_label(name):
    # Never copy arbitrary thread names (which can include input data) to receipts.
    if name in ("ExoPlayer:SimpleCacheInit", "ExoPlayer:DownloadManager", "Nexus:FetchAhead", "GatedServer"):
        return name
    if re.fullmatch(r"SDK \d+ Main Thread @coroutine#\d+", name):
        return "MainThread@coroutine"
    return anonymous("worker", name)


MAX_GROUPS = 64
MAX_LINE = 65536
ATTEMPT = re.compile(r"(?:jvm-(?:on|off)|named-off)(?:\.alone\.[\w$.-]+)?")
# Frozen labels from the retained corpus. Unknown names (even apparent package
# members and nested classes) cannot put arbitrary strings in an advisory.
KNOWN_CLASSES = {
    "org.medianexus.music.downloads.OnTheDiskTest",
    "org.medianexus.music.downloads.WifiOnlyTest",
    "org.medianexus.music.nexus.NeverWaitsTest",
    "org.medianexus.music.playback.CarListStartTest",
    "org.medianexus.music.playback.ColdStartTest",
    "org.medianexus.music.playback.ContinueHereTest",
    "org.medianexus.music.playback.DefaultAsReleasedTest",
    "org.medianexus.music.playback.DrawnPlaysTest",
    "org.medianexus.music.playback.ForAccountTest",
    "org.medianexus.music.playback.ForgedStartTest",
    "org.medianexus.music.playback.FormatLineTest",
    "org.medianexus.music.playback.KnownHostsTest",
    "org.medianexus.music.playback.MenuLookupTest",
    "org.medianexus.music.playback.OrderOfChoicesTest",
    "org.medianexus.music.playback.PendingPlayTest",
    "org.medianexus.music.playback.SeekBeforeReadyTest",
    "org.medianexus.music.playback.StartCreditTest",
    "org.medianexus.music.playback.StartingTest",
    "org.medianexus.music.playback.SteeredPlaybackTest",
    "org.medianexus.music.playback.SystemEntryPointTest",
    "org.medianexus.music.playback.SystemTakeoverTest",
    "org.medianexus.music.ui.held.HeldHistoryQuestionTest",
}
BOUNDARY = re.compile(r"\r\n|[\r\n\v\f\x1c-\x1e\x85\u2028\u2029]")
SPLIT = re.compile(r'Exception in thread "(.*?)"\s*$')
CONTINUATION = re.compile(r'((?:[\w$]+\.)+[\w$]+|[\w$]*(?:Exception|Error))(?=:|$)')


def class_label(value):
    if not value:
        return "unattributed"
    if value in KNOWN_CLASSES:
        return value
    return anonymous("class", value)


def step_label(name):
    step, sep, suffix = name.partition(".alone.")
    if not sep or suffix == "NeverWaitsTest":  # the sole entry in gate.time-budget
        return name
    return step + sep + anonymous("attempt", suffix)


class Stream:
    """One log or XML output element. Hold at most one line plus a pending header."""
    def __init__(self, report, step, cls, source, stream, probes):
        self.report = report
        self.where = step, cls, source, stream
        self.probes = probes
        self.number = 0
        self.tail = ""
        self.after_cr = False
        self.split_worker = self.vm = None
        self.fatal = False

    def feed(self, chunk):
        # Both the raw reader and the XML parser supply bounded chunks.
        if not chunk:
            return
        if self.after_cr and chunk.startswith("\n"):
            chunk = chunk[1:]
        self.after_cr = chunk.endswith("\r")
        parts = BOUNDARY.split(chunk)
        # None discards chunks of one overlong line until its boundary.
        parts[0] = None if self.tail is None else self.tail + parts[0]
        self.tail = parts.pop()
        if self.tail is not None and len(self.tail) > MAX_LINE:
            self.tail = None
        for line in parts:
            self.number += 1
            if line is None or len(line) > MAX_LINE:
                self.report.long_line = True
                self.split_worker = self.vm = None
                self.fatal = False
                continue
            self.line(LOGCAT.sub("", line.strip()))

    def finish(self):
        if self.tail != "":
            self.feed("\n")
        if self.split_worker:
            self.report.incomplete = "truncated"

    def emit(self, kind, worker="-", previous=False):
        self.report.add(*self.where, self.number - int(previous), kind, worker)

    def line(self, line):
        if line.startswith('Exception in thread "') and line.count('Exception in thread "') > 1:
            self.report.interleaved = True
        if self.split_worker:
            worker, self.split_worker = self.split_worker, None
            match = CONTINUATION.match(line)
            if match:
                kind = match[1]
                self.emit(kind if kind in TYPES else anonymous("throwable", kind), worker, True)
                return
            self.report.incomplete = "truncated"
        if self.vm:
            if line.startswith("at "):
                self.emit(self.vm, previous=True)
            self.vm = None
        # A process description and the exception immediately following the
        # AndroidRuntime fatal banner are part of that same crash.
        if self.fatal:
            if line.startswith("Process:"):
                return
            self.fatal = False
            if VM_ERROR.match(line) or COROUTINE.match(line):
                return
        thread = THREAD.match(line)
        vm = VM_ERROR.match(line)
        if thread:
            kind = thread[2]
            self.emit(kind if kind in TYPES else anonymous("throwable", kind), worker_label(thread[1]))
        elif line.startswith("Exception in thread"):
            split = SPLIT.fullmatch(line)
            if split:
                self.split_worker = worker_label(split[1])
            else:
                self.report.incomplete = "truncated"
        elif FATAL.match(line):
            self.emit("RuntimeFatal")
            self.fatal = line.startswith("FATAL EXCEPTION:")
        elif ANR.match(line):
            self.emit("ANR")
        elif line.startswith("Exception: ") and " thrown from the UncaughtExceptionHandler in thread " in line:
            self.emit("UncaughtHandlerFailure")
        elif COROUTINE.match(line):
            self.emit("CoroutineFailure")
        elif vm:
            self.vm = "java.lang." + vm[1]
        elif line.startswith("Terminating due to "):
            termination = VM_ERROR.match(line.removeprefix("Terminating due to "))
            if termination:
                self.emit("java.lang." + termination[1])
        elif PANIC.match(line):
            site = line.removeprefix("nexus-core: panicked at ")
            probe = next((p for p in self.probes if site == self.report.sites.get(p)), None)
            if probe:
                self.probes.remove(probe)
                return
            self.emit("RustPanic")


def scan_xml(report, path, step, probes):
    """Read only output and the two passing JNI witnesses. Never change JUnit decisions."""
    from xml.parsers import expat
    filename = os.path.basename(path)
    if not filename.isascii() and any(0xdc80 <= ord(c) <= 0xdcff for c in filename):
        report.incomplete = "filename"
    source = "xml-" + hashlib.sha256(os.fsencode(filename)).hexdigest()[:12]
    owner = case = stream = None
    ordinal = 0
    passed = False

    def start(tag, attrs):
        nonlocal owner, case, stream, ordinal, passed
        if tag == "testsuite":
            owner = attrs.get("name")
        elif tag == "testcase":
            ordinal += 1
            case = (attrs.get("classname") or owner, attrs.get("name"))
            passed = True
        elif tag in ("failure", "error", "skipped"):
            passed = False
        elif tag in ("system-out", "system-err"):
            cls = class_label(case[0] if case else owner)
            origin = source + (f"#testcase-{ordinal}" if case else "")
            stream = Stream(report, step, cls, origin, tag, set())

    def end(tag):
        nonlocal case, stream
        if tag == "testcase":
            if passed and case in PROBES:
                probes.add(case)
            case = None
        elif tag in ("system-out", "system-err"):
            stream.finish()
            stream = None

    def data(text):
        if stream:
            stream.feed(text)

    parser = expat.ParserCreate()
    parser.StartElementHandler = start
    parser.EndElementHandler = end
    parser.CharacterDataHandler = data
    parser.buffer_text = True
    for chunk in report.chunks(path):
        parser.Parse(chunk, False)
    parser.Parse(b"", True)


class Warnings:
    def __init__(self, locations):
        self.locations = locations
        self.groups = Counter()
        self.count = self.probes = self.unverified = 0
        self.incomplete = None
        self.interleaved = self.long_line = self.bad_utf8 = False
        self.bytes_left = 128 << 20
        self.files_left = 4096
        locations.write("step\tclass\tsource\tstream\tline\ttype\tworker\n")

    def chunks(self, path, limit=64 << 20):
        # Check both sides of the open. Never wait for a writer or chase a
        # growing file. The shell also limits wall time, memory and output.
        if not stat.S_ISREG(os.lstat(path).st_mode):
            raise ValueError("nonregular input")
        flags = os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW
        with open(path, "rb", opener=lambda p, _: os.open(p, flags)) as f:
            info = os.fstat(f.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_size > min(limit, self.bytes_left):
                raise ValueError("invalid input or size")
            self.files_left -= 1
            if self.files_left < 0:
                raise ValueError("file limit")
            self.bytes_left -= info.st_size
            remaining = info.st_size
            while chunk := f.read(16384):
                remaining -= len(chunk)
                if remaining < 0:
                    raise ValueError("growing input")
                yield chunk
            if remaining:
                raise ValueError("short read")

    def add(self, step, cls, source, stream, line, kind, worker):
        self.count += 1
        self.groups[f"{step} {cls} {kind} {worker}"] += 1
        if self.count > 32768 or len(self.groups) > 16384:
            raise ValueError("index limit")
        self.locations.write(f"{step}\t{cls}\t{source}\t{stream}\t{line}\t{kind}\t{worker}\n")

    def attempt(self, run, name, completed):
        step = step_label(name)
        probes = set()
        if name != "native":
            folder = os.path.join(run, name)
            found = False
            if os.path.lexists(folder):
                if not stat.S_ISDIR(os.lstat(folder).st_mode):
                    raise ValueError("invalid results folder")
                with os.scandir(folder) as entries:
                    for entry in entries:
                        if entry.name.endswith(".xml"):
                            scan_xml(self, entry.path, step, probes)
                            found = True
            if not found:
                self.incomplete = "missing"
        if not completed:
            self.incomplete = "unfinished"
            probes = set(PROBES) if name != "native" else set()
        before = len(probes)
        log = os.path.join(run, name + ".log")
        if not os.path.lexists(log):
            self.incomplete = "missing"
            return
        stream = Stream(self, step, "unattributed", step + ".log", "log", probes)
        for chunk in codecs.iterdecode(self.chunks(log), "utf-8", "surrogateescape"):
            # Distinguish damaged bytes from a valid, literal U+FFFD in the log.
            chunk, bad = re.subn(r"[\udc80-\udcff]", "\ufffd", chunk)
            if bad:
                self.bad_utf8 = True
            stream.feed(chunk)
        stream.finish()
        if completed:
            self.probes += before - len(probes)
            if probes:
                self.incomplete = "probe"
        else:
            self.unverified += before - len(probes)

    def summary(self):
        out = []
        fields = ["uncaught.policy=warn", f"uncaught.count={self.count}", f"uncaught.probes={self.probes}"]
        if self.unverified:
            fields.append(f"uncaught.unverified_probes={self.unverified}")
            out.append(f"  WARNING unverified JNI hooks  {self.unverified}")
        rows = sorted(self.groups.items())[:MAX_GROUPS]
        for i, (label, count) in enumerate(rows, 1):
            out.append(f"  WARNING UNCAUGHT  {label} x{count}")
            fields.append(f"uncaught.{i}={label} x{count}")
        omitted = len(self.groups) - MAX_GROUPS
        if omitted > 0:
            out.append(f"  WARNING {omitted} more groups in uncaught.tsv")
            fields.append(f"uncaught.omitted={omitted}")
        reason = "utf8" if self.bad_utf8 else self.incomplete
        reason = "interleaved" if self.interleaved else "long line" if self.long_line else reason
        if reason:
            out.append(f"  WARNING incomplete uncaught evidence  {reason}")
            fields.append(f"uncaught.incomplete={reason}")
        return out, fields


def collect(run, report):
    report.sites = probe_sites(run, report)
    recorded = set()
    # Bound the small step manifest independently of the logs.
    steps = b"".join(report.chunks(os.path.join(run, "steps.tsv"), 65536)).decode()
    for line in steps.split("\n"):
        name = line.partition("\t")[0]
        if name == "native" or ATTEMPT.fullmatch(name):
            recorded.add(name)
    for name in sorted(recorded):
        report.attempt(run, name, True)
    with os.scandir(run) as entries:
        for entry in entries:
            # Per-step .peak files and other regular siblings aren't result folders.
            if not entry.name.endswith(".log") and not entry.is_dir(follow_symlinks=False) and not entry.is_symlink():
                continue
            name = entry.name.removesuffix(".log")
            if name in recorded or (name != "native" and not ATTEMPT.fullmatch(name)):
                continue
            if entry.name.endswith(".log") or not os.path.lexists(entry.path + ".log"):
                report.attempt(run, name, False)


class Output:
    """Hash the intended bytes as they are spooled. The parent checks before publishing."""
    def __init__(self, file):
        self.file = file
        self.digest = hashlib.sha256()

    def write(self, text):
        data = text.encode()
        self.digest.update(data)
        if self.file.write(data) != len(data):
            raise OSError("short write")


def main(run, scratch):
    # The shell made this private directory exclusively for this one child.
    with open(os.path.join(scratch, "index"), "xb") as f:
        index = Output(f)
        report = Warnings(index)
        collect(run, report)
    manifest = [index.digest.hexdigest() + "  index"]
    for name, lines in zip(("warnings", "fields"), report.summary()):
        with open(os.path.join(scratch, name), "xb") as f:
            output = Output(f)
            if lines:
                output.write("\n".join(lines) + "\n")
            manifest.append(output.digest.hexdigest() + "  " + name)
    with open(os.path.join(scratch, "ready"), "x", encoding="ascii") as f:
        f.write("\n".join(manifest) + "\n")


if __name__ == "__main__":
    main(*sys.argv[1:])
