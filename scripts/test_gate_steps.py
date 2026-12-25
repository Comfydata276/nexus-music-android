#!/usr/bin/env python3
"""What scripts/gate asks of Gradle and cargo, step by step.
python3 scripts/test_gate_steps.py

The gate's own step stage, on a small repository of the test's own, with a stand-in for scripts/dx
that only writes down what it is given. No Gradle, no container, no turn on the machine.
"""
import os
import shutil
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
LINT_HEAP = ["-Dorg.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8", "-Pkotlin.daemon.jvmargs=-Xmx2g"]


class Steps(unittest.TestCase):
    def asked(self, mode="full", positions="off+on", classes=""):
        """Each step's name and the arguments it gave to Gradle or cargo."""
        home = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, home)
        repo, run, asked = home / "repo", home / "run", home / "asked"
        shutil.copytree(HERE, repo / "scripts", ignore=shutil.ignore_patterns("__pycache__"))
        for path, does in (("scripts/dx", f"printf '%s\\t' \"$@\" >> {asked}; echo >> {asked}"), ("native/pin-check", "exit 0")):
            (repo / path).parent.mkdir(exist_ok=True)
            (repo / path).write_text(f"#!/usr/bin/env bash\n{does}\n")
            (repo / path).chmod(0o755)
        (repo / ".gitignore").write_text("/build\n/app/build\n")
        env = dict(HOME=str(home), PATH="/usr/bin:/bin", GIT_AUTHOR_NAME="Test", GIT_AUTHOR_EMAIL="test@example.org",
                   GIT_COMMITTER_NAME="Test", GIT_COMMITTER_EMAIL="test@example.org", GIT_CONFIG_NOSYSTEM="1", NEXUS_SLICE="test",
                   NEXUS_GATE_STAGE="turn", NEXUS_GATE_RUN=str(run), GATE_MODE=mode, GATE_POSITIONS=positions, GATE_CLASSES=classes)
        for args in (["init", "-q"], ["add", "-A"], ["commit", "-q", "-m", "one"]):
            subprocess.run(["git", *args], cwd=repo, env=env, check=True)
        (home / ".cache/nexus-music-android").mkdir(parents=True)
        run.mkdir()
        (run / "commit").write_text(subprocess.run(["git", "rev-parse", "HEAD"], cwd=repo, env=env, check=True, capture_output=True, text=True).stdout)
        (run / "asked").write_text(str(int(time.time())))
        r = subprocess.run(["bash", str(repo / "scripts/gate")], cwd=repo, env=env, capture_output=True, text=True, timeout=60)
        self.assertEqual(0, r.returncode, r.stdout + r.stderr)
        self.assertFalse((run / "refused").exists(), "the stage ran")
        # (bash -c <what> <step> <command...>)
        lines = [line.rstrip("\t").split("\t") for line in asked.read_text().splitlines()]
        return {line[3]: line[4:] for line in lines}

    def test_lint_has_a_larger_heap_and_no_other_step_has(self):
        steps = self.asked()
        self.assertEqual({"native", "jvm-off", "jvm-on", "lint-debug-off", "lint-debug-on"}, set(steps))
        for name, args in steps.items():
            with self.subTest(step=name):
                lint = name.startswith("lint-debug-")
                self.assertEqual(lint, ":app:lintDebug" in args)
                self.assertEqual(LINT_HEAP if lint else [], [arg for arg in args if "jvmargs" in arg])

    def test_only_the_position_on_has_linking_on(self):
        for name, args in self.asked().items():
            self.assertEqual(name.endswith("-on"), "-PnexusOneHost=true" in args, name)

    def test_a_round_has_no_larger_heap(self):
        steps = self.asked("round", "on", "NeverWaitsTest")
        self.assertEqual({"named-off", "jvm-on"}, set(steps))
        self.assertFalse([arg for args in steps.values() for arg in args if "jvmargs" in arg])


if __name__ == "__main__":
    unittest.main()
