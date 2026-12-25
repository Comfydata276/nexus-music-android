#!/usr/bin/env python3
"""scripts/release-beta's build: its steps, and when one fails its exit status says so and nothing is published.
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
LINT_HEAP = ["-Dorg.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8", "-Pkotlin.daemon.jvmargs=-Xmx2g"]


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

    def release(self, build, *options, turn='"$@"', receipt=False):
        """The script on a commit whose build (`scripts/dx`) does `build`, in a turn that does `turn`, with a gate's `receipt` or none."""
        self.repo = self.home / "repo"
        shutil.copytree(HERE, self.repo / "scripts", ignore=shutil.ignore_patterns("__pycache__"))
        self.put(self.repo / "scripts/dx", build)
        (self.repo / ".gitignore").write_text("/build\n")
        self.git("init", "-q", "-b", "work")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "one")
        self.git("init", "-q", "--bare", self.env["RELEASE_REMOTE"], cwd=self.home)
        self.git("push", "-q", self.env["RELEASE_REMOTE"], "work")
        kept = self.home / ".cache/nexus-music-android"
        self.put(kept / "bin/build-turn", turn)
        if receipt:
            commit = self.git("rev-parse", "HEAD").strip()
            (kept / "gates/receipts").mkdir(parents=True, exist_ok=True)
            (kept / f"gates/receipts/{commit}.off+on.full").write_text(f"commit={commit}\nmode=full\npositions=off+on\nverdict=PASS\n")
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
        self.failed(self.release('case "$*" in *assembleRelease*) echo "FAILURE: Build failed" >&2; exit 1 ;; esac', "--linking-off"), "The build or its tests failed")

    def test_the_build_with_linking_on(self):
        self.failed(self.release('case "$*" in *assembleRelease*) exit 1 ;; esac', "--one-host"), "The build or its tests failed")

    def test_the_debug_tests_before_it(self):
        for options in (("--linking-off",), ("--one-host",)):
            with self.subTest(options=options):
                r, runs = self.steps(*options, build='case "$*" in *testDebugUnitTest*) exit 1 ;; esac')
                self.failed(r, "The debug tests failed")
                self.assertEqual([[":app:testDebugUnitTest"]], [[task for task in run if task.startswith(":")] for run in runs],
                                 "in a run of their own, and nothing after it")
                self.assertIn("-PnexusOneHost=false", runs[0], "they check that linking is off unless asked for")
            self.again()

    def steps(self, *options, build="exit 0", receipt=False):
        """What Gradle was asked for, run by run, and how many turns were taken."""
        asked = self.home / "asked"
        turns = self.home / "turns"
        r = self.release(f"printf '%s\\t' \"$@\" >> {asked}; echo >> {asked}\n{build}", *options, turn=f'echo turn >> {turns}; "$@"', receipt=receipt)
        self.assertEqual(["turn"], turns.read_text().split(), "one turn on the machine for all of it")
        return r, [run.rstrip("\t").split("\t") for run in asked.read_text().splitlines() if "gradlew" in run]

    def again(self):
        shutil.rmtree(self.repo)
        shutil.rmtree(self.env["RELEASE_REMOTE"])
        (self.home / "asked").unlink()
        (self.home / "turns").unlink()

    def test_the_debug_builds_work_comes_first_and_the_releases_has_a_gradle_of_its_own(self):
        # Lint and R8 in one Gradle filled its heap, and the debug and the release app at once the
        # Kotlin compiler's (25 Dec 2026).
        for options, linking in ((("--linking-off",), []), (("--one-host",), ["-PnexusOneHost=true"])):
            with self.subTest(options=options):
                _, runs = self.steps(*options)
                checks, build = runs[-2:]
                self.assertEqual([":app:lintDebug"], [task for task in checks if task.startswith(":")], "lint has a Gradle to itself")
                self.assertEqual([":app:testReleaseUnitTest", ":app:assembleRelease"], [task for task in build if task.startswith(":")])
                self.assertFalse([run for run in runs[:-1] if ":app:assembleRelease" in run])
                flags = [flag for flag in build if flag.startswith("-")]
                self.assertEqual(["--no-daemon", f"-PversionName={VERSION}", "-PnexusChannel=beta", *linking], flags)
                self.assertEqual([*flags, *LINT_HEAP], [flag for flag in checks if flag.startswith("-")],
                                 "both are the same build, and lint has a larger heap (it holds 1.5 of 2 GB)")
                self.assertEqual(1, sum(":app:testDebugUnitTest" in run for run in runs), "the debug tests, once")
            self.again()

    def test_after_a_full_gate_the_debug_tests_are_not_run_again(self):
        # As every morning's release is made.
        for options in (("--linking-off",), ("--one-host",)):
            with self.subTest(options=options):
                _, runs = self.steps(*options, receipt=True)
                self.assertEqual([[":app:lintDebug"], [":app:testReleaseUnitTest", ":app:assembleRelease"]],
                                 [[task for task in run if task.startswith(":")] for run in runs])
                for run in runs:
                    self.assertEqual("--one-host" in options, "-PnexusOneHost=true" in run)
            self.again()

    def test_a_run_that_does_not_say_whether_linking_is_on(self):
        # (It was built with linking off then, and phones on Beta would have lost it.)
        asked = self.home / "asked-of-anyone"
        self.put(self.bin / "curl", f"echo curl >> {asked}; echo '[]'")
        self.put(self.bin / "git", f'case "$*" in "ls-remote "*" refs/heads/"*) echo git >> {asked} ;; esac; exec /usr/bin/git "$@"')
        for options in ((), ("--dry-run",)):
            with self.subTest(options=options):
                self.failed(self.release(f"echo build >> {asked}", *options), "Say --one-host or --linking-off")
                self.assertFalse(asked.exists(), "nothing is asked of GitHub, or built")
            asked.unlink(missing_ok=True)
            shutil.rmtree(self.repo)
            shutil.rmtree(self.env["RELEASE_REMOTE"])

    def test_a_run_that_says_both(self):
        r = self.release("exit 0", "--one-host", "--linking-off")
        self.assertNotEqual(0, r.returncode)
        self.assertIn("--one-host or --linking-off, one of them and once", r.stderr)

    def test_the_builds_container_has_the_gates_memory(self):
        said = self.home / "memory"
        self.release(f'echo "$NEXUS_MEMORY" >> {said}', "--linking-off")
        self.assertEqual({"8g"}, set(said.read_text().split()))

    def test_a_github_that_cannot_be_asked_for_the_tag(self):
        self.put(self.bin / "git", f'case "$*" in "ls-remote "*" refs/tags/v{VERSION}") exit 128 ;; esac; exec /usr/bin/git "$@"')
        asked = self.home / "asked"
        r = self.release(f'echo "$*" >> {asked}', "--linking-off")
        self.failed(r, "for its tags")
        self.assertFalse(asked.exists(), "nothing is built")

    def test_a_release_test_that_fails_beside_the_shrunk_build(self):
        # The build itself may have ended well by then, its file ready to publish.
        leaves = "mkdir -p app/build/outputs/apk/release; echo a build > app/build/outputs/apk/release/app-release.apk"
        for options in (("--linking-off",), ("--one-host",)):
            with self.subTest(options=options):
                r, runs = self.steps(*options, build=f'case "$*" in *testReleaseUnitTest*) {leaves}; exit 1 ;; esac')
                self.failed(r, "The build or its tests failed")
                self.assertIn(":app:testReleaseUnitTest", runs[-1])
                self.assertIn(":app:assembleRelease", runs[-1])
                checkout = self.repo / "build/release-beta-checkout"
                self.assertTrue((checkout / "app/build/outputs/apk/release/app-release.apk").exists(), "the stand-in left a file")
                self.assertFalse((checkout / "build/release-beta").exists(), "and it was not put by to publish")
            self.again()

    def test_lint_that_fails_before_the_shrunk_build(self):
        r, runs = self.steps("--one-host", build='case "$*" in *lintDebug*) exit 1 ;; esac')
        self.failed(r, "Lint failed")
        self.assertFalse([run for run in runs if ":app:assembleRelease" in run], "nothing is built after it")

    def test_a_build_that_is_killed(self):
        self.failed(self.release('case "$*" in *assembleRelease*) kill -KILL $$ ;; esac', "--linking-off"), "The build or its tests failed")

    def test_no_turn_on_the_machine(self):
        self.failed(self.release("exit 0", "--linking-off", turn="exit 75"), "No build turn was had")

    def test_a_build_that_ends_well_and_leaves_nothing(self):
        self.failed(self.release("exit 0", "--linking-off"), "left no BuildConfig")


if __name__ == "__main__":
    unittest.main()
