"""Tests for offline_check.py: forbidden calls are stopped, clean verifiers pass through.

Run: timeout 120 python3 -m unittest discover -s tools -p 'test_offline_check.py'
"""

from __future__ import annotations

import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

GUARD = Path(__file__).resolve().parent / "offline_check.py"


class OfflineCheckTest(unittest.TestCase):
    def setUp(self) -> None:
        self.scratch = tempfile.TemporaryDirectory()
        self.addCleanup(self.scratch.cleanup)

    def run_guarded(self, source: str, *args: str) -> subprocess.CompletedProcess:
        script = Path(self.scratch.name) / "verifier.py"
        script.write_text(textwrap.dedent(source))
        return subprocess.run([sys.executable, str(GUARD), str(script), *args],
                              capture_output=True, text=True, timeout=60)

    def test_process_start_is_stopped_and_named(self) -> None:
        completed = self.run_guarded("""
            import subprocess
            try:
                subprocess.run(["true"], timeout=10)
            except Exception:
                pass
            print("reached")
        """)
        self.assertEqual(completed.returncode, 3)
        self.assertNotIn("reached", completed.stdout)
        self.assertIn("verifier.py attempted subprocess.Popen: true", completed.stderr)

    def test_library_load_is_stopped_and_named(self) -> None:
        completed = self.run_guarded("""
            import ctypes
            ctypes.CDLL(None)
        """)
        self.assertEqual(completed.returncode, 3)
        self.assertIn("verifier.py attempted ctypes.dlopen: dlopen(None)", completed.stderr)

    def test_os_system_is_stopped(self) -> None:
        completed = self.run_guarded("""
            import os
            os.system("lbug --version")
        """)
        self.assertEqual(completed.returncode, 3)
        self.assertIn("attempted os.system: lbug --version", completed.stderr)

    def test_clean_verifier_passes_exit_code_and_arguments(self) -> None:
        completed = self.run_guarded("""
            import sys
            from pathlib import Path
            print(Path(sys.argv[0]).name, sys.argv[1:], __name__)
            sys.exit(7)
        """, "--check", "--profile", "mid-scale")
        self.assertEqual(completed.returncode, 7, completed.stderr)
        self.assertEqual(completed.stdout.strip(),
                         "verifier.py ['--check', '--profile', 'mid-scale'] __main__")

    def test_clean_verifier_exits_zero(self) -> None:
        completed = self.run_guarded("print('ok')\n")
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertEqual(completed.stdout, "ok\n")


if __name__ == "__main__":
    unittest.main()
