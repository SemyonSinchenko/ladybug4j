"""The hermeticity guard and the sanctioned child helper."""

from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

import _child
import _guard
import pytest


def test_a_direct_process_start_is_refused_naming_the_command():
    with pytest.raises(_guard.ForbiddenProcessError, match="subprocess.Popen true"):
        subprocess.run(["true"], timeout=10)
    violations = _guard.take_violations()
    assert len(violations) == 1 and "true" in violations[0]


def test_posix_spawn_is_allowed_only_for_the_sanctioned_executable():
    with _guard.allow_child(sys.executable):
        pid = os.posix_spawn(sys.executable, [sys.executable, "-c", "pass"], os.environ)
    assert os.waitpid(pid, 0)[1] == 0
    with pytest.raises(_guard.ForbiddenProcessError, match="os.posix_spawn"):
        with _guard.allow_child(sys.executable):
            os.posix_spawn("/bin/true", ["true"], os.environ)
    assert len(_guard.take_violations()) == 1


def test_a_swallowed_violation_still_fails_the_test(tmp_path):
    planted = tmp_path / "test_planted.py"
    planted.write_text(
        "import subprocess\n"
        "def test_swallows():\n"
        "    try:\n"
        "        subprocess.run(['true'], timeout=10)\n"
        "    except Exception:\n"
        "        pass\n"
    )
    outcome = _child.run(
        "import sys, pytest; sys.exit(pytest.main(['-q', '-p', '_guard', '-p', 'no:cacheprovider', sys.argv[1]]))",
        str(planted),
        cwd=tmp_path,
        env={**os.environ, "PYTHONPATH": str(Path(__file__).parent)},
    )
    assert outcome.returncode == 1, outcome
    assert "a test started a process outside tests/_child.py: subprocess.Popen true" in outcome.stdout


def test_a_library_named_lbug_is_refused():
    import ctypes

    with pytest.raises(_guard.ForbiddenProcessError, match="liblbug"):
        ctypes.CDLL("liblbug.so")
    assert _guard.take_violations()


def test_a_child_past_its_timeout_is_killed_and_fails():
    with pytest.raises(AssertionError, match="did not end within 1 s and was killed"):
        _child.run("import time; time.sleep(30)", timeout=1)


def test_a_child_runs_the_current_interpreter():
    outcome = _child.run("import sys; print(sys.executable)")
    assert outcome.returncode == 0 and outcome.stderr == ""
    assert os.path.normpath(outcome.stdout.strip()) == os.path.normpath(sys.executable)
