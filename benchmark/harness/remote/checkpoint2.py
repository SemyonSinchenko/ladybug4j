#!/usr/bin/env python3
"""The second performance checkpoint of change 124.10 (design D1-D11), stdlib only.

Runs on a dedicated instance inside tmux, from the synced repository after provision.sh, on top of
the change 124.1 kit (checkpoint.py: phases with bounds, the drop order, resumable steps,
calibrations, the shared cell):

    python3 benchmark/harness/remote/checkpoint2.py --profile checkpoint2-a \
        --results ~/session-124-10-checkpoint2-a
    python3 benchmark/harness/remote/checkpoint2.py --profile checkpoint2-b \
        --results ~/session-124-10-checkpoint2-b
    python3 benchmark/harness/remote/checkpoint2.py restore-idle --results <results>
    python3 benchmark/harness/remote/checkpoint2.py report --out <fetched results>

Profile A answers fixed cost, concurrency, memory, the JVM and the environment on LDBC SF0.1 and
SF1; profile B answers per-row work, storage and code generation on the typed experiment, the
fan-out ladder, LDBC SF1, LSQB SF1 and temporal `medium` and `large` (design D1). Every phase names
the hypothesis families it feeds (FAMILIES).

Idle states (design D2): the session records the CPU idle states before it changes them, disables
C1E and C6 for the measured cells, records the states before and after every phase, and restores
the recorded initial states when it ends, fails or is stopped. A session stopped without restoring
(a killed tmux, a reboot) is restored by the next start of the kit before any phase, and by
`restore-idle`. Phase `idle` measures default against shallow states on purpose.

    --dry-run   laptop correctness check: SF0.1, temporal tiny, types-tiny and the fan-out ladder,
                short settings, no trees, profilers, JMH grids or idle-state changes
"""

from __future__ import annotations

import argparse
import json
import math
import shutil
import signal
import statistics
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import attribution  # noqa: E402
import checkpoint as base  # noqa: E402
import scale_map  # noqa: E402
import session as kit  # noqa: E402

REPO = kit.REPO
DATASETS = kit.DATASETS
WORKLOAD = base.WORKLOAD
LDBC_QUERIES = base.LDBC_QUERIES
TYPES_QUERIES = base.TYPES_QUERIES
TEMPORAL_QUERIES = base.TEMPORAL_QUERIES
FANOUT_QUERIES = WORKLOAD / "fanout/fanout.queries.json"
SESSION_BOUND_SECONDS = 15 * 3600
# Design D3: 104.7, before 124.8, before 124.9; HEAD is the synced tree.
TREES = {"t1047": "2544e2e", "pre1248": "30d5479", "pre1249": "5692753"}
TREE_ORDER = ["t1047", "pre1248", "pre1249", "head"]
# Design D6, maintainer decision 2026-11-13: the 10 worst SF0.1 t1 gaps of the 124.1 report and
# two short representative queries.
JMH_QUERIES = ["q01", "q02", "q03", "q04", "q07", "q08", "q09", "q10", "q17", "q20", "q23", "q26"]
SUBSET = base.JMH_QUERIES  # q01 q03 q08 q09 q17 q20 q26: the idle-state matrix and the GC cells
SERIES_QUERIES = ["q01", "q02", "q03", "q08", "q09", "q17", "q20", "q26"]
SHALLOW_DISABLED = ("C1E", "C6")
REGION_CHUNKS = [65536, 262144, 524288, 1048576]
BUDGETS = ["512m", "1g", "2g", "4g", None]
GC_VARIANTS = {"g1": ["-XX:+UseG1GC"], "parallel": ["-XX:+UseParallelGC"],
               "zgc": ["-XX:+UseZGC"], "shenandoah": ["-XX:+UseShenandoahGC"]}
HEAPS = {"default": [], "1g": ["-Xms1g", "-Xmx1g"], "4g": ["-Xms4g", "-Xmx4g"]}
JIT_VARIANTS = {"c1-only": ["-XX:TieredStopAtLevel=1"], "no-superword": ["-XX:-UseSuperWord"]}
ADAPTIVE_THRESHOLDS = [1000, 10000, 100000]
MICRO_JMH = "KernelLoopBenchmark|CompareToBitmaskBenchmark|IdFillBenchmark"
MODULE_JMH = (r"^io\.github\.semyonsinchenko\.ladybug4j\."
              r"(common|storage|function|expression|codegen|processor|main)\."
              r"(?!LdbcExecution|KernelLoop|CompareToBitmask|BitUnpack|IdFill)")
TYPED_SCALES = ("small", "medium", "large")

# Runner settings (design D8); MEASURE and TYPED are the 124.1 settings.
MEASURE = base.MEASURE
TYPED = base.TYPED
SUBSET_MEASURE = ["--forks", "1", "--warmup-min", "5s", "--warmup-max", "20s", "--runs", "20",
                  "--measure-max", "40s", "--fork-timeout", "900s"]
SERIES = ["--forks", "1", "--warmup-min", "0s", "--warmup-max", "1ms", "--window", "1",
          "--runs", "2000", "--measure-max", "120s", "--fork-timeout", "900s"]
DRY = base.DRY

# Phases: (name, bound minutes, protected). Expected minutes are design D8's "Expected" column,
# recalibrated in task 4.3: gaps-a from the 124.1 per-pass times (about 8-10 minutes per engine
# and setting), datasets-b from the attended typed `large` build (42 minutes, done before the
# session).
PROFILES = {
    "checkpoint2-a": {
        "phases": [("build", 50, True), ("datasets", 30, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("gaps-a", 180, True), ("trees", 130, False),
                   ("memory", 150, False), ("calibration-2", 25, True), ("execution", 160, False),
                   ("jvm", 90, False), ("cold-warm", 60, False), ("idle", 60, False),
                   ("recordings-a", 100, False), ("jmh-a", 100, False), ("repeat-a", 20, True),
                   ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("idle", 40), ("jvm:shenandoah", 12), ("trees:round-2", 50), ("jmh-a:t4", 38),
                  ("memory:chunks", 15), ("execution:sf1", 25)],
        "trees": TREES,
    },
    "checkpoint2-b": {
        "phases": [("build", 40, True), ("datasets", 240, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("coverage-b", 80, True), ("typed", 300, True),
                   ("fanout", 45, False), ("calibration-2", 25, True), ("micro-jmh", 130, False),
                   ("profiles-b", 100, False), ("codegen", 70, False),
                   ("lsqb-temporal", 150, False), ("recordings-b", 60, False),
                   ("repeat-b", 20, True), ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("recordings-b", 40), ("codegen:adaptive", 25), ("lsqb-temporal:t7", 50),
                  ("profiles-b:medium", 35), ("fanout:t4", 15)],
        "trees": {},
    },
    # Added 2026-11-13 at the maintainer's invitation to use B's time after its main session:
    # every measured phase is droppable, and `--end-by` stops the session before shutdown.
    "checkpoint2-b-extra": {
        "phases": [("build", 30, True), ("calibration-1", 25, True), ("trees-typed", 40, False),
                   ("idle-b", 40, False), ("memory-large", 45, False),
                   ("typed-large-repeat", 35, False), ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("typed-large-repeat", 30), ("memory-large", 40), ("idle-b", 32)],
        "trees": {"pre1249": TREES["pre1249"]},
    },
}
EXPECTED = {
    "checkpoint2-a": {"build": 25, "datasets": 10, "calibration-1": 3, "shared-cell-1": 6,
                      "gaps-a": 160, "trees": 100, "memory": 120, "calibration-2": 3,
                      "execution": 120, "jvm": 70, "cold-warm": 45, "idle": 40,
                      "recordings-a": 75, "jmh-a": 75, "repeat-a": 10, "calibration-closing": 3},
    "checkpoint2-b": {"build": 15, "datasets": 10, "calibration-1": 3, "shared-cell-1": 6,
                      "coverage-b": 50, "typed": 240, "fanout": 30, "calibration-2": 3,
                      "micro-jmh": 100, "profiles-b": 75, "codegen": 50, "lsqb-temporal": 100,
                      "recordings-b": 40, "repeat-b": 10, "calibration-closing": 3},
    "checkpoint2-b-extra": {"build": 10, "calibration-1": 3, "trees-typed": 22, "idle-b": 32,
                            "memory-large": 40, "typed-large-repeat": 30,
                            "calibration-closing": 3},
}
# The hypothesis families each phase feeds (design "Hypothesis families").
FAMILIES = {
    "gaps-a": ["FC1", "EM1"], "trees": ["TR1"], "memory": ["MM1", "MM2", "MM3"],
    "execution": ["EM1", "EM2", "EM3"], "jvm": ["MM4", "JV2"], "cold-warm": ["JV1"],
    "idle": ["EN1"], "recordings-a": ["FC1", "FC2", "EM2"], "jmh-a": ["FC1", "CG1"],
    "typed": ["PR1", "PR2", "CG1"], "fanout": ["PR5"], "micro-jmh": ["PR3", "PR4"],
    "profiles-b": ["PR1", "PR2"], "codegen": ["CG1", "CG2"], "lsqb-temporal": ["PR1", "PR5"],
    "recordings-b": ["PR1", "FC2"], "trees-typed": ["TR1", "PR2"], "idle-b": ["EN1"],
    "memory-large": ["MM2"], "typed-large-repeat": ["PR2"],
}


def profile_problems() -> list[str]:
    """The offline consistency check of both profiles, with the 124.1 rules, plus: every phase has
    a session handler, every measured phase names its families, and the expected minutes fit the
    15-hour bound."""
    problems = []
    for name, profile in PROFILES.items():
        phases = [phase for phase, _, _ in profile["phases"]]
        protected = {phase for phase, _, keep in profile["phases"] if keep}
        if len(set(phases)) != len(phases):
            problems.append(f"{name}: duplicate phase names")
        for phase in phases:
            if phase not in EXPECTED[name]:
                problems.append(f"{name}: phase {phase} has no expected duration")
            if not hasattr(Checkpoint2, "phase_" + phase.replace("-", "_")):
                problems.append(f"{name}: phase {phase} has no handler")
            if phase not in protected | {"datasets", "build"} and phase not in FAMILIES:
                problems.append(f"{name}: phase {phase} names no hypothesis family")
        for item, _ in profile["drops"]:
            stem = item.split(":")[0]
            if stem not in phases and stem not in profile.get("tags", []):
                problems.append(f"{name}: drop item {item} names no phase or tag")
            if stem in protected:
                problems.append(f"{name}: drop item {item} names a never-dropped phase")
        if sum(EXPECTED[name].values()) * 60 > SESSION_BOUND_SECONDS:
            problems.append(f"{name}: the expected minutes exceed the session bound")
    return problems


# ---- idle states (design D2) ----

CPU_ROOT = Path("/sys/devices/system/cpu")


def idle_states(root: Path = CPU_ROOT) -> dict | None:
    """The idle states of every CPU: {"names": [...], "disabled": {cpu: [flag per state]}}, or
    None when the system exposes no cpuidle directory."""
    cpus = sorted((path for path in root.glob("cpu[0-9]*") if (path / "cpuidle").is_dir()),
                  key=lambda path: int(path.name[3:]))
    if not cpus:
        return None
    states = sorted((cpus[0] / "cpuidle").glob("state[0-9]*"), key=lambda p: int(p.name[5:]))
    names = [(state / "name").read_text().strip() for state in states]
    disabled = {}
    for cpu in cpus:
        disabled[cpu.name] = [int((cpu / "cpuidle" / state.name / "disable").read_text().strip())
                              for state in states]
    return {"names": names, "disabled": disabled}


def write_idle_states(target: dict, root: Path = CPU_ROOT) -> None:
    """Writes the disable flag of every CPU and state of `target` (needs passwordless sudo)."""
    lines = []
    for cpu, flags in target["disabled"].items():
        for index, flag in enumerate(flags):
            lines.append(f"echo {flag} > {root / cpu / 'cpuidle' / f'state{index}' / 'disable'}")
    subprocess.run(["sudo", "sh", "-c", "\n".join(lines)], check=True, timeout=120)


def shallow(states: dict) -> dict:
    """`states` with C1E and C6 disabled on every CPU, the other flags unchanged."""
    indexes = [i for i, name in enumerate(states["names"]) if name in SHALLOW_DISABLED]
    disabled = {cpu: [1 if i in indexes else flag for i, flag in enumerate(flags)]
                for cpu, flags in states["disabled"].items()}
    return {"names": states["names"], "disabled": disabled}


def summary(states: dict | None) -> dict | None:
    """The compact label of a cell: per state name, the CPUs on which it is disabled ("all",
    "none", or a count)."""
    if states is None:
        return None
    label = {}
    cpus = len(states["disabled"])
    for index, name in enumerate(states["names"]):
        count = sum(flags[index] for flags in states["disabled"].values())
        label[name] = "all" if count == cpus else "none" if count == 0 else f"{count}/{cpus}"
    return label


class IdleControl:
    """The session's idle-state record and changes, persisted in the results directory so that a
    stopped session is restored on the next start (perf-harness "Session idle-state record")."""

    def __init__(self, results: Path, enabled: bool, log, root: Path = CPU_ROOT,
                 writer=write_idle_states):
        self.initial_file = results / "idle-initial.json"
        self.record_file = results / "idle-record.json"
        self.enabled = enabled
        self.log = log
        self.root = root
        self.writer = writer

    def record(self, event: str, states: dict | None = None) -> None:
        record = kit.read_json(self.record_file, {"events": [], "applied": False})
        current = idle_states(self.root) if states is None else states
        record["events"].append({"at": kit.now(), "event": event, "states": summary(current)})
        if event in ("apply-shallow", "apply-default"):
            record["applied"] = event == "apply-shallow"
        if event.startswith("restore"):
            record["applied"] = False
        kit.write_json(self.record_file, record)

    def start(self) -> None:
        """Records the initial states once, restores them first if an earlier start left its
        changes in place, then disables C1E and C6."""
        current = idle_states(self.root)
        if current is None or not self.enabled:
            self.record("start-unchanged", current)
            return
        record = kit.read_json(self.record_file, {"events": [], "applied": False})
        if not self.initial_file.is_file():
            kit.write_json(self.initial_file, current)
        elif record["applied"]:
            self.writer(kit.read_json(self.initial_file), self.root)
            self.record("restore-after-stop")
            self.log("idle states: restored the initial states left changed by a stopped session")
        self.apply_shallow()

    def apply_shallow(self) -> None:
        if not self.enabled or not self.initial_file.is_file():
            return
        self.writer(shallow(kit.read_json(self.initial_file)), self.root)
        self.record("apply-shallow")

    def apply_default(self) -> None:
        if not self.enabled or not self.initial_file.is_file():
            return
        self.writer(kit.read_json(self.initial_file), self.root)
        self.record("apply-default")

    def restore(self, event: str = "restore-at-end") -> None:
        if not self.enabled or not self.initial_file.is_file():
            return
        self.writer(kit.read_json(self.initial_file), self.root)
        self.record(event)
        self.log("idle states: restored the initial states")

    def label(self) -> dict | None:
        return summary(idle_states(self.root))


class Stopped(kit.SessionStop):
    """The operator stopped the session (SIGTERM or SIGHUP, as `tmux kill-session` sends)."""


def stop_on_signal(signum, _frame):
    raise Stopped(f"signal {signal.Signals(signum).name}")


# ---- the session ----


class Checkpoint2(base.Checkpoint):
    def __init__(self, results: Path, jdk: Path, dry_run: bool, profile: str,
                 only: set[str] | None = None, end_by: float | None = None):
        # The base constructor and its drop planning look the profile up in the 124.1 tables;
        # registering the 124.10 profile there keeps one implementation of both.
        base.PROFILES.setdefault(profile, PROFILES[profile])
        base.EXPECTED.setdefault(profile, EXPECTED[profile])
        super().__init__(results, jdk, dry_run, profile, only)
        self.idle = IdleControl(results, not dry_run, self.log)
        if end_by is not None:
            self.state.setdefault("endByEpoch", end_by)

    def remaining(self) -> float:
        left = SESSION_BOUND_SECONDS - (time.time() - self.state["startedEpoch"])
        if self.state.get("endByEpoch"):
            left = min(left, self.state["endByEpoch"] - time.time())
        return left

    def run(self) -> int:
        self.results.mkdir(parents=True, exist_ok=True)
        signal.signal(signal.SIGTERM, stop_on_signal)
        signal.signal(signal.SIGHUP, stop_on_signal)
        try:
            self.idle.start()
            return super().run()
        finally:
            self.idle.restore("restore-at-end" if not self.state.get("stopped")
                              else "restore-at-stop")

    def run_named(self, name: str, bound: float) -> None:
        record = self.state["phases"].setdefault(name, {"name": name})
        record.setdefault("idle", []).append({"before": self.idle.label()})
        record["families"] = FAMILIES.get(name, [])
        self.save()
        if self.state.get("endByEpoch"):
            # A wall-clock end (`--end-by`) caps every phase, protected ones included.
            bound = max(0.0, min(bound, self.state["endByEpoch"] - time.time()))
        try:
            super().run_named(name, bound)
        finally:
            record = self.state["phases"][name]
            record["idle"][-1]["after"] = self.idle.label()
            self.save()

    # ---- helpers ----

    def cell_options(self, options: list[str]) -> list[str]:
        return DRY if self.dry else options

    def wide_or(self, threads: int) -> int:
        return self.wide() if threads == 7 else threads

    def subset(self, name: str, source: Path, names) -> Path:
        return base.subset(self.results / "queries" / f"{name}.queries.json", source, set(names))

    def interleaved(self, cells: list, order: int) -> None:
        """Runs `cells` (callables) in order, or reversed for an odd `order` (design D3)."""
        for cell in (cells if order % 2 == 0 else cells[::-1]):
            cell()

    def engines(self, label: str, db: Path, queries: Path, threads: int, options: list[str],
                out: Path, modes: tuple[str, ...], native: bool, order: int,
                extra: list[str] | None = None) -> None:
        """Native and Ladybug4j cells of one setting, interleaved, alternating the first."""
        cells = []
        if native:
            cells.append(lambda: self.native_cell(f"{label}-native-t{threads}", db, queries,
                                                  threads, options,
                                                  out / f"native-t{threads}.json"))
        for mode in modes:
            cells.append(lambda mode=mode: self.bench(
                f"{label}-{mode}-t{threads}", db, queries, mode, threads,
                [*options, *(extra or [])], out / f"{mode}-t{threads}.json"))
        self.interleaved(cells, order)

    def write_label(self, path: Path, **facts) -> None:
        kit.write_json(path, {"idle": self.idle.label(), **facts})

    # ---- build and datasets ----

    def phase_datasets(self) -> None:
        python = [sys.executable, str(kit.DATASETS_PY)]
        self.ensure_dataset("ldbc-sf0.1", python + ["ldbc", "--scale", "0.1"], 1800)
        self.ensure_dataset("temporal-tiny", python + ["temporal", "--scale", "tiny"], 600)
        if self.dry:
            self.build_types("tiny")
            self.ensure_fanout()
            return
        # Calibrations use temporal small (124.1 D7).
        self.ensure_dataset("temporal-small", python + ["temporal", "--scale", "small"], 1800)
        self.ensure_dataset("ldbc-sf1", python + ["ldbc", "--scale", "1"], 7200)
        if self.profile_name == "checkpoint2-a":
            return
        self.ensure_dataset("lsqb-sf1", python + ["hf", "lsqb-sf1"], 3600)
        self.ensure_dataset("temporal-medium", python + ["temporal", "--scale", "medium"], 1800)
        self.ensure_dataset("temporal-large", python + ["temporal", "--scale", "large"], 3600)
        self.build_types("small")
        self.build_types("medium")
        self.ensure_fanout()
        # Typed large: about 2.5 hours; maintainer decision 2026-11-13 builds it attended before
        # the session, so here it is normally present. A failed build skips the large cells.
        if not dataset("types-large").is_file():
            self.step("dataset-types-large", python + ["types", "--scale", "large"], 6 * 3600)

    def ensure_fanout(self) -> None:
        if dataset("fanout").is_file():
            self.log("dataset fanout: present")
            return
        self.step("dataset-fanout", [sys.executable, str(kit.DATASETS_PY), "fanout"], 1800)

    # ---- profile A ----

    def phase_gaps_a(self) -> None:
        """FC1, EM1: native, interpreted and eager at SF0.1 1/2/4/7 and SF1 1/4/7 workers; every
        Ladybug4j cell carries the execution series and the phase split."""
        out = self.results / "gaps-a"
        plan = [("sf0.1", 1)] if self.dry else [("sf0.1", 1), ("sf0.1", 2), ("sf0.1", 4),
                                                 ("sf0.1", 7), ("sf1", 1), ("sf1", 4), ("sf1", 7)]
        for order, (scale, threads) in enumerate(plan):
            threads = self.wide_or(threads)
            forks = 2 if threads == 1 and scale == "sf0.1" else 1
            # SF1 eager runs at 1 worker only; it costs a full SF1 pass per setting.
            modes = ("interpreted", "eager") if scale == "sf0.1" or threads == 1 else \
                ("interpreted",)
            self.engines(f"gaps-{scale}", dataset(f"ldbc-{scale}"), LDBC_QUERIES, threads,
                         self.cell_options(["--forks", str(forks), *MEASURE]),
                         out / scale, modes, True, order)

    def phase_trees(self) -> None:
        """TR1: four trees at SF0.1 1 and 4 workers and SF1 1 worker, two rounds, the tree order
        reversed in the second."""
        out = self.results / "trees"
        cells = [("sf0.1", 1)] if self.dry else [("sf0.1", 1), ("sf0.1", 4), ("sf1", 1)]
        rounds = [1] if self.dry or self.dropped("trees:round-2") else [1, 2]
        for round_number in rounds:
            order = TREE_ORDER if round_number == 1 else TREE_ORDER[::-1]
            for scale, threads in cells:
                for label in order:
                    jar = self.tree_jar(label)
                    if jar is None:
                        self.log(f"trees: tree {label} missing, skipped")
                        continue
                    self.bench(f"trees-r{round_number}-{scale}-{label}-t{threads}",
                               dataset(f"ldbc-{scale}"), LDBC_QUERIES, "interpreted", threads,
                               self.cell_options(["--forks", "1", *MEASURE]),
                               out / f"round-{round_number}" / scale / f"{label}-t{threads}.json",
                               jar=jar)

    def phase_memory(self) -> None:
        """MM1: region against owner arenas; MM3: region chunk sizes; MM2: memory budgets; NMT
        summaries of one region and one owner cell."""
        out = self.results / "memory"
        plan = [("sf0.1", 1)] if self.dry else [("sf0.1", 1), ("sf0.1", 4), ("sf0.1", 7),
                                                 ("sf1", 4)]
        for order, (scale, threads) in enumerate(plan):
            threads = self.wide_or(threads)
            cells = [lambda mode=mode, extra=extra: self.bench(
                f"memory-{scale}-{mode}-t{threads}", dataset(f"ldbc-{scale}"), LDBC_QUERIES,
                "interpreted", threads, self.cell_options(["--forks", "1", *MEASURE]) + extra,
                out / "region" / scale / f"{mode}-t{threads}.json")
                for mode, extra in (("region", []), ("owner", ["--no-execution-region"]))]
            self.interleaved(cells, order)
        subset12 = self.subset("jmh12", LDBC_QUERIES, JMH_QUERIES)
        if not self.dry and not self.dropped("memory:chunks"):
            for order, chunk in enumerate(REGION_CHUNKS):
                self.bench(f"memory-chunk-{chunk}", dataset("ldbc-sf0.1"), subset12,
                           "interpreted", 4,
                           [*SUBSET_MEASURE, "--engine-option", f"region.chunkBytes={chunk}"],
                           out / "chunks" / f"chunk-{chunk}-t4.json")
        budgets = BUDGETS[-1:] if self.dry else BUDGETS
        for threads in ((1,) if self.dry else (1, self.wide())):
            for budget in budgets:
                name = budget or "default"
                extra = ["--memory-budget", budget] if budget else []
                self.bench(f"memory-budget-{name}-t{threads}",
                           dataset("ldbc-sf0.1" if self.dry else "ldbc-sf1"), subset12,
                           "interpreted", threads, self.cell_options(SUBSET_MEASURE) + extra,
                           out / "budgets" / f"{name}-t{threads}.json")
        if self.dry:
            return
        for mode, extra in (("region", []), ("owner", ["--no-execution-region"])):
            recordings = out / "nmt" / f"{mode}-t4"
            self.bench(f"memory-nmt-{mode}-t4", dataset("ldbc-sf0.1"), subset12, "interpreted", 4,
                       [*SUBSET_MEASURE, *extra, "--jfr", str(recordings),
                        "--jvm-arg", "-XX:NativeMemoryTracking=summary"],
                       out / "nmt" / f"{mode}-t4.json")
            self.summarize_recordings(recordings)

    def phase_execution(self) -> None:
        """EM2: one worker per pipeline against shared workers; EM3: the load matrix."""
        out = self.results / "execution"
        for order, threads in enumerate((2,) if self.dry else (2, 4, self.wide())):
            cells = [lambda policy=policy, extra=extra: self.bench(
                f"execution-{policy}-t{threads}", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                "interpreted", threads, self.cell_options(["--forks", "1", *MEASURE]) + extra,
                out / "policy" / f"{policy}-t{threads}.json")
                for policy, extra in (("shared", []),
                                      ("one-worker", ["--one-worker-per-pipeline"]))]
            self.interleaved(cells, order)
        warmup, measure = ("1s", "3s") if self.dry else ("20s", "45s")
        matrix = [("sf0.1", w, c) for w in (1, 2, 4) for c in (1, 4, 8, 16, 32)]
        if not self.dropped("execution:sf1"):
            matrix += [("sf1", w, c) for w in (1, 4) for c in (1, 8, 16)]
        if self.dry:
            matrix = [("sf0.1", 1, 2)]
        cpus = self.placement["server"]
        for order, (scale, workers, clients) in enumerate(matrix):
            db = dataset(f"ldbc-{scale}")
            load = ["--clients", str(clients), "--load-warmup", warmup, "--load-measure", measure,
                    "--fork-timeout", "900s", "--seed", "1"]
            cell = out / "load" / scale / f"w{workers}-c{clients}"
            # Ladybug4j: `workers` per query; native: the pool of every server CPU with at most
            # `workers` threads per query.
            cells = [lambda: self.bench(f"load-{scale}-w{workers}-c{clients}-java", db,
                                        LDBC_QUERIES, "interpreted", workers, load,
                                        cell / "java.json", cpus=cpus, timeout=1200),
                     lambda: self.native_cell(f"load-{scale}-w{workers}-c{clients}-native", db,
                                              LDBC_QUERIES, len(cpus),
                                              ["--threads-per-query", str(workers), *load],
                                              cell / "native.json", cpus=cpus, timeout=1200)]
            if clients == 16 and scale == "sf0.1":
                cells.append(lambda: self.bench(
                    f"load-{scale}-w{workers}-c{clients}-owner", db, LDBC_QUERIES, "interpreted",
                    workers, [*load, "--no-execution-region"], cell / "owner.json", cpus=cpus,
                    timeout=1200))
            self.interleaved(cells, order)

    def phase_jvm(self) -> None:
        """MM4: collectors and heap sizes at SF0.1 4 workers over the subset; JV2: C1-only and
        no-SuperWord at SF0.1 1 worker."""
        out = self.results / "jvm"
        subset = self.subset("subset7", LDBC_QUERIES, SUBSET)
        for collector, flags in GC_VARIANTS.items():
            if collector == "shenandoah" and self.dropped("jvm:shenandoah"):
                continue
            for heap, sizes in HEAPS.items():
                options = self.cell_options(SUBSET_MEASURE)
                for flag in [*flags, *sizes]:
                    options = [*options, "--jvm-arg", flag]
                self.bench(f"jvm-{collector}-{heap}-t4", dataset("ldbc-sf0.1"), subset,
                           "interpreted", 4, options, out / "gc" / f"{collector}-{heap}-t4.json")
                if self.dry:
                    return
        for order, variant in enumerate(["default", *JIT_VARIANTS]):
            options = ["--forks", "1", *MEASURE]
            for flag in JIT_VARIANTS.get(variant, []):
                options += ["--jvm-arg", flag]
            self.bench(f"jvm-jit-{variant}-t1", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                       "interpreted", 1, options, out / "jit" / f"{variant}-t1.json")

    def phase_cold_warm(self) -> None:
        """JV1: cold start with and without an AOT cache (the 124.1 cells), and 2,000-execution
        series of 8 queries with and without it."""
        self.phase_cold_start()
        out = self.results / "cold-start"
        series = self.subset("series8", LDBC_QUERIES, SERIES_QUERIES)
        options = DRY if self.dry else SERIES
        cache = out / "ldbc-sf01.aot"
        variants = [("plain", [])]
        if cache.is_file():
            variants.append(("aot", ["--jvm-arg", f"-XX:AOTCache={cache}"]))
        for variant, extra in variants:
            self.bench(f"cold-warm-series-{variant}", dataset("ldbc-sf0.1"), series,
                       "interpreted", 1, [*options, *extra], out / f"series-{variant}.json")

    def phase_idle(self) -> None:
        """EN1: default against shallow idle states, 7 queries, 1 and 4 workers, both engines,
        interleaved with the first state alternating; the session's shallow states are restored
        after every cell pair."""
        out = self.results / "idle"
        subset = self.subset("subset7", LDBC_QUERIES, SUBSET)
        options = self.cell_options(SUBSET_MEASURE)
        try:
            for order, threads in enumerate((1,) if self.dry else (1, 4)):
                states = ["default", "shallow"] if order % 2 == 0 else ["shallow", "default"]
                for state in states:
                    if state == "default":
                        self.idle.apply_default()
                    else:
                        self.idle.apply_shallow()
                    directory = out / state
                    self.write_label(directory / f"t{threads}.idle.json", state=state)
                    self.engines(f"idle-{state}", dataset("ldbc-sf0.1"), subset, threads, options,
                                 directory, ("interpreted",), True, order)
        finally:
            self.idle.apply_shallow()

    def phase_recordings_a(self) -> None:
        """FC1, FC2, EM2: per-query JFR at SF0.1 1/4 and SF1 1; the change 104.6 attribution at
        SF0.1 1/4/7 workers; async-profiler cpu/alloc/lock and wall on the 10 worst queries."""
        out = self.results / "recordings-a"
        self.recorded("recordings-sf01-t1", dataset("ldbc-sf0.1"), LDBC_QUERIES, "interpreted", 1,
                      out / "sf0.1")
        if self.dry:
            return
        self.recorded("recordings-sf01-t4", dataset("ldbc-sf0.1"), LDBC_QUERIES, "interpreted", 4,
                      out / "sf0.1")
        self.recorded("recordings-sf1-t1", dataset("ldbc-sf1"), LDBC_QUERIES, "interpreted", 1,
                      out / "sf1")
        settings = [attribution.SETTINGS[0], attribution.SETTINGS[2],
                    attribution.wide_setting(self.placement)]
        attribution.run_phase(self.step, self.java_path(), out / "attribution", self.placement,
                              settings=settings, prefix="recordings-attribution")
        attribution.table(out / "attribution", str(self.jdk / "bin/jfr"))
        worst = self.worst(self.results / "gaps-a/sf0.1/native-t1.json",
                           self.results / "gaps-a/sf0.1/interpreted-t1.json", 10) or JMH_QUERIES
        kit.write_json(out / "worst.json", worst)
        queries = self.subset("worst10", LDBC_QUERIES, worst)
        if not base.ASYNC_PROFILER.is_file():
            kit.write_json(out / "async-absent.json", {"reason": f"no {base.ASYNC_PROFILER}"})
            return
        for event, agent in (("cpu-alloc-lock", "event=cpu,interval=1ms,alloc=256k,lock=1ms"),
                             ("wall", "event=wall,interval=5ms")):
            directory = out / "async" / event
            directory.mkdir(parents=True, exist_ok=True)
            self.bench(f"recordings-async-{event}", dataset("ldbc-sf0.1"), queries, "interpreted",
                       1, [*SUBSET_MEASURE, "--jvm-arg",
                           f"-agentpath:{base.ASYNC_PROFILER}=start,{agent},jfr,"
                           f"file={directory}/%p.jfr"], directory / "result.json")

    def phase_jmh_a(self) -> None:
        """FC1, CG1: LdbcExecutionBenchmark at the full preset over the 12-query set, interpreted
        and eager, 1 and 4 workers."""
        out = self.results / "jmh-a"
        queries = ",".join(JMH_QUERIES[:1] if self.dry else JMH_QUERIES)
        settings = (1,) if self.dry or self.dropped("jmh-a:t4") else (1, 4)
        for threads in settings:
            self.gradle_jmh(f"jmh-a-t{threads}", "LdbcExecutionBenchmark",
                            f"query={queries};mode=interpreted,eager;threads={threads}",
                            out / f"t{threads}", self.cpus(threads), dataset("ldbc-sf0.1"),
                            preset="smoke" if self.dry else "full",
                            timeout=1800 if self.dry else 7200)

    # ---- profile B ----

    def phase_coverage_b(self) -> None:
        """Every workload query once, Ladybug4j first, then native over what Ladybug4j ran."""
        out = self.results / "coverage"
        once = ["--forks", "1", *base.COLD[:-2], "--fork-timeout", "900s"]
        sets = [("ldbc-sf0.1", LDBC_QUERIES), ("types-tiny", TYPES_QUERIES /
                                               "types-tiny.queries.json"),
                ("fanout", FANOUT_QUERIES)] if self.dry else [
            ("ldbc-sf1", LDBC_QUERIES), ("lsqb-sf1", self.lsqb(base.LSQB_ALL, "all")),
            ("temporal-medium", TEMPORAL_QUERIES),
            ("types-small", TYPES_QUERIES / "types-small.queries.json"),
            ("fanout", FANOUT_QUERIES)]
        for name, queries in sets:
            self.bench(f"coverage-{name}-interpreted", dataset(name), queries, "interpreted", 1,
                       once, out / f"{name}-interpreted.json", timeout=5400)
            ran = self.runnable(name)
            if ran:
                self.native_cell(f"coverage-{name}-native", dataset(name),
                                 base.subset(out / f"{name}-ran.queries.json", queries, ran), 1,
                                 once, out / f"{name}-native.json", timeout=5400)

    def phase_typed(self) -> None:
        """PR1, PR2, CG1: the typed experiment at small (all queries), medium and large (core)."""
        out = self.results / "typed"
        if self.dry:
            self.typed_scale("tiny", "", [(1, ("interpreted", "eager"), True)], out / "tiny")
            return
        self.typed_scale("small", "", [(1, ("interpreted", "eager"), True)], out / "small")
        self.typed_scale("small", "-core", [(4, ("interpreted",), True),
                                            (self.wide(), ("interpreted",), True)], out / "small")
        self.typed_scale("medium", "-core", [(1, ("interpreted", "eager"), True),
                                             (self.wide(), ("interpreted",), True)],
                         out / "medium")
        self.typed_scale("large", "-core", [(1, ("interpreted", "eager"), True),
                                            (self.wide(), ("interpreted",), True)], out / "large")

    def typed_scale(self, scale: str, suffix: str, settings, out: Path) -> None:
        db = dataset(f"types-{scale}")
        queries = TYPES_QUERIES / f"types-{scale}{suffix}.queries.json"
        if not db.is_file() or not queries.is_file():
            self.log(f"typed {scale}: no database or query file, skipped")
            kit.write_json(out / f"skipped{suffix}.json", {"reason": f"no {db} or {queries}"})
            return
        options = DRY if self.dry else TYPED
        for order, (threads, modes, native) in enumerate(settings):
            self.engines(f"typed-{scale}{suffix}", db, queries, threads, options,
                         out / (suffix.lstrip("-") or "all"), modes, native, order)

    def phase_fanout(self) -> None:
        """PR5: the ladder, native, interpreted and eager, 1 and 4 workers."""
        out = self.results / "fanout"
        options = DRY if self.dry else TYPED
        settings = (1,) if self.dry or self.dropped("fanout:t4") else (1, 4)
        for order, threads in enumerate(settings):
            self.engines("fanout", dataset("fanout"), FANOUT_QUERIES, threads, options, out,
                         ("interpreted", "eager"), True, order)

    def phase_micro_jmh(self) -> None:
        """PR3, PR4: the 124.9 micro-benchmarks at the grid preset, the bit-unpack width ladder
        1-64, and every other module benchmark once at smoke."""
        out = self.results / "micro-jmh"
        preset = "smoke" if self.dry else "grid"
        if self.dry:
            self.gradle_jmh("micro-jmh-kernel", "KernelLoopBenchmark",
                            "shape=lt-filter;form=ALL;selectivity=50;nulls=0", out / "grid",
                            self.cpus(1), timeout=1200)
            return
        self.gradle_jmh("micro-jmh-grid", MICRO_JMH, "", out / "grid", self.cpus(1),
                        preset=preset, timeout=4 * 3600)
        widths = ",".join(str(width) for width in range(1, 65))
        self.gradle_jmh("micro-jmh-bit-unpack", "BitUnpackBenchmark",
                        f"width={widths};frameOfReference=false,true", out / "bit-unpack",
                        self.cpus(1), preset=preset, timeout=4 * 3600)
        self.gradle_jmh("micro-jmh-modules", MODULE_JMH, "", out / "modules", self.cpus(1),
                        dataset("ldbc-sf0.1"), timeout=3600)

    def shape_queries(self, scale: str) -> dict[str, Path]:
        """One query file per core shape of the typed experiment at `scale`."""
        generator = load_types_generator()
        by_shape: dict[str, list[str]] = {}
        for entry in generator.queries(scale):
            if entry["shape"] in generator.CORE:
                by_shape.setdefault(entry["shape"], []).append(entry["name"])
        source = TYPES_QUERIES / f"types-{scale}-core.queries.json"
        return {shape: self.subset(f"types-{scale}-{shape}", source, names)
                for shape, names in by_shape.items()}

    def phase_profiles_b(self) -> None:
        """PR1, PR2: `perf stat` and async-profiler cpu and alloc per typed core shape, small and
        medium, interpreted and eager. Profiled cells are never timing cells (D7)."""
        out = self.results / "profiles-b"
        perf = shutil.which("perf")
        scales = ["tiny"] if self.dry else ["small"] + ([] if self.dropped("profiles-b:medium")
                                                        else ["medium"])
        quick = DRY if self.dry else ["--forks", "1", "--warmup-min", "2s", "--warmup-max", "5s",
                                      "--runs", "10", "--measure-max", "20s",
                                      "--fork-timeout", "600s"]
        for scale in scales:
            db = dataset(f"types-{scale}")
            if not db.is_file():
                continue
            for shape, queries in self.shape_queries(scale).items():
                for mode in ("interpreted",) if self.dry else ("interpreted", "eager"):
                    cell = out / scale / shape
                    if perf:
                        stat = cell / f"{mode}.perf.txt"
                        stat.parent.mkdir(parents=True, exist_ok=True)
                        self.bench(f"profiles-perf-{scale}-{shape}-{mode}", db, queries, mode, 1,
                                   quick, cell / f"{mode}-perf.json",
                                   wrap=[perf, "stat", "-e", base.PERF_EVENTS, "-x", ",", "-o",
                                         str(stat), "--"])
                    if self.dry or not base.ASYNC_PROFILER.is_file():
                        continue
                    directory = cell / f"{mode}-async"
                    directory.mkdir(parents=True, exist_ok=True)
                    self.bench(f"profiles-async-{scale}-{shape}-{mode}", db, queries, mode, 1,
                               [*quick, "--jvm-arg",
                                f"-agentpath:{base.ASYNC_PROFILER}=start,event=cpu,interval=1ms,"
                                f"alloc=256k,jfr,file={directory}/%p.jfr"],
                               directory / "result.json")
        if not perf:
            kit.write_json(out / "perf-absent.json", {"reason": "perf not installed"})

    def phase_codegen(self) -> None:
        """CG1: eager against interpreted with RegionCompile events (recorded cells) on typed
        medium core and SF1; CG2: adaptive mode at batch thresholds 1k/10k/100k."""
        out = self.results / "codegen"
        typed = ("tiny", TYPES_QUERIES / "types-tiny-core.queries.json") if self.dry else \
            ("medium", TYPES_QUERIES / "types-medium-core.queries.json")
        cells = [(f"types-{typed[0]}", typed[1])] + ([] if self.dry else
                                                      [("ldbc-sf1", LDBC_QUERIES)])
        for name, queries in cells:
            for mode in ("interpreted", "eager"):
                self.recorded(f"codegen-{name}-{mode}-t1", dataset(name), queries, mode, 1,
                              out / name)
        if self.dry or self.dropped("codegen:adaptive"):
            return
        for name, queries in cells:
            for threshold in ADAPTIVE_THRESHOLDS:
                self.bench(f"codegen-{name}-adaptive-{threshold}", dataset(name), queries,
                           "adaptive", 1,
                           ["--forks", "1", *MEASURE, "--engine-option",
                            f"codegen.adaptiveBatchThreshold={threshold}"],
                           out / name / f"adaptive-{threshold}-t1.json")

    def phase_lsqb_temporal(self) -> None:
        """PR1, PR5: LSQB SF1 (short queries) and the runnable temporal queries at medium and large,
        native and interpreted, 1 and 7 workers."""
        out = self.results / "lsqb-temporal"
        if self.dry:
            return
        short = self.lsqb(scale_map.LSQB_SHORT, "short")
        temporal = self.temporal_runnable()
        settings = (1,) if self.dropped("lsqb-temporal:t7") else (1, self.wide())
        for order, threads in enumerate(settings):
            options = ["--forks", "1", *MEASURE]
            self.engines("lsqb", dataset("lsqb-sf1"), short, threads, options, out / "lsqb",
                         ("interpreted",), True, order)
            if temporal is None:
                continue
            for scale in ("medium", "large"):
                self.engines(f"temporal-{scale}", dataset(f"temporal-{scale}"), temporal, threads,
                             options, out / f"temporal-{scale}", ("interpreted",), True,
                             order + 1)

    def phase_recordings_b(self) -> None:
        """PR1, FC2: per-query JFR, typed medium core and SF1, 1 worker."""
        out = self.results / "recordings-b"
        if self.dry:
            self.recorded("recordings-b-types-tiny", dataset("types-tiny"),
                          TYPES_QUERIES / "types-tiny-core.queries.json", "interpreted", 1,
                          out / "types-tiny")
            return
        self.recorded("recordings-b-types-medium", dataset("types-medium"),
                      TYPES_QUERIES / "types-medium-core.queries.json", "interpreted", 1,
                      out / "types-medium")
        self.recorded("recordings-b-sf1", dataset("ldbc-sf1"), LDBC_QUERIES, "interpreted", 1,
                      out / "sf1")


    # ---- profile B extra ----

    def phase_trees_typed(self) -> None:
        """TR1, PR2: before 124.9 against HEAD on typed medium core (tiny in a dry run),
        interpreted, 1 worker, interleaved."""
        scale = "tiny" if self.dry else "medium"
        out = self.results / "trees-typed" / scale
        queries = TYPES_QUERIES / f"types-{scale}-core.queries.json"
        labels = ["head"] if self.dry else ["pre1249", "head"]
        for label in labels:
            jar = self.tree_jar(label)
            if jar is None:
                self.log(f"trees-typed: tree {label} missing, skipped")
                continue
            self.bench(f"trees-typed-{scale}-{label}-t1", dataset(f"types-{scale}"), queries,
                       "interpreted", 1, DRY if self.dry else TYPED, out / f"{label}-t1.json",
                       jar=jar)

    def phase_idle_b(self) -> None:
        """EN1 on per-row work: default against shallow idle states, typed small core and the
        fan-out ladder, native and interpreted, 1 worker."""
        out = self.results / "idle-b"
        scale = "tiny" if self.dry else "small"
        sets = [(f"types-{scale}", TYPES_QUERIES / f"types-{scale}-core.queries.json"),
                ("fanout", FANOUT_QUERIES)]
        options = DRY if self.dry else TYPED
        try:
            for order, (name, queries) in enumerate(sets):
                states = ["default", "shallow"] if order % 2 == 0 else ["shallow", "default"]
                for state in states:
                    if state == "default":
                        self.idle.apply_default()
                    else:
                        self.idle.apply_shallow()
                    directory = out / name / state
                    self.write_label(directory / "t1.idle.json", state=state)
                    self.engines(f"idle-b-{name}-{state}", dataset(name), queries, 1, options,
                                 directory, ("interpreted",), True, order)
        finally:
            self.idle.apply_shallow()

    def typed_shapes(self, scale: str, shapes: tuple[str, ...]) -> Path:
        generator = load_types_generator()
        names = [entry["name"] for entry in generator.queries(scale) if entry["shape"] in shapes]
        return self.subset(f"types-{scale}-{'-'.join(shapes)}",
                           TYPES_QUERIES / f"types-{scale}-core.queries.json", names)

    def phase_memory_large(self) -> None:
        """MM2 at typed large scale: memory budgets 4g and 8g against the default, scan, filter and
        group shapes, interpreted, the widest worker setting."""
        scale = "tiny" if self.dry else "large"
        out = self.results / "memory-large"
        queries = self.typed_shapes(scale, ("scan", "filter-10", "group"))
        threads = 1 if self.dry else self.wide()
        for budget in ([None] if self.dry else ["4g", "8g", None]):
            name = budget or "default"
            self.bench(f"memory-large-{name}-t{threads}", dataset(f"types-{scale}"), queries,
                       "interpreted", threads,
                       (DRY if self.dry else TYPED) + (["--memory-budget", budget] if budget
                                                       else []),
                       out / f"{name}-t{threads}.json")

    def phase_typed_large_repeat(self) -> None:
        """PR2 noise: a repeat of typed large core interpreted at 1 worker (tiny in a dry run)."""
        scale = "tiny" if self.dry else "large"
        self.bench(f"typed-large-repeat-{scale}", dataset(f"types-{scale}"),
                   TYPES_QUERIES / f"types-{scale}-core.queries.json", "interpreted", 1,
                   DRY if self.dry else TYPED,
                   self.results / "typed-large-repeat" / "interpreted-t1.json")


def dataset(name: str) -> Path:
    """The 124.1 datasets plus typed `large` and the fan-out ladder (only this module's cells use
    the two new names)."""
    extra = {"types-large": DATASETS / "types-large/db", "fanout": DATASETS / "fanout/db"}
    return extra[name] if name in extra else base.dataset(name)


def load_types_generator():
    import importlib.util
    spec = importlib.util.spec_from_file_location(
        "types_generate", REPO / "benchmark/harness/types/generate.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


# ---- report (design D10) ----


def read(path: Path) -> dict | None:
    return base.read(path)


def ok_entries(document: dict | None) -> dict[str, dict]:
    return {name: entry for name, entry in base.entries(document).items()
            if entry.get("status") == "ok" and entry.get("warm")}


def median_ms(entry: dict) -> float:
    return entry["warm"]["medianNanos"] / 1e6


def gap_table(out: Path, pairs: list[tuple[str, str, str]]) -> dict:
    """Label to the geomean gap, query count, and disagreements, for each pair present."""
    table = {}
    for label, native, java in pairs:
        nat, lb = read(out / native), read(out / java)
        if nat and lb:
            compared = base.compare(nat, lb)
            table[label] = {"geomeanGap": compared["geomeanGap"], "queries": compared["queries"],
                            "mismatches": len(compared["mismatches"])}
    return table


def ratio_table(out: Path, pairs: list[tuple[str, str, str]]) -> dict:
    table = {}
    for label, first, second in pairs:
        a, b = read(out / first), read(out / second)
        if a and b:
            compared = base.ratio(a, b)
            table[label] = {"geomean": compared["geomean"], "queries": compared["queries"]}
    return table


def workload_gaps(out: Path) -> dict:
    pairs = []
    for scale, settings in (("sf0.1", (1, 2, 4, 7)), ("sf1", (1, 4, 7))):
        for threads in settings:
            for mode in ("interpreted", "eager"):
                pairs.append((f"LDBC {scale} {mode} t{threads}",
                              f"gaps-a/{scale}/native-t{threads}.json",
                              f"gaps-a/{scale}/{mode}-t{threads}.json"))
    for scale in TYPED_SCALES + ("tiny",):
        for part in ("all", "core"):
            for threads in (1, 4, 7):
                for mode in ("interpreted", "eager"):
                    pairs.append((f"typed {scale} {part} {mode} t{threads}",
                                  f"typed/{scale}/{part}/native-t{threads}.json",
                                  f"typed/{scale}/{part}/{mode}-t{threads}.json"))
    for threads in (1, 4):
        for mode in ("interpreted", "eager"):
            pairs.append((f"fanout {mode} t{threads}", f"fanout/native-t{threads}.json",
                          f"fanout/{mode}-t{threads}.json"))
    for name in ("lsqb", "temporal-medium", "temporal-large"):
        for threads in (1, 7):
            pairs.append((f"{name} interpreted t{threads}",
                          f"lsqb-temporal/{name}/native-t{threads}.json",
                          f"lsqb-temporal/{name}/interpreted-t{threads}.json"))
    return gap_table(out, pairs)


def typed_shape_gaps(out: Path) -> list[dict]:
    """PR1: per typed query file, the gap by shape and column (the query name is
    `<column>-<shape>`) for each scale, part, worker count and mode."""
    rows = []
    for java_path in sorted((out / "typed").glob("*/*/*-t*.json")):
        mode, _, threads = java_path.stem.rpartition("-t")
        if mode == "native":
            continue
        native = read(java_path.with_name(f"native-t{threads}.json"))
        java = read(java_path)
        nat, lb = ok_entries(native), ok_entries(java)
        scale, part = java_path.parent.parent.name, java_path.parent.name
        for name, entry in lb.items():
            other = nat.get(name)
            if other is None or (other.get("rows"), other.get("unorderedChecksum")) != \
                    (entry.get("rows"), entry.get("unorderedChecksum")):
                continue
            column, _, shape = name.partition("-")
            rows.append({"scale": scale, "part": part, "mode": mode, "threads": int(threads),
                         "column": column, "shape": shape,
                         "gap": median_ms(entry) / median_ms(nat[name]),
                         "ladybug4jMs": median_ms(entry), "nativeMs": median_ms(nat[name])})
    return rows


def by_shape(rows: list[dict]) -> dict:
    """Geomean gap per (scale, mode, threads, shape) and per (scale, column)."""
    shapes: dict[str, list[float]] = {}
    columns: dict[str, list[float]] = {}
    for row in rows:
        shapes.setdefault(f"{row['scale']} {row['mode']} t{row['threads']} {row['shape']}",
                          []).append(row["gap"])
        if row["threads"] == 1 and row["mode"] == "interpreted":
            columns.setdefault(f"{row['scale']} {row['column']}", []).append(row["gap"])
    return {"byShape": {k: base.geomean(v) for k, v in sorted(shapes.items())},
            "byColumn": {k: base.geomean(v) for k, v in sorted(columns.items())}}


def phase_split(entry: dict) -> dict | None:
    """Median started, first-batch and drained milliseconds over every fork of an entry."""
    splits = [s for s in entry.get("phaseSplit") or [] if s]
    if not splits:
        return None
    pooled = {key: [v for s in splits for v in s.get(key) or []]
              for key in ("startedNanos", "firstBatchNanos", "drainedNanos")}
    if not pooled["drainedNanos"]:
        return None
    return {key.replace("Nanos", "Ms"): statistics.median(values) / 1e6
            for key, values in pooled.items()}


def cost_decomposition(out: Path) -> dict:
    """FC1: per LDBC query at 1 worker, the phase split at SF0.1, and the fixed and per-row parts
    of a linear model t = F + R * scale through SF0.1 and SF1 (F is the fixed cost)."""
    small = ok_entries(read(out / "gaps-a/sf0.1/interpreted-t1.json"))
    large = ok_entries(read(out / "gaps-a/sf1/interpreted-t1.json"))
    rows = {}
    for name, entry in small.items():
        row = {"sf01Ms": median_ms(entry), "split": phase_split(entry)}
        if name in large:
            per_scale = (median_ms(large[name]) - median_ms(entry)) / 0.9
            fixed = median_ms(entry) - 0.1 * per_scale
            row.update(sf1Ms=median_ms(large[name]), fixedMs=fixed,
                       fixedShareSf01=fixed / median_ms(entry))
        rows[name] = row
    return rows


def candidate_problems(out: Path, decomposition: dict) -> list[dict]:
    """Ranked by (gap - 1) x the query's share of the cell's total Ladybug4j wall time, with the
    evidence the session has for each: fixed share, phase split, heap per execution, and the
    attribution's unexplained rest."""
    attribution_rows = read(out / "recordings-a/attribution/attribution.json") or {}
    cells = [("LDBC sf0.1 t1", "gaps-a/sf0.1/native-t1.json", "gaps-a/sf0.1/interpreted-t1.json"),
             ("LDBC sf1 t1", "gaps-a/sf1/native-t1.json", "gaps-a/sf1/interpreted-t1.json"),
             ("typed small t1", "typed/small/all/native-t1.json",
              "typed/small/all/interpreted-t1.json"),
             ("fanout t1", "fanout/native-t1.json", "fanout/interpreted-t1.json")]
    ranked = []
    for label, native_path, java_path in cells:
        native, java = read(out / native_path), read(out / java_path)
        if not native or not java:
            continue
        rows = [row for row in base.compare(native, java)["rows"] if "gap" in row]
        total = sum(row["ladybug4jMs"] for row in rows)
        for row in rows:
            share = row["ladybug4jMs"] / total if total else 0
            entry = base.entries(java)[row["query"]]
            memory = (entry.get("memory") or [None])[0] or {}
            rest = [(value.get("median") or {}).get("rest")
                    for key, value in attribution_rows.items()
                    if key.endswith("/" + row["query"]) and isinstance(value, dict)]
            evidence = {"fixedShare": (decomposition.get(row["query"]) or {}).get("fixedShareSf01")
                        if label == "LDBC sf0.1 t1" else None,
                        "split": phase_split(entry),
                        "heapBytesPerExecution": memory.get("heapAllocatedBytesPerExecution"),
                        "unexplainedNanos": [r for r in rest if r is not None] or None}
            ranked.append({"cell": label, "query": row["query"], "gap": row["gap"],
                           "share": share, "score": (row["gap"] - 1) * share,
                           "evidence": evidence})
    ranked.sort(key=lambda item: -item["score"])
    return ranked[:40]


def fanout_fit(out: Path) -> dict:
    """PR5: per query kind and mode, the least-squares line t(d) = a + c * n_d through the six
    buckets, n_d = 2^20 / d bound nodes: c is the cost per bound node (ns), a the rest (the scan
    and the 2^20 edges, equal in every bucket)."""
    fits = {}
    for path in sorted((out / "fanout").glob("*-t*.json")):
        engine = path.stem
        entries = ok_entries(read(path))
        kinds: dict[str, list[tuple[float, float]]] = {}
        for name, entry in entries.items():
            degree, _, kind = name.partition("-")
            nodes = (1 << 20) / int(degree.lstrip("d"))
            kinds.setdefault(kind, []).append((nodes, entry["warm"]["medianNanos"]))
        for kind, points in kinds.items():
            if len(points) < 2:
                continue
            mean_x = statistics.fmean(x for x, _ in points)
            mean_y = statistics.fmean(y for _, y in points)
            sxx = sum((x - mean_x) ** 2 for x, _ in points)
            slope = sum((x - mean_x) * (y - mean_y) for x, y in points) / sxx if sxx else None
            fits[f"{engine} {kind}"] = {
                "nsPerBoundNode": slope,
                "restMs": (mean_y - slope * mean_x) / 1e6 if slope is not None else None,
                "buckets": len(points)}
    return fits


def warmup_curves(out: Path) -> dict:
    """JV1: per series query, the executions until the time stays within 10 % of the final
    median (the median of the last 200), with and without the AOT cache."""
    curves = {}
    for variant in ("plain", "aot"):
        for name, entry in base.entries(read(out / f"cold-start/series-{variant}.json")).items():
            series = [s for s in entry.get("series") or [] if s]
            if not series:
                continue
            nanos = series[0]["nanos"]
            if len(nanos) < 50:
                continue
            final = statistics.median(nanos[-200:])
            settled = len(nanos)
            for index in range(len(nanos) - 1, -1, -1):
                if abs(nanos[index] - final) > 0.1 * final:
                    break
                settled = index
            curves[f"{variant} {name}"] = {"settledAfter": settled, "finalMs": final / 1e6,
                                           "firstMs": nanos[0] / 1e6}
    return curves


def process_facts(out: Path, path: str) -> dict:
    """EM1/MM2: per query of a cell, measured-window context switches and page faults per
    execution, from the first fork."""
    facts = {}
    for name, entry in ok_entries(read(out / path)).items():
        process = ((entry.get("process") or [None])[0] or {}).get("measured") or {}
        runs = entry["warm"]["runs"] or 1
        facts[name] = {key: (process.get(key) / runs if process.get(key) is not None else None)
                       for key in ("voluntaryContextSwitches", "involuntaryContextSwitches",
                                   "minorPageFaults", "majorPageFaults")}
    return facts


def sum_facts(facts: dict) -> dict:
    totals = {}
    for row in facts.values():
        for key, value in row.items():
            if value is not None:
                totals[key] = totals.get(key, 0) + value
    return totals


def load_matrix(out: Path) -> dict:
    """EM3: executions per second and tail latency (geomean over queries of p99) per cell."""
    table = {}
    for java in sorted((out / "execution/load").glob("*/*/java.json")):
        row = {}
        for engine in ("java", "native", "owner"):
            document = read(java.with_name(f"{engine}.json"))
            runs = (document or {}).get("runs") or []
            if not runs:
                continue
            run = runs[0]
            p99 = [q["latency"]["p99Nanos"] for q in run.get("queries") or []
                   if q.get("latency") and q["latency"].get("p99Nanos")]
            windows = [w.get("executionsPerSecond") for w in run.get("windows") or []
                       if w.get("executionsPerSecond") is not None]
            row[engine] = {"executionsPerSecond": run.get("executionsPerSecond"),
                           "geomeanP99Ms": (base.geomean(p99) or 0) / 1e6 or None,
                           "minWindowPerMax": min(windows) / max(windows)
                           if windows and max(windows) else None}
        table[str(java.parent.relative_to(out / "execution/load"))] = row
    return table


def jmh_scores(out: Path, directory: str) -> list[dict]:
    """PR3/PR4/FC1: every JMH result row under `directory`: benchmark, params, score, unit, and the
    GC profiler's normalized allocation."""
    rows = []
    for path in sorted((out / directory).rglob("*.json")):
        try:
            document = json.loads(path.read_text())
        except (OSError, ValueError):
            continue
        if not isinstance(document, list):
            continue
        for result in document:
            if not isinstance(result, dict) or "primaryMetric" not in result:
                continue
            alloc = (result.get("secondaryMetrics") or {}).get("gc.alloc.rate.norm") or {}
            rows.append({"benchmark": result.get("benchmark", "").rsplit(".", 2)[-2:],
                         "params": result.get("params"),
                         "score": result["primaryMetric"].get("score"),
                         "unit": result["primaryMetric"].get("scoreUnit"),
                         "allocBytesPerOp": alloc.get("score")})
    return rows


def families(out: Path) -> dict:
    """One table per hypothesis family; each holds what the fetched results support."""
    sf01 = "gaps-a/sf0.1"
    table: dict = {}
    table["FC1"] = {"costDecomposition": cost_decomposition(out)}
    table["FC2"] = {"heapPerExecution": {
        name: ((entry.get("memory") or [None])[0] or {}).get("heapAllocatedBytesPerExecution")
        for name, entry in ok_entries(read(out / f"{sf01}/interpreted-t1.json")).items()}}
    table["MM1"] = ratio_table(out, [
        (f"owner/region {scale} t{t}", f"memory/region/{scale}/region-t{t}.json",
         f"memory/region/{scale}/owner-t{t}.json")
        for scale, t in (("sf0.1", 1), ("sf0.1", 4), ("sf0.1", 7), ("sf1", 4))])
    table["MM2"] = {f"{budget} t{t}": {
        "medians": base.medians(read(out / f"memory/budgets/{budget}-t{t}.json")),
        "faults": sum_facts(process_facts(out, f"memory/budgets/{budget}-t{t}.json"))}
        for budget in ("512m", "1g", "2g", "4g", "default") for t in (1, 7)
        if read(out / f"memory/budgets/{budget}-t{t}.json")}
    table["MM3"] = ratio_table(out, [(f"chunk {chunk}/{REGION_CHUNKS[1]}",
                                      f"memory/chunks/chunk-{REGION_CHUNKS[1]}-t4.json",
                                      f"memory/chunks/chunk-{chunk}-t4.json")
                                     for chunk in REGION_CHUNKS if chunk != REGION_CHUNKS[1]])
    table["MM4"] = ratio_table(out, [(f"{gc} {heap}/g1 default", "jvm/gc/g1-default-t4.json",
                                      f"jvm/gc/{gc}-{heap}-t4.json")
                                     for gc in GC_VARIANTS for heap in HEAPS
                                     if (gc, heap) != ("g1", "default")])
    table["EM1"] = {"scaling": ratio_table(out, [
        (f"sf0.1 t{t}/t1", f"{sf01}/interpreted-t1.json", f"{sf01}/interpreted-t{t}.json")
        for t in (2, 4, 7)] + [(f"native sf0.1 t{t}/t1", f"{sf01}/native-t1.json",
                                f"{sf01}/native-t{t}.json") for t in (2, 4, 7)]),
        "contextSwitches": {f"t{t}": sum_facts(process_facts(out, f"{sf01}/interpreted-t{t}.json"))
                            for t in (1, 2, 4, 7)}}
    table["EM2"] = ratio_table(out, [(f"one-worker/shared t{t}",
                                      f"execution/policy/shared-t{t}.json",
                                      f"execution/policy/one-worker-t{t}.json")
                                     for t in (2, 4, 7)])
    table["EM3"] = load_matrix(out)
    rows = typed_shape_gaps(out)
    table["PR1"] = by_shape(rows)
    table["PR2"] = {f"{r['scale']} {r['column']}-{r['shape']}": r["ladybug4jMs"]
                    for r in rows if r["threads"] == 1 and r["mode"] == "interpreted"
                    and r["part"] in ("all", "core")}
    table["PR3"] = jmh_scores(out, "micro-jmh/grid")
    table["PR4"] = jmh_scores(out, "micro-jmh/bit-unpack")
    table["PR5"] = fanout_fit(out)
    table["CG1"] = ratio_table(out, [
        ("LDBC sf0.1 eager/interpreted t1", f"{sf01}/interpreted-t1.json", f"{sf01}/eager-t1.json"),
        ("LDBC sf1 eager/interpreted t1", "gaps-a/sf1/interpreted-t1.json",
         "gaps-a/sf1/eager-t1.json"),
        ("typed small eager/interpreted t1", "typed/small/all/interpreted-t1.json",
         "typed/small/all/eager-t1.json"),
        ("typed medium eager/interpreted t1", "typed/medium/core/interpreted-t1.json",
         "typed/medium/core/eager-t1.json"),
        ("typed large eager/interpreted t1", "typed/large/core/interpreted-t1.json",
         "typed/large/core/eager-t1.json"),
        ("fanout eager/interpreted t1", "fanout/interpreted-t1.json", "fanout/eager-t1.json")])
    table["CG1"]["jmh"] = jmh_scores(out, "jmh-a")
    table["CG2"] = ratio_table(out, [
        (f"{name} adaptive {threshold}/interpreted", f"codegen/{name}/interpreted-t1.json",
         f"codegen/{name}/adaptive-{threshold}-t1.json")
        for name in ("types-medium", "ldbc-sf1") for threshold in ADAPTIVE_THRESHOLDS])
    table["JV1"] = warmup_curves(out)
    table["JV2"] = ratio_table(out, [(f"{variant}/default", "jvm/jit/default-t1.json",
                                      f"jvm/jit/{variant}-t1.json") for variant in JIT_VARIANTS])
    table["EN1"] = environment(out)["idle"]
    table["TR1"] = ratio_table(out, [
        (f"round {r} {scale} t{t} {later}/{earlier}",
         f"trees/round-{r}/{scale}/{earlier}-t{t}.json",
         f"trees/round-{r}/{scale}/{later}-t{t}.json")
        for r in (1, 2) for scale, t in (("sf0.1", 1), ("sf0.1", 4), ("sf1", 1))
        for earlier, later in zip(TREE_ORDER, TREE_ORDER[1:])])
    return table


def environment(out: Path) -> dict:
    """Environment sensitivity per query: shallow/default idle states per engine and worker
    count, collectors against G1, and the JIT variants against the default."""
    idle = {}
    for engine in ("native", "interpreted"):
        for threads in (1, 4):
            default = base.medians(read(out / f"idle/default/{engine}-t{threads}.json"))
            shallow_states = base.medians(read(out / f"idle/shallow/{engine}-t{threads}.json"))
            per_query = {q: shallow_states[q] / default[q] for q in default
                         if q in shallow_states and default[q] > 0}
            if per_query:
                idle[f"{engine} t{threads}"] = {"geomean": base.geomean(list(per_query.values())),
                                                "perQuery": per_query}
    collectors = {}
    reference = base.medians(read(out / "jvm/gc/g1-default-t4.json"))
    for path in sorted((out / "jvm/gc").glob("*-t4.json")):
        other = base.medians(read(path))
        per_query = {q: other[q] / reference[q] for q in reference if q in other and reference[q]}
        if per_query and path.stem != "g1-default-t4":
            collectors[path.stem] = per_query
    jit = {}
    reference = base.medians(read(out / "jvm/jit/default-t1.json"))
    for variant in JIT_VARIANTS:
        other = base.medians(read(out / f"jvm/jit/{variant}-t1.json"))
        per_query = {q: other[q] / reference[q] for q in reference if q in other and reference[q]}
        if per_query:
            jit[variant] = per_query
    return {"idle": idle, "collectors": collectors, "jit": jit}


def report(out: Path) -> dict:
    """The tables of design D10 that the fetched results of one profile support."""
    state = read(out / "state.json") or {}
    result = {"state": {"profile": state.get("profile"), "drops": state.get("drops"),
                        "phases": {name: {"status": record.get("status"),
                                          "seconds": record.get("seconds"),
                                          "families": record.get("families"),
                                          "idle": record.get("idle")}
                                   for name, record in (state.get("phases") or {}).items()}},
              "stability": read(out / "stability.json"),
              "idleRecord": read(out / "idle-record.json"),
              "shared": gap_table(out, [
                  ("shared-1 SF0.1 t1", "shared-cell-1/native-t1.json",
                   "shared-cell-1/interpreted-t1.json"),
                  ("shared-2 SF0.1 t1", "shared-cell-2/native-t1.json",
                   "shared-cell-2/interpreted-t1.json")]),
              "drift": ratio_table(out, [
                  ("shared-2/shared-1 Ladybug4j", "shared-cell-1/interpreted-t1.json",
                   "shared-cell-2/interpreted-t1.json"),
                  ("shared-2/shared-1 native", "shared-cell-1/native-t1.json",
                   "shared-cell-2/native-t1.json")]),
              "gaps": workload_gaps(out)}
    result["families"] = families(out)
    result["candidates"] = candidate_problems(out, result["families"]["FC1"]["costDecomposition"])
    result["environment"] = environment(out)
    return result


def markdown(result: dict) -> str:
    def number(value, digits=2):
        return f"{value:.{digits}f}" if isinstance(value, (int, float)) else "-"

    state = result.get("state") or {}
    stability = result.get("stability") or {}
    lines = ["# Second checkpoint report (change 124.10)", "",
             f"Profile {state.get('profile')}; stable: {stability.get('stable')} "
             f"{stability.get('reasons') or ''}; drops: {state.get('drops')}", "",
             "## Phases", "", "| Phase | Status | Minutes | Families | Idle states before |",
             "|---|---|---:|---|---|"]
    for name, phase in (state.get("phases") or {}).items():
        idle = (phase.get("idle") or [{}])[0].get("before")
        lines.append(f"| {name} | {phase.get('status')} | "
                     f"{number((phase.get('seconds') or 0) / 60, 0)} | "
                     f"{', '.join(phase.get('families') or [])} | {idle} |")
    lines += ["", "## Gap to native (geomean of warm medians, Ladybug4j / native)", "",
              "| Cell | Queries | Gap | Disagreements |", "|---|---:|---:|---:|"]
    for label, gap in {**result["shared"], **result["gaps"]}.items():
        lines.append(f"| {label} | {gap['queries']} | {number(gap['geomeanGap'])} | "
                     f"{gap['mismatches']} |")
    lines += ["", "## Drift", "", "| Comparison | Queries | Ratio |", "|---|---:|---:|"]
    for label, value in result["drift"].items():
        lines.append(f"| {label} | {value['queries']} | {number(value['geomean'], 3)} |")
    lines += ["", "## Candidate problems ((gap - 1) x share of wall time)", "",
              "| Rank | Cell | Query | Gap | Share | Score | Fixed share | Split (start/first/"
              "drain ms) | Heap B/exec | Unexplained ns |", "|---:|---|---|---:|---:|---:|---:|---|"
              "---:|---|"]
    for rank, item in enumerate(result["candidates"], 1):
        evidence = item["evidence"]
        split = evidence["split"]
        split_text = "/".join(number(split[k], 3) for k in ("startedMs", "firstBatchMs",
                                                             "drainedMs")) if split else "-"
        lines.append(f"| {rank} | {item['cell']} | {item['query']} | {number(item['gap'])} | "
                     f"{number(item['share'], 3)} | {number(item['score'], 3)} | "
                     f"{number(evidence['fixedShare'])} | {split_text} | "
                     f"{number(evidence['heapBytesPerExecution'], 0)} | "
                     f"{evidence['unexplainedNanos'] or '-'} |")
    lines += ["", "## Hypothesis families", ""]
    for family, table in result["families"].items():
        lines += [f"### {family}", "", "```json", json.dumps(table, indent=1, sort_keys=True,
                                                             default=str)[:6000], "```", ""]
    environment_table = result["environment"]
    lines += ["## Environment sensitivity (geomean ratio)", "", "| Factor | Ratio |", "|---|---:|"]
    for label, value in environment_table["idle"].items():
        lines.append(f"| idle shallow/default {label} | {number(value['geomean'], 3)} |")
    for kind in ("collectors", "jit"):
        for label, per_query in environment_table[kind].items():
            ratio_value = base.geomean(list(per_query.values()))
            lines.append(f"| {kind} {label} | {number(ratio_value, 3)} |")
    return "\n".join(lines) + "\n"


def report_self_test() -> list[str]:
    """The offline check of `report` over a small fixture results tree with one table of each kind
    (task 4.2), plus the idle-state record and restore on a fake sysfs tree."""
    import tempfile

    def entry(name, rows, checksum, median, heap=None, split=None, process=None, series=None):
        return {"name": name, "status": "ok", "rows": rows, "unorderedChecksum": checksum,
                "warm": {"runs": 10, "medianNanos": median, "p95Nanos": median * 1.5},
                "memory": [{"heapAllocatedBytesPerExecution": heap, "peakRssBytes": 1}],
                "phaseSplit": [split] if split else None,
                "process": [{"measured": process}] if process else None,
                "series": [series] if series else None}

    def doc(*queries):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": list(queries)}

    split = {"startedNanos": [100_000] * 3, "firstBatchNanos": [500_000] * 3,
             "drainedNanos": [2_000_000] * 3}
    files = {
        "state.json": {"profile": "checkpoint2-a", "drops": [], "phases": {
            "gaps-a": {"status": "done", "seconds": 600, "families": ["FC1", "EM1"],
                       "idle": [{"before": {"C6": "all"}, "after": {"C6": "all"}}]}}},
        "stability.json": {"stable": True, "reasons": []},
        "gaps-a/sf0.1/native-t1.json": doc(entry("q01", 5, "aa", 1_000_000),
                                           entry("q02", 5, "bb", 1_000_000)),
        "gaps-a/sf0.1/interpreted-t1.json": doc(
            entry("q01", 5, "aa", 4_000_000, heap=1000, split=split,
                  process={"voluntaryContextSwitches": 20, "involuntaryContextSwitches": 0,
                           "minorPageFaults": 10, "majorPageFaults": 0}),
            entry("q02", 5, "bb", 2_000_000, heap=10)),
        "gaps-a/sf1/interpreted-t1.json": doc(entry("q01", 5, "cc", 13_000_000)),
        "fanout/interpreted-t1.json": doc(*[entry(f"d{d:04d}-count", 1, "x",
                                                  1_000_000 + 50 * (1 << 20) // d)
                                            for d in (1, 4, 16, 64, 256, 1024)]),
        "typed/small/all/native-t1.json": doc(entry("i64-scan", 1, "s", 1_000_000)),
        "typed/small/all/interpreted-t1.json": doc(entry("i64-scan", 1, "s", 3_000_000)),
        "idle/default/native-t1.json": doc(entry("q01", 5, "aa", 2_000_000)),
        "idle/shallow/native-t1.json": doc(entry("q01", 5, "aa", 1_000_000)),
        "cold-start/series-plain.json": doc(entry("q01", 5, "aa", 1, series={
            "nanos": [9_000_000] * 30 + [1_000_000] * 270})),
        "execution/load/sf0.1/w1-c4/java.json": {"runs": [{
            "executionsPerSecond": 100.0, "windows": [{"executionsPerSecond": 50.0},
                                                      {"executionsPerSecond": 100.0}],
            "queries": [{"latency": {"p99Nanos": 2_000_000}}]}]},
        "jmh-a/t1/run/result.json": [{"benchmark": "a.b.LdbcExecutionBenchmark.run",
                                      "params": {"query": "q01"},
                                      "primaryMetric": {"score": 3.0, "scoreUnit": "ms/op"},
                                      "secondaryMetrics": {"gc.alloc.rate.norm": {"score": 64}}}],
    }
    problems = []

    def expect(condition, message):
        if not condition:
            problems.append(f"checkpoint2 report: {message}")

    with tempfile.TemporaryDirectory() as directory:
        out = Path(directory)
        for name, content in files.items():
            (out / name).parent.mkdir(parents=True, exist_ok=True)
            (out / name).write_text(json.dumps(content))
        try:
            result = report(out)
            text = markdown(result)
        except Exception as failure:  # noqa: BLE001 - the check reports any crash as a problem
            return [f"checkpoint2 report: fails on the fixture tree: "
                    f"{type(failure).__name__}: {failure}"]
        problems += idle_self_test(Path(directory) / "idle")
    gap = result["gaps"].get("LDBC sf0.1 interpreted t1") or {}
    expect(abs((gap.get("geomeanGap") or 0) - math.sqrt(8)) < 1e-9, f"gap {gap}")
    decomposition = result["families"]["FC1"]["costDecomposition"]["q01"]
    # t = F + R * scale through (0.1, 4 ms) and (1, 13 ms): R = 10 ms, F = 3 ms.
    expect(abs(decomposition.get("fixedMs", 0) - 3.0) < 1e-9
           and abs(decomposition["split"]["firstBatchMs"] - 0.5) < 1e-9,
           f"cost decomposition {decomposition}")
    top = result["candidates"][0] if result["candidates"] else {}
    expect(top.get("query") == "i64-scan" or top.get("query") == "q01",
           f"candidate ranking {result['candidates'][:2]}")
    expect([c["query"] for c in result["candidates"] if c["cell"] == "LDBC sf0.1 t1"]
           == ["q01", "q02"], "q01 ((4-1) x 2/3) ranks above q02 ((2-1) x 1/3)")
    fit = result["families"]["PR5"].get("interpreted-t1 count") or {}
    expect(abs((fit.get("nsPerBoundNode") or 0) - 50.0) < 1e-6
           and abs((fit.get("restMs") or 0) - 1.0) < 1e-6, f"fan-out fit {fit}")
    shape = result["families"]["PR1"]["byShape"].get("small interpreted t1 scan")
    expect(shape is not None and abs(shape - 3.0) < 1e-9, f"typed shape gap {shape}")
    idle = result["environment"]["idle"].get("native t1") or {}
    expect(abs((idle.get("geomean") or 0) - 0.5) < 1e-9, f"idle ratio {idle}")
    curve = result["families"]["JV1"].get("plain q01") or {}
    expect(curve.get("settledAfter") == 30, f"warm-up curve {curve}")
    load = result["families"]["EM3"].get("sf0.1/w1-c4", {}).get("java") or {}
    expect(load.get("minWindowPerMax") == 0.5 and abs(load.get("geomeanP99Ms", 0) - 2.0) < 1e-9,
           f"load matrix {load}")
    expect(result["families"]["CG1"]["jmh"][0]["allocBytesPerOp"] == 64,
           f"jmh rows {result['families']['CG1']['jmh']}")
    switches = result["families"]["EM1"]["contextSwitches"]["t1"]
    expect(switches.get("voluntaryContextSwitches") == 2.0, f"context switches {switches}")
    for heading in ("## Phases", "## Gap to native", "## Candidate problems",
                    "## Hypothesis families", "## Environment sensitivity"):
        expect(heading in text, f"the markdown has no {heading} section")
    return problems


def idle_self_test(root: Path) -> list[str]:
    """Idle states on a fake sysfs tree: recorded, made shallow, left changed by a stop, restored
    by the next start before it applies them again, and restored at the end."""
    problems = []
    names = ["POLL", "C1", "C1E", "C6"]
    for cpu in ("cpu0", "cpu1"):
        for index, name in enumerate(names):
            state = root / "sys" / cpu / "cpuidle" / f"state{index}"
            state.mkdir(parents=True, exist_ok=True)
            (state / "name").write_text(name + "\n")
            (state / "disable").write_text("0\n")

    def writer(target: dict, sys_root: Path) -> None:
        for cpu, flags in target["disabled"].items():
            for index, flag in enumerate(flags):
                (sys_root / cpu / "cpuidle" / f"state{index}" / "disable").write_text(f"{flag}\n")

    results = root / "results"
    results.mkdir(parents=True)
    first = IdleControl(results, True, lambda message: None, root / "sys", writer)
    first.start()
    shallow_label = summary(idle_states(root / "sys"))
    if shallow_label != {"POLL": "none", "C1": "none", "C1E": "all", "C6": "all"}:
        problems.append(f"checkpoint2 idle: shallow states {shallow_label}")
    # The session is killed here: nothing restores. The next start must.
    second = IdleControl(results, True, lambda message: None, root / "sys", writer)
    second.start()
    events = [event["event"] for event in kit.read_json(results / "idle-record.json")["events"]]
    if events != ["apply-shallow", "restore-after-stop", "apply-shallow"]:
        problems.append(f"checkpoint2 idle: events after a stop {events}")
    second.restore()
    restored = summary(idle_states(root / "sys"))
    if restored != {"POLL": "none", "C1": "none", "C1E": "none", "C6": "none"}:
        problems.append(f"checkpoint2 idle: restored states {restored}")
    if kit.read_json(results / "idle-record.json")["applied"]:
        problems.append("checkpoint2 idle: the record still says applied after the restore")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description="change 124.10 checkpoint session")
    parser.add_argument("command", nargs="?", default="run",
                        choices=["run", "report", "restore-idle"])
    parser.add_argument("--profile", choices=sorted(PROFILES))
    parser.add_argument("--results", type=Path)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--jdk", type=Path, default=kit.DEFAULT_JDK)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--only", help="comma-separated phase names to run (testing only)")
    parser.add_argument("--end-by", help="UTC time the session must end by, such as "
                                         "2026-11-14T07:30:00Z; caps every phase")
    args = parser.parse_args()
    if args.command == "report":
        out = args.out or args.results
        result = report(out)
        kit.write_json(out / "report.json", result)
        (out / "report.md").write_text(markdown(result))
        print(f"report written to {out / 'report.md'}")
        return 0
    if args.command == "restore-idle":
        if not args.results:
            parser.error("restore-idle needs --results")
        IdleControl(args.results, True, print).restore("restore-by-operator")
        return 0
    if not args.profile or not args.results:
        parser.error("run needs --profile and --results")
    only = set(args.only.split(",")) if args.only else None
    end_by = None
    if args.end_by:
        from datetime import datetime
        end_by = datetime.fromisoformat(args.end_by.replace("Z", "+00:00")).timestamp()
    return Checkpoint2(args.results, args.jdk, args.dry_run, args.profile, only, end_by).run()


if __name__ == "__main__":
    sys.exit(main())
