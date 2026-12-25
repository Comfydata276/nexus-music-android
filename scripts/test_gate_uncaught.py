"""Offline fixtures. Run with python3 -IB scripts/test_gate_uncaught.py."""
import hashlib
import os
from pathlib import Path
import select
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import xml.etree.ElementTree as ET

SCRIPT = Path(__file__).with_name("gate_results.py").resolve()
SUPERVISOR = SCRIPT.with_name("gate-observe")
OBSERVER = SCRIPT.with_name("gate_uncaught.py")
HEADER = 'Exception in thread "GatedServer" java.lang.InterruptedException'
HEAP = 'Exception in thread "SDK 35 Main Thread @coroutine#19" java.lang.OutOfMemoryError: Java heap space'
SUITE = "org.medianexus.music.ui.held.HeldHistoryQuestionTest"
CASE = "org.medianexus.music.nexus.NeverWaitsTest"
INTERRUPT = "java.lang.InterruptedException GatedServer"
OOM = "java.lang.OutOfMemoryError MainThread@coroutine"
HOOKS = "nexus-core: panicked at src/lib.rs:951:62\nnexus-core: panicked at src/requests.rs:257:24\n"
# Independent, trimmed source fixtures at the original hook positions.
SOURCES = {
    "lib.rs": "\n" * 949 + (
        'pub extern "system" fn Java_org_medianexus_music_core_Core_stop<\'l>() {\n'
        '    call(env, input, |given: String| -> Result<(), String> { panic!("{given}") })\n}\n'),
    "requests.rs": "\n" * 255 + (
        'pub extern "system" fn Java_org_medianexus_music_core_Core_wireProbe<\'l>() {\n'
        '            "panic" => panic!("the probe was asked to, holding an answer"),\n}\n'),
}
WITNESSES = [
    ("org.medianexus.music.core.CoreTest",
     "a panic in the library is an exception here without the panic's own words, and the next call works"),
    ("org.medianexus.music.core.CoreHttpTest",
     "a panic in the library while it holds an answer is the one exception, and the answer is let go"),
]


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()[:12]


class GateWarnings(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.run_dir = self.home / "aaaaaaaaaaaa.round.on.20261216T000000"
        self.run_dir.mkdir()
        self.bin = self.run_dir / "bin"
        self.bin.mkdir()
        for name, source in SOURCES.items():
            (self.bin / name).write_text(source)
        self.supervisor = self.home / "gate-observe"
        self.observer = self.home / "gate_uncaught.py"
        shutil.copyfile(SUPERVISOR, self.supervisor)
        shutil.copyfile(OBSERVER, self.observer)
        self.receipts = self.home / "receipts"
        self.receipt = self.receipts / ("a" * 40 + ".on.round")
        self.args = ["verdict", str(self.run_dir), "0", "1", str(self.receipts)]
        (self.run_dir / "commit").write_text("a" * 40)
        (self.run_dir / "meta").write_text("mode=round\npositions=on\n")
        self.step("pin-check")
        for name in ("named-off", "jvm-on"):
            self.step(name)
            self.xml(name)

    def step(self, name, code=0, log=""):
        with (self.run_dir / "steps.tsv").open("a") as f:
            f.write(f"{name}\t{code}\t1\n")
        (self.run_dir / (name + ".log")).write_text(log)

    def xml(self, step, owner=SUITE, err="", output="", failure=False, cls=CASE):
        folder = self.run_dir / step
        folder.mkdir(exist_ok=True)
        suite = ET.Element("testsuite", name=owner)
        case = ET.SubElement(suite, "testcase", name="one", classname=cls)
        if failure:
            ET.SubElement(case, "failure", message="ordinary failure")
        ET.SubElement(case, "system-out").text = output
        ET.SubElement(suite, "system-err").text = err
        ET.ElementTree(suite).write(folder / "TEST-one.xml")

    def decide(self, turn=0, limit=None, file_limit=None):
        self.args[2] = str(turn)
        command = [sys.executable, "-IB", str(SCRIPT), *self.args]
        if limit:
            command = ["prlimit", "--as=" + str(limit), "--", *command]
        if file_limit:
            command = ["prlimit", "--fsize=" + str(file_limit), "--", *command]
        with (self.run_dir / "verdict.txt").open("wb") as f:
            outcome = subprocess.run(command, stdout=f, stderr=subprocess.PIPE, timeout=10)
        (self.run_dir / "exit").write_text(str(outcome.returncode) + "\n")
        return outcome

    def original(self):
        return {p: p.read_bytes() for p in [self.receipt, *(self.run_dir / name for name in ("exit", "failed.txt", "verdict.txt"))]}

    def observe(self, limit=None):
        before = self.original()
        command = ["bash", str(self.supervisor), str(self.run_dir), str(self.receipt)]
        if limit:
            command = ["prlimit", "--" + limit, "--", *command]
        child = subprocess.run(command, capture_output=True, timeout=80)
        self.assertEqual(child.returncode, 0, child.stderr)
        self.assertEqual(before, self.original())
        self.assertEqual(list(self.run_dir.glob(".observe.*")), [])
        self.assertEqual(list(self.receipts.glob(".observe.*")), [])
        self.output = (self.run_dir / "verdict.txt").read_text() + (self.run_dir / "uncaught.txt").read_text()
        self.sibling = Path(str(self.receipt) + ".uncaught")
        self.assertEqual(self.sibling.read_text().splitlines()[0],
                         "uncaught.receipt_sha256=" + hashlib.sha256(before[self.receipt]).hexdigest())

    def verdict(self, *groups, expected=0, turn=0, incomplete=None, omitted=0, probes=0):
        result = self.decide(turn)
        self.assertEqual(result.returncode, expected, result.stderr)
        if expected in (2, 75):
            self.assertFalse(self.receipts.exists())
            return
        self.observe()
        lines = self.receipt.read_text().splitlines() + self.sibling.read_text().splitlines()
        self.fields = dict(line.split("=", 1) for line in lines)
        self.assertEqual(len(lines), len(self.fields))
        self.assertEqual(self.fields["uncaught.policy"], "warn")
        self.assertEqual(self.fields.get("uncaught.incomplete"), incomplete)
        if incomplete:
            self.assertIn("WARNING incomplete uncaught evidence  " + incomplete, self.output)
        if expected == 0:
            self.assertTrue(self.output.startswith("GATE PASSED  "))
            self.assertEqual(self.fields["verdict"], "PASS")
        if incomplete == "observation":
            return
        self.assertEqual(self.fields["uncaught.probes"], str(probes))
        self.assertEqual(self.fields.get("uncaught.omitted"), str(omitted) if omitted else None)
        actual = [v for k, v in self.fields.items() if k.startswith("uncaught.") and k[9:].isdigit()]
        self.assertEqual(sorted(actual), sorted(groups))
        shown = [s for s in self.output.splitlines() if s.startswith("  WARNING UNCAUGHT")]
        self.assertEqual(sorted(shown), sorted("  WARNING UNCAUGHT  " + g for g in groups))
        self.locations = (self.run_dir / "uncaught.tsv").read_text()
        self.assertEqual(int(self.fields["uncaught.count"]), len(self.locations.splitlines()) - 1)

    def final(self, warn="0", status=1, script=None):
        self.receipts.mkdir(exist_ok=True)
        result = subprocess.run([sys.executable, "-IB", script or SCRIPT.with_name("gate_finalize.py"),
                                 self.run_dir, "0", "3", self.receipt, warn],
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, status, result.stdout + result.stderr)
        self.assertEqual(result.stdout.split()[1], "FAILED" if status else "PASSED")
        self.assertIn(f"  receipt {self.receipt}\n", result.stdout)
        self.assertIn("verdict=" + ("FAIL" if status else "PASS"), self.receipt.read_text().splitlines())
        sibling = Path(str(self.receipt) + ".uncaught").read_text().splitlines()
        self.assertIn("uncaught.receipt_sha256=" + hashlib.sha256(self.receipt.read_bytes()).hexdigest(), sibling)
        self.assertIn("uncaught.policy=" + ("fail" if warn == "0" else "warn"), sibling)
        return sibling

    def full(self, positions="off+on"):
        self.run_dir = self.home / "full"
        self.run_dir.mkdir()
        (self.run_dir / "commit").write_text("a" * 40)
        (self.run_dir / "meta").write_text(f"mode=full\npositions={positions}\n")
        self.receipt = self.receipts / ("a" * 40 + f".{positions}.full")
        self.step("pin-check")
        self.step("native", log="test result: ok. 1 passed; 0 failed; 0 ignored\n")
        for pos in positions.split("+"):
            self.step(f"jvm-{pos}")
            self.xml(f"jvm-{pos}")
            self.step(f"lint-debug-{pos}")
        if "off" in positions:
            (self.run_dir / "jvm-off/TEST-host.xml").write_text(
                '<testsuite><testcase classname="HostScreensTest" name="theSwitchIsOffByDefault"/></testsuite>')

    def positions(self):
        return [line for line in self.receipt.read_text().splitlines() if line.startswith("position.")]

    def test_only_positions_with_blocking_events_fail_and_steps_stay_ordinary(self):
        self.full()
        self.final(status=0)
        clean = self.receipt.read_text().splitlines()
        self.xml("jvm-on", err=HEADER)
        self.final()
        lines = self.receipt.read_text().splitlines()
        self.assertEqual(self.positions(), ["position.off=PASS", "position.on=FAIL"])
        self.assertEqual([s for s in clean if s.startswith("step.")], [s for s in lines if s.startswith("step.")])
        self.xml("jvm-off", err=HEAP)
        self.final()
        self.assertEqual(self.positions(), ["position.off=FAIL", "position.on=FAIL"])
        self.final(warn="1", status=0)
        self.assertEqual(self.positions(), ["position.off=PASS", "position.on=PASS"])

    def test_position_includes_an_event_in_an_alone_attempt_beyond_the_group_cap(self):
        self.full()
        self.xml("jvm-off", err="".join(f'Exception in thread "w{i}" java.lang.Error: failed\n'
                                       for i in range(65)))
        attempt = "jvm-on.alone.NeverWaitsTest"
        self.step(attempt)
        self.xml(attempt, err=HEADER)
        self.assertIn("uncaught.omitted=2", self.final())
        self.assertEqual(self.positions(), ["position.off=FAIL", "position.on=FAIL"])

    def test_an_ordinary_failure_in_the_other_position_is_preserved(self):
        self.full()
        steps = self.run_dir / "steps.tsv"
        steps.write_text(steps.read_text().replace("jvm-off\t0", "jvm-off\t1"))
        self.xml("jvm-off", failure=True)
        self.xml("jvm-on", err=HEADER)
        self.final()
        self.assertEqual(self.positions(), ["position.off=FAIL", "position.on=FAIL"])
        self.final(warn="1")
        self.assertEqual(self.positions(), ["position.off=FAIL", "position.on=PASS"])

    def test_incomplete_evidence_fails_every_position_even_with_override(self):
        self.full()
        (self.run_dir / "jvm-on.log").unlink()
        for warn in ("0", "1"):
            self.assertIn("uncaught.incomplete=missing", self.final(warn))
            self.assertEqual(self.positions(), ["position.off=FAIL", "position.on=FAIL"])

    def test_a_single_switch_and_a_round_gain_no_position_keys(self):
        self.xml("jvm-on", err=HEADER)
        self.final()
        self.assertEqual(self.positions(), [])
        self.full("off")
        self.xml("jvm-off", err=HEADER)
        self.final()
        self.assertEqual(self.positions(), ["position.off=FAIL"])

    def test_no_verdict_after_admission_does_not_restore_a_previous_pass(self):
        self.full()
        self.final(status=0)
        prior = self.receipt.read_bytes()
        # Run the shell's two inner stages offline. The first step records
        # retirement and stops before any native or Gradle command can run.
        run = self.home / "second"
        run.mkdir()
        (run / "commit").write_text("a" * 40)
        (run / "asked").write_text(str(int(time.time())))
        tree = self.home / "fixture"
        (tree / "native").mkdir(parents=True)
        shutil.copy2(SCRIPT.with_name("gate"), self.bin / "gate")
        (self.bin / "gate_finalize.py").write_text("raise SystemExit(3)\n")
        scripts = {
            self.bin / "turn": 'exec "$@"',
            self.bin / "git": 'case "$1" in rev-parse) cat "$NEXUS_GATE_RUN/commit";; status) :;; *) exit 1;; esac',
            tree / "native/pin-check": '''if [ ! -e "$PRIOR" ]; then
    cp "$NEXUS_GATE_RUN/previous.receipt" "$HOME/retired"
fi
exit 1''',
        }
        for path, body in scripts.items():
            path.write_text("#!/bin/sh\n" + body + "\n")
            path.chmod(0o755)
        env = dict(HOME=str(self.home), PATH=f"{self.bin}:/usr/bin:/bin", PRIOR=str(self.receipt),
                   NEXUS_GATE_DIR=str(self.home), NEXUS_GATE_ROOT=str(tree), NEXUS_GATE_RUN=str(run),
                   NEXUS_BUILD_TURN=str(self.bin / "turn"), NEXUS_GATE_STAGE="detached",
                   NEXUS_SLICE="fixture", GATE_MODE="full", GATE_POSITIONS="off+on", GATE_CLASSES="")
        result = subprocess.run(["bash", self.bin / "gate"], env=env, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertTrue((run / "verdict.txt").read_text().startswith("GATE NO VERDICT"))
        self.assertEqual((self.home / "retired").read_bytes(), prior)
        self.assertFalse(self.receipt.exists())

    def test_policy_decides_every_event_and_binds_the_final_bytes(self):
        self.assertIn("uncaught.count=0", self.final(status=0))
        self.xml("jvm-on", err=HEADER)
        self.assertIn("uncaught.count=1", self.final())
        self.assertIn("FAILED UNCAUGHT", (self.run_dir / "uncaught.txt").read_text())
        self.assertIn("jvm-on", (self.run_dir / "failed.txt").read_text())
        self.assertIn("uncaught.count=1", self.final(warn="1", status=0))
        self.assertIn("WARNING UNCAUGHT", (self.run_dir / "uncaught.txt").read_text())
        self.assertIn("uncaught.count=1", self.final())
        self.assertEqual(len(list(self.receipts.iterdir())), 2)

    def test_incomplete_cannot_pass_under_either_policy(self):
        (self.run_dir / "jvm-on.log").unlink()
        for warn in ("0", "1"):
            self.assertIn("uncaught.incomplete=missing", self.final(warn))

    def test_broken_observer_or_wrong_evidence_cannot_reuse_a_pass(self):
        self.final(status=0)
        for name in ("gate_finalize.py", "gate_results.py"):
            shutil.copyfile(SCRIPT.with_name(name), self.home / name)
        for code in ("exit 91", "exit 0", 'echo uncaught.count=0 > "$2.uncaught"'):
            self.supervisor.write_text(code + "\n")
            notes = self.final(script=self.home / "gate_finalize.py")
            self.assertIn("uncaught.incomplete=observation", notes)


    def test_a_failed_receipt_stops_the_beta_before_any_remote_call(self):
        tree = self.home / "tree"
        (tree / "scripts").mkdir(parents=True)
        release = tree / "scripts/release-beta"
        shutil.copy2(SCRIPT.with_name("release-beta"), release)
        notes = tree / "notes"
        notes.write_text("Test only")
        home = self.home / "fake-home"
        folder = home / ".cache/nexus-music-android/gates/receipts"
        folder.mkdir(parents=True)
        commit = "a" * 40
        (folder / (commit + ".off+on.full")).write_text(
            f"commit={commit}\nmode=full\npositions=off+on\nverdict=FAIL\n")
        git = self.home / "git"
        git.write_text("""#!/bin/sh
case "$1" in
  remote) echo /local ;;
  status) ;;
  symbolic-ref) echo work ;;
  rev-parse) echo aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa ;;
  *) exit 99 ;;
esac
""")
        git.chmod(0o755)
        env = dict(HOME=str(home), PATH=f"{self.home}:/usr/bin:/bin",
                   RELEASE_REMOTE="/local", RELEASE_STAND_IN="http://127.0.0.1:1")
        result = subprocess.run([release, "--dry-run", "0.2.3", notes],
                                capture_output=True, text=True, env=env)
        self.assertEqual(result.returncode, 1)
        self.assertIn("says FAIL", result.stderr)

    def test_every_group_counts_even_beyond_the_display_limit(self):
        self.xml("jvm-on", err="".join(f'Exception in thread "other{i}" java.lang.Error: failed\n'
                                        for i in range(70)))
        notes = self.final()
        self.assertIn("uncaught.omitted=6", notes)
        self.assertIn("uncaught.count=70", notes)
        self.assertEqual(70, (self.run_dir / "failed.txt").read_text().count("jvm-on\t"))

    def test_successful_budget_rerun_cannot_hide_the_first_attempt(self):
        steps = self.run_dir / "steps.tsv"
        steps.write_text(steps.read_text().replace("jvm-on\t0", "jvm-on\t1"))
        self.xml("jvm-on", err=HEADER, failure=True)
        (self.run_dir / "jvm-on.log").write_text("There were failing tests")
        self.step("jvm-on.alone.NeverWaitsTest")
        self.xml("jvm-on.alone.NeverWaitsTest")
        self.assertIn("uncaught.count=1", self.final())
        self.assertIn("passed alone", self.receipt.read_text())
        self.assertIn("ordinary failure", (self.run_dir / "failed.txt").read_text())

    def test_supervisor_term_publishes_both_notes_and_reaps_the_observer(self):
        self.verdict()
        for path in (self.sibling, self.run_dir / "uncaught.txt", self.run_dir / "uncaught.tsv"):
            path.unlink()
        before = self.original()
        files = set(self.home.rglob("*"))
        read, write = os.pipe()
        self.addCleanup(os.close, read)
        self.observer.write_text(f"""import os, signal, time
def stop(*args):
    os.write({write}, b"T")
    raise SystemExit(0)
signal.signal(signal.SIGTERM, stop)
os.write({write}, b"R")
time.sleep(300)
""")
        with subprocess.Popen(["bash", self.supervisor, self.run_dir, self.receipt],
                              pass_fds=(write,), stderr=subprocess.PIPE) as supervisor:
            os.close(write)
            ready, _, _ = select.select([read], [], [], 5)
            supervisor.terminate()
            _, err = supervisor.communicate(timeout=10)
            self.assertEqual(supervisor.returncode, 143, err)
            self.assertTrue(ready)
            self.assertEqual(os.read(read, 2), b"RT")
        self.assertEqual(before, self.original())
        self.assertEqual(set(self.home.rglob("*")) - files, {self.sibling, self.run_dir / "uncaught.txt"})
        self.assertIn("WARNING incomplete", (self.run_dir / "uncaught.txt").read_text())
        note = self.sibling.read_text().splitlines()
        self.assertIn("uncaught.receipt_sha256=" + hashlib.sha256(before[self.receipt]).hexdigest(), note)
        self.assertIn("uncaught.incomplete=observation", note)
        self.assertIn("uncaught.observer_exit=143", note)

    def test_oversized_warnings_and_fields_with_valid_digests_are_rejected(self):
        for large in ("warnings", "fields"):
            with self.subTest(large=large):
                self.observer.write_text(f"""import hashlib, pathlib, sys
scratch = pathlib.Path(sys.argv[2])
with (scratch / "ready").open("xb") as manifest:
    for name in ("index", "warnings", "fields"):
        data = b"uncaught.policy=warn\\nuncaught.count=0\\n" if name == "fields" else b""
        if name == {large!r}:
            data += b"uncaught.padding=" if name == "fields" else b""
            data = data.ljust(65537, b"x")
        with (scratch / name).open("xb") as f:
            f.write(data)
        manifest.write((hashlib.sha256(data).hexdigest() + "  " + name + "\\n").encode())
""")
                self.verdict(incomplete="observation")
                self.assertEqual(self.fields["uncaught.observer_exit"], "0")

    def test_observer_failure_keeps_only_its_numeric_exit(self):
        for code, status in (("raise SystemExit(7)", "7"),
                             ("import signal; signal.raise_signal(signal.SIGKILL)", "137")):
            with self.subTest(status=status):
                self.observer.write_text("print('opaque-marker')\n" + code)
                self.verdict(incomplete="observation")
                self.assertEqual(self.fields["uncaught.observer_exit"], status)
                self.assertNotIn("opaque-marker", self.sibling.read_text() + (self.run_dir / "uncaught.txt").read_text())

    def test_case_and_suite_streams_keep_both_attempts_and_omit_messages(self):
        self.xml("named-off", err=HEADER + "\n" + HEADER, output=HEAP)
        self.xml("jvm-on", err=HEADER)
        self.verdict(f"named-off {SUITE} {INTERRUPT} x2", f"named-off {CASE} {OOM} x1", f"jvm-on {SUITE} {INTERRUPT} x1")
        self.assertEqual(self.output.splitlines()[0], "GATE PASSED  round gate, switch on, aaaaaaaaaaaa (?, slice ?)")
        self.assertEqual(self.fields["uncaught.count"], "4")
        self.assertNotIn("Java heap space", str(self.fields))
        self.assertEqual((self.run_dir / "failed.txt").read_text(), "")

    def test_non_headers_expected_exceptions_and_causes(self):
        self.xml("named-off", err="\n".join([
            "caught: " + HEADER, '"' + HEADER + '"', "Caused by: java.lang.OutOfMemoryError",
            "  at sample.call(Source:1)", "Suppressed: kotlinx.coroutines.internal.DiagnosticCoroutineContextException",
            "java.lang.Throwable", "  at sample.CloseGuard.open(Source:1)", "java.lang.StackOverflowError",
            "expected an ANR", "FATAL is an example", "expected thread 'x' panicked at file", "java.lang.OutOfMemoryError",
        ]))
        self.verdict()
        self.assertEqual(self.fields["uncaught.count"], "0")
        self.assertNotIn("WARNING", self.output)

    def test_runtime_headers_vm_stack_and_interleaved_workers(self):
        self.xml("named-off", err="\n".join([
            HEADER, HEAP, "Caused by: java.lang.OutOfMemoryError", "  at sample.call(Source:1)",
            "StackOverflowError", "  at sample.call(Source:1)", "E/AndroidRuntime: FATAL EXCEPTION: main",
            "ActivityManager: ANR in sample.app", "Uncaught exception in coroutine worker",
            "kotlinx.coroutines.CoroutinesInternalError: Fatal exception in coroutines machinery",
            "Exception: java.lang.OutOfMemoryError thrown from the UncaughtExceptionHandler in thread main",
        ]))
        self.verdict(*(f"named-off {SUITE} {label}" for label in [
            INTERRUPT + " x1", OOM + " x1", "java.lang.StackOverflowError - x1", "RuntimeFatal - x1",
            "ANR - x1", "CoroutineFailure - x2", "UncaughtHandlerFailure - x1"]))
        self.assertEqual(self.fields["uncaught.count"], "8")

    def test_split_and_terminated_and_truncated(self):
        (self.run_dir / "jvm-on.log").write_text(
            'Exception in thread "GatedServer" \njava.lang.InterruptedException\n  at test.call(Source:1)\n'
            'Terminating due to java.lang.OutOfMemoryError: Java heap space\nException in thread "GatedServer"')
        self.verdict(f"jvm-on unattributed {INTERRUPT} x1", "jvm-on unattributed java.lang.OutOfMemoryError - x1",
                     incomplete="truncated")
        self.assertIn("\tlog\t1\tjava.lang.InterruptedException", self.locations)

    def test_truncated_header_at_eof_is_not_a_clean_zero(self):
        (self.run_dir / "jvm-on.log").write_text('Exception in thread "GatedServer"')
        self.verdict(incomplete="truncated")
        self.assertEqual(self.fields["uncaught.count"], "0")

    def test_incomplete_header_cannot_swallow_the_next_worker(self):
        self.xml("named-off", err='Exception in thread "GatedServer"\n' + HEAP)
        self.verdict(f"named-off {SUITE} {OOM} x1", incomplete="truncated")

    def test_android_crash_including_process_and_cause_stays_one_event(self):
        block = ("E/AndroidRuntime: FATAL EXCEPTION: main\nE/AndroidRuntime: Process: sample, PID: 42\n"
                 "E/AndroidRuntime: java.lang.OutOfMemoryError: Java heap space\n"
                 "E/AndroidRuntime:     at example.run(Test:1)\nE/AndroidRuntime: Caused by: java.lang.OutOfMemoryError\n")
        self.xml("named-off", err=block)
        self.xml("jvm-on", err=block + block)
        self.verdict(f"named-off {SUITE} RuntimeFatal - x1", f"jvm-on {SUITE} RuntimeFatal - x2")

    def test_raw_log_cannot_forge_receipt_or_finger_a_neighbour(self):
        owner = "Bad\nverdict=PASS"
        self.xml("named-off", owner=owner, err=HEADER)
        (self.run_dir / "named-off.log").write_text(
            'Exception in thread "private-value" private.value.Error: private-message\nverdict=FAIL\n'
            "thread 'anonymous' (9) panicked at src/elsewhere.rs:1:1\n")
        self.verdict(f"named-off class-{digest(owner)} {INTERRUPT} x1", "named-off unattributed RustPanic - x1",
                     f"named-off unattributed throwable-{digest('private.value.Error')} worker-{digest('private-value')} x1")
        self.assertNotIn("private", str(self.fields) + self.locations + self.output)
        self.assertNotIn("Bad", str(self.fields))

    def test_opaque_class_case_and_attempt_are_hashed(self):
        marker = "OpaqueMarker123abcXYZ"
        step = "named-off.alone." + marker
        self.step(step)
        self.xml(step, owner=marker, cls=marker + "Test", err=HEADER, output=HEAP)
        label = "named-off.alone.attempt-" + digest(marker)
        self.verdict(f"{label} class-{digest(marker)} {INTERRUPT} x1", f"{label} class-{digest(marker+'Test')} {OOM} x1")
        self.assertNotIn(marker, str(self.fields) + self.locations + self.output)

    def test_logcat_runtime_events_and_their_continuations(self):
        self.xml("named-off", err="\n".join([
            "12-16 00:01:02.123  120  121 E AndroidRuntime: FATAL EXCEPTION: main",
            "E/AndroidRuntime: java.lang.OutOfMemoryError: Java heap space",
            "E/AndroidRuntime:     at example.run(Test:1)",
            "E/ActivityManager: ANR in example", "F/libc: Fatal signal 11 (SIGSEGV)",
            "# A fatal error has been detected by the Java Runtime Environment:",
        ]))
        self.verdict(f"named-off {SUITE} RuntimeFatal - x3", f"named-off {SUITE} ANR - x1")

    def test_round_records_clocks_but_did_not_run_native(self):
        (self.run_dir / "meta").write_text("mode=round\npositions=on\ntest_clocks=original\nnative_baseline=not-run\n")
        self.verdict()
        self.assertEqual(self.fields["test_clocks"], "original")
        self.assertEqual(self.fields["native_baseline"], "not-run")

    def test_full_receipt_settings_are_descriptive_and_covered_by_the_digest(self):
        self.step("native", log="test result: ok. 1 passed; 0 failed; 0 ignored\n")
        self.step("lint-debug-on")
        self.receipt = self.receipts / ("a" * 40 + ".on.full")
        for clocks, baseline in [("fast", "0"), ("fast", "1"), ("original", "0"), ("original", "1"),
                                 (None, None), ("unexpected", "not-run")]:
            with self.subTest(clocks=clocks, baseline=baseline):
                meta = "mode=full\npositions=on\n"
                if clocks is not None:
                    meta += f"test_clocks={clocks}\nnative_baseline={baseline}\n"
                (self.run_dir / "meta").write_text(meta)
                self.verdict()
                self.assertEqual(self.fields["position.on"], "PASS")
                if clocks in (None, "unexpected"):
                    self.assertEqual(self.fields["test_clocks"], "unknown")
                    self.assertEqual(self.fields["native_baseline"], "unknown")
                else:
                    self.assertEqual(self.fields["test_clocks"], clocks)
                    self.assertEqual(self.fields["native_baseline"], baseline)

    def test_native_raw_panic_does_not_change_a_single_position_receipt(self):
        (self.run_dir / "meta").write_text("mode=full\npositions=on\n")
        (self.run_dir / "steps.tsv").write_text("pin-check\t0\t1\n")
        (self.run_dir / "named-off.log").unlink()
        (self.run_dir / "named-off" / "TEST-one.xml").unlink()
        (self.run_dir / "named-off").rmdir()
        self.step("native", log="thread 'detached' panicked at src/a.rs:1:2\n"
                  "test result: ok. 1 passed; 0 failed; 0 ignored\n")
        self.step("jvm-on")
        self.step("lint-debug-on")
        self.receipt = self.receipts / ("a" * 40 + ".on.full")
        self.verdict("native unattributed RustPanic - x1")
        self.assertEqual(self.fields["position.on"], "PASS")
        self.assertNotIn("position.off", self.fields)

    def test_partial_log_is_visible_without_claiming_the_probe_passed(self):
        (self.run_dir / "jvm-on.alone.NeverWaitsTest.log").write_text(
            "nexus-core: panicked at src/lib.rs:951:62\n" + HEAP)
        self.verdict(f"jvm-on.alone.NeverWaitsTest unattributed {OOM} x1", incomplete="unfinished")
        self.assertEqual(self.fields["uncaught.unverified_probes"], "1")

    def witnesses(self, name="named-off", skipped=False):
        suite = ET.Element("testsuite")
        for cls, method in WITNESSES:
            case = ET.SubElement(suite, "testcase", name=method, classname=cls)
            if skipped:
                ET.SubElement(case, "skipped")
        ET.ElementTree(suite).write(self.run_dir / name / "TEST-probes.xml")

    def test_blank_line_above_each_probe_keeps_both_recognised(self):
        self.witnesses()
        for name, source in SOURCES.items():
            (self.bin / name).write_text("\n" + source)
        (self.run_dir / "named-off.log").write_text(
            "nexus-core: panicked at src/lib.rs:952:62\nnexus-core: panicked at src/requests.rs:258:24\n")
        self.verdict(probes=2)

    def test_real_panics_at_both_former_positions_survive_before_the_probes(self):
        self.witnesses()
        for name, source in SOURCES.items():
            lines = source.splitlines(keepends=True)
            column = lines[-2].index("panic!")
            lines.insert(-2, " " * column + 'panic!("unexpected");\n')
            (self.bin / name).write_text("".join(lines))
        (self.run_dir / "named-off.log").write_text(HOOKS +
            "nexus-core: panicked at src/lib.rs:952:62\nnexus-core: panicked at src/requests.rs:258:24\n")
        self.verdict("named-off unattributed RustPanic - x2", probes=2)
        self.assertEqual([row.split("\t")[4] for row in self.locations.splitlines()[1:]], ["1", "2"])

    def test_missing_source_and_lookalike_in_another_function_cannot_hide_a_panic(self):
        self.witnesses()
        (self.bin / "lib.rs").unlink()
        (self.bin / "requests.rs").write_text(SOURCES["requests.rs"].replace("wireProbe", "other"))
        (self.run_dir / "named-off.log").write_text(HOOKS)
        self.verdict("named-off unattributed RustPanic - x2", probes=0, incomplete="probe")

    def test_only_one_exact_hook_per_passing_probe_in_its_own_attempt(self):
        self.witnesses()
        self.witnesses("jvm-on", skipped=True)
        (self.run_dir / "named-off.log").write_text(HOOKS + HOOKS + "nexus-core: panicked at src/lib.rs:952:62\n")
        (self.run_dir / "jvm-on.log").write_text(HOOKS)
        self.verdict("named-off unattributed RustPanic - x3", "jvm-on unattributed RustPanic - x2", probes=2)

        surviving = [(r[0], r[4]) for r in (line.split("\t") for line in self.locations.splitlines()[1:])]
        self.assertEqual(sorted(surviving), [("jvm-on", "1"), ("jvm-on", "2"), ("named-off", "3"),
                                             ("named-off", "4"), ("named-off", "5")])

    def test_each_witness_matches_its_own_site_only(self):
        for step, (cls, method) in zip(("named-off", "jvm-on"), WITNESSES):
            suite = ET.Element("testsuite")
            ET.SubElement(suite, "testcase", name=method, classname=cls)
            ET.ElementTree(suite).write(self.run_dir / step / "TEST-probes.xml")
            (self.run_dir / (step + ".log")).write_text(HOOKS)
        self.verdict("named-off unattributed RustPanic - x1", "jvm-on unattributed RustPanic - x1", probes=2)
        surviving = [(r[0], r[4]) for r in (line.split("\t") for line in self.locations.splitlines()[1:])]
        self.assertEqual(sorted(surviving), [("jvm-on", "1"), ("named-off", "2")])

    def test_successful_budget_rerun_preserves_original_warning(self):
        (self.run_dir / "steps.tsv").write_text("pin-check\t0\t1\njvm-on\t0\t1\n")
        self.step("named-off", 1, "There were failing tests")
        self.xml("named-off", CASE, err=HEAP, failure=True)
        self.step("named-off.alone.NeverWaitsTest")
        (self.run_dir / "named-off.alone.NeverWaitsTest.peak").write_text("1024\n")
        self.xml("named-off.alone.NeverWaitsTest", err=HEADER)
        self.verdict(f"named-off {CASE} {OOM} x1", f"named-off.alone.NeverWaitsTest {SUITE} {INTERRUPT} x1")
        self.assertIn("passed alone", self.output)

    def test_invalid_and_missing_coverage(self):
        self.xml("named-off", err=HEAP)
        (self.run_dir / "changed").write_text("tree changed")
        (self.run_dir / "jvm-on.log").unlink()
        self.verdict(f"named-off {SUITE} {OOM} x1", expected=1, incomplete="missing")
        self.assertEqual(self.fields["verdict"], "INVALID")

    def test_no_turn_or_refusal_still_writes_no_receipt(self):
        self.verdict(expected=75, turn=75)
        (self.run_dir / "refused").write_text("tree changed")
        self.verdict(expected=2)

    def test_non_utf8_filename_preserves_pass(self):
        self.xml("named-off", output="ordinary output")
        path = self.run_dir / "named-off" / "TEST-one.xml"
        path.rename(path.with_name(os.fsdecode(b"TEST-\xff.xml")))
        self.verdict(incomplete="filename")

    def test_extra_unknown_encoding_is_observation_only(self):
        step = "jvm-on.alone.NeverWaitsTest"
        (self.run_dir / (step + ".log")).touch()
        (self.run_dir / step).mkdir()
        (self.run_dir / step / "TEST-two.xml").write_text('<?xml version="1.0" encoding="unknown"?>\n<testsuite/>')
        self.verdict(incomplete="observation")

    def test_extra_directory_named_like_xml_is_observation_only(self):
        step = self.run_dir / "jvm-on.alone.NeverWaitsTest"
        (step / "TEST-two.xml").mkdir(parents=True)
        self.verdict(incomplete="observation")

    def test_deciding_xml_keeps_its_original_error(self):
        (self.run_dir / "named-off" / "TEST-two.xml").mkdir()
        result = self.decide()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(b"IsADirectoryError", result.stderr)
        self.assertFalse(self.receipt.exists())

    def test_unrecorded_xml_fifo_and_device(self):
        step = self.run_dir / "jvm-on.alone.NeverWaitsTest"
        step.mkdir()
        file = step / "TEST-other.xml"
        os.mkfifo(file)
        self.verdict(incomplete="observation")
        file.unlink()
        file.symlink_to("/dev/zero")
        self.verdict(incomplete="observation")

    def test_oversized_unrecorded_log_is_refused(self):
        with (self.run_dir / "jvm-on.alone.NeverWaitsTest.log").open("xb") as log:
            log.truncate((64 << 20) + 1)
        self.verdict(incomplete="observation")

    def test_links_cannot_change_any_published_file(self):
        self.xml("jvm-on", err=HEADER)
        for name in ["failed.txt", "verdict.txt", "exit"]:
            with self.subTest(name=name):
                link = self.run_dir / "uncaught.tsv.new"
                link.symlink_to(name)
                self.verdict(f"jvm-on {SUITE} {INTERRUPT} x1")
                self.assertTrue(link.is_symlink())
                link.unlink()

    def test_publication_replaces_links_without_following_them(self):
        self.xml("jvm-on", err=HEADER)
        self.assertEqual(self.decide().returncode, 0)
        links = [self.run_dir / "uncaught.tsv", self.run_dir / "uncaught.txt", Path(str(self.receipt) + ".uncaught")]
        for link, target in zip(links, [self.run_dir / "failed.txt", self.run_dir / "verdict.txt", self.receipt]):
            link.symlink_to(target)
        self.observe()
        self.assertTrue(all(not link.is_symlink() for link in links))
        self.assertIn("WARNING UNCAUGHT", self.output)

    def test_old_receipt_is_never_paired_with_another_run(self):
        self.assertEqual(self.decide().returncode, 0)
        self.receipt.write_text(self.receipt.read_text().replace("run=", "run=previous/"))
        before = self.original()
        subprocess.run(["bash", self.supervisor, self.run_dir, self.receipt], timeout=10, check=True)
        self.assertEqual(before, self.original())
        self.assertFalse(Path(str(self.receipt) + ".uncaught").exists())
        self.assertFalse((self.run_dir / "uncaught.txt").exists())

    def test_package_shaped_imitation_and_nested_class_are_hashed(self):
        marker = "OpaqueMarker123abcXYZ"
        owner = "org.medianexus.music." + marker + "Test"
        cls = owner + "$" + marker
        self.xml("jvm-on", owner=owner, cls=cls, err=HEADER, output=HEAP)
        self.verdict(f"jvm-on class-{digest(owner)} {INTERRUPT} x1", f"jvm-on class-{digest(cls)} {OOM} x1")
        self.assertNotIn(marker, str(self.fields) + self.locations + self.output)

    def test_xml_encoded_cr_and_unterminated_tail(self):
        (self.run_dir / "jvm-on" / "TEST-one.xml").write_text(
            f'<testsuite name="{SUITE}"><testcase name="one"/><system-out>before&#13;{HEADER}&#13;{HEADER}</system-out></testsuite>')
        self.verdict(f"jvm-on {SUITE} {INTERRUPT} x2")
        self.assertEqual([line.split("\t")[4] for line in self.locations.splitlines()[1:]], ["2", "3"])

    def test_xml_crlf_split_between_parser_calls(self):
        start = f'<testsuite name="{SUITE}"><testcase name="one"/><system-out>'
        before = start.ljust(16384 - len("&#13;"), "x") + "&#13;"
        (self.run_dir / "jvm-on" / "TEST-one.xml").write_text(
            before + f"&#10;{HEADER}&#13;&#10;{HEADER}</system-out></testsuite>")
        self.verdict(f"jvm-on {SUITE} {INTERRUPT} x2")
        self.assertEqual([line.split("\t")[4] for line in self.locations.splitlines()[1:]], ["2", "3"])

    def test_raw_splitlines_including_crlf_across_chunks(self):
        boundaries = ["\r\n", "\n", "\r", "\v", "\f", "\x1c", "\x1d", "\x1e", "\x85", "\u2028", "\u2029"]
        (self.run_dir / "jvm-on.log").write_bytes(("x" * 16383 + "".join(b + HEADER for b in boundaries)).encode())
        self.verdict(f"jvm-on unattributed {INTERRUPT} x11")
        self.assertEqual([int(line.split("\t")[4]) for line in self.locations.splitlines()[1:]], list(range(2, 13)))

    def test_two_headers_per_line_keep_the_rows_and_mark_interleaving(self):
        self.xml("jvm-on", err=(
            'Exception in thread "GatedServer" Exception in thread "ExoPlayer:DownloadManager" '
            'java.lang.IllegalStateException: closed\n'
            'Exception in thread "Nexus:FetchAhead" java.lang.InterruptedException '
            'Exception in thread "GatedServer" java.lang.RuntimeException'))
        self.verdict(f"jvm-on {SUITE} throwable-{digest('Exception')} GatedServer x1",
                     f"jvm-on {SUITE} java.lang.InterruptedException Nexus:FetchAhead x1",
                     incomplete="interleaved")
        self.assertEqual(self.fields["uncaught.count"], "2")

    def test_interleaved_split_header_at_eof(self):
        self.xml("jvm-on", err='Exception in thread "one"Exception in thread "two"')
        self.verdict(incomplete="interleaved")

    def test_bad_utf8_preserves_both_sides_of_the_damage_and_other_steps(self):
        self.xml("named-off", err=HEAP)
        log = self.run_dir / "jvm-on.log"
        log.write_bytes((HEADER + "\n").encode() + b"\xff\xfe\n" + HEADER.encode())
        self.verdict(f"named-off {SUITE} {OOM} x1", f"jvm-on unattributed {INTERRUPT} x2", incomplete="utf8")
        rows = [row.split("\t") for row in self.locations.splitlines()[1:]]
        self.assertEqual([r[4] for r in rows if r[0] == "jvm-on"], ["1", "3"])
        log.write_text("\ufffd\n" + HEADER)
        self.verdict(f"named-off {SUITE} {OOM} x1", f"jvm-on unattributed {INTERRUPT} x1")

    def test_long_lines_skip_only_the_affected_line_and_keep_positions(self):
        large = "é" * 200000
        exact = HEADER.ljust(65536)
        self.xml("jvm-on", err=exact + "\n" + large + "\n" + HEADER + "\n" + large)
        (self.run_dir / "named-off.log").write_text(exact + "\r\n" + large + "\r\n" + HEADER)
        self.verdict(f"jvm-on {SUITE} {INTERRUPT} x2", f"named-off unattributed {INTERRUPT} x2",
                     incomplete="long line")
        rows = [row.split("\t") for row in self.locations.splitlines()[1:]]
        self.assertEqual(sorted((r[0], r[4]) for r in rows),
                         [("jvm-on", "1"), ("jvm-on", "3"), ("named-off", "1"), ("named-off", "3")])

    def test_parent_handles_timeout_even_if_the_observer_ignores_term(self):
        self.observer.write_text("import signal, time\nsignal.signal(signal.SIGTERM, signal.SIG_IGN)\ntime.sleep(300)\n")
        started = time.monotonic()
        self.verdict(incomplete="observation")
        self.assertGreaterEqual(time.monotonic() - started, 60)

    def test_attach_prints_the_original_then_the_warning_and_preserves_status(self):
        # Exercise just the display function against a finished synthetic run.
        source = SCRIPT.with_name("gate").read_text()
        attach = source[source.index("attach() {"):].split("\n}", 1)[0] + '\n}\nattach "$1"'
        (self.run_dir / "started").touch()
        self.xml("jvm-on", err=HEADER)
        for status in (0, 1):
            if status:
                (self.run_dir / "changed").write_text("tree changed")
            self.verdict(f"jvm-on {SUITE} {INTERRUPT} x1", expected=status)
            result = subprocess.run(["bash", "-c", attach, "fixture", self.run_dir],
                                    capture_output=True, timeout=10)
            self.assertEqual(result.returncode, status)
            self.assertEqual(result.stdout, self.output.encode())

    def test_parent_handles_kill_abnormal_exit_and_missing_observer(self):
        for code in ("import os, signal; signal.raise_signal(signal.SIGKILL)", "raise SystemExit(7)",
                     "raise GeneratorExit", "raise MemoryError", "raise RecursionError", None):
            with self.subTest(code=code):
                if code:
                    self.observer.write_text(code)
                else:
                    self.observer.unlink()
                self.verdict(incomplete="observation")

    def test_even_a_complete_result_with_one_megabyte_of_noise_is_rejected(self):
        with self.observer.open("a") as f:
            f.write("\nprint('x' * 1048576)\n")
        self.verdict(incomplete="observation")
        self.assertNotIn("x" * 80, self.output)

    def test_index_publication_failure(self):
        (self.run_dir / "uncaught.tsv").mkdir()
        self.verdict(incomplete="observation")

    def test_side_publication_failure(self):
        self.assertEqual(self.decide().returncode, 0)
        before = self.original()
        Path(str(self.receipt) + ".uncaught").mkdir()
        subprocess.run(["bash", str(self.supervisor), self.run_dir, self.receipt], capture_output=True, timeout=10)
        self.assertEqual(before, self.original())
        self.assertIn("WARNING incomplete", (self.run_dir / "uncaught.txt").read_text())

    def many_workers(self):
        with (self.run_dir / "jvm-on.log").open("w") as f:
            for n in range(500):
                f.write(f'Exception in thread "worker{n}" java.lang.InterruptedException\n')

    def test_500_workers_are_spooled_and_numbered_groups_bounded(self):
        self.many_workers()
        labels = sorted(f"jvm-on unattributed java.lang.InterruptedException worker-{digest('worker'+str(i))} x1"
                        for i in range(500))
        self.verdict(*labels[:64], omitted=436)
        self.assertEqual(self.fields["uncaught.count"], "500")
        self.assertIn("436 more groups", self.output)

    def test_original_process_memory_at_the_review_limits(self):
        for mib, size in ((42, 9_500_000), (56, 17_100_000), (56, 18_500_000)):
            with self.subTest(mib=mib, size=size):
                with (self.run_dir / "jvm-on.log").open("wb") as f:
                    block = b"ordinary log words\n" * 1000
                    for _ in range(size // len(block)):
                        f.write(block)
                    f.write(block[:size % len(block)])
                result = self.decide(limit=mib << 20)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.observe("as=" + str(mib << 20))
                self.assertIn("uncaught.count=0", self.sibling.read_text())
                self.assertIn("verdict=PASS", self.receipt.read_text())

    def test_4_kib_and_500_workers(self):
        self.many_workers()
        self.assertEqual(self.decide(file_limit=4096).returncode, 0)
        self.observe("fsize=4096")
        self.assertIn("WARNING incomplete", self.output)
        self.assertIn("uncaught.incomplete=observation", self.sibling.read_text())

    def test_nearly_full_verdict_stays_whole(self):
        with (self.run_dir / "meta").open("a") as f:
            f.write("branch=" + "a" * 2950 + "\n")
        (self.run_dir / "jvm-on.log").write_text("".join(
            f'Exception in thread "worker{i}" java.lang.InterruptedException\n' for i in range(8)))
        self.assertEqual(self.decide(file_limit=4096).returncode, 0)
        self.observe("fsize=4096")
        self.assertEqual(self.output.count("WARNING UNCAUGHT"), 8)
        self.assertGreater(len(self.output), 4096)

    def test_short_final_warning_gets_the_parent_note(self):
        # Deliberately ignore a real partial write. Even with a zero exit,
        # the parent must catch the short final warning via the manifest.
        self.xml("jvm-on", err=HEADER)
        source = self.observer.read_text()
        write = 'output.write("\\n".join(lines) + "\\n")'
        self.assertEqual(source.count(write), 1)
        self.observer.write_text(source.replace(write, """if name == "warnings":
                    data = b"x" * 5000
                    output.digest.update(data)
                    assert os.write(f.fileno(), data) == 4096
                else:
                    """ + write) + """
with open(os.path.join(sys.argv[1], "returned"), "x"):
    pass
""")
        self.assertEqual(self.decide().returncode, 0)
        self.observe("fsize=4096")
        self.assertTrue((self.run_dir / "returned").exists())
        self.assertIn("WARNING incomplete", self.output)
        self.assertIn("uncaught.incomplete=observation", self.sibling.read_text())


if __name__ == "__main__":
    unittest.main()
