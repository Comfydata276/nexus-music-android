#!/usr/bin/env python3
"""scripts/release-beta, when its build fails: its exit status says so, and nothing is published.
python3 scripts/test_release_beta_fails.py

The script itself, whole, on a small repository of the test's own with a local remote, and with a
stand-in for the build, for the releases (`curl`) and for the turn on the machine. Nothing is asked
of GitHub, and no Gradle is started.
"""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
VERSION = "0.9.999"


class ABuildThatFails(unittest.TestCase):
    def setUp(self):
        self.home = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.home)
        self.bin = self.home / "bin"
        self.bin.mkdir()
        self.put(self.bin / "curl", "echo '[]'")
        self.put(self.bin / "gh", "echo gh was asked >&2; exit 99")
        self.reference = self.home / "reference.apk"
        self.reference.write_text("a build")
        self.notes = self.home / "notes.md"
        self.notes.write_text("Notes")
        self.env = dict(HOME=str(self.home), PATH=f"{self.bin}:/usr/bin:/bin", RELEASE_STAND_IN="http://127.0.0.1:1",
                        RELEASE_REMOTE=str(self.home / "remote.git"), RELEASE_SIGNER_REFERENCE=str(self.reference),
                        GIT_AUTHOR_NAME="Test", GIT_AUTHOR_EMAIL="test@example.org", GIT_COMMITTER_NAME="Test",
                        GIT_COMMITTER_EMAIL="test@example.org", GIT_CONFIG_NOSYSTEM="1")

    def put(self, path, does):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("#!/usr/bin/env bash\n" + does + "\n")
        path.chmod(0o755)

    def git(self, *args, cwd=None):
        return subprocess.run(["git", *args], cwd=cwd or self.repo, env=self.env, check=True, capture_output=True, text=True).stdout

    def release(self, build, *options, turn='"$@"'):
        """The script on a commit whose build (`scripts/dx`) does `build`, in a turn that does `turn`."""
        self.repo = self.home / "repo"
        shutil.copytree(HERE, self.repo / "scripts", ignore=shutil.ignore_patterns("__pycache__"))
        self.put(self.repo / "scripts/dx", build)
        (self.repo / ".gitignore").write_text("/build\n")
        self.git("init", "-q", "-b", "work")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "one")
        self.git("init", "-q", "--bare", self.env["RELEASE_REMOTE"], cwd=self.home)
        self.git("push", "-q", self.env["RELEASE_REMOTE"], "work")
        self.put(self.home / ".cache/nexus-music-android/bin/build-turn", turn)
        r = subprocess.run([str(self.repo / "scripts/release-beta"), *options, VERSION, str(self.notes)],
                           env=self.env, capture_output=True, text=True, timeout=60)
        self.assertEqual("", self.git("ls-remote", self.env["RELEASE_REMOTE"], "refs/tags/*"), "no tag was made")
        self.assertNotIn("gh was asked", r.stderr)
        return r

    def failed(self, r, words):
        self.assertNotEqual(0, r.returncode, r.stdout + r.stderr)
        self.assertIn(words, r.stderr)
        self.assertIn("published", r.stderr.splitlines()[-1], "what became of it is the last thing said")
        self.assertNotIn("Published", r.stdout)

    def test_the_build(self):
        # (As on 25 Dec 2026: Gradle's daemon stopped, and Gradle ended with 1.)
        self.failed(self.release('case "$*" in *assembleRelease*) echo "FAILURE: Build failed" >&2; exit 1 ;; esac'), "The build, its tests or lint failed")

    def test_the_build_with_linking_on(self):
        self.failed(self.release('case "$*" in *assembleRelease*) exit 1 ;; esac', "--one-host"), "The build, its tests or lint failed")

    def test_the_debug_tests_before_it(self):
        self.failed(self.release('case "$*" in *testDebugUnitTest*) exit 1 ;; esac', "--one-host"), "The debug tests failed")

    def test_a_build_that_is_killed(self):
        self.failed(self.release('kill -KILL $$'), "The build, its tests or lint failed")

    def test_no_turn_on_the_machine(self):
        self.failed(self.release("exit 0", turn="exit 75"), "No build turn was had")

    def test_a_build_that_ends_well_and_leaves_nothing(self):
        self.failed(self.release("exit 0"), "left no BuildConfig")


if __name__ == "__main__":
    unittest.main()
