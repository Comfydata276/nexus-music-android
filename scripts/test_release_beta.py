#!/usr/bin/env python3
"""scripts/release-beta on the 0.x line publishes 0.x only. python3 scripts/test_release_beta.py

Nothing is asked of GitHub or built: every run is given a notes file that isn't there, which the
script says straight after it has looked at the version. So a version it takes ends there, and one it
refuses ends sooner, by the refusal.
"""
import os
import subprocess
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "release-beta")
REFUSED = "This is the 0.x line"
NEXT = "Give a file with the release notes"


def said(version, *options):
    r = subprocess.run([SCRIPT, *options, version, "/no/such/notes.md"], capture_output=True, text=True, timeout=30, env={"PATH": "/usr/bin:/bin", "HOME": "/nonexistent"})
    return r.returncode, r.stderr


class OnlyZeroPoint(unittest.TestCase):
    def test_any_other_version_is_refused_in_a_dry_run_too(self):
        for options in (), ("--dry-run",), ("--one-host",), ("--dry-run", "--one-host"):
            for version in "1.0.0", "1.0.1", "2.0.0", "10.0.0":
                with self.subTest(version=version, options=options):
                    code, words = said(version, *options)
                    self.assertEqual(1, code)
                    self.assertIn(REFUSED, words)
                    self.assertIn(version, words)

    def test_its_own_versions_go_on_to_the_next_check(self):
        for options in (), ("--dry-run",), ("--dry-run", "--one-host"):
            for version in "0.9.29", "0.10.0", "0.999.999":
                with self.subTest(version=version, options=options):
                    code, words = said(version, *options)
                    self.assertEqual(1, code)
                    self.assertNotIn(REFUSED, words)
                    self.assertIn(NEXT, words)


if __name__ == "__main__":
    unittest.main()
