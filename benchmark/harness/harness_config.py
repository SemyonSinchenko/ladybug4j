"""The committed harness configuration `benchmark/harness/harness-config.json`, stdlib only.

One flat JSON object holds every session-tunable constant of the measurement harness: the runner
defaults and windows, the JMH preset sizes, the noise rule, the idle states a session disables and
the checkpoint steady-state windows. The Java runner reads it from the benchmark jar's classpath,
build-logic reads the JMH preset sizes from its plugin classpath, and the Python kit reads it here.
A missing key or a value of the wrong type fails naming the key.
"""

from __future__ import annotations

import json
import re
from pathlib import Path

CONFIG = Path(__file__).resolve().parent / "harness-config.json"
SCHEMA = "ladybug4j.harness-config/1"

# Every key the Python kit reads (native_runner.py, remote/session.py, remote/checkpoint2.py,
# remote/checkpoint3.py, remote/rebaseline.py, remote/campaign150.py), with the type of its value.
PYTHON_KEYS: dict[str, type] = {
    "runner.default.forks": int,
    "runner.default.warmupMinMillis": int,
    "runner.default.warmupMaxMillis": int,
    "runner.default.windowRuns": int,
    "runner.default.spread": float,
    "runner.default.runs": int,
    "runner.default.measureMinMillis": int,
    "runner.default.measureMaxMillis": int,
    "runner.default.forkTimeoutMillis": int,
    "runner.default.seed": int,
    "runner.default.loadWarmupMillis": int,
    "runner.default.loadMeasureMillis": int,
    "runner.series.completeExecutions": int,
    "runner.slowExecution.medianFactor": float,
    "runner.load.throughputWindowMillis": int,
    "runner.load.joinTimeoutMillis": int,
    "jmh.smoke.forks": int,
    "jmh.smoke.warmupIterations": int,
    "jmh.smoke.warmupTime": str,
    "jmh.smoke.measurementIterations": int,
    "jmh.smoke.measurementTime": str,
    "jmh.full.forks": int,
    "jmh.full.warmupIterations": int,
    "jmh.full.warmupTime": str,
    "jmh.full.measurementIterations": int,
    "jmh.full.measurementTime": str,
    "jmh.grid.forks": int,
    "jmh.grid.warmupIterations": int,
    "jmh.grid.warmupTime": str,
    "jmh.grid.measurementIterations": int,
    "jmh.grid.measurementTime": str,
    "session.noise.medianDrift": float,
    "session.noise.spread": float,
    "session.idle.disabledStates": list,
    "checkpoint.forkSpread.flagAbove": float,
    "checkpoint.steady.warmupMinMillis": int,
    "checkpoint.steady.runs": int,
    "checkpoint.steady.measureMinMillis": int,
}

_values: dict | None = None


def values() -> dict:
    global _values
    if _values is None:
        _values = json.loads(CONFIG.read_text())
    return _values


def _typed(value, kind: type) -> bool:
    if kind is float:
        return isinstance(value, (int, float)) and not isinstance(value, bool)
    if kind is int:
        return isinstance(value, int) and not isinstance(value, bool)
    if kind is list:
        return isinstance(value, list) and all(isinstance(item, str) for item in value)
    return isinstance(value, kind)


def get(key: str):
    """The value of `key`, which must be in PYTHON_KEYS and have its type there."""
    kind = PYTHON_KEYS[key]
    value = values().get(key)
    if not _typed(value, kind):
        raise ValueError(f"the harness configuration has no {kind.__name__} under {key}, "
                         f"found {value!r}")
    return value


def nanos(key: str) -> int:
    """A `...Millis` value of the configuration in nanoseconds."""
    return get(key) * 1_000_000


def time_text(key: str) -> str:
    """A `...Millis` value as a runner time argument: `20s` for whole seconds, else `500ms`."""
    millis = get(key)
    return f"{millis // 1000}s" if millis % 1000 == 0 else f"{millis}ms"


def jmh_options(preset: str, fail_on_error: bool) -> list[str]:
    """The JMH options of `preset` as build-logic JmhPreset passes them, without the result file."""
    return ["-f", str(get(f"jmh.{preset}.forks")),
            "-wi", str(get(f"jmh.{preset}.warmupIterations")),
            "-w", get(f"jmh.{preset}.warmupTime"),
            "-i", str(get(f"jmh.{preset}.measurementIterations")),
            "-r", get(f"jmh.{preset}.measurementTime"),
            "-prof", "gc", "-foe", "true" if fail_on_error else "false"]


def self_test_problems() -> list[str]:
    """Every key the Python kit reads exists with its type; part of the offline manifest check."""
    problems = []
    try:
        loaded = values()
    except (OSError, ValueError) as failure:
        return [f"harness configuration: {CONFIG} cannot be read: {failure}"]
    if loaded.get("schema") != SCHEMA:
        problems.append(f"harness configuration: the schema is not {SCHEMA}")
    for key, kind in PYTHON_KEYS.items():
        if not _typed(loaded.get(key), kind):
            problems.append(f"harness configuration: no {kind.__name__} under {key}, "
                            f"found {loaded.get(key)!r}")
    return problems


# Literal forms of configured values that a Python reader must no longer contain, per file.
HARD_CODED = {
    "datasets/native_runner.py": [r'"warmupMin": \d', r'"spread": \d', r"time_ > \d",
                                  r"SERIES_COMPLETE = \d", r"WINDOW_NANOS = \d",
                                  r"JOIN_TIMEOUT_SECONDS = \d", r"Default: \d+m?s\.",
                                  r"Default: 0\.\d", r"Default: [1-9]\d*\."],
    "remote/session.py": [r'JMH_\w+ = \["-f"', r"STABLE_\w+ = \d"],
    "remote/checkpoint2.py": [r'SHALLOW_DISABLED = \("'],
    "remote/checkpoint3.py": [r"CROSS_SESSION_NOISE = \d", r"MAX_FORK_SPREAD = \d", r"over 1\.3"],
    "remote/rebaseline.py": [r"STEADY_\w+ = \d"],
    "remote/campaign150.py": [r"SPREAD = \d", r"DRIFT = \d", r"FORK_SPREAD_FLAG = \d"],
}


def hard_coded_problems() -> list[str]:
    """The readers of the configuration hard-code none of its values; part of the offline check."""
    problems = []
    for name, patterns in HARD_CODED.items():
        source = (CONFIG.parent / name).read_text()
        for pattern in patterns:
            found = re.search(pattern, source)
            if found:
                problems.append(f"harness configuration: {name} hard-codes {found.group()!r}")
    return problems
