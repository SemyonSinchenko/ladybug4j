#!/usr/bin/env python3
"""The night checkpoint session of change 124.1 (design D1-D14), stdlib only.

Runs on a dedicated instance inside tmux, from the synced repository after provision.sh:

    python3 benchmark/harness/remote/checkpoint.py --profile checkpoint-a --results ~/session-124-1-a
    python3 benchmark/harness/remote/checkpoint.py --profile checkpoint-b --results ~/session-124-1-b
    python3 benchmark/harness/remote/checkpoint.py --profile gate-124-8 --results ~/session-124-8
    python3 benchmark/harness/remote/checkpoint.py --profile gate-124-9 --results ~/session-124-9

The gate-124-8 profile is the AWS gate of change 124.8 (its design "Phase 3"): every cell runs the
base tree (the commit before the change) and the change, whose default is one region per execution,
interleaved and
alternating which runs first, with the /proc/interrupts TLB shootdown count read around each run.

The gate-124-9 profile is the AWS gate of change 124.9 (its design "Phase 3"): HEAD before the
change against the change, interleaved per cell with the first tree alternating, over the typed
experiment (types-small all queries at 1 worker and core queries at 4 workers, types-medium core
queries, interpreted and eager, beside native for the gap), LDBC SF0.1 and SF1 at 1 and 4 workers,
and the change's Phase 1 JMH cases plus LdbcExecutionBenchmark run from both trees. The warm-up is
the gate setting below: a 1-worker cell runs on the "four" CPUs so C2 settles on cores of its own.

Each profile is an ordered list of named phases with bounds (design D8). Before each phase, when
the bounds of the pending phases no longer fit the session bound, items of the profile's drop order
are dropped and recorded (design D8). A finished phase or step is skipped on restart, so starting
the script again resumes the session. Calibration 1 that fails the noise rule is repeated once
after ten minutes; if it fails again, the session is marked not stable and continues (design D7).

    --dry-run   laptop correctness check: SF0.1, temporal tiny and types-tiny, short settings, no
                baseline trees, profilers, or JMH grids
    report      `checkpoint.py report --out <results>` writes report.md and report.json (design D9)
"""

from __future__ import annotations

import argparse
import json
import math
import os
import shutil
import statistics
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import attribution  # noqa: E402
import scale_map  # noqa: E402
import session as kit  # noqa: E402

REPO = kit.REPO
DATASETS = kit.DATASETS
WORKLOAD = REPO / "benchmark/harness/workload"
LDBC_QUERIES = WORKLOAD / "ldbc-regression.queries.json"
LDBC_QUERY_DIR = WORKLOAD / "queries"
TEMPORAL_QUERIES = WORKLOAD / "temporal/temporal.queries.json"
TYPES_QUERIES = WORKLOAD / "types"
LSQB_ALL = [f"q{i}" for i in range(1, 10)]
TREES = {"b0": "2544e2e", "b1": "b41a13d"}
SHARED_QUERIES = ["q03", "q08", "q20", "q26"]
JMH_QUERIES = ["q01", "q03", "q08", "q09", "q17", "q20", "q26"]
ASYNC_PROFILER = Path.home() / "async-profiler-4.6-linux-x64/lib/libasyncProfiler.so"
PERF_EVENTS = ("cycles,instructions,cache-references,cache-misses,branch-misses,dTLB-load-misses,"
               "context-switches,cpu-migrations,page-faults")
SESSION_BOUND_SECONDS = 9 * 3600 + 30 * 60
# Change 124.8: the commit before the change, built as the gate's base tree.
GATE_TREES = {"base": "30d5479"}
# Report section 2: with one CPU per worker, a 5-10 s warm-up does not settle C2. A 1-worker gate
# cell therefore runs on the "four" CPUs so the JIT has cores of its own, with the 104.7 setting.
GATE_MEASURE = ["--warmup-min", "20s", "--warmup-max", "60s", "--runs", "30", "--measure-min",
                "5s", "--measure-max", "60s", "--fork-timeout", "900s"]
GATE_JMH_QUERIES = ["q01", "q03", "q08", "q09", "q17", "q20", "q26"]
# Change 124.9: HEAD before the change, built as the gate's base tree, and the Phase 1 JMH cases the
# gate runs from both trees (their sources are copied into the base tree before it builds).
GATE_124_9_TREES = {"base": "5692753"}
GATE_124_9_JMH = "KernelLoopBenchmark|CompareToBitmaskBenchmark|BitUnpackBenchmark|IdFillBenchmark"
GATE_124_9_JMH_SOURCES = [
    "expression/src/jmh/java/io/github/semyonsinchenko/ladybug4j/expression/KernelLoopBenchmark.java",
    "expression/src/jmh/java/io/github/semyonsinchenko/ladybug4j/expression/"
    "CompareToBitmaskBenchmark.java",
    "storage/src/jmh/java/io/github/semyonsinchenko/ladybug4j/storage/BitUnpackBenchmark.java",
    "storage/src/jmh/java/io/github/semyonsinchenko/ladybug4j/storage/IdFillBenchmark.java",
]

# Runner settings (design D8). MEASURE is the change 104.7 setting; change 135.5.1 raised the
# warm-up maximum to 60 s because compile-quiescent warm-up of a one-worker cell on one CPU ends
# after 30-48 s.
# Change 135.6.1: a fork measures at least 5 s, so its median spans many of the intermittent slow
# streaks instead of landing in one.
MEASURE = ["--warmup-min", "20s", "--warmup-max", "60s", "--runs", "30", "--measure-min", "5s",
           "--measure-max", "60s",
           "--fork-timeout", "900s"]
TYPED = ["--forks", "1", "--warmup-min", "2s", "--warmup-max", "5s", "--runs", "10",
         "--measure-max", "20s", "--fork-timeout", "300s"]
RECORDED = ["--forks", "1", "--warmup-min", "5s", "--warmup-max", "10s", "--runs", "10",
            "--measure-max", "30s", "--fork-timeout", "900s"]
COLD = ["--runs", "1", "--warmup-min", "0s", "--warmup-max", "1ms", "--window", "1",
        "--measure-max", "60s", "--fork-timeout", "600s"]
LONG = ["--forks", "1", "--warmup-min", "0s", "--warmup-max", "1ms", "--window", "1", "--runs", "3",
        "--measure-max", "30m", "--fork-timeout", "1800s"]
DRY = ["--forks", "1", "--warmup-min", "0s", "--warmup-max", "1s", "--runs", "3", "--measure-max",
       "5s", "--fork-timeout", "300s"]
GC_VARIANTS = {"g1": [], "parallel": ["-XX:+UseParallelGC"], "zgc": ["-XX:+UseZGC"],
               "g1-fixed-2g": ["-Xms2g", "-Xmx2g"]}
# Change 125: a cell starts only when its longest possible time fits what is left of its phase; a
# cell the bound cuts writes no result document. Per fork, beyond the windows: the JVM start, the
# database open and the cold run.
FORK_START_SECONDS = 5
RUNNER_DEFAULTS = {"--forks": "1", "--warmup-max": "20s", "--measure-max": "60s",
                   "--load-warmup": "30s", "--load-measure": "60s"}

# Profiles (design D8): (phase, bound in minutes, never dropped). Drop items are phases or
# "phase:part" names with the minutes they save.
# Expected minutes per phase (design D8 "Expected"); the drop check compares these, not the bounds,
# with the time left, because the bounds deliberately add up to more than the session bound.
EXPECTED = {
    "checkpoint-a": {'build': 20, 'datasets': 10, 'calibration-1': 2, 'shared-cell-1': 6, 'native-sf01': 30, 'head-sf01': 50, 'trees-sf01': 40, 'calibration-2': 2, 'types-small': 70, 'codegen-sf01': 35, 'cold-start': 30, 'jmh-sf01': 45, 'jfr-sf01': 40, 'profile-sf01': 35, 'attribution-sf01': 20, 'load-sf01': 35, 'micro-jmh': 30, 'gc-sf01': 28, 'repeat-a': 13, 'calibration-closing': 2},
    "checkpoint-b": {'build': 15, 'datasets': 90, 'calibration-1': 2, 'shared-cell-1': 6, 'coverage': 45, 'native-sf1': 35, 'head-sf1': 45, 'codegen-sf1': 35, 'calibration-2': 2, 'types-medium': 40, 'lsqb-long': 75, 'load-sf1': 85, 'jfr-sf1': 40, 'jmh-sf1': 25, 'tree-sf1': 15, 'repeat-b': 6, 'calibration-closing': 2},
    "gate-124-8": {'build': 25, 'datasets': 90, 'calibration-1': 2, 'gate-sf01': 100, 'gate-sf1': 140, 'gate-jmh': 75, 'gate-attribution': 40, 'gate-load': 40, 'calibration-closing': 2},
    "gate-124-9": {'build': 10, 'datasets': 10, 'calibration-1': 2, 'gate-types-small': 110, 'gate-types-medium': 50, 'gate-sf01': 100, 'gate-sf1': 140, 'gate-micro-jmh': 25, 'gate-ldbc-jmh': 50, 'calibration-closing': 2},
}

PROFILES = {
    "checkpoint-a": {
        "phases": [("build", 40, True), ("datasets", 35, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("native-sf01", 45, False),
                   ("head-sf01", 65, False), ("trees-sf01", 55, False),
                   ("calibration-2", 15, True), ("types-small", 90, False),
                   ("codegen-sf01", 50, False), ("cold-start", 45, False),
                   ("jmh-sf01", 60, False), ("jfr-sf01", 50, False), ("profile-sf01", 45, False),
                   ("attribution-sf01", 30, False), ("load-sf01", 45, False),
                   ("micro-jmh", 40, False), ("gc-sf01", 35, False), ("repeat-a", 20, True),
                   ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("gc-sf01", 35), ("micro-jmh", 40), ("profile-sf01:async", 25),
                  ("load-sf01", 45), ("codegen-sf01:tiered-adaptive", 15),
                  ("types-small:wide", 20), ("attribution-sf01", 30)],
    },
    "checkpoint-b": {
        "phases": [("build", 40, True), ("datasets", 160, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("coverage", 60, False),
                   ("native-sf1", 50, False), ("head-sf1", 60, False),
                   ("codegen-sf1", 50, False), ("calibration-2", 15, True),
                   ("types-medium", 55, False), ("lsqb-long", 100, False),
                   ("load-sf1", 105, False), ("jfr-sf1", 50, False), ("jmh-sf1", 40, False),
                   ("tree-sf1", 25, False), ("repeat-b", 10, True),
                   ("calibration-closing", 15, True)],
        # A tag that is not a phase names cells spread over several phases.
        "tags": ["temporal-large"],
        "drops": [("tree-sf1", 25), ("load-sf1:eager", 20), ("temporal-large", 20),
                  ("jmh-sf1", 40), ("types-medium:wide", 20), ("jfr-sf1:types", 10)],
    },
    "gate-124-8": {
        "phases": [("build", 50, True), ("datasets", 160, True), ("calibration-1", 25, True),
                   ("gate-sf01", 150, True), ("gate-sf1", 180, False),
                   ("gate-jmh", 100, False), ("gate-attribution", 60, False),
                   ("gate-load", 60, False), ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("gate-load", 60), ("gate-jmh:t4", 35),
                  ("gate-attribution", 60)],
        "trees": GATE_TREES,
    },
    "gate-124-9": {
        "phases": [("build", 60, True), ("datasets", 180, True), ("calibration-1", 25, True),
                   ("gate-types-small", 150, True), ("gate-types-medium", 70, False),
                   ("gate-sf01", 150, True), ("gate-sf1", 180, False),
                   ("gate-micro-jmh", 90, False), ("gate-ldbc-jmh", 110, False),
                   ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("gate-ldbc-jmh:t4", 40), ("gate-sf1", 180), ("gate-types-medium", 70)],
        "trees": GATE_124_9_TREES,
    },
}


def profile_problems() -> list[str]:
    """The offline consistency check of every profile (perf-harness "Session profiles with a drop
    order"): drop items name a phase, a phase part, or a declared tag; no never-dropped phase is in
    the drop order; every phase has an expected duration; phase names are unique."""
    problems = []
    for name, profile in PROFILES.items():
        phases = [phase for phase, _, _ in profile["phases"]]
        protected = {phase for phase, _, keep in profile["phases"] if keep}
        if len(set(phases)) != len(phases):
            problems.append(f"{name}: duplicate phase names")
        for phase in phases:
            if phase not in EXPECTED[name]:
                problems.append(f"{name}: phase {phase} has no expected duration")
        for item, _ in profile["drops"]:
            base = item.split(":")[0]
            if base not in phases and base not in profile.get("tags", []):
                problems.append(f"{name}: drop item {item} names no phase or tag")
            if base in protected:
                problems.append(f"{name}: drop item {item} names a never-dropped phase")
    return problems


def tlb_shootdowns() -> int | None:
    """The sum over CPUs of the TLB shootdown interrupts in /proc/interrupts, or None when the
    kernel reports none (change 124.8 design D9)."""
    try:
        lines = Path("/proc/interrupts").read_text().splitlines()
    except OSError:
        return None
    for line in lines:
        label, _, counts = line.strip().partition(":")
        if label == "TLB":
            return sum(int(field) for field in counts.split() if field.isdigit())
    return None


def dataset(name: str) -> Path:
    return {"ldbc-sf0.1": DATASETS / "ldbc-snb-sf0.1/db", "ldbc-sf1": DATASETS / "ldbc-snb-sf1/db",
            "lsqb-sf1": DATASETS / "hf-lsqb-sf1/db",
            "temporal-tiny": DATASETS / "temporal-tiny/db",
            "temporal-small": DATASETS / "temporal-small/db",
            "temporal-medium": DATASETS / "temporal-medium/db",
            "temporal-large": DATASETS / "temporal-large/db",
            "types-tiny": DATASETS / "types-tiny/db", "types-small": DATASETS / "types-small/db",
            "types-medium": DATASETS / "types-medium/db"}[name]


def query_file(path: Path, names: list[str], directory: Path, prefix: str = "") -> Path:
    """A runner query file of `names` read from `directory/<name>.cypher`."""
    path.parent.mkdir(parents=True, exist_ok=True)
    kit.write_json(path, {"schema": "ladybug4j.benchmark-queries/1", "queries": [
        {"name": f"{prefix}{name}", "path": str(directory / f"{name}.cypher")} for name in names]})
    return path


def subset(path: Path, source: Path, names: set[str]) -> Path:
    """The entries of query file `source` whose names are in `names`, paths made absolute."""
    document = json.loads(source.read_text())
    entries = []
    for entry in document["queries"]:
        if entry["name"] in names:
            entry = dict(entry)
            if "path" in entry:
                entry["path"] = str((source.parent / entry["path"]).resolve())
            entries.append(entry)
    path.parent.mkdir(parents=True, exist_ok=True)
    kit.write_json(path, {"schema": document["schema"], "queries": entries})
    return path


def read(path: Path) -> dict | None:
    """The JSON object in `path`, or None when it is missing, malformed, or not an object (a
    list-valued file such as a JMH result is not a runner document)."""
    try:
        document = json.loads(path.read_text())
    except (OSError, ValueError):
        return None
    return document if isinstance(document, dict) else None


def ran_ok(document: dict | None) -> set[str]:
    """The names of the ok entries of a result document."""
    return {e["name"] for e in (document or {}).get("queries") or [] if e.get("status") == "ok"}


def medians(document: dict | None) -> dict[str, float]:
    """Query name to warm median nanos of the ok entries of a result document."""
    found = {}
    for entry in (document or {}).get("queries") or []:
        if entry.get("status") == "ok" and entry.get("warm"):
            found[entry["name"]] = entry["warm"]["medianNanos"]
    return found


class Checkpoint(kit.Session):
    def __init__(self, results: Path, jdk: Path, dry_run: bool, profile: str,
                 only: set[str] | None = None):
        super().__init__(results, jdk, dry_run, set())
        self.only = only
        self.profile_name = profile
        self.profile = PROFILES[profile]
        self.state.setdefault("profile", profile)
        self.state.setdefault("unstable", None)
        self.trees: dict[str, Path] = {}

    # ---- the session loop (design D8) ----

    def remaining(self) -> float:
        return SESSION_BOUND_SECONDS - (time.time() - self.state["startedEpoch"])

    def finished(self, name: str) -> bool:
        record = self.state["phases"].get(name)
        return bool(record) and record["status"] in ("done", "overrun", "failed", "dropped")

    def dropped(self, item: str) -> bool:
        return item in self.state["drops"]

    def run(self) -> int:
        self.results.mkdir(parents=True, exist_ok=True)
        os.sched_setaffinity(0, set(range(os.cpu_count() or 1)))
        self.placement = kit.placement()
        kit.write_json(self.results / "placement.json", self.placement)
        os.sched_setaffinity(0, set(self.placement["osCpus"]))
        self.log(f"checkpoint {self.profile_name}{' dry run' if self.dry else ''} in "
                 f"{self.results}")
        try:
            for name, bound, _ in self.profile["phases"]:
                if self.only is not None and name not in self.only:
                    continue
                if self.finished(name):
                    self.log(f"phase {name}: {self.state['phases'][name]['status']} earlier, "
                             "skipped")
                    continue
                self.plan_drops(name)
                if self.dropped(name):
                    self.state["phases"][name] = {"name": name, "status": "dropped"}
                    self.save()
                    self.log(f"phase {name}: dropped for the session budget")
                    continue
                self.run_named(name, (min(bound, 20) if self.dry else bound) * 60)
        except kit.SessionStop as stop:
            self.state["stopped"] = str(stop)
            self.save()
            self.log(f"session stopped: {stop}")
            return 1
        self.state["finished"] = kit.now()
        self.save()
        self.log("session finished")
        return 0

    def plan_drops(self, current: str) -> None:
        """Drops items in the profile's order while the expected minutes of the pending phases,
        from `current` on, exceed the time left (design D8)."""
        if self.dry:
            return
        expected = EXPECTED[self.profile_name]
        names = [name for name, _, _ in self.profile["phases"]]
        pending = names[names.index(current):]
        pending = [name for name in pending if not self.finished(name) and not self.dropped(name)
                   and (self.only is None or name in self.only)]
        needed = sum(expected[name] for name in pending) * 60
        for item, saving in self.profile["drops"]:
            if ":" in item and self.dropped(item) and item.split(":")[0] in pending:
                needed -= saving * 60
        left = self.remaining() + kit.DROP_SLACK_SECONDS
        protected = {name for name, _, keep in self.profile["phases"] if keep}
        for item, saving in self.profile["drops"]:
            if needed <= left:
                break
            phase = item.split(":")[0]
            if self.dropped(item) or phase in protected:
                continue
            if phase in names and phase not in pending:
                continue
            self.state["drops"].append(item)
            needed -= (expected[item] if item in expected else saving) * 60
            self.log(f"budget: {int(left)} s left for {int(needed)} s after dropping {item}")
        self.save()

    def run_named(self, name: str, bound: float) -> None:
        record = self.state["phases"].setdefault(name, {"name": name})
        spent = record.get("seconds", 0)
        record.update({"status": "running", "started": record.get("started", kit.now()),
                       "bound": bound})
        record.setdefault("steal", []).append({"at": kit.now(), "before": kit.steal()})
        self.save()
        self.deadline = time.time() + max(0.0, bound - spent)
        started = time.time()
        self.log(f"phase {name}: start (bound {int(bound)} s, spent {int(spent)} s)")
        status = "done"
        try:
            getattr(self, "phase_" + name.replace("-", "_"))()
        except kit.PhaseOverrun as cut:
            status = "overrun"
            record["cutAt"] = str(cut)
        except (OSError, ValueError, KeyError, TypeError, IndexError, RuntimeError,
                ZeroDivisionError) as failure:
            status = "failed"
            record["error"] = f"{type(failure).__name__}: {failure}"
            self.log(f"phase {name}: failed: {record['error']}")
        record["status"] = status
        record["finished"] = kit.now()
        record["seconds"] = round(spent + time.time() - started, 1)
        record["steal"][-1]["after"] = kit.steal()
        self.save()
        self.log(f"phase {name}: {status} in {int(time.time() - started)} s")

    # ---- cells ----

    def cpus(self, threads: int) -> list[int]:
        if threads >= len(self.placement["wide"]):
            return self.placement["wide"]
        return self.placement[{1: "single", 2: "coldPath", 4: "four"}[threads]]

    def wide(self) -> int:
        return len(self.placement["wide"])

    def measure(self, forks: int = 1) -> list[str]:
        return DRY if self.dry else ["--forks", str(forks), *MEASURE]

    def bench(self, name: str, db: Path, queries: Path, mode: str, threads: int,
              options: list[str], out: Path, jar: Path | None = None, cpus: list[int] | None = None,
              timeout: float = 3600, wrap: list[str] | None = None) -> bool:
        """One Ladybug4j runner cell; the runner pins its forks itself."""
        if not db.is_file():
            self.log(f"step {name}: skipped, no database {db}")
            kit.write_json(out.with_suffix(".skipped.json"), {"reason": f"no database {db}"})
            return False
        if not self.fits(name, queries, len(mode.split(",")), options, out):
            return False
        jar = jar or attribution.bench_jar()
        out.parent.mkdir(parents=True, exist_ok=True)
        command = [self.java_path(), "--add-modules", "jdk.incubator.vector", "-jar", str(jar),
                   "--db", str(db), "--queries", str(queries), "--modes", mode, "--threads",
                   str(threads), "--cpus", ",".join(map(str, cpus or self.cpus(threads))),
                   *options, "--out", str(out)]
        ok = self.step(name, (wrap or []) + command, timeout, controller=True)
        if not ok:
            # A cut cell keeps the queries it finished (change 135.7).
            kit.salvage_cut_cell(out)
        return ok

    def native_cell(self, name: str, db: Path, queries: Path, threads: int, options: list[str],
                    out: Path, cpus: list[int] | None = None, timeout: float = 3600,
                    wrap: list[str] | None = None) -> bool:
        if not db.is_file():
            self.log(f"step {name}: skipped, no database {db}")
            return False
        if not self.fits(name, queries, 1, options, out):
            return False
        out.parent.mkdir(parents=True, exist_ok=True)
        command = [sys.executable, str(kit.NATIVE_RUNNER), "--db", str(db), "--queries",
                   str(queries), "--threads", str(threads),
                   "--cpus", ",".join(map(str, cpus or self.cpus(threads))), *options,
                   "--out", str(out)]
        ok = self.step(name, (wrap or []) + command, timeout, controller=True)
        if not ok:
            # A cut cell keeps the queries it finished (change 135.7).
            kit.salvage_cut_cell(out)
        return ok

    def fits(self, name: str, queries: Path, modes: int, options: list[str], out: Path) -> bool:
        """Whether cell `name` can end within its phase (longest_seconds); a cell that cannot is
        skipped and recorded, and the phase goes on with its next cell."""
        if self.deadline is None or self.step_finished(name):
            return True
        longest = longest_seconds(queries, modes, options)
        left = self.deadline - time.time()
        if longest is None or longest <= left:
            return True
        self.log(f"step {name}: skipped, it can take {int(longest)} s and the phase has "
                 f"{int(left)} s left")
        kit.write_json(out.with_suffix(".skipped.json"),
                       {"reason": "does not fit the phase", "longestSeconds": longest,
                        "leftSeconds": round(left, 1)})
        return False

    def java_path(self) -> str:
        return str(self.jdk / "bin/java")

    def pair(self, label: str, db: Path, queries: Path, threads: int, options: list[str],
             directory: Path, modes: tuple[str, ...] = ("interpreted",), native: bool = True,
             swap: bool = False) -> None:
        """Native and Ladybug4j cells of one setting, alternating which engine runs first."""
        cells = []
        if native:
            cells.append(lambda: self.native_cell(f"{label}-native-t{threads}", db, queries,
                                                  threads, options,
                                                  directory / f"native-t{threads}.json"))
        for mode in modes:
            cells.append(lambda mode=mode: self.bench(f"{label}-{mode}-t{threads}", db, queries,
                                                      mode, threads, options,
                                                      directory / f"{mode}-t{threads}.json"))
        for cell in (cells[::-1] if swap else cells):
            cell()

    def shared_cell(self, index: int) -> None:
        out = self.results / f"shared-cell-{index}"
        queries = subset(out / "queries.json", LDBC_QUERIES, set(SHARED_QUERIES))
        options = DRY if self.dry else ["--forks", "2", *MEASURE]
        self.pair(f"shared-{index}", dataset("ldbc-sf0.1"), queries, 1, options, out)

    # ---- calibration (design D7) ----

    def unattended_calibration(self, index: int) -> None:
        try:
            self.calibration(index)
        except kit.SessionStop as unstable:
            if index != 1:
                raise
            if not self.state.get("calibrationRetried"):
                self.state["calibrationRetried"] = True
                self.save()
                self.log(f"calibration 1 unstable ({unstable}); repeating once in 10 minutes")
                time.sleep(5 if self.dry else 600)
                for marker in (self.results / "steps").glob("calibration-1-*.done"):
                    marker.unlink()
                try:
                    self.calibration(1)
                    return
                except kit.SessionStop as again:
                    unstable = again
            self.state["unstable"] = str(unstable)
            self.save()
            self.log(f"calibration 1 unstable twice; every number of this session is noisy: "
                     f"{unstable}")

    def phase_calibration_1(self) -> None:
        self.unattended_calibration(1)

    def phase_calibration_2(self) -> None:
        self.unattended_calibration(2)

    def phase_calibration_closing(self) -> None:
        self.unattended_calibration(3)

    # ---- build and datasets ----

    def phase_build(self) -> None:
        self.phase_0()
        gradle = ["./gradlew", "--no-daemon", "--console=plain"]
        self.step("build-jmh-classes", gradle + ["jmhClasses"], 1800)
        if self.dry:
            return
        self.build_trees()

    def build_trees(self) -> None:
        """Builds the bench jar of every tree of the profile from its tarball and records the
        jars with HEAD's in trees.json."""
        trees = {}
        for label, commit in self.profile.get("trees", TREES).items():
            if self.profile_name == "checkpoint-b" and label != "b0":
                continue
            tarball = REPO / "build/checkpoint/trees" / f"{commit}.tar"
            directory = Path.home() / f"ladybug4j-{commit}"
            if not tarball.is_file():
                self.log(f"tree {label} {commit}: no tarball {tarball}, skipped")
                continue
            if not (directory / "build.gradle.kts").is_file():
                directory.mkdir(parents=True, exist_ok=True)
                subprocess.run(["tar", "-xf", str(tarball), "-C", str(directory)], check=True,
                               timeout=600)
            cache = directory / ".build-cache"
            if not cache.exists():
                cache.symlink_to(DATASETS.parent)
            if self.profile_name == "gate-124-9":
                # The Phase 1 cases measure the base tree's loops through the same benchmark code.
                for source in GATE_124_9_JMH_SOURCES:
                    (directory / source).parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(REPO / source, directory / source)
            built = self.step(f"build-tree-{label}",
                              ["bash", "-c", f"cd {directory} && ./gradlew --no-daemon "
                               "--console=plain :benchmark:fatJarWithBenchmark"], 1800)
            jars = sorted((directory / "benchmark/build/libs").glob("ladybug4j-*-bench.jar"))
            if built and len(jars) == 1:
                trees[label] = {"commit": commit, "jar": str(jars[0]),
                                "sha256": file_sha256(jars[0])}
        head = attribution.bench_jar()
        trees["head"] = {"commit": "HEAD", "jar": str(head), "sha256": file_sha256(head)}
        kit.write_json(self.results / "trees.json", trees)

    def tree_jar(self, label: str) -> Path | None:
        trees = read(self.results / "trees.json") or {}
        if label == "head":
            return attribution.bench_jar()
        entry = trees.get(label)
        return Path(entry["jar"]) if entry else None

    def ensure_dataset(self, name: str, command: list[str], timeout: float) -> None:
        if dataset(name).is_file():
            self.log(f"dataset {name}: present")
            return
        self.step(f"dataset-{name}", command, timeout)

    def build_types(self, scale: str) -> None:
        if not (TYPES_QUERIES / f"types-{scale}.queries.json").is_file():
            self.log(f"dataset types-{scale}: no typed query file yet, skipped")
            return
        python = [sys.executable, str(kit.DATASETS_PY)]
        self.ensure_dataset(f"types-{scale}", python + ["types", "--scale", scale], 5400)

    def phase_datasets(self) -> None:
        python = [sys.executable, str(kit.DATASETS_PY)]
        self.ensure_dataset("ldbc-sf0.1", python + ["ldbc", "--scale", "0.1"], 1800)
        self.ensure_dataset("temporal-tiny", python + ["temporal", "--scale", "tiny"], 600)
        if self.dry:
            self.build_types("tiny")
            return
        if self.profile_name == "gate-124-8":
            self.ensure_dataset("ldbc-sf1", python + ["ldbc", "--scale", "1"], 7200)
            return
        if self.profile_name == "gate-124-9":
            self.ensure_dataset("ldbc-sf1", python + ["ldbc", "--scale", "1"], 7200)
            self.build_types("small")
            self.build_types("medium")
            return
        self.ensure_dataset("temporal-small", python + ["temporal", "--scale", "small"], 1800)
        if self.profile_name == "checkpoint-a":
            self.build_types("small")
            return
        self.ensure_dataset("ldbc-sf1", python + ["ldbc", "--scale", "1"], 7200)
        self.ensure_dataset("lsqb-sf1", python + ["hf", "lsqb-sf1"], 3600)
        self.ensure_dataset("temporal-medium", python + ["temporal", "--scale", "medium"], 1800)
        self.ensure_dataset("temporal-large", python + ["temporal", "--scale", "large"], 3600)
        self.build_types("medium")

    def phase_shared_cell_1(self) -> None:
        self.shared_cell(1)

    # ---- profile A: small graphs ----

    def phase_native_sf01(self) -> None:
        out = self.results / "native-sf01"
        for threads in ((1,) if self.dry else (1, 4, self.wide())):
            self.native_cell(f"native-sf01-t{threads}", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                             threads, self.measure(), out / f"native-t{threads}.json")

    def phase_head_sf01(self) -> None:
        out = self.results / "head-sf01"
        plan = [(1, 1)] if self.dry else [(1, 3), (4, 2), (2, 1), (self.wide(), 1)]
        for threads, forks in plan:
            self.bench(f"head-sf01-t{threads}", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                       "interpreted", threads, self.measure(forks),
                       out / f"interpreted-t{threads}.json")

    def phase_trees_sf01(self) -> None:
        out = self.results / "trees-sf01"
        rounds = [(1, ["b0", "b1", "head"]), (4, ["head", "b0", "b1"])]
        for threads, order in rounds:
            for label in order:
                jar = self.tree_jar(label)
                if jar is None:
                    self.log(f"trees-sf01: tree {label} missing, skipped")
                    continue
                self.bench(f"trees-sf01-{label}-t{threads}", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                           "interpreted", threads, self.measure(),
                           out / f"{label}-t{threads}.json", jar=jar)

    def types_cells(self, scale: str, out: Path, wide_part: str) -> None:
        queries = TYPES_QUERIES / f"types-{scale}.queries.json"
        core = TYPES_QUERIES / f"types-{scale}-core.queries.json"
        db = dataset(f"types-{scale}")
        if not queries.is_file() or not db.is_file():
            self.log(f"types-{scale}: no dataset or query file, skipped")
            return
        options = DRY if self.dry else TYPED
        full = scale != "medium"
        self.native_cell(f"types-{scale}-native-t1", db, queries if full else core, 1, options,
                         out / "native-t1.json")
        self.bench(f"types-{scale}-interpreted-t1", db, queries if full else core,
                   "interpreted", 1, options, out / "interpreted-t1.json")
        self.bench(f"types-{scale}-eager-t1", db, core, "eager", 1, options, out / "eager-t1.json")
        if self.dry or self.dropped(wide_part):
            return
        threads = 4 if scale == "small" else self.wide()
        self.native_cell(f"types-{scale}-native-t{threads}", db, core, threads, options,
                         out / f"native-t{threads}.json")
        self.bench(f"types-{scale}-interpreted-t{threads}", db, core, "interpreted", threads,
                   options, out / f"interpreted-t{threads}.json")

    def phase_types_small(self) -> None:
        self.types_cells("tiny" if self.dry else "small", self.results / "types-small",
                         "types-small:wide")

    def phase_codegen_sf01(self) -> None:
        out = self.results / "codegen-sf01"
        db = dataset("ldbc-sf0.1")
        self.bench("codegen-sf01-eager-t1", db, LDBC_QUERIES, "eager", 1, self.measure(),
                   out / "eager-t1.json")
        if self.dry:
            return
        self.bench("codegen-sf01-eager-t4", db, LDBC_QUERIES, "eager", 4, self.measure(),
                   out / "eager-t4.json")
        if not self.dropped("codegen-sf01:tiered-adaptive"):
            for mode in ("tiered", "adaptive"):
                self.bench(f"codegen-sf01-{mode}-t1", db, LDBC_QUERIES, mode, 1, self.measure(),
                           out / f"{mode}-t1.json")
        temporal = dataset("temporal-small")
        for mode in ("interpreted", "eager"):
            self.bench(f"codegen-temporal-small-{mode}-t1", temporal, TEMPORAL_QUERIES, mode, 1,
                       TYPED, out / f"temporal-small-{mode}-t1.json")
        # Native runs only what Ladybug4j ran in this session; the rest are slow and unpaired.
        ran = ran_ok(read(out / "temporal-small-interpreted-t1.json"))
        if not ran:
            self.log("step codegen-temporal-small-native-t1: skipped, no runnable temporal query")
            return
        self.native_cell("codegen-temporal-small-native-t1", temporal,
                         subset(out / "temporal-small-ran.queries.json", TEMPORAL_QUERIES, ran),
                         1, TYPED, out / "temporal-small-native-t1.json")

    def phase_cold_start(self) -> None:
        out = self.results / "cold-start"
        db = dataset("ldbc-sf0.1")
        forks = 2 if self.dry else 10
        cold = ["--forks", str(forks), *COLD]
        self.native_cell("cold-native", db, LDBC_QUERIES, 1, ["--forks", str(min(forks, 5)), *COLD],
                         out / "native.json")
        self.bench("cold-head", db, LDBC_QUERIES, "interpreted", 1, cold, out / "head.json")
        cache = out / "ldbc-sf01.aot"
        if not cache.is_file():
            # One JVM runs every query (load mode) so the cache covers all 30 (design D5).
            self.bench("cold-aot-training", db, LDBC_QUERIES, "interpreted", 1,
                       ["--clients", "1", "--load-warmup", "1s",
                        "--load-measure", "5s" if self.dry else "20s", "--fork-timeout", "900s",
                        "--jvm-arg", f"-XX:AOTCacheOutput={cache}"],
                       out / "aot-training.json")
        if cache.is_file():
            self.bench("cold-head-aot", db, LDBC_QUERIES, "interpreted", 1,
                       [*cold, "--jvm-arg", f"-XX:AOTCache={cache}"], out / "head-aot.json")
        else:
            self.log("cold-start: no AOT cache was written; see logs/cold-aot-training.log")

    def gradle_jmh(self, name: str, include: str, params: str, out: Path, cpus: list[int],
                   database: Path | None = None, jfr: bool = False, timeout: float = 3600,
                   preset: str = "smoke") -> None:
        gradle = ["./gradlew", "--no-daemon", "--console=plain", "jmh", f"-Ppreset={preset}",
                  f"-Pinclude={include}"]
        if params:
            gradle.append(f"-Pparams={params}")
        if database is not None:
            gradle.append(f"-PjvmArgsAppend=-Dladybug4j.ldbcDb={database}")
        if jfr:
            gradle.append("-Pjfr=true")
        perf = REPO / "build/perf"
        before = set(perf.glob("*-jmh")) if perf.is_dir() else set()
        self.step(name, gradle, timeout, cpus=cpus)
        for run in sorted(set(perf.glob("*-jmh")) - before):
            shutil.copytree(run, out / run.name, dirs_exist_ok=True)

    def ldbc_jmh(self, label: str, db: Path, thread_settings: tuple[int, ...]) -> None:
        out = self.results / label
        queries = ",".join(JMH_QUERIES[:1] if self.dry else
                           sorted(p.stem for p in LDBC_QUERY_DIR.glob("q*.cypher")))
        for threads in thread_settings:
            self.gradle_jmh(f"{label}-t{threads}", "LdbcExecutionBenchmark",
                            f"query={queries};mode=interpreted,eager;threads={threads}", out,
                            self.cpus(threads), db)

    def phase_jmh_sf01(self) -> None:
        self.ldbc_jmh("jmh-sf01", dataset("ldbc-sf0.1"), (1,) if self.dry else (1, 4))

    def recorded(self, label: str, db: Path, queries: Path, mode: str, threads: int,
                 out: Path, windows: list[str] | None = None) -> None:
        """A recorded cell (design D5): one JFR file per fork plus native memory tracking, then the
        `jfr view` summaries and zstd compression (design D11). `windows` replaces RECORDED when
        the cell is one side of a ratio (change 125 design D3)."""
        recordings = out / "jfr" / f"{mode}-t{threads}"
        options = [*(DRY if self.dry else windows or RECORDED), "--jfr", str(recordings),
                   "--jvm-arg", "-XX:NativeMemoryTracking=summary"]
        self.bench(label, db, queries, mode, threads, options, out / f"{mode}-t{threads}.json")
        self.summarize_recordings(recordings)

    def summarize_recordings(self, directory: Path) -> None:
        jfr = str(self.jdk / "bin/jfr")
        for recording in sorted(directory.glob("*.jfr")):
            views = recording.with_suffix(".views.txt")
            if not views.is_file():
                with views.open("w") as text:
                    for view in ("hot-methods", "allocation-by-class", "allocation-by-site",
                                 "gc-pauses", "contention-by-site", "native-methods"):
                        text.write(f"===== {view}\n")
                        text.flush()
                        subprocess.run([jfr, "view", "--width", "200", view, str(recording)],
                                       stdout=text, stderr=subprocess.STDOUT, timeout=300,
                                       check=False)
            if shutil.which("zstd"):
                subprocess.run(["zstd", "-q", "-T0", "--rm", "-f", str(recording)], timeout=600,
                               check=False)

    def phase_jfr_sf01(self) -> None:
        out = self.results / "jfr-sf01"
        db = dataset("ldbc-sf0.1")
        self.recorded("jfr-sf01-interpreted-t1", db, LDBC_QUERIES, "interpreted", 1, out)
        if self.dry:
            return
        self.recorded("jfr-sf01-interpreted-t4", db, LDBC_QUERIES, "interpreted", 4, out)
        self.recorded("jfr-sf01-eager-t1", db, LDBC_QUERIES, "eager", 1, out)
        core = TYPES_QUERIES / "types-small-core.queries.json"
        if core.is_file() and dataset("types-small").is_file():
            for mode in ("interpreted", "eager"):
                self.recorded(f"jfr-types-small-{mode}-t1", dataset("types-small"), core, mode, 1,
                              out / "types-small")
        self.gradle_jmh("jfr-sf01-jmh", "LdbcExecutionBenchmark",
                        f"query={','.join(JMH_QUERIES)};mode=interpreted;threads=1",
                        out / "jmh", self.cpus(1), db, jfr=True)

    def worst(self, native: Path, java: Path, count: int) -> list[str]:
        nat, lb = medians(read(native)), medians(read(java))
        ratios = sorted(((lb[q] / nat[q], q) for q in lb if q in nat and nat[q] > 0), reverse=True)
        return [q for _, q in ratios[:count]]

    def phase_profile_sf01(self) -> None:
        out = self.results / "profile-sf01"
        db = dataset("ldbc-sf0.1")
        quick = DRY if self.dry else ["--forks", "1", "--warmup-min", "3s", "--warmup-max", "10s",
                                      "--runs", "10", "--measure-max", "20s",
                                      "--fork-timeout", "600s"]
        perf = shutil.which("perf")
        if perf:
            for threads in ((1,) if self.dry else (1, self.wide())):
                for engine in ("native", "interpreted"):
                    stat = out / "perf-stat" / f"{engine}-t{threads}.txt"
                    stat.parent.mkdir(parents=True, exist_ok=True)
                    wrap = [perf, "stat", "-e", PERF_EVENTS, "-x", ",", "-o", str(stat), "--"]
                    if engine == "native":
                        self.native_cell(f"perf-stat-native-t{threads}", db, LDBC_QUERIES, threads,
                                         quick, out / "perf-stat" / f"native-t{threads}.json",
                                         wrap=wrap)
                    else:
                        self.bench(f"perf-stat-interpreted-t{threads}", db, LDBC_QUERIES,
                                   "interpreted", threads, quick,
                                   out / "perf-stat" / f"interpreted-t{threads}.json", wrap=wrap)
        else:
            kit.write_json(out / "perf-absent.json", {"reason": "perf not installed"})
        if self.dry or self.dropped("profile-sf01:async"):
            return
        worst = self.worst(self.results / "native-sf01/native-t1.json",
                           self.results / "head-sf01/interpreted-t1.json", 10) or JMH_QUERIES
        kit.write_json(out / "worst.json", worst)
        queries = subset(out / "worst.queries.json", LDBC_QUERIES, set(worst))
        if ASYNC_PROFILER.is_file():
            for event, agent in (("cpu-alloc-lock", "event=cpu,interval=1ms,alloc=256k,lock=1ms"),
                                 ("wall", "event=wall,interval=5ms")):
                directory = out / "async" / event
                directory.mkdir(parents=True, exist_ok=True)
                # %p keeps one file per fork; the runner's log names each fork's query.
                self.bench(f"async-{event}", db, queries, "interpreted", 1,
                           [*quick, "--jvm-arg",
                            f"-agentpath:{ASYNC_PROFILER}=start,{agent},jfr,"
                            f"file={directory}/%p.jfr"],
                           directory / "result.json")
        else:
            kit.write_json(out / "async-absent.json", {"reason": f"no {ASYNC_PROFILER}"})
        if perf:
            for query in worst:
                one = subset(out / "perf-record" / f"{query}.queries.json", LDBC_QUERIES, {query})
                data = out / "perf-record" / f"{query}.perf.data"
                self.native_cell(f"perf-record-native-{query}", db, one, 1, quick,
                                 out / "perf-record" / f"{query}.json",
                                 wrap=[perf, "record", "-g", "-F", "999", "-o", str(data), "--"])
                if data.is_file():
                    with data.with_suffix(".txt").open("w") as text:
                        subprocess.run([perf, "report", "-i", str(data), "--stdio",
                                        "--no-children", "--percent-limit", "0.5"],
                                       stdout=text, stderr=subprocess.DEVNULL, timeout=600,
                                       check=False)
                    subprocess.run(["zstd", "-q", "--rm", "-f", str(data)], timeout=600,
                                   check=False)

    def phase_attribution_sf01(self) -> None:
        out = self.results / "attribution-sf01"
        attribution.run_phase(self.step, self.java_path(), out, self.placement,
                              runs=50 if self.dry else attribution.RUNS)
        attribution.table(out, str(self.jdk / "bin/jfr"))

    def load_cells(self, label: str, mixes: dict[str, tuple[Path, Path]], clients: list[int],
                   warmup: str, measure: str, eager: bool) -> None:
        cpus = self.placement["server"]
        pool = len(cpus)
        out = self.results / label
        order = 0
        for mix, (db, queries) in mixes.items():
            for policy in ("shared", "one-worker"):
                for count in clients:
                    cell = out / mix / f"{policy}-c{count}"
                    load = ["--clients", str(count), "--load-warmup", warmup, "--load-measure",
                            measure, "--fork-timeout", "900s", "--seed", "1"]
                    java_extra = ["--one-worker-per-pipeline"] if policy == "one-worker" else []
                    native_extra = ["--threads-per-query", "1"] if policy == "one-worker" else []
                    runs = [lambda: self.bench(f"{label}-{mix}-{policy}-c{count}-java", db,
                                               queries, "interpreted", pool,
                                               [*java_extra, *load], cell / "java.json",
                                               cpus=cpus, timeout=1200),
                            lambda: self.native_cell(f"{label}-{mix}-{policy}-c{count}-native",
                                                     db, queries, pool, [*native_extra, *load],
                                                     cell / "native.json", cpus=cpus,
                                                     timeout=1200)]
                    for run in (runs if order % 2 == 0 else runs[::-1]):
                        run()
                    order += 1
                    if eager and policy == "one-worker" and count in (1, 8, 16):
                        self.bench(f"{label}-{mix}-{policy}-c{count}-eager", db, queries, "eager",
                                   pool, [*java_extra, *load], cell / "eager.json", cpus=cpus,
                                   timeout=1200)

    def phase_load_sf01(self) -> None:
        self.load_cells("load-sf01", {"interactive": (dataset("ldbc-sf0.1"), LDBC_QUERIES)},
                        [1, 2] if self.dry else [1, 2, 4, 8, 16],
                        "1s" if self.dry else "20s", "3s" if self.dry else "45s", False)

    def phase_micro_jmh(self) -> None:
        include = (r"^io\.github\.semyonsinchenko\.ladybug4j\."
                   r"(common|storage|function|codegen|processor|main)\.(?!LdbcExecution)")
        self.gradle_jmh("micro-jmh", include, "", self.results / "micro-jmh", self.cpus(1),
                        dataset("ldbc-sf0.1"), timeout=2700)

    def phase_gc_sf01(self) -> None:
        out = self.results / "gc-sf01"
        for name, flags in GC_VARIANTS.items():
            options = list(self.measure())
            for flag in flags:
                options += ["--jvm-arg", flag]
            self.bench(f"gc-sf01-{name}", dataset("ldbc-sf0.1"), LDBC_QUERIES, "interpreted", 1,
                       options, out / f"{name}.json")
            if self.dry:
                return

    def phase_repeat_a(self) -> None:
        self.bench("repeat-a-head-sf01-t1", dataset("ldbc-sf0.1"), LDBC_QUERIES, "interpreted", 1,
                   self.measure(), self.results / "repeat-a" / "interpreted-t1.json")
        self.shared_cell(2)

    # ---- profile gate-124-8: one arena per execution (change 124.8 design "Phase 3") ----

    def gate_jar(self) -> Path | None:
        """The base tree's runner; in a dry run, the change's own runner without the region."""
        return attribution.bench_jar() if self.dry else self.tree_jar("base")

    def gate_cpus(self, threads: int) -> list[int]:
        return self.cpus(4) if threads == 1 else self.cpus(threads)

    def gate_cell(self, label: str, db: Path, queries: Path, threads: int, options: list[str],
                  out: Path, order: int) -> None:
        """One interleaved cell: the base tree and the change (one region per execution), the first
        engine alternating with `order`, each run between two /proc/interrupts TLB readings."""
        base = self.gate_jar()
        if base is None:
            self.log(f"{label}: no base tree, skipped")
            return
        change = "change" if self.profile_name == "gate-124-9" else "region"
        runs = [("base", base, []), (change, attribution.bench_jar(), [])]
        for engine, jar, extra in (runs if order % 2 == 0 else runs[::-1]):
            name = f"{label}-{engine}-t{threads}"
            before = tlb_shootdowns()
            self.bench(name, db, queries, "interpreted", threads, [*options, *extra],
                       out / f"{engine}-t{threads}.json", jar=jar, cpus=self.gate_cpus(threads))
            kit.write_json(out / f"{engine}-t{threads}.tlb.json",
                           {"before": before, "after": tlb_shootdowns()})

    def gate_options(self) -> list[str]:
        return DRY if self.dry else ["--forks", "1", *GATE_MEASURE]

    def phase_gate_sf01(self) -> None:
        out = self.results / "gate-sf01"
        for order, threads in enumerate((1,) if self.dry else (1, 4, self.wide())):
            self.gate_cell("gate-sf01", dataset("ldbc-sf0.1"), LDBC_QUERIES, threads,
                           self.gate_options(), out, order)

    def phase_gate_sf1(self) -> None:
        if self.dry:
            return
        out = self.results / "gate-sf1"
        settings = (1, 4)
        for order, threads in enumerate(settings):
            self.gate_cell("gate-sf1", dataset("ldbc-sf1"), LDBC_QUERIES, threads,
                           self.gate_options(), out, order + 1)

    def phase_gate_jmh(self) -> None:
        """LdbcExecutionBenchmark at the full preset, one arena per owner against the region in
        the change's tree (JMH runs from the repository, so the base tree is not measured here)."""
        out = self.results / "gate-jmh"
        queries = ",".join(GATE_JMH_QUERIES[:1] if self.dry else GATE_JMH_QUERIES)
        settings = (1,) if self.dry or self.dropped("gate-jmh:t4") else (1, 4)
        for threads in settings:
            self.gradle_jmh(f"gate-jmh-t{threads}", "LdbcExecutionBenchmark",
                            f"query={queries};mode=interpreted;threads={threads};"
                            "region=false,true", out, self.gate_cpus(threads),
                            dataset("ldbc-sf0.1"), preset="smoke" if self.dry else "full",
                            timeout=1800 if self.dry else 7200)

    def phase_gate_attribution(self) -> None:
        """The change 104.6 attribution, each setting with the region and with an arena per owner
        (`-owner`); the recorded forks keep their handshake logs (H1)."""
        out = self.results / "gate-attribution"
        settings = []
        for setting, threads, extra, key in attribution.SETTINGS:
            settings.append((setting, threads, extra, key))
            settings.append((f"{setting}-owner", threads, [*extra, "--no-execution-region"], key))
        attribution.run_phase(self.step, self.java_path(), out, self.placement,
                              runs=50 if self.dry else attribution.RUNS, settings=settings,
                              prefix="gate-attribution")
        attribution.table(out, str(self.jdk / "bin/jfr"))

    # ---- profile gate-124-9: reshaped kernel loops (change 124.9 design "Phase 3") ----

    def gate_types(self, scale: str, out: Path, settings: list[tuple[str, int]]) -> None:
        """Typed cells: native once, then per (query set, workers) the base tree and the change in
        interpreted and eager mode, interleaved with the first tree alternating."""
        db = dataset(f"types-{scale}")
        if not db.is_file():
            self.log(f"gate types-{scale}: no dataset, skipped")
            return
        base = self.gate_jar()
        # Typed queries scan 1-10 M rows each; the typed-experiment setting gives every one of
        # the 202 queries several warm-up seconds, and the 1-worker cells still run on 4 CPUs.
        options = DRY if self.dry else TYPED
        for order, (queries, threads) in enumerate(settings):
            query_file = TYPES_QUERIES / f"types-{scale}{queries}.queries.json"
            label = f"gate-types-{scale}{queries}"
            self.native_cell(f"{label}-native-t{threads}", db, query_file, threads, options,
                             out / f"native{queries}-t{threads}.json", cpus=self.gate_cpus(threads))
            if base is None:
                self.log(f"{label}: no base tree, skipped")
                continue
            runs = [("base", base), ("change", attribution.bench_jar())]
            for engine, jar in (runs if order % 2 == 0 else runs[::-1]):
                for mode in ("interpreted", "eager"):
                    self.bench(f"{label}-{engine}-{mode}-t{threads}", db, query_file, mode, threads,
                               options, out / f"{engine}-{mode}{queries}-t{threads}.json", jar=jar,
                               cpus=self.gate_cpus(threads))

    def phase_gate_types_small(self) -> None:
        scale = "tiny" if self.dry else "small"
        settings = [("", 1)] if self.dry else [("", 1), ("-core", 4)]
        self.gate_types(scale, self.results / "gate-types-small", settings)

    def phase_gate_types_medium(self) -> None:
        if self.dry:
            return
        self.gate_types("medium", self.results / "gate-types-medium", [("-core", 1)])

    def tree_jmh(self, name: str, directory: Path, include: str, params: str, out: Path,
                 cpus: list[int], database: Path | None, preset: str, timeout: float) -> None:
        """One JMH run from a tree's own checkout, its run directories copied to `out`."""
        gradle = ["./gradlew", "--no-daemon", "--console=plain", "jmh", f"-Ppreset={preset}",
                  f"-Pinclude={include}"]
        if params:
            gradle.append(f"-Pparams={params}")
        if database is not None:
            gradle.append(f"-PjvmArgsAppend=-Dladybug4j.ldbcDb={database}")
        perf = directory / "build/perf"
        before = set(perf.glob("*-jmh")) if perf.is_dir() else set()
        self.step(name, ["bash", "-c", f"cd {directory} && " + " ".join(
            "'" + part.replace("'", "'\\''") + "'" for part in gradle)], timeout, cpus=cpus)
        for run in sorted(set(perf.glob("*-jmh")) - before):
            shutil.copytree(run, out / run.name, dirs_exist_ok=True)

    def gate_trees(self) -> list[tuple[str, Path]]:
        trees = [("change", REPO)]
        base = GATE_124_9_TREES["base"]
        directory = Path.home() / f"ladybug4j-{base}"
        if not self.dry and (directory / "build.gradle.kts").is_file():
            trees.insert(0, ("base", directory))
        return trees

    def phase_gate_micro_jmh(self) -> None:
        """The Phase 1 JMH cases from both trees, alternating which runs first."""
        out = self.results / "gate-micro-jmh"
        trees = self.gate_trees()
        include = "KernelLoopBenchmark" if self.dry else GATE_124_9_JMH
        params = "shape=lt-filter;form=ALL;selectivity=50;nulls=0" if self.dry else ""
        # The smoke preset over 96 cells per tree; the full preset would take hours per tree.
        for label, directory in trees:
            self.tree_jmh(f"gate-micro-jmh-{label}", directory, include, params, out / label,
                          self.cpus(1), None, "smoke", 1200 if self.dry else 3600)

    def phase_gate_ldbc_jmh(self) -> None:
        """LdbcExecutionBenchmark, interpreted and eager, from both trees."""
        out = self.results / "gate-ldbc-jmh"
        queries = ",".join(GATE_JMH_QUERIES[:1] if self.dry else GATE_JMH_QUERIES)
        settings = (1,) if self.dry or self.dropped("gate-ldbc-jmh:t4") else (1, 4)
        trees = self.gate_trees()
        for order, threads in enumerate(settings):
            for label, directory in (trees if order % 2 == 0 else trees[::-1]):
                self.tree_jmh(f"gate-ldbc-jmh-{label}-t{threads}", directory,
                              "LdbcExecutionBenchmark",
                              f"query={queries};mode=interpreted,eager;threads={threads}",
                              out / label / f"t{threads}", self.gate_cpus(threads),
                              dataset("ldbc-sf0.1"), "smoke" if self.dry else "full",
                              1800 if self.dry else 7200)

    def phase_gate_load(self) -> None:
        """The SF0.1 load cells, base tree against the change with the region."""
        base = self.gate_jar()
        if base is None:
            self.log("gate-load: no base tree, skipped")
            return
        cpus = self.placement["server"]
        out = self.results / "gate-load"
        warmup, measure = ("1s", "3s") if self.dry else ("20s", "45s")
        for order, count in enumerate([1, 2] if self.dry else [1, 4, 16]):
            load = ["--clients", str(count), "--load-warmup", warmup, "--load-measure", measure,
                    "--fork-timeout", "900s", "--seed", "1"]
            runs = [("base", base, []), ("region", attribution.bench_jar(), [])]
            for engine, jar, extra in (runs if order % 2 == 0 else runs[::-1]):
                before = tlb_shootdowns()
                self.bench(f"gate-load-c{count}-{engine}", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                           "interpreted", len(cpus), [*load, *extra],
                           out / f"c{count}" / f"{engine}.json", jar=jar, cpus=cpus,
                           timeout=1200)
                kit.write_json(out / f"c{count}" / f"{engine}.tlb.json",
                               {"before": before, "after": tlb_shootdowns()})

    # ---- profile B: medium graphs ----

    def lsqb(self, names: list[str], label: str) -> Path:
        return query_file(self.results / "queries" / f"lsqb-{label}.queries.json", names,
                          WORKLOAD / "lsqb", "lsqb-")

    def phase_coverage(self) -> None:
        out = self.results / "coverage"
        once = ["--forks", "1", *COLD[:-2], "--fork-timeout", "900s"]
        sets = [("ldbc-sf1", LDBC_QUERIES), ("lsqb-sf1", self.lsqb(LSQB_ALL, "all")),
                ("temporal-medium", TEMPORAL_QUERIES)]
        for name, queries in sets:
            # Ladybug4j first; native then runs only what Ladybug4j ran, for the cross-check.
            self.bench(f"coverage-{name}-interpreted", dataset(name), queries, "interpreted", 1,
                       once, out / f"{name}-interpreted.json", timeout=5400)
            ran = self.runnable(name)
            if ran:
                self.native_cell(f"coverage-{name}-native", dataset(name),
                                 subset(out / f"{name}-ran.queries.json", queries, ran), 1, once,
                                 out / f"{name}-native.json", timeout=5400)

    def runnable(self, name: str) -> set[str]:
        """The queries of coverage cell `name` that Ladybug4j ran ok."""
        return ran_ok(read(self.results / "coverage" / f"{name}-interpreted.json"))

    def temporal_runnable(self) -> Path | None:
        """The temporal queries this session's coverage ran ok, or None (temporal cells are then
        skipped: a guessed set would pair native with queries Ladybug4j cannot run)."""
        names = self.runnable("temporal-medium")
        if not names:
            self.log("temporal cells: skipped, this session's coverage found no runnable query")
            return None
        return subset(self.results / "queries" / "temporal-runnable.queries.json",
                      TEMPORAL_QUERIES, names)

    def phase_native_sf1(self) -> None:
        out = self.results / "native-sf1"
        short = self.lsqb(scale_map.LSQB_SHORT, "short")
        temporal = self.temporal_runnable()
        for threads in (1, 4, self.wide()):
            self.native_cell(f"native-sf1-ldbc-t{threads}", dataset("ldbc-sf1"), LDBC_QUERIES,
                             threads, self.measure(), out / f"ldbc-native-t{threads}.json")
        for threads in (1, self.wide()):
            self.native_cell(f"native-sf1-lsqb-t{threads}", dataset("lsqb-sf1"), short, threads,
                             self.measure(), out / f"lsqb-native-t{threads}.json")
            if temporal is None:
                continue
            self.native_cell(f"native-temporal-medium-t{threads}", dataset("temporal-medium"),
                             temporal, threads, self.measure(),
                             out / f"temporal-medium-native-t{threads}.json")
            if not self.dropped("temporal-large"):
                self.native_cell(f"native-temporal-large-t{threads}", dataset("temporal-large"),
                                 temporal, threads, self.measure(),
                                 out / f"temporal-large-native-t{threads}.json")

    def phase_head_sf1(self) -> None:
        out = self.results / "head-sf1"
        short = self.lsqb(scale_map.LSQB_SHORT, "short")
        temporal = self.temporal_runnable()
        for threads, forks in ((1, 2), (4, 1), (self.wide(), 1)):
            self.bench(f"head-sf1-ldbc-t{threads}", dataset("ldbc-sf1"), LDBC_QUERIES,
                       "interpreted", threads, self.measure(forks),
                       out / f"ldbc-interpreted-t{threads}.json")
            self.bench(f"head-sf1-lsqb-t{threads}", dataset("lsqb-sf1"), short, "interpreted",
                       threads, self.measure(), out / f"lsqb-interpreted-t{threads}.json")
        if temporal is None:
            return
        for threads in (1, self.wide()):
            self.bench(f"head-temporal-medium-t{threads}", dataset("temporal-medium"), temporal,
                       "interpreted", threads, self.measure(),
                       out / f"temporal-medium-interpreted-t{threads}.json")
            if not self.dropped("temporal-large"):
                self.bench(f"head-temporal-large-t{threads}", dataset("temporal-large"), temporal,
                           "interpreted", threads, self.measure(),
                           out / f"temporal-large-interpreted-t{threads}.json")

    def phase_codegen_sf1(self) -> None:
        out = self.results / "codegen-sf1"
        short = self.lsqb(scale_map.LSQB_SHORT, "short")
        for threads in (1, self.wide()):
            self.bench(f"codegen-sf1-ldbc-eager-t{threads}", dataset("ldbc-sf1"), LDBC_QUERIES,
                       "eager", threads, self.measure(), out / f"ldbc-eager-t{threads}.json")
            self.bench(f"codegen-sf1-lsqb-eager-t{threads}", dataset("lsqb-sf1"), short, "eager",
                       threads, self.measure(), out / f"lsqb-eager-t{threads}.json")
        self.bench("codegen-sf1-ldbc-adaptive-t1", dataset("ldbc-sf1"), LDBC_QUERIES, "adaptive",
                   1, self.measure(), out / "ldbc-adaptive-t1.json")
        temporal = self.temporal_runnable()
        if temporal is None:
            return
        self.bench("codegen-temporal-medium-eager-t1", dataset("temporal-medium"), temporal,
                   "eager", 1, self.measure(), out / "temporal-medium-eager-t1.json")
        if not self.dropped("temporal-large"):
            self.bench("codegen-temporal-large-eager-t1", dataset("temporal-large"), temporal,
                       "eager", 1, self.measure(), out / "temporal-large-eager-t1.json")

    def phase_types_medium(self) -> None:
        self.types_cells("medium", self.results / "types-medium", "types-medium:wide")

    def phase_lsqb_long(self) -> None:
        out = self.results / "lsqb-long"
        ran = {name.removeprefix("lsqb-") for name in self.runnable("lsqb-sf1")}
        long = sorted(ran - set(scale_map.LSQB_SHORT))
        if long:
            queries = self.lsqb(long, "long")
            for threads in (1, self.wide()):
                self.native_cell(f"lsqb-long-native-t{threads}", dataset("lsqb-sf1"), queries,
                                 threads, LONG, out / f"native-t{threads}.json", timeout=7200)
                self.bench(f"lsqb-long-interpreted-t{threads}", dataset("lsqb-sf1"), queries,
                           "interpreted", threads, LONG, out / f"interpreted-t{threads}.json",
                           timeout=7200)
            self.bench(f"lsqb-long-eager-t{self.wide()}", dataset("lsqb-sf1"), queries, "eager",
                       self.wide(), LONG, out / f"eager-t{self.wide()}.json", timeout=7200)
        if "q3" not in ran:
            q3 = self.lsqb(["q3"], "q3")
            self.bench(f"lsqb-q3-24g-t{self.wide()}", dataset("lsqb-sf1"), q3, "interpreted",
                       self.wide(),
                       [*LONG, "--memory-budget", "24g", "--query-memory-limit", "24g"],
                       out / "q3-24g.json", timeout=3600)

    def phase_load_sf1(self) -> None:
        names = {f"lsqb-{q}" for q in scale_map.LSQB_SHORT}
        analytic = self.lsqb(sorted(n.removeprefix("lsqb-") for n in names), "short")
        self.load_cells("load-sf1", {"interactive": (dataset("ldbc-sf1"), LDBC_QUERIES),
                                     "analytic": (dataset("lsqb-sf1"), analytic)},
                        [1, 2, 4, 8, 16], "30s", "60s", not self.dropped("load-sf1:eager"))

    def phase_jfr_sf1(self) -> None:
        out = self.results / "jfr-sf1"
        db = dataset("ldbc-sf1")
        short = self.lsqb(scale_map.LSQB_SHORT, "short")
        self.recorded("jfr-sf1-interpreted-t1", db, LDBC_QUERIES, "interpreted", 1, out)
        self.recorded(f"jfr-sf1-interpreted-t{self.wide()}", db, LDBC_QUERIES, "interpreted",
                      self.wide(), out)
        self.recorded("jfr-sf1-eager-t1", db, LDBC_QUERIES, "eager", 1, out)
        self.recorded("jfr-lsqb-interpreted-t1", dataset("lsqb-sf1"), short, "interpreted", 1,
                      out / "lsqb")
        self.recorded(f"jfr-lsqb-interpreted-t{self.wide()}", dataset("lsqb-sf1"), short,
                      "interpreted", self.wide(), out / "lsqb")
        core = TYPES_QUERIES / "types-medium-core.queries.json"
        if not self.dropped("jfr-sf1:types") and core.is_file() and \
                dataset("types-medium").is_file():
            for mode in ("interpreted", "eager"):
                self.recorded(f"jfr-types-medium-{mode}-t1", dataset("types-medium"), core, mode,
                              1, out / "types-medium")

    def phase_jmh_sf1(self) -> None:
        self.ldbc_jmh("jmh-sf1", dataset("ldbc-sf1"), (1,))

    def phase_tree_sf1(self) -> None:
        out = self.results / "tree-sf1"
        for label in ("b0", "head"):
            jar = self.tree_jar(label)
            if jar is None:
                self.log(f"tree-sf1: tree {label} missing, skipped")
                continue
            self.bench(f"tree-sf1-{label}-t1", dataset("ldbc-sf1"), LDBC_QUERIES, "interpreted", 1,
                       self.measure(), out / f"{label}-t1.json", jar=jar)

    def phase_repeat_b(self) -> None:
        self.shared_cell(2)


def seconds(text: str) -> float:
    """A runner duration (`500ms`, `20s`, `2m`) in seconds."""
    for unit, scale in (("ms", 0.001), ("s", 1), ("m", 60)):
        if text.endswith(unit):
            return int(text[:-len(unit)]) * scale
    raise ValueError(f"no runner duration: {text}")


def longest_seconds(queries: Path, modes: int, options: list[str]) -> float | None:
    """The longest time a runner cell can take from its windows: per query, mode and fork the
    maximum warm-up and measurement plus FORK_START_SECONDS; a load cell its warm-up and
    measurement once. None when the query file cannot be read."""
    values = dict(RUNNER_DEFAULTS)
    for flag, value in zip(options, options[1:]):
        if flag in values or flag == "--clients":
            values[flag] = value
    if "--clients" in values:
        return seconds(values["--load-warmup"]) + seconds(values["--load-measure"]) + \
            FORK_START_SECONDS
    try:
        count = len(json.loads(queries.read_text())["queries"])
    except (OSError, ValueError, KeyError, TypeError):
        return None
    per_fork = seconds(values["--warmup-max"]) + seconds(values["--measure-max"]) + \
        FORK_START_SECONDS
    return count * modes * int(values["--forks"]) * per_fork


def file_sha256(path: Path) -> str:
    import hashlib
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


# ---- report (design D9, D10) ----


def geomean(values: list[float]) -> float | None:
    values = [v for v in values if v and v > 0]
    return math.exp(sum(math.log(v) for v in values) / len(values)) if values else None


def entries(document: dict | None) -> dict[str, dict]:
    if not isinstance(document, dict):
        return {}
    return {e["name"]: e for e in document.get("queries") or []}


def spread(entry: dict) -> float | None:
    warm = entry.get("warm") or {}
    median, p95 = warm.get("medianNanos"), warm.get("p95Nanos")
    return (p95 - median) / median if median and p95 is not None else None


# The runner settings that make a cell's warm-up and measuring windows, for series and load
# cells too (change 125 design D3).
WINDOW_SETTINGS = ("warmupMinNanos", "warmupMaxNanos", "window", "spread", "runs",
                   "measureMaxNanos", "warmupNanos", "measureNanos")


def window_difference(first: dict | None, second: dict | None) -> list[str]:
    """The window settings in which two result documents differ; empty when they agree or when
    either records no settings."""
    a, b = (first or {}).get("settings"), (second or {}).get("settings")
    if not isinstance(a, dict) or not isinstance(b, dict):
        return []
    return [key for key in WINDOW_SETTINGS if a.get(key) != b.get(key)]


def compare(native_doc: dict | None, java_doc: dict | None) -> dict:
    """Per-query gap, the same-session native cross-check (design D10), and their summary."""
    nat, lb = entries(native_doc), entries(java_doc)
    rows, mismatches = [], []
    for name, java in lb.items():
        other = nat.get(name)
        row = {"query": name, "status": java.get("status")}
        if other and other.get("rows") is not None and java.get("rows") is not None:
            same = (other.get("rows"), other.get("unorderedChecksum")) == \
                (java.get("rows"), java.get("unorderedChecksum"))
            row["matchesNative"] = same
            if not same:
                mismatches.append({"query": name, "native": [other.get("rows"),
                                                             other.get("unorderedChecksum")],
                                   "ladybug4j": [java.get("rows"),
                                                 java.get("unorderedChecksum")]})
        jm = (java.get("warm") or {}).get("medianNanos")
        nm = ((other or {}).get("warm") or {}).get("medianNanos")
        if jm and nm and row.get("matchesNative", True):
            row.update(ladybug4jMs=jm / 1e6, nativeMs=nm / 1e6, gap=jm / nm,
                       spread=spread(java))
        memory = java.get("memory") or []
        if memory and memory[0]:
            row["heapBytesPerExecution"] = memory[0].get("heapAllocatedBytesPerExecution")
            row["peakRssBytes"] = max((m or {}).get("peakRssBytes") or 0 for m in memory)
            row["nativeReservedBytes"] = memory[0].get("nativeReservedBytes")
        rows.append(row)
    gaps = [r["gap"] for r in rows if "gap" in r]
    return {"geomeanGap": geomean(gaps), "queries": len(gaps), "rows": rows,
            "mismatches": mismatches, "windowsDiffer": window_difference(native_doc, java_doc)}


def ratio(base: dict | None, other: dict | None) -> dict:
    """Per-query median ratio other/base over queries ok in both."""
    a, b = medians(base), medians(other)
    rows = {q: b[q] / a[q] for q in a if q in b and a[q] > 0}
    return {"geomean": geomean(list(rows.values())), "queries": len(rows), "perQuery": rows,
            "windowsDiffer": window_difference(base, other)}


def cold(document: dict | None) -> dict[str, float]:
    """Query name to the median over forks of the cold total (open + prepare + first run), ms."""
    found = {}
    for name, entry in entries(document).items():
        totals = [c["totalNanos"] for c in entry.get("cold") or [] if c]
        if totals:
            found[name] = statistics.median(totals) / 1e6
    return found


# The comparisons each profile's results support, by path relative to the results directory:
# (label, native file, Ladybug4j file) for gaps, (label, base, other) for ratios.
GAPS = [
    ("shared-1 SF0.1 t1", "shared-cell-1/native-t1.json", "shared-cell-1/interpreted-t1.json"),
    ("shared-2 SF0.1 t1", "shared-cell-2/native-t1.json", "shared-cell-2/interpreted-t1.json"),
    ("SF0.1 interpreted t1", "native-sf01/native-t1.json", "head-sf01/interpreted-t1.json"),
    ("SF0.1 interpreted t4", "native-sf01/native-t4.json", "head-sf01/interpreted-t4.json"),
    ("SF0.1 interpreted t7", "native-sf01/native-t7.json", "head-sf01/interpreted-t7.json"),
    ("SF0.1 eager t1", "native-sf01/native-t1.json", "codegen-sf01/eager-t1.json"),
    ("SF0.1 eager t4", "native-sf01/native-t4.json", "codegen-sf01/eager-t4.json"),
    ("SF0.1 repeat interpreted t1", "native-sf01/native-t1.json", "repeat-a/interpreted-t1.json"),
    ("types-small interpreted t1", "types-small/native-t1.json", "types-small/interpreted-t1.json"),
    ("types-small eager t1 (core)", "types-small/native-t1.json", "types-small/eager-t1.json"),
    ("types-small interpreted t4 (core)", "types-small/native-t4.json",
     "types-small/interpreted-t4.json"),
    ("temporal-small interpreted t1", "codegen-sf01/temporal-small-native-t1.json",
     "codegen-sf01/temporal-small-interpreted-t1.json"),
    ("LDBC SF1 interpreted t1", "native-sf1/ldbc-native-t1.json",
     "head-sf1/ldbc-interpreted-t1.json"),
    ("LDBC SF1 interpreted t4", "native-sf1/ldbc-native-t4.json",
     "head-sf1/ldbc-interpreted-t4.json"),
    ("LDBC SF1 interpreted t7", "native-sf1/ldbc-native-t7.json",
     "head-sf1/ldbc-interpreted-t7.json"),
    ("LDBC SF1 eager t1", "native-sf1/ldbc-native-t1.json", "codegen-sf1/ldbc-eager-t1.json"),
    ("LDBC SF1 eager t7", "native-sf1/ldbc-native-t7.json", "codegen-sf1/ldbc-eager-t7.json"),
    ("LDBC SF1 adaptive t1", "native-sf1/ldbc-native-t1.json",
     "codegen-sf1/ldbc-adaptive-t1.json"),
    ("LSQB short interpreted t1", "native-sf1/lsqb-native-t1.json",
     "head-sf1/lsqb-interpreted-t1.json"),
    ("LSQB short interpreted t7", "native-sf1/lsqb-native-t7.json",
     "head-sf1/lsqb-interpreted-t7.json"),
    ("LSQB short eager t1", "native-sf1/lsqb-native-t1.json", "codegen-sf1/lsqb-eager-t1.json"),
    ("LSQB long interpreted t1", "lsqb-long/native-t1.json", "lsqb-long/interpreted-t1.json"),
    ("LSQB long interpreted t7", "lsqb-long/native-t7.json", "lsqb-long/interpreted-t7.json"),
    ("temporal-medium interpreted t1", "native-sf1/temporal-medium-native-t1.json",
     "head-sf1/temporal-medium-interpreted-t1.json"),
    ("temporal-medium interpreted t7", "native-sf1/temporal-medium-native-t7.json",
     "head-sf1/temporal-medium-interpreted-t7.json"),
    ("types-medium interpreted t1 (core)", "types-medium/native-t1.json",
     "types-medium/interpreted-t1.json"),
    ("types-medium eager t1 (core)", "types-medium/native-t1.json", "types-medium/eager-t1.json"),
    ("coverage LDBC SF1 (cold, 1 run)", "coverage/ldbc-sf1-native.json",
     "coverage/ldbc-sf1-interpreted.json"),
    ("coverage LSQB (cold, 1 run)", "coverage/lsqb-sf1-native.json",
     "coverage/lsqb-sf1-interpreted.json"),
]
RATIOS = [
    ("trees SF0.1 t1 B1/B0", "trees-sf01/b0-t1.json", "trees-sf01/b1-t1.json"),
    ("trees SF0.1 t1 HEAD/B1", "trees-sf01/b1-t1.json", "trees-sf01/head-t1.json"),
    ("trees SF0.1 t1 HEAD/B0", "trees-sf01/b0-t1.json", "trees-sf01/head-t1.json"),
    ("trees SF0.1 t4 B1/B0", "trees-sf01/b0-t4.json", "trees-sf01/b1-t4.json"),
    ("trees SF0.1 t4 HEAD/B1", "trees-sf01/b1-t4.json", "trees-sf01/head-t4.json"),
    ("trees SF0.1 t4 HEAD/B0", "trees-sf01/b0-t4.json", "trees-sf01/head-t4.json"),
    ("trees SF1 t1 HEAD/B0", "tree-sf1/b0-t1.json", "tree-sf1/head-t1.json"),
    ("drift: repeat/first HEAD SF0.1 t1", "head-sf01/interpreted-t1.json",
     "repeat-a/interpreted-t1.json"),
    ("drift: shared-2/shared-1 Ladybug4j", "shared-cell-1/interpreted-t1.json",
     "shared-cell-2/interpreted-t1.json"),
    ("drift: shared-2/shared-1 native", "shared-cell-1/native-t1.json",
     "shared-cell-2/native-t1.json"),
    ("SF0.1 eager/interpreted t1", "head-sf01/interpreted-t1.json", "codegen-sf01/eager-t1.json"),
    ("SF0.1 eager/interpreted t4", "head-sf01/interpreted-t4.json", "codegen-sf01/eager-t4.json"),
    ("SF0.1 tiered/interpreted t1", "head-sf01/interpreted-t1.json",
     "codegen-sf01/tiered-t1.json"),
    ("SF0.1 adaptive/interpreted t1", "head-sf01/interpreted-t1.json",
     "codegen-sf01/adaptive-t1.json"),
    ("SF0.1 t4/t1 Ladybug4j", "head-sf01/interpreted-t1.json", "head-sf01/interpreted-t4.json"),
    ("SF0.1 t4/t1 native", "native-sf01/native-t1.json", "native-sf01/native-t4.json"),
    ("types-small eager/interpreted t1", "types-small/interpreted-t1.json",
     "types-small/eager-t1.json"),
    ("LDBC SF1 eager/interpreted t1", "head-sf1/ldbc-interpreted-t1.json",
     "codegen-sf1/ldbc-eager-t1.json"),
    ("LDBC SF1 eager/interpreted t7", "head-sf1/ldbc-interpreted-t7.json",
     "codegen-sf1/ldbc-eager-t7.json"),
    ("LDBC SF1 adaptive/interpreted t1", "head-sf1/ldbc-interpreted-t1.json",
     "codegen-sf1/ldbc-adaptive-t1.json"),
    ("LSQB short eager/interpreted t1", "head-sf1/lsqb-interpreted-t1.json",
     "codegen-sf1/lsqb-eager-t1.json"),
    ("types-medium eager/interpreted t1", "types-medium/interpreted-t1.json",
     "types-medium/eager-t1.json"),
    ("GC parallel/G1", "gc-sf01/g1.json", "gc-sf01/parallel.json"),
    ("GC ZGC/G1", "gc-sf01/g1.json", "gc-sf01/zgc.json"),
    ("GC G1 fixed 2g/G1", "gc-sf01/g1.json", "gc-sf01/g1-fixed-2g.json"),
]


def report(out: Path) -> dict:
    """The tables of design D9 that the fetched results of one profile support."""
    result: dict = {"state": read(out / "state.json"), "stability": read(out / "stability.json"),
                    "trees": read(out / "trees.json"), "gaps": {}, "ratios": {}, "cold": {},
                    "load": {}, "memory": {}}
    for label, native_path, java_path in GAPS:
        nat, lb = read(out / native_path), read(out / java_path)
        if nat and lb:
            result["gaps"][label] = compare(nat, lb)
    for label, base, other in RATIOS:
        a, b = read(out / base), read(out / other)
        if a and b:
            result["ratios"][label] = ratio(a, b)
    if (out / "cold-start").is_dir():
        native, head, aot = (cold(read(out / "cold-start" / f"{name}.json"))
                             for name in ("native", "head", "head-aot"))
        result["cold"] = {"perQueryMs": {q: {"native": native.get(q), "head": head.get(q),
                                             "headAot": aot.get(q)} for q in head},
                          "geomeanMs": {"native": geomean(list(native.values())),
                                        "head": geomean(list(head.values())),
                                        "headAot": geomean(list(aot.values()))}}
    for path in sorted(out.rglob("java.json")):
        lb, nat = read(path), read(path.with_name("native.json"))
        if lb is None:
            continue
        eager = read(path.with_name("eager.json"))
        result["load"][str(path.parent.relative_to(out))] = {
            engine: [{"status": run.get("status"),
                      "executionsPerSecond": run.get("executionsPerSecond"),
                      "peakRssBytes": run.get("peakRssBytes")}
                     for run in (doc or {}).get("runs") or []]
            for engine, doc in (("ladybug4j", lb), ("native", nat), ("eager", eager)) if doc}
    for label in ("head-sf01/interpreted-t1.json", "head-sf1/ldbc-interpreted-t1.json",
                  "types-small/interpreted-t1.json", "types-medium/interpreted-t1.json"):
        document = read(out / label)
        if document:
            heap = [(e.get("memory") or [{}])[0].get("heapAllocatedBytesPerExecution")
                    for e in entries(document).values() if e.get("memory")]
            rss = [max((m or {}).get("peakRssBytes") or 0 for m in e["memory"])
                   for e in entries(document).values() if e.get("memory")]
            heap = [h for h in heap if h]
            result["memory"][label] = {
                "medianHeapBytesPerExecution": statistics.median(heap) if heap else None,
                "maxHeapBytesPerExecution": max(heap) if heap else None,
                "maxPeakRssBytes": max(rss) if rss else None}
    return result


def markdown(result: dict) -> str:
    def number(value, digits=2):
        return f"{value:.{digits}f}" if isinstance(value, (int, float)) else "-"

    state = result.get("state") or {}
    stability = result.get("stability") or {}
    lines = ["# Checkpoint report (change 124.1)", "",
             f"Profile {state.get('profile')}; stable: {stability.get('stable')} "
             f"{stability.get('reasons') or ''}; drops: {state.get('drops')}", "",
             "## Gap to native (geometric mean of warm medians, Ladybug4j / native)", "",
             "| Cell | Queries | Gap | Disagreements with native |", "|---|---:|---:|---:|"]
    for label, gap in result["gaps"].items():
        lines.append(f"| {label} | {gap['queries']} | {number(gap['geomeanGap'])} | "
                     f"{len(gap['mismatches'])} |")
    lines += ["", "## Ratios (geometric mean, other / base)", "",
              "| Comparison | Queries | Ratio |", "|---|---:|---:|"]
    for label, value in result["ratios"].items():
        lines.append(f"| {label} | {value['queries']} | {number(value['geomean'], 3)} |")
    if result["cold"]:
        geo = result["cold"]["geomeanMs"]
        lines += ["", "## Cold start (open + prepare + first execution, geometric mean ms)", "",
                  f"native {number(geo['native'], 1)}, Ladybug4j {number(geo['head'], 1)}, "
                  f"Ladybug4j with AOT cache {number(geo['headAot'], 1)}"]
    if result["memory"]:
        lines += ["", "## Memory (per query, measured window)", "",
                  "| Cell | Median heap B/exec | Max heap B/exec | Max peak RSS MB |",
                  "|---|---:|---:|---:|"]
        for label, value in result["memory"].items():
            rss = value["maxPeakRssBytes"]
            lines.append(f"| {label} | {number(value['medianHeapBytesPerExecution'], 0)} | "
                         f"{number(value['maxHeapBytesPerExecution'], 0)} | "
                         f"{number(rss / 2**20 if rss else None, 0)} |")
    if result["load"]:
        lines += ["", "## Load (executions per second)", "",
                  "| Cell | Ladybug4j | Native | Ladybug4j eager |", "|---|---:|---:|---:|"]
        for label, value in result["load"].items():
            def eps(engine):
                runs = value.get(engine) or []
                return ", ".join(number(r["executionsPerSecond"], 1) for r in runs) or "-"
            lines.append(f"| {label} | {eps('ladybug4j')} | {eps('native')} | {eps('eager')} |")
    return "\n".join(lines) + "\n"


def report_self_test() -> list[str]:
    """The offline check of `report` over a small fixture results tree: one table of each kind, a
    list-valued JSON file where a runner document is expected, and a gap cell whose Ladybug4j half
    is missing."""
    import tempfile

    def entry(name, rows, checksum, median, heap=None):
        return {"name": name, "status": "ok", "rows": rows, "unorderedChecksum": checksum,
                "warm": {"medianNanos": median, "p95Nanos": median * 1.5},
                "cold": [{"totalNanos": median * 10}],
                "memory": [{"heapAllocatedBytesPerExecution": heap, "peakRssBytes": 2 << 20,
                            "nativeReservedBytes": 0}] if heap else []}

    def doc(*queries):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": list(queries)}

    files = {
        "state.json": {"profile": "checkpoint-a", "drops": []},
        "stability.json": {"stable": True, "reasons": []},
        "native-sf01/native-t1.json": doc(entry("q1", 5, "aa", 1_000_000),
                                          entry("q2", 7, "bb", 2_000_000)),
        "head-sf01/interpreted-t1.json": doc(entry("q1", 5, "aa", 4_000_000, heap=100),
                                             entry("q2", 8, "cc", 1_000_000, heap=300)),
        "head-sf01/interpreted-t4.json": doc(entry("q1", 5, "aa", 2_000_000)),
        "native-sf01/native-t4.json": [{"benchmark": "a JMH list, not a runner document"}],
        "shared-cell-1/native-t1.json": doc(entry("q1", 5, "aa", 1_000_000)),
        "cold-start/native.json": doc(entry("q1", 5, "aa", 1_000_000)),
        "cold-start/head.json": doc(entry("q1", 5, "aa", 3_000_000)),
        "cold-start/head-aot.json": doc(entry("q1", 5, "aa", 2_000_000)),
        "load-sf01/interactive/java.json": {"runs": [{"status": "ok",
                                                      "executionsPerSecond": 50.0,
                                                      "peakRssBytes": 1}]},
        "load-sf01/interactive/native.json": {"runs": [{"status": "ok",
                                                        "executionsPerSecond": 200.0,
                                                        "peakRssBytes": 2}]},
        "load-sf01/analytic/java.json": [1, 2],
    }
    problems = []

    def expect(condition, message):
        if not condition:
            problems.append(f"checkpoint report: {message}")

    with tempfile.TemporaryDirectory() as directory:
        out = Path(directory)
        for name, content in files.items():
            (out / name).parent.mkdir(parents=True, exist_ok=True)
            (out / name).write_text(json.dumps(content))
        try:
            result = report(out)
            text = markdown(result)
        except Exception as failure:  # noqa: BLE001 - the check reports any crash as a problem
            return [f"checkpoint report: fails on the fixture tree: "
                    f"{type(failure).__name__}: {failure}"]
    gap = result["gaps"].get("SF0.1 interpreted t1")
    expect(list(result["gaps"]) == ["SF0.1 interpreted t1"],
           f"gap cells {list(result['gaps'])}; the missing pair and the list file build none")
    if gap:
        expect(gap["queries"] == 1 and abs(gap["geomeanGap"] - 4.0) < 1e-9,
               f"gap {gap['geomeanGap']} over {gap['queries']} queries, expected 4.0 over 1")
        expect(gap["mismatches"] == [{"query": "q2", "native": [7, "bb"],
                                      "ladybug4j": [8, "cc"]}],
               f"mismatches {gap['mismatches']}")
        expect(not any("gap" in row for row in gap["rows"] if row["query"] == "q2"),
               "a disagreeing query has a timing")
    t4 = result["ratios"].get("SF0.1 t4/t1 Ladybug4j")
    expect(list(result["ratios"]) == ["SF0.1 t4/t1 Ladybug4j"],
           f"ratio cells {list(result['ratios'])}; the list file builds none")
    if t4:
        expect(abs(t4["geomean"] - 0.5) < 1e-9, f"t4/t1 ratio {t4['geomean']}, expected 0.5")
    geo = (result["cold"] or {}).get("geomeanMs") or {}
    expected_cold = {"native": 10.0, "head": 30.0, "headAot": 20.0}
    expect(geo.keys() == expected_cold.keys()
           and all(abs(geo[k] - v) < 1e-9 for k, v in expected_cold.items()),
           f"cold start {geo}")
    expect(list(result["load"]) == ["load-sf01/interactive"]
           and result["load"]["load-sf01/interactive"]["native"][0]["executionsPerSecond"]
           == 200.0, f"load cells {result['load']}")
    memory = result["memory"].get("head-sf01/interpreted-t1.json") or {}
    expect(memory.get("medianHeapBytesPerExecution") == 200
           and memory.get("maxHeapBytesPerExecution") == 300
           and memory.get("maxPeakRssBytes") == 2 << 20, f"memory {memory}")
    for heading in ("## Gap to native", "## Ratios", "## Cold start", "## Memory", "## Load"):
        expect(heading in text, f"the markdown has no {heading} table")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description="change 124.1 checkpoint session")
    parser.add_argument("command", nargs="?", default="run", choices=["run", "report"])
    parser.add_argument("--profile", choices=sorted(PROFILES))
    parser.add_argument("--results", type=Path)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--jdk", type=Path, default=kit.DEFAULT_JDK)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--only", help="comma-separated phase names to run (testing only)")
    args = parser.parse_args()
    if args.command == "report":
        out = args.out or args.results
        result = report(out)
        kit.write_json(out / "report.json", result)
        (out / "report.md").write_text(markdown(result))
        print(f"report written to {out / 'report.md'}")
        return 0
    if not args.profile or not args.results:
        parser.error("run needs --profile and --results")
    only = set(args.only.split(",")) if args.only else None
    return Checkpoint(args.results, args.jdk, args.dry_run, args.profile, only).run()


if __name__ == "__main__":
    sys.exit(main())
