#!/usr/bin/env python3
"""The change 150-0 measurement campaign (design D1, D2, D4, D6, D7): four host roles on the
change 135 kit (checkpoint4.py), and the per-question report.

    campaign150.py --profile campaign150-a --results ~/c150-a [--end-by ...] [--dry-run]
    campaign150.py plan [--profile campaign150-a] [--hours 28]
    campaign150.py check
    campaign150.py index --results <results>
    campaign150.py report --results <a> <b> <c> <d> [--out <dir>]
    campaign150.py restore-idle --results <results>

Roles (design D2): `campaign150-a` startup, cold, the AOT image and JVM variants (Q1, Q2, Q7,
Q17); `campaign150-b` LDBC and LSQB SF1, fan-out and the sweeps (Q3-Q5, Q9-Q11, Q15, Q16);
`campaign150-c` temporal and AML (Q3-Q5, Q8, Q12-Q14, crossover maps); `campaign150-d` LDBC SF10
(Q6, Q16) on the r7i host.

Each profile is a phase list in priority order. Every phase's expected minutes come from its cell
plan and the cost model below (`plan` prints them); its bound is 1.25 times that plus the slack
its longest cell needs; the session bound is 28 h (`--end-by` caps it further). Before each phase
the kit drops items of the profile's drop order, lowest priority first, while the expected minutes
of the pending work exceed the time left; a drop item is a phase or a part of one (a cell tag).

Every Ladybug4j timing cell runs beside a native cell of the same dataset, queries and worker
count in the same phase, in rounds (native first in odd rounds, last in even ones), with the
steady-state windows; the report checks rows and the order-insensitive checksum against native.
Q10 and Q11 compare against an in-phase default-setting cell instead; their native ratios come
from the main grid of the same session. Every executed cell writes its metadata to
`cells/<step>.json`, the index the report reads. When the session ends, `<results>.DONE` records
how it ended and the java processes left on the host; a host is stopped only after it exists and
lists none.

    --dry-run   laptop check: tiny stand-in datasets, one query per cell, short windows, no
                GraalVM, no image build, no idle-state changes; prints the phase plan first
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
from dataclasses import asdict, dataclass, replace
from datetime import datetime
from functools import lru_cache
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import attribution  # noqa: E402
import checkpoint as base  # noqa: E402
import checkpoint2 as c2  # noqa: E402
import checkpoint4 as c4  # noqa: E402
import session as kit  # noqa: E402

REMOTE = Path(__file__).resolve().parent
DRIVER = REMOTE / "aot" / "AotDriver.java"
JVM_OPTIONS = kit.REPO / "main/src/main/resources/io/github/semyonsinchenko/ladybug4j/main/jvm-options"
JFC = kit.REPO / "benchmark/perf/ladybug4j.jfc"
PROFILER_MAIN = "io.github.semyonsinchenko.ladybug4j.benchmark.QueryProfiler"
MEMORY_SOURCES = kit.REPO / "common/src/main/java/io/github/semyonsinchenko/ladybug4j/common/memory"
SESSION_HOURS = 28
BOUND_FACTOR = 1.25
SPREAD = kit.harness_config.get("session.noise.spread")
DRIFT = kit.harness_config.get("session.noise.medianDrift")
FORK_SPREAD_FLAG = kit.harness_config.get("checkpoint.forkSpread.flagAbove")
# The steady-state windows of every timing cell, without the fork timeout each cell sets itself.
STEADY = c2.MEASURE[:-2]
DRY = base.DRY

GRAAL_URL = ("https://github.com/graalvm/graalvm-ce-builds/releases/download/jdk-25.0.2/"
             "graalvm-community-jdk-25.0.2_linux-x64_bin.tar.gz")
GRAAL_HOME = Path.home() / "graalvm-community-25.0.2"
# Design D4 step 5, applied to a scratch copy only: the shared arenas become automatic ones and
# their closes are removed, which is what the image needs and what the memory contract forbids.
SCRATCH_FILES = ("MemoryOwner.java", "ExecutionRegion.java", "ResultStreamRegion.java")
SCRATCH_SHARED_SITES = 4
SCRATCH_CLOSE_SITES = 5
SCRATCH_CLOSE = re.compile(r"^(\s*)(arena|leaseArena|ownerArena|epoch\.arena)\.close\(\);", re.M)
# No `-H:+VectorAPISupport`: with it, GraalVM CE 25.0.2's image segfaults in
# `AsciiVectorKernels.confirmEncoding` while binding a string literal (campaign host A,
# 2026-11-26); without it the Vector API runs in the image's emulated form.
IMAGE_FLAGS = ["-H:+UnlockExperimentalVMOptions"]
# The scratch copy leaves out what the image build does not read (remote.sh `sync` excludes).
SCRATCH_EXCLUDES = ["--exclude=/.git", "--exclude=/.build-cache", "--exclude=build/",
                    "--exclude=.gradle/", "--exclude=/ladybug/", "--exclude=/.agents-memory/",
                    "--exclude=__pycache__/", "--exclude=.venv/", "--exclude=*.lbdb",
                    "--exclude=/.claude-container", "--exclude=/.codex-container",
                    "--exclude=/.agent-shell", "--exclude=/.dsh", "--exclude=/.aws-bench/"]
IMAGE_WARM_RUNS = 50
SF10_RECORD = kit.DATASETS / "ldbc-snb-sf10" / "build-record.json"
SF10_WAIT_MINUTES = 330

# ---- query sets ----

SOURCES = {"ldbc": base.LDBC_QUERIES, "temporal": base.TEMPORAL_QUERIES,
           "fanout": c2.FANOUT_QUERIES, "lsqb": base.WORKLOAD / "lsqb/lsqb.queries.json",
           "types-medium": base.TYPES_QUERIES / "types-medium.queries.json"}
DRY_SOURCES = {"types-medium": base.TYPES_QUERIES / "types-tiny.queries.json"}
# q03h: the q03 shape on a one-row post (change 135.5 design D1), generated next to q03.
Q03H_POST = 32484
LDBC_COLD = ("q01", "q09", "q14")
TEMPORAL_COLD = ("a01_window_sum_1pct", "a07_window_decimal_fee")
LSQB_SHORT = ("lsqb-q2", "lsqb-q4")
LSQB_LONG = tuple(f"lsqb-q{i}" for i in (1, 3, 5, 6, 7, 8, 9))
AVX_COLUMNS, AVX_SHAPES = ("i32", "i64", "ss", "sl"), ("scan", "filter-10", "group", "distinct")
STRING_COLUMNS = ("ss", "sl", "sln")
CROSSOVER_COLUMNS = ("i32", "i64", "u8", "d", "dec18", "dt", "ts", "ss", "sl", "i64n", "dn",
                     "dec18n", "sln")
CROSSOVER_SHAPES = ("filter-1", "filter-10", "filter-50")
COLD_REPEATS_PER_ROUND = 10
SERIES = 200
VECTOR_CAPACITIES = (2048, 1024, 4096, 8192)
ADAPTIVE_THRESHOLDS = (10000, 1000, 3000, 100000)
MEMORY_SETTINGS = (None, "4g", "1g", "512m")
LOAD_CLIENTS = (1, 4, 16)
SF10_T1_LIMIT_NANOS = 2_000_000_000
SLOWEST_SF10 = 5


@lru_cache(maxsize=None)
def names_of(source: str, dry: bool = False) -> tuple[str, ...]:
    path = DRY_SOURCES.get(source, SOURCES[source]) if dry else SOURCES[source]
    return tuple(c4.query_names(path))


def temporal(prefix: str, controls: bool | None = None) -> tuple[str, ...]:
    """Temporal query names of a class (`a`, `b`, `c`); `controls` False or True keeps only the
    queries or only their `_ctl` controls."""
    chosen = [name for name in names_of("temporal") if name.startswith(prefix)]
    if controls is not None:
        chosen = [name for name in chosen if name.endswith("_ctl") == controls]
    return tuple(chosen)


def numbered(names, numbers) -> tuple[str, ...]:
    return tuple(name for name in names if int(name[1:3]) in numbers)


def typed(columns, shapes=None) -> tuple[str, ...]:
    chosen = []
    for name in names_of("types-medium"):
        column, _, shape = name.partition("-")
        if column in columns and (shapes is None or shape in shapes):
            chosen.append(name)
    return tuple(chosen)


TEMPORAL_A_CORE = numbered(temporal("a"), {1, 7, 11, 12, 13, 14, 15})
TEMPORAL_C_K23 = numbered(temporal("c"), {1, 2, 3, 4, 5, 6})
TEMPORAL_Q12 = numbered(temporal("a", False), {1, 7, 8, 9, 10, 11, 12, 13, 14, 15})
GRAAL_TEMPORAL = numbered(temporal("a", False), {1, 7, 11, 12, 13, 14, 15})


def dataset(name: str) -> Path:
    if name == "ldbc-sf10":
        return kit.DATASETS / "ldbc-snb-sf10/db"
    return c2.dataset(name)


DRY_STAND_INS = {"ldbc-sf0.1": "ldbc-sf0.1", "ldbc-sf1": "ldbc-sf0.1", "ldbc-sf10": "ldbc-sf0.1",
                 "temporal-medium": "temporal-tiny", "temporal-large": "temporal-tiny",
                 "types-medium": "types-tiny", "fanout": "fanout", "lsqb-sf1": None}

# ---- the cost model (design D2 estimates) ----

# Typical seconds per execution at one worker, (Ladybug4j, native). LDBC SF1: the mean of the
# 135.13 AWS medians (q30 0.35 s, the rest 0.1-10 ms); SF10 ten times that. Temporal `medium` class
# A: the 149 gate medians (0.1-2.7 s Ladybug4j, 0.2-5.7 s native); `large` the 149 large cells
# (1-7 s, native 2.6-40 s). LSQB long: the 124.1 cells. Class C and fan-out are guesses with wide
# margins; class C cells carry a fork timeout so a blow-up costs at most that.
EXEC_SECONDS = {
    "ldbc-sf0.1": (0.0015, 0.0012), "ldbc-sf1": (0.014, 0.013), "ldbc-sf10": (0.14, 0.13),
    "lsqb-short": (0.6, 0.4), "lsqb-long": (40.0, 2.7), "fanout": (0.01, 0.01),
    "temporal-medium-a": (0.75, 1.9), "temporal-medium-b": (0.5, 1.0),
    "temporal-medium-c": (5.0, 5.0), "temporal-large-a": (3.0, 15.0),
    "temporal-large-c": (60.0, 60.0), "types-medium": (0.05, 0.04),
}
SPEEDUP = {1: 1.0, 2: 0.6, 4: 0.45, 8: 0.35, 16: 0.33}
OPEN_SECONDS = {"ldbc-sf10": 3.0}
# Extra seconds of a cold fork per configuration: heap pre-touch, page-cache refill, no CDS.
COLD_EXTRA = {"xmx8g-pretouch": 1.5, "page-cache-dropped": 3.0, "cds-off": 0.4, "xmx16g": 0.1}
# Fixed phases, minutes: the 135.13 sessions' build (jars, tests) and calibrations; the shared cell
# under the steady windows (4 queries, 2 forks, both engines).
FIXED_MINUTES = {"build": 8, "datasets": 2, "calibration-1": 4, "calibration-2": 4,
                 "calibration-closing": 4, "shared-cell-1": 10}


def exec_seconds(workload: str, engine: str, threads: int) -> float:
    java, native = EXEC_SECONDS[workload]
    return (native if engine == "native" else java) * SPEEDUP.get(threads, 0.35)


@dataclass(frozen=True)
class Variant:
    """One engine setting of a grid row: native or a Ladybug4j mode, with its configuration."""
    engine: str
    config: str = "default"
    extra: tuple[str, ...] = ()
    java: str = "temurin"
    part: str | None = None

    @property
    def stem(self) -> str:
        return self.engine if self.config == "default" else f"{self.engine}-{self.config}"


NATIVE = Variant("native")


@dataclass(frozen=True)
class Cell:
    """One runner invocation (or one profiled query): what it runs, where it writes, what it
    costs."""
    phase: str
    step: str
    out: str
    dataset: str
    source: str
    names: tuple[str, ...]
    engine: str
    threads: int
    workload: str
    kind: str = "steady"           # steady, cold, series, load, profile, async
    forks: int = 1                 # forks, or cold processes for `cold`
    extra: tuple[str, ...] = ()
    config: str = "default"
    java: str = "temurin"
    part: str | None = None
    round: int = 1
    series: int = 0
    clients: int = 0
    load: tuple[str, str] = ("30s", "60s")
    fork_timeout: int = 900
    cpus: str | None = None
    requires: str | None = None
    questions: tuple[str, ...] = ()
    warmups: int = 0

    def count(self) -> int:
        return len(self.names) if self.names else len(names_of(self.source))

    def per_fork(self) -> float:
        e = exec_seconds(self.workload, self.engine, self.threads)
        java = self.engine != "native"
        opening = OPEN_SECONDS.get(self.dataset, 0.0)
        start = (3.0 if java else 1.0) + opening
        if self.kind == "steady":
            floor = (40.0 if self.threads == 1 else 22.0) if java else 20.0
            warm = max(floor, min(60.0, 6 * e), e)
            measure = max(min(60.0, max(5.0, 30 * e)), e)
            total = start + e + warm + measure
        elif self.kind == "cold":
            total = (2.5 if java else 0.5) + opening + e + COLD_EXTRA.get(self.config, 0.0)
        elif self.kind == "series":
            total = start + e + self.series * e
        elif self.kind == "profile":
            total = start + (self.warmups + 1) * e + 3.0
        else:  # async
            total = start + e + min(10.0, max(3.0, 6 * e)) + min(15.0, max(e, 30 * e)) + 5.0
        return min(total, float(self.fork_timeout))

    def seconds(self) -> float:
        if self.kind == "load":
            return 15.0 + base.seconds(self.load[0]) + base.seconds(self.load[1])
        return self.count() * self.forks * self.per_fork()

    def window_seconds(self) -> float:
        """The longest time the phase bound reserves for this cell: the window-based worst case
        of `checkpoint.longest_seconds` for steady and load cells, twice the estimate for the
        others, whose windows the runner sets itself."""
        if self.kind == "steady":
            e = exec_seconds(self.workload, self.engine, self.threads)
            per = min(float(self.fork_timeout), base.FORK_START_SECONDS + e + 120.0)
            return self.count() * self.forks * per
        if self.kind == "load":
            return self.seconds() + base.FORK_START_SECONDS
        return 2 * self.seconds() + 60

    def timeout_seconds(self) -> float:
        """The step timeout: every fork at its fork timeout (the phase bound cuts earlier)."""
        if self.kind == "load":
            return self.fork_timeout + 300.0
        return self.count() * self.forks * self.fork_timeout + 300.0

    def options(self, dry: bool) -> list[str]:
        if dry:
            windows = {"steady": DRY, "async": DRY,
                       "cold": ["--cold-repeats", "2", "--fork-timeout", "300s"],
                       "series": ["--series", "5", "--forks", "1", "--fork-timeout", "300s"],
                       "load": ["--clients", str(min(self.clients, 2)), "--load-warmup", "1s",
                                "--load-measure", "3s", "--fork-timeout", "300s", "--seed", "1"],
                       "profile": []}[self.kind]
            return [*windows, *self.extra]
        timeout = ["--fork-timeout", f"{self.fork_timeout}s"]
        windows = {
            "steady": ["--forks", str(self.forks), *STEADY, *timeout],
            "cold": ["--cold-repeats", str(self.forks), *timeout],
            "series": ["--series", str(self.series), "--forks", str(self.forks), *timeout],
            "load": ["--clients", str(self.clients), "--load-warmup", self.load[0],
                     "--load-measure", self.load[1], *timeout, "--seed", "1"],
            "async": [*c4.PROFILED[:-2], *timeout],
            "profile": [],
        }[self.kind]
        return [*windows, *self.extra]


# ---- the profiles (design D2): phases in priority order, never-dropped flags, drop order ----

FAMILIES = {
    "cold-grid": ["Q1"], "image": ["Q2"], "breakeven": ["Q1"], "q17-fork-states": ["Q17"],
    "graal-jit": ["Q7"], "load-mode": ["Q7"], "memory-pressure": ["Q7"], "avx": ["Q7"],
    "ldbc-sf1-r1": ["Q3", "Q4", "Q5", "Q9"], "ldbc-sf1-r2": ["Q3", "Q4", "Q5", "Q9"],
    "lsqb-sf1": ["Q3", "Q4", "Q5"], "fanout-modes": ["Q3", "Q4", "Q5"],
    "vector-capacity": ["Q11", "Q5"], "adaptive-threshold": ["Q10"],
    "attribution-sf1": ["Q15", "Q16"], "best-of": ["Q5"],
    "temporal-c": ["Q8"], "temporal-a": ["Q3", "Q4", "Q5", "Q9"], "temporal-b": ["Q13", "Q3"],
    "temporal-large": ["Q5", "Q8"], "profiles-c": ["Q12", "Q14"], "crossover": ["Q7"],
    "best-of-temporal": ["Q5"],
    "ldbc-sf10-r1": ["Q6"], "ldbc-sf10-r2": ["Q6"], "attribution-sf10": ["Q6", "Q16"],
    "ldbc-sf10-t1": ["Q6"],
}
PHASE_DATASETS = {
    "cold-grid": ["ldbc-sf0.1", "ldbc-sf1", "temporal-medium"],
    "image": ["ldbc-sf0.1", "ldbc-sf1", "temporal-medium"],
    "breakeven": ["ldbc-sf1", "temporal-medium"], "q17-fork-states": ["ldbc-sf1"],
    "graal-jit": ["ldbc-sf1", "temporal-medium"], "load-mode": ["ldbc-sf1", "temporal-medium"],
    "memory-pressure": ["ldbc-sf1"], "avx": ["ldbc-sf1", "types-medium"],
    "ldbc-sf1-r1": ["ldbc-sf1"], "ldbc-sf1-r2": ["ldbc-sf1"], "lsqb-sf1": ["lsqb-sf1"],
    "fanout-modes": ["fanout"], "vector-capacity": ["ldbc-sf1", "fanout"],
    "adaptive-threshold": ["ldbc-sf1"], "attribution-sf1": ["ldbc-sf1"],
    "best-of": ["ldbc-sf1", "fanout", "lsqb-sf1"],
    "temporal-c": ["temporal-medium"], "temporal-a": ["temporal-medium"],
    "temporal-b": ["temporal-medium"], "temporal-large": ["temporal-large"],
    "profiles-c": ["temporal-medium", "types-medium", "ldbc-sf1"], "crossover": ["types-medium"],
    "best-of-temporal": ["temporal-medium"],
    "ldbc-sf10-r1": ["ldbc-sf10"], "ldbc-sf10-r2": ["ldbc-sf10"],
    "attribution-sf10": ["ldbc-sf10"], "ldbc-sf10-t1": ["ldbc-sf10"],
}
START = [("build", True), ("datasets", True), ("calibration-1", True), ("shared-cell-1", True)]
END = [("calibration-closing", True)]
ROLES = {
    "campaign150-a": {
        "phases": START + [("cold-grid", True), ("image", False), ("breakeven", False),
                           ("calibration-2", True), ("q17-fork-states", False),
                           ("graal-jit", False), ("load-mode", False),
                           ("memory-pressure", False), ("avx", False)] + END,
        "drops": ["avx", "memory-pressure", "load-mode:adaptive", "graal-jit:temporal",
                  "breakeven:temporal-ctl", "q17-fork-states", "load-mode", "graal-jit",
                  "image:jvm-head", "image:temporal-r2", "breakeven", "image"],
        "tags": [],
    },
    "campaign150-b": {
        "phases": START + [("ldbc-sf1-r1", True), ("lsqb-sf1", False), ("fanout-modes", False),
                           ("calibration-2", True), ("ldbc-sf1-r2", False),
                           ("vector-capacity", False), ("adaptive-threshold", False),
                           ("attribution-sf1", False), ("best-of", True)] + END,
        "drops": ["vector-capacity:fanout", "adaptive-threshold:3000", "lsqb-sf1:long",
                  "ldbc-sf1-r2:t8", "vector-capacity:t8", "attribution-sf1:profiles",
                  "ldbc-sf1-r2:t4", "adaptive-threshold", "vector-capacity", "ldbc-sf1-r2",
                  "fanout-modes", "attribution-sf1", "lsqb-sf1"],
        "tags": [],
    },
    "campaign150-c": {
        "phases": START + [("temporal-c", True), ("temporal-a", True), ("temporal-b", True),
                           ("calibration-2", True), ("temporal-large", False),
                           ("profiles-c", False), ("crossover", False),
                           ("best-of-temporal", False)] + END,
        "drops": ["best-of-temporal", "temporal-large:c-t1", "crossover:r2",
                  "temporal-a-adaptive-r2", "temporal-c-adaptive", "profiles-c:ldbc",
                  "temporal-a-adjacency-off", "crossover", "temporal-large", "profiles-c"],
        # Parts of never-dropped phases drop as tags of their own.
        "tags": ["temporal-a-adaptive-r2", "temporal-a-adjacency-off", "temporal-c-adaptive"],
    },
    "campaign150-d": {
        "phases": [("build", True), ("datasets", True), ("calibration-1", True),
                   ("ldbc-sf10-r1", True), ("calibration-2", True), ("ldbc-sf10-r2", False),
                   ("attribution-sf10", False), ("ldbc-sf10-t1", False)] + END,
        "drops": ["ldbc-sf10-t1:eager", "ldbc-sf10-t1", "ldbc-sf10-r2:t8", "attribution-sf10",
                  "ldbc-sf10-r2"],
        "tags": [],
    },
}
# The SF10 build runs separately on host D; its datasets phase waits for it (design D7.1).
BOUND_OVERRIDES = {("campaign150-d", "datasets"): 360}
EXPECTED_OVERRIDES = {("campaign150-d", "datasets"): 5, ("campaign150-a", "build"): 12}
SESSION_SECONDS = SESSION_HOURS * 3600


def phase_names(profile: str) -> list[str]:
    return [name for name, _ in ROLES[profile]["phases"]]


def results_name(profile: str) -> str:
    """`campaign150-a` writes `~/c150-a` and `~/c150-a.DONE` (design D3.8)."""
    return "c150-" + profile.rsplit("-", 1)[1]


# ---- the planner: cells per phase, shared by the session, the estimates and the checks ----


class Planner:
    """The cell plans of every phase. A session is a Planner; `Planner.standalone` plans without
    a session (estimates, checks), reading results only where a plan depends on them."""

    results: Path
    dry: bool
    profile_name: str
    state: dict

    @classmethod
    def standalone(cls, profile: str, results: Path | None = None,
                   dry: bool = False) -> "Planner":
        planner = cls.__new__(cls)
        planner.results = results or Path("/nonexistent/c150-plan")
        planner.dry = dry
        planner.profile_name = profile
        planner.state = {"drops": []}
        return planner

    def dropped(self, item: str) -> bool:
        return item in self.state["drops"]

    def plan(self, phase: str) -> list[Cell] | None:
        method = getattr(self, "plan_" + phase.replace("-", "_"), None)
        return None if method is None else method()

    # ---- grid helper ----

    def grid(self, phase: str, label: str, data: str, source: str, names: tuple[str, ...],
             workload: str, threads: list[int], variants: list[Variant], forks: int,
             rounds: int, out: str, first_round: int = 1, kind: str = "steady",
             part_by_threads: dict | None = None, part: str | None = None,
             fork_timeout: int = 900, series: int = 0, order: int = 0) -> list[Cell]:
        """Cells of `variants` at each worker count, round by round; the row order alternates
        with the round and the worker count, so native runs first and last in turn."""
        cells = []
        for number in range(first_round, first_round + rounds):
            for index, count in enumerate(threads):
                row = []
                for variant in variants:
                    chosen = variant.part or (part_by_threads or {}).get(count) or part
                    row.append(Cell(
                        phase=phase, step=f"{label}-r{number}-{variant.stem}-t{count}",
                        out=f"{out}/round-{number}/{variant.stem}-t{count}.json", dataset=data,
                        source=source, names=names, engine=variant.engine, threads=count,
                        workload=workload, kind=kind, forks=forks, extra=variant.extra,
                        config=variant.config, java=variant.java, part=chosen, round=number,
                        series=series, fork_timeout=fork_timeout,
                        questions=tuple(FAMILIES.get(phase, []))))
                if (number - 1 + index + order) % 2:
                    row.reverse()
                cells += row
        return cells

    @staticmethod
    def modes(*names: str) -> list[Variant]:
        return [NATIVE, *(Variant(name) for name in names)]

    # ---- campaign150-a ----

    def plan_cold_grid(self) -> list[Cell]:
        """Q1: one factor at a time around 4 workers, ergonomic heap, G1, default CDS, warm page
        cache, interpreted; 10 cold processes per cell and round, two rounds; native at 1, 4, 8
        (and 16 on SF1) workers with a warm and a dropped page cache."""
        cells = []
        for data, source, names, workload in (
                ("ldbc-sf0.1", "ldbc", LDBC_COLD, "ldbc-sf0.1"),
                ("ldbc-sf1", "ldbc", LDBC_COLD, "ldbc-sf1"),
                ("temporal-medium", "temporal", TEMPORAL_COLD, "temporal-medium-a")):
            out = f"cold-grid/{data}"
            cache = self.results / out / "aot.cache"
            variants = [
                ("base", 4, "interpreted", ()), ("workers-1", 1, "interpreted", ()),
                ("workers-8", 8, "interpreted", ()),
                *([("workers-16", 16, "interpreted", ())] if data == "ldbc-sf1" else []),
                ("xmx2g", 4, "interpreted", ("--jvm-arg", "-Xmx2g")),
                ("xmx8g", 4, "interpreted", ("--jvm-arg", "-Xmx8g")),
                ("xmx16g", 4, "interpreted", ("--jvm-arg", "-Xmx16g")),
                ("xmx8g-pretouch", 4, "interpreted",
                 ("--jvm-arg", "-Xmx8g", "--jvm-arg", "-XX:+AlwaysPreTouch")),
                ("parallel-gc", 4, "interpreted", ("--jvm-arg", "-XX:+UseParallelGC")),
                ("zgc", 4, "interpreted", ("--jvm-arg", "-XX:+UseZGC")),
                ("cds-off", 4, "interpreted", ("--jvm-arg", "-Xshare:off")),
                ("aot-cache", 4, "interpreted", ("--jvm-arg", f"-XX:AOTCache={cache}")),
                ("page-cache-dropped", 4, "interpreted", ("--drop-page-cache",)),
                ("adaptive", 4, "adaptive", ())]
            natives = [(count, cached) for count in (4, 1, 8, *([16] if data == "ldbc-sf1" else []))
                       for cached in ("warm", "dropped")]
            cells.append(Cell(
                phase="cold-grid", step=f"cold-{data}-aot-training",
                out=f"{out}/aot-training.json", dataset=data, source=source, names=names,
                engine="interpreted", threads=4, workload=workload, kind="load", clients=1,
                load=("5s", "20s"), extra=("--jvm-arg", f"-XX:AOTCacheOutput={cache}"),
                config="aot-training", questions=("Q1",)))
            for number in (1, 2):
                row = []
                for count, cached in natives:
                    row.append(Cell(
                        phase="cold-grid", step=f"cold-{data}-r{number}-native-{cached}-t{count}",
                        out=f"{out}/round-{number}/native-{cached}-t{count}.json", dataset=data,
                        source=source, names=names, engine="native", threads=count,
                        workload=workload, kind="cold", forks=COLD_REPEATS_PER_ROUND,
                        extra=("--drop-page-cache",) if cached == "dropped" else (),
                        config="page-cache-dropped" if cached == "dropped" else "base",
                        round=number, questions=("Q1",)))
                for config, count, mode, extra in variants:
                    row.append(Cell(
                        phase="cold-grid", step=f"cold-{data}-r{number}-{mode}-{config}",
                        out=f"{out}/round-{number}/{mode}-{config}-t{count}.json", dataset=data,
                        source=source, names=names, engine=mode, threads=count,
                        workload=workload, kind="cold", forks=COLD_REPEATS_PER_ROUND,
                        extra=extra, config=config, round=number, questions=("Q1",),
                        requires=str(cache) if config == "aot-cache" else None))
                cells += row if number == 1 else row[::-1]
        return cells

    def image_runs(self) -> list[dict]:
        """Q2: the driver per query set, variant and round: the image, the scratch jar and the
        committed jar on the Temurin JVM, rounds alternating the order."""
        runs = []
        for data, source, names, workload in (("ldbc-sf1", "ldbc", names_of("ldbc"), "ldbc-sf1"),
                                              ("temporal-medium", "temporal", temporal("a"),
                                               "temporal-medium-a")):
            for number in (1, 2):
                variants = ["image", "jvm-scratch", "jvm-head"]
                for variant in variants if number == 1 else variants[::-1]:
                    part = "image:jvm-head" if variant == "jvm-head" else None
                    if data == "temporal-medium" and number == 2:
                        part = part or "image:temporal-r2"
                    e = exec_seconds(workload, "java", 4) * (2.5 if variant == "image" else 1.0)
                    seconds = 3 + len(names) * (0.3 + (IMAGE_WARM_RUNS + 1) * e)
                    runs.append({"name": f"image-{data}-{variant}-r{number}", "dataset": data,
                                 "source": source, "names": names, "variant": variant,
                                 "round": number, "part": part, "seconds": seconds})
        return runs

    def plan_breakeven(self) -> list[Cell]:
        """Q1 break-even: 200 timed executions per fork without warm-up, 3 forks, 4 workers,
        interpreted and adaptive beside native; temporal controls are a droppable part."""
        variants = self.modes("interpreted", "adaptive")
        cells = self.grid("breakeven", "breakeven-ldbc-sf1", "ldbc-sf1", "ldbc", (), "ldbc-sf1",
                          [4], variants, 3, 1, "breakeven/ldbc-sf1", kind="series", series=SERIES)
        cells += self.grid("breakeven", "breakeven-temporal", "temporal-medium", "temporal",
                           temporal("a", False), "temporal-medium-a", [4], variants, 3, 1,
                           "breakeven/temporal-medium", kind="series", series=SERIES, order=1)
        cells += self.grid("breakeven", "breakeven-temporal-ctl", "temporal-medium", "temporal",
                           temporal("a", True), "temporal-medium-a", [4], variants, 3, 1,
                           "breakeven/temporal-medium-ctl", kind="series", series=SERIES,
                           part="breakeven:temporal-ctl")
        return cells

    def plan_q17_fork_states(self) -> list[Cell]:
        """Q17: LDBC SF1 q12 at one worker, 16 plain forks per mode beside native, then 8 forks per
        mode with JIT recordings and compilation logs (`q17-forks.json` maps them to forks)."""
        cells = self.grid("q17-fork-states", "q17-plain", "ldbc-sf1", "ldbc", ("q12",), "ldbc-sf1",
                          [1], [NATIVE], 2, 1, "q17/plain")
        for mode in ("interpreted", "eager"):
            cells += self.grid("q17-fork-states", "q17-plain", "ldbc-sf1", "ldbc", ("q12",),
                               "ldbc-sf1", [1], [Variant(mode)], 16, 1, "q17/plain")
        for mode in ("interpreted", "eager"):
            directory = self.results / "q17" / "logged" / mode
            flags = tuple(c4.diagnostic_flags("jit", directory, self.results / "diag" / "jit.jfc"))
            cells += self.grid("q17-fork-states", "q17-logged", "ldbc-sf1", "ldbc", ("q12",),
                               "ldbc-sf1", [1], [Variant(mode, "logged", flags)], 8, 1,
                               "q17/logged")
        return cells

    def plan_graal_jit(self) -> list[Cell]:
        """Q7: the runner on GraalVM Community 25 (Graal as the JIT) beside Temurin C2,
        interpreted and adaptive, 1 and 8 workers, two rounds of one fork, native beside."""
        variants = [NATIVE, Variant("interpreted"), Variant("interpreted", "graal", java="graal"),
                    Variant("adaptive"), Variant("adaptive", "graal", java="graal")]
        cells = self.grid("graal-jit", "graal-ldbc-sf1", "ldbc-sf1", "ldbc", (), "ldbc-sf1",
                          [1, 8], variants, 1, 2, "graal-jit/ldbc-sf1")
        cells += self.grid("graal-jit", "graal-temporal", "temporal-medium", "temporal",
                           GRAAL_TEMPORAL, "temporal-medium-a", [1, 8], variants, 1, 2,
                           "graal-jit/temporal-medium", part="graal-jit:temporal")
        return cells

    def plan_load_mode(self) -> list[Cell]:
        """Q7: load mode, 1, 4 and 16 clients on one database, 8 workers on the eight-core
        placement, native beside interpreted and adaptive."""
        cells = []
        for data, source, names, workload in (
                ("ldbc-sf1", "ldbc", (), "ldbc-sf1"),
                ("temporal-medium", "temporal", temporal("a") + temporal("b"),
                 "temporal-medium-a")):
            for index, clients in enumerate(LOAD_CLIENTS):
                row = []
                for variant in (NATIVE, Variant("interpreted"),
                                Variant("adaptive", part="load-mode:adaptive")):
                    row.append(Cell(
                        phase="load-mode", step=f"load-{data}-c{clients}-{variant.stem}",
                        out=f"load-mode/{data}/c{clients}/{variant.stem}.json", dataset=data,
                        source=source, names=names, engine=variant.engine, threads=8,
                        workload=workload, kind="load", clients=clients, part=variant.part,
                        questions=("Q7",)))
                cells += row[::-1] if index % 2 else row
        return cells

    def plan_memory_pressure(self) -> list[Cell]:
        """Q7: LDBC SF1, 4 workers, Ladybug4j `--memory-budget` against native `--buffer-pool` of
        the same size, and both unconstrained."""
        cells = []
        for index, setting in enumerate(MEMORY_SETTINGS):
            config = f"budget-{setting or 'default'}"
            variants = [Variant("native", config, ("--buffer-pool", setting) if setting else ()),
                        Variant("interpreted", config,
                                ("--memory-budget", setting) if setting else ())]
            cells += self.grid("memory-pressure", f"memory-{config}", "ldbc-sf1", "ldbc", (),
                               "ldbc-sf1", [4], variants, 1, 1, f"memory-pressure/{config}",
                               order=index)
        return cells

    def plan_avx(self) -> list[Cell]:
        """Q7: `-XX:UseAVX=2` against the default (AVX-512) at one worker, interpreted, on the
        typed columns with Vector API kernels and the 12 LDBC JMH queries, beside native."""
        variants = [NATIVE, Variant("interpreted"),
                    Variant("interpreted", "avx2", ("--jvm-arg", "-XX:UseAVX=2"))]
        cells = self.grid("avx", "avx-types", "types-medium", "types-medium",
                          typed(AVX_COLUMNS, AVX_SHAPES), "types-medium", [1], variants, 1, 2,
                          "avx/types-medium")
        cells += self.grid("avx", "avx-ldbc", "ldbc-sf1", "ldbc", tuple(c2.JMH_QUERIES),
                           "ldbc-sf1", [1], variants, 1, 2, "avx/ldbc-sf1", order=1)
        return cells

    # ---- campaign150-b ----

    def plan_ldbc_sf1_r1(self) -> list[Cell]:
        """Q3, Q4, Q5, Q9: LDBC SF1, three modes at 1, 4, 8 and 16 workers, two forks, native."""
        return self.grid("ldbc-sf1-r1", "ldbc-sf1", "ldbc-sf1", "ldbc", (), "ldbc-sf1",
                         [1, 4, 8, 16], self.modes("interpreted", "eager", "adaptive"), 2, 1,
                         "ldbc-sf1")

    def plan_ldbc_sf1_r2(self) -> list[Cell]:
        """The second round, order reversed; 16 workers run in round 1 only."""
        return self.grid("ldbc-sf1-r2", "ldbc-sf1", "ldbc-sf1", "ldbc", (), "ldbc-sf1", [1, 4, 8],
                         self.modes("interpreted", "eager", "adaptive"), 2, 1, "ldbc-sf1",
                         first_round=2,
                         part_by_threads={4: "ldbc-sf1-r2:t4", 8: "ldbc-sf1-r2:t8"})

    def plan_lsqb_sf1(self) -> list[Cell]:
        """LSQB SF1: q2 and q4 in three modes at 1 and 8 workers, two rounds; the long queries
        interpreted and eager at 8 workers, one fork (droppable)."""
        cells = self.grid("lsqb-sf1", "lsqb-short", "lsqb-sf1", "lsqb", LSQB_SHORT, "lsqb-short",
                          [1, 8], self.modes("interpreted", "eager", "adaptive"), 1, 2,
                          "lsqb-sf1/short")
        cells += self.grid("lsqb-sf1", "lsqb-long", "lsqb-sf1", "lsqb", LSQB_LONG, "lsqb-long",
                           [8], self.modes("interpreted", "eager"), 1, 1, "lsqb-sf1/long",
                           part="lsqb-sf1:long", fork_timeout=1800)
        return cells

    def plan_fanout_modes(self) -> list[Cell]:
        """Fan-out ladder (24 queries), interpreted and eager at 1 and 8 workers, two rounds."""
        return self.grid("fanout-modes", "fanout", "fanout", "fanout", (), "fanout", [1, 8],
                         self.modes("interpreted", "eager"), 1, 2, "fanout")

    def plan_vector_capacity(self) -> list[Cell]:
        """Q11: `execution.vectorCapacity` 1024-8192 against the in-phase 2048 cell, interpreted,
        LDBC SF1 at 1, 4 and 8 workers and the fan-out ladder at 1 and 8."""
        variants = [Variant("interpreted", f"vc-{capacity}",
                            ("--engine-option", f"execution.vectorCapacity={capacity}"))
                    for capacity in VECTOR_CAPACITIES]
        cells = self.grid("vector-capacity", "vc-ldbc-sf1", "ldbc-sf1", "ldbc", (), "ldbc-sf1",
                          [1, 4, 8], variants, 1, 1, "vector-capacity/ldbc-sf1",
                          part_by_threads={8: "vector-capacity:t8"})
        cells += self.grid("vector-capacity", "vc-fanout", "fanout", "fanout", (), "fanout",
                           [1, 8], variants, 1, 1, "vector-capacity/fanout",
                           part="vector-capacity:fanout")
        return cells

    def plan_adaptive_threshold(self) -> list[Cell]:
        """Q10: `codegen.adaptiveBatchThreshold` 1000, 3000 and 100000 against the in-phase
        default (10000), adaptive, LDBC SF1, one worker, two rounds, native beside."""
        variants = [NATIVE] + [
            Variant("adaptive", f"threshold-{value}",
                    ("--engine-option", f"codegen.adaptiveBatchThreshold={value}"),
                    part="adaptive-threshold:3000" if value == 3000 else None)
            for value in ADAPTIVE_THRESHOLDS]
        return self.grid("adaptive-threshold", "threshold", "ldbc-sf1", "ldbc", (), "ldbc-sf1",
                         [1], variants, 1, 2, "adaptive-threshold")

    def plan_attribution_sf1(self) -> list[Cell]:
        """Q15: q03h and q03 at 1 and 4 workers beside native (the JFR worker-build split runs
        after, through attribution.py); Q16: one profiled execution per LDBC SF1 query at 4
        workers (QueryProfiler, droppable) and of q03h and q03 at 1 and 4."""
        cells = self.grid("attribution-sf1", "q03h", "ldbc-sf1", "q03h", ("q03h", "q03"),
                          "ldbc-sf1", [1, 4], self.modes("interpreted"), 1, 2,
                          "attribution-sf1/timing")
        for name in ("q03h", "q03"):
            for count in (1, 4):
                cells.append(self.profile_cell("attribution-sf1", "ldbc-sf1", "q03h", name,
                                               "interpreted", count, "ldbc-sf1", 200, None))
        for name in names_of("ldbc"):
            if name != "q03":
                cells.append(self.profile_cell("attribution-sf1", "ldbc-sf1", "ldbc", name,
                                               "interpreted", 4, "ldbc-sf1", 200,
                                               "attribution-sf1:profiles"))
        return cells

    def profile_cell(self, phase: str, data: str, source: str, name: str, mode: str, count: int,
                     workload: str, warmups: int, part: str | None) -> Cell:
        return Cell(phase=phase, step=f"{phase}-profile-{name}-{mode}-t{count}",
                    out=f"{phase}/profiles/{mode}-t{count}/{name}", dataset=data, source=source,
                    names=(name,), engine=mode, threads=count, workload=workload, kind="profile",
                    part=part, warmups=warmups, questions=("Q16",))

    def plan_best_of(self) -> list[Cell]:
        """Q5 (design D6): per query the best (mode, workers, vector capacity) of this session's
        round 1, Q11 and the fan-out and LSQB grids, confirmed on fresh forks: two rounds of two
        forks, native beside at the chosen worker counts."""
        sets = [("ldbc-sf1", "ldbc", "ldbc-sf1", ["ldbc-sf1/round-1",
                                                  "vector-capacity/ldbc-sf1/round-1"]),
                ("fanout", "fanout", "fanout", ["fanout/round-1",
                                                "vector-capacity/fanout/round-1"]),
                ("lsqb-sf1", "lsqb", "lsqb-short", ["lsqb-sf1/short/round-1",
                                                    "lsqb-sf1/long/round-1"])]
        return self.best_of_cells("best-of", sets, forks=2)

    # ---- campaign150-c ----

    def plan_temporal_c(self) -> list[Cell]:
        """Q8: class C at `medium`, interpreted, eager and adaptive (a tag) at 1 and 8 workers,
        one fork, a 600 s fork timeout, native beside."""
        variants = [NATIVE, Variant("interpreted"), Variant("eager"),
                    Variant("adaptive", part="temporal-c-adaptive")]
        return self.grid("temporal-c", "temporal-c", "temporal-medium", "temporal",
                         temporal("c"), "temporal-medium-c", [1, 8], variants, 1, 1,
                         "temporal-medium/c", fork_timeout=600)

    def plan_temporal_a(self) -> list[Cell]:
        """Class A (a01-a15 with controls) in three modes at 1, 4 and 8 workers, two rounds of one
        fork, temporal adjacency `auto` (the default), plus interpreted with adjacency `off` at 1
        and 8 workers (a tag); round 2 of adaptive is a tag too."""
        off = Variant("interpreted", "adjacency-off", ("--engine-option", "adjacency.temporal=off"),
                      part="temporal-a-adjacency-off")
        cells = self.grid("temporal-a", "temporal-a", "temporal-medium", "temporal", temporal("a"),
                          "temporal-medium-a", [1, 4, 8],
                          self.modes("interpreted", "eager", "adaptive") + [off], 1, 2,
                          "temporal-medium/a")
        cells = [cell for cell in cells if not (cell.config == "adjacency-off" and
                                                cell.threads == 4)]
        return [replace(cell, part="temporal-a-adaptive-r2")
                if cell.engine == "adaptive" and cell.round == 2 else cell for cell in cells]

    def plan_temporal_b(self) -> list[Cell]:
        """Q13: class B (b01, b02 with controls), as class A without the adjacency cells."""
        return self.grid("temporal-b", "temporal-b", "temporal-medium", "temporal", temporal("b"),
                         "temporal-medium-b", [1, 4, 8],
                         self.modes("interpreted", "eager", "adaptive"), 1, 2,
                         "temporal-medium/b")

    def plan_temporal_large(self) -> list[Cell]:
        """Temporal `large`: class A core (a01, a07, a11-a15 with controls) and class C k2/k3
        forms, interpreted and eager at 1 and 8 workers, one fork, native beside; class C at one
        worker is droppable."""
        cells = self.grid("temporal-large", "large-a", "temporal-large", "temporal",
                          TEMPORAL_A_CORE, "temporal-large-a", [1, 8],
                          self.modes("interpreted", "eager"), 1, 1, "temporal-large/a-core",
                          fork_timeout=1800)
        cells += self.grid("temporal-large", "large-c", "temporal-large", "temporal",
                           TEMPORAL_C_K23, "temporal-large-c", [8, 1],
                           self.modes("interpreted", "eager"), 1, 1, "temporal-large/c-k23",
                           part_by_threads={1: "temporal-large:c-t1"}, fork_timeout=1800)
        return cells

    def plan_profiles_c(self) -> list[Cell]:
        """Q12: async-profiler collapsed CPU stacks of a01 and a07-a15, eager and interpreted, one
        worker; Q14: the string queries of typed `medium` and LDBC SF1 (droppable), interpreted.
        One profiled fork per query; never a timing cell."""
        cells = []
        sets = [("temporal-medium", "temporal", TEMPORAL_Q12, "temporal-medium-a",
                 ("eager", "interpreted"), None),
                ("types-medium", "types-medium", typed(STRING_COLUMNS), "types-medium",
                 ("interpreted",), None),
                ("ldbc-sf1", "ldbc", names_of("ldbc"), "ldbc-sf1", ("interpreted",),
                 "profiles-c:ldbc")]
        for data, source, names, workload, modes, part in sets:
            for mode in modes:
                for name in names:
                    directory = self.results / "profiles-c" / data / f"{mode}-t1"
                    agent = (f"-agentpath:{base.ASYNC_PROFILER}=start,event=cpu,interval=1ms,"
                             f"collapsed,file={directory}/{name}-%p.collapsed")
                    cells.append(Cell(
                        phase="profiles-c", step=f"profiles-{data}-{mode}-{name}",
                        out=f"profiles-c/{data}/{mode}-t1/{name}.json", dataset=data,
                        source=source, names=(name,), engine=mode, threads=1,
                        workload=workload, kind="async", extra=("--jvm-arg", agent),
                        config="async-cpu", part=part, fork_timeout=600,
                        questions=("Q12",) if data == "temporal-medium" else ("Q14",)))
        return cells

    def plan_crossover(self) -> list[Cell]:
        """Selectivity crossover maps: typed `medium` filters at 1, 10 and 50 % on value and
        nullable columns, interpreted and eager, one worker, two rounds, native beside."""
        cells = self.grid("crossover", "crossover", "types-medium", "types-medium",
                          typed(CROSSOVER_COLUMNS, CROSSOVER_SHAPES), "types-medium", [1],
                          self.modes("interpreted", "eager"), 1, 2, "crossover")
        return [replace(cell, part="crossover:r2") if cell.round == 2 else cell
                for cell in cells]

    def plan_best_of_temporal(self) -> list[Cell]:
        """Q5 for temporal `medium` classes A and B: the best (mode, workers) of round 1,
        confirmed on two fresh forks."""
        sets = [("temporal-medium", "temporal", "temporal-medium-a",
                 ["temporal-medium/a/round-1", "temporal-medium/b/round-1"])]
        return self.best_of_cells("best-of-temporal", sets, forks=1)

    # ---- campaign150-d ----

    def plan_ldbc_sf10_r1(self) -> list[Cell]:
        """Q6: LDBC SF10, three modes at 4 and 8 workers, two forks, native beside."""
        return self.grid("ldbc-sf10-r1", "ldbc-sf10", "ldbc-sf10", "ldbc", (), "ldbc-sf10", [4, 8],
                         self.modes("interpreted", "eager", "adaptive"), 2, 1, "ldbc-sf10",
                         fork_timeout=1800)

    def plan_ldbc_sf10_r2(self) -> list[Cell]:
        return self.grid("ldbc-sf10-r2", "ldbc-sf10", "ldbc-sf10", "ldbc", (), "ldbc-sf10", [4, 8],
                         self.modes("interpreted", "eager", "adaptive"), 2, 1, "ldbc-sf10",
                         first_round=2, part_by_threads={8: "ldbc-sf10-r2:t8"},
                         fork_timeout=1800)

    def sf10_medians(self) -> dict[str, float]:
        return base.medians(base.read(self.results / "ldbc-sf10/round-1/interpreted-t4.json"))

    def plan_attribution_sf10(self) -> list[Cell]:
        """Q16 at SF10: one profiled execution of the five slowest queries of round 1
        (interpreted, 4 workers), interpreted and eager."""
        medians = self.sf10_medians()
        slowest = [name for _, name in sorted(((-value, name) for name, value in medians.items()))]
        names = slowest[:SLOWEST_SF10] or ["q30", "q05", "q20", "q12", "q11"]
        return [self.profile_cell("attribution-sf10", "ldbc-sf10", "ldbc", name, mode, 4,
                                  "ldbc-sf10", 20, None)
                for name in names for mode in ("interpreted", "eager")]

    def plan_ldbc_sf10_t1(self) -> list[Cell]:
        """Q6 at one worker: the queries under 2 s at 4 workers in round 1, interpreted and eager
        (droppable), two rounds, native beside."""
        medians = self.sf10_medians()
        names = tuple(name for name in names_of("ldbc")
                      if medians.get(name, 0) < SF10_T1_LIMIT_NANOS) if medians else ()
        if medians and not names:
            return []
        variants = [NATIVE, Variant("interpreted"), Variant("eager", part="ldbc-sf10-t1:eager")]
        return self.grid("ldbc-sf10-t1", "ldbc-sf10-t1", "ldbc-sf10", "ldbc", names, "ldbc-sf10",
                         [1], variants, 1, 2, "ldbc-sf10-t1", fork_timeout=1800)

    # ---- best-of (design D6) ----

    def best_of_cells(self, phase: str, sets, forks: int) -> list[Cell]:
        cells, choices = [], {}
        for data, source, workload, directories in sets:
            choice = choose_best([self.results / directory for directory in directories])
            choices[data] = choice
            if not choice:
                # Before the grids ran (estimates, checks): every query interpreted at 8 workers.
                names = names_of(source)
                if source == "lsqb":
                    names = LSQB_SHORT
                choice = {name: {"mode": "interpreted", "threads": 8, "config": "default",
                                 "extra": []} for name in names}
            groups: dict[tuple, list[str]] = {}
            for name, best in choice.items():
                key = (best["mode"], best["threads"], best["config"], tuple(best["extra"]))
                groups.setdefault(key, []).append(name)
            by_threads: dict[int, list[str]] = {}
            for (_, count, _, _), names in groups.items():
                by_threads.setdefault(count, []).extend(names)
            for number in (1, 2):
                row = []
                for count, names in sorted(by_threads.items()):
                    row.append(self.best_cell(phase, data, source, workload, tuple(sorted(names)),
                                              NATIVE, count, forks, number))
                for (mode, count, config, extra), names in sorted(groups.items()):
                    variant = Variant(mode, "best" if config == "default" else f"best-{config}",
                                      extra)
                    row.append(self.best_cell(phase, data, source, workload, tuple(sorted(names)),
                                              variant, count, forks, number))
                cells += row if number == 1 else row[::-1]
        if not self.dry and self.results.is_dir() and any(choices.values()):
            kit.write_json(self.results / phase / "choice.json", choices)
        return cells

    def best_cell(self, phase, data, source, workload, names, variant, count, forks, number):
        stem = f"{variant.stem}-t{count}"
        return Cell(phase=phase, step=f"{phase}-{data}-r{number}-{stem}",
                    out=f"{phase}/{data}/round-{number}/{stem}.json", dataset=data, source=source,
                    names=names, engine=variant.engine, threads=count, workload=workload,
                    forks=forks, extra=variant.extra, config=variant.config, round=number,
                    fork_timeout=1800 if source == "lsqb" else 900, questions=("Q5",))


def choose_best(directories: list[Path]) -> dict[str, dict]:
    """Per query, the Ladybug4j cell with the lowest warm median among `directories`: its mode,
    worker count, configuration and runner extras; only ok entries whose rows and
    order-insensitive checksum match the same directory's native cell at the same worker count
    take part (a directory without that native cell takes part unchecked)."""
    best: dict[str, dict] = {}
    for directory in directories:
        if not directory.is_dir():
            continue
        cells = {}
        for path in sorted(directory.glob("*-t*.json")):
            if path.name.endswith(".skipped.json"):
                continue
            stem, _, count = path.stem.rpartition("-t")
            if count.isdigit():
                cells[(stem, int(count))] = base.read(path)
        for (stem, count), document in sorted(cells.items()):
            if stem == "native" or document is None:
                continue
            native = base.entries(cells.get(("native", count)))
            meta = cell_meta(directory, stem, count)
            for entry in (document.get("queries") or []):
                warm = entry.get("warm") or {}
                if entry.get("status") != "ok" or not warm.get("medianNanos"):
                    continue
                other = native.get(entry["name"])
                if other is not None and not same_result(other, entry):
                    continue
                current = best.get(entry["name"])
                if current is None or warm["medianNanos"] < current["medianNanos"]:
                    mode, _, config = stem.partition("-")
                    best[entry["name"]] = {"mode": entry.get("mode") or mode, "threads": count,
                                           "config": config or "default",
                                           "extra": meta.get("extra", []),
                                           "medianNanos": warm["medianNanos"],
                                           "from": f"{directory}/{stem}-t{count}"}
    return best


def cell_meta(directory: Path, stem: str, count: int) -> dict:
    """The recorded runner extras of the cell that wrote `<directory>/<stem>-t<count>.json`; the
    configuration's extras otherwise (an `execution.vectorCapacity` setting from its name)."""
    for parent in [directory, *directory.parents]:
        cells = parent / "cells"
        if cells.is_dir():
            relative = directory.relative_to(parent) / f"{stem}-t{count}.json"
            for path in cells.glob("*.json"):
                meta = base.read(path) or {}
                if meta.get("out") == str(relative):
                    return {"extra": [value for value in meta.get("extra", [])]}
            break
    _, _, config = stem.partition("-")
    if config.startswith("vc-"):
        return {"extra": ["--engine-option", f"execution.vectorCapacity={config[3:]}"]}
    return {"extra": []}


def same_result(native: dict, java: dict) -> bool:
    return (native.get("rows"), native.get("unorderedChecksum")) == \
        (java.get("rows"), java.get("unorderedChecksum"))


# ---- estimates, bounds and the static plan ----


def phase_estimate(profile: str, phase: str, planner: Planner | None = None,
                   finished=None) -> float:
    """Expected seconds of a phase from its plan: the cells not dropped (and, during a session,
    not finished) plus their fixed parts; fixed phases from FIXED_MINUTES."""
    planner = planner or Planner.standalone(profile)
    if planner.dropped(phase):
        return 0.0
    if (profile, phase) in EXPECTED_OVERRIDES:
        return EXPECTED_OVERRIDES[(profile, phase)] * 60.0
    if phase in FIXED_MINUTES:
        return FIXED_MINUTES[phase] * 60.0
    if phase == "image":
        return 15 * 60.0 + sum(run["seconds"] for run in planner.image_runs()
                               if not (run["part"] and planner.dropped(run["part"])))
    cells = planner.plan(phase) or []
    seconds = sum(cell.seconds() for cell in cells
                  if not (cell.part and planner.dropped(cell.part))
                  and not (finished and finished(cell.step)))
    if phase == "graal-jit":
        seconds += 5 * 60.0       # GraalVM download, checksum and extraction
    if phase == "attribution-sf1":
        seconds += 6 * 60.0       # attribution.py: q03h and q03, two settings, two runs each
    return seconds


def part_saving(profile: str, item: str, planner: Planner | None = None) -> float:
    """Seconds a drop item saves: a whole phase's estimate, or its part's cells (image runs)."""
    planner = planner or Planner.standalone(profile)
    if ":" not in item and item in phase_names(profile):
        return phase_estimate(profile, item, Planner.standalone(profile))
    total = sum(run["seconds"] for run in planner.image_runs() if run["part"] == item) \
        if item.startswith("image:") else 0.0
    for phase in phase_names(profile):
        for cell in planner.plan(phase) or []:
            if cell.part == item:
                total += cell.seconds()
    return total


def owner(profile: str, item: str) -> str | None:
    """The phase a drop item removes or shortens."""
    if item in phase_names(profile):
        return item
    stem = item.split(":")[0]
    if stem in phase_names(profile):
        return stem
    planner = Planner.standalone(profile)
    for phase in phase_names(profile):
        if any(cell.part == item for cell in planner.plan(phase) or []):
            return phase
    return None


def phase_bound(profile: str, phase: str) -> int:
    """Minutes: 1.25 times the estimate plus the slack the phase's worst cell needs beyond its
    estimate (the fit check reserves a cell's window-based longest time), at least 10."""
    if (profile, phase) in BOUND_OVERRIDES:
        return BOUND_OVERRIDES[(profile, phase)]
    planner = Planner.standalone(profile)
    expected = phase_estimate(profile, phase, planner)
    cells = planner.plan(phase) or []
    slack = max((cell.window_seconds() - cell.seconds() for cell in cells), default=0.0)
    return max(10, 5 * math.ceil((expected * BOUND_FACTOR + max(0.0, slack)) / 300))


@lru_cache(maxsize=None)
def profile_table(profile: str) -> dict:
    """The kit's profile record (phases with bounds, drops with savings, tags, session bound) and
    the expected minutes per phase."""
    role = ROLES[profile]
    phases = [(name, phase_bound(profile, name), keep) for name, keep in role["phases"]]
    expected = {name: max(1, round(phase_estimate(profile, name) / 60))
                for name, _ in role["phases"]}
    drops = [(item, max(1, round(part_saving(profile, item) / 60))) for item in role["drops"]]
    return {"phases": phases, "tags": list(role["tags"]), "drops": drops, "trees": {},
            "boundSeconds": SESSION_SECONDS, "expected": expected}


def register() -> None:
    """Makes the campaign profiles known to the 135, 124.15, 124.10 and 124.1 tables."""
    c4.register()
    for name in ROLES:
        table = profile_table(name)
        record = {key: table[key] for key in ("phases", "tags", "drops", "trees", "boundSeconds")}
        c2.PROFILES.setdefault(name, record)
        c2.EXPECTED.setdefault(name, dict(table["expected"]))
    for phase, families in FAMILIES.items():
        c2.FAMILIES.setdefault(phase, families)
    for phase, names in PHASE_DATASETS.items():
        c2.PHASE_DATASETS.setdefault(phase, names)


def simulate_start_drops(profile: str, hours: float = SESSION_HOURS) -> tuple[list[str], float]:
    """The items the drop planner removes before the first phase of a fresh `hours` session when
    every estimate holds, and the expected minutes left after them."""
    planner = Planner.standalone(profile)

    def needed() -> float:
        return sum(phase_estimate(profile, name, planner) for name in phase_names(profile))

    left = hours * 3600 + kit.DROP_SLACK_SECONDS
    required, dropped = needed(), []
    for item in ROLES[profile]["drops"]:
        if required <= left:
            break
        planner.state["drops"].append(item)
        dropped.append(item)
        required = needed()
    return dropped, required / 60


def plan_text(profile: str, hours: float = SESSION_HOURS) -> str:
    table = profile_table(profile)
    lines = [f"{profile} (results ~/{results_name(profile)}, session bound {hours:g} h)",
             f"  {'phase':<22} {'never dropped':>13} {'expected min':>12} {'bound min':>9}  "
             f"questions"]
    for name, bound, keep in table["phases"]:
        lines.append(f"  {name:<22} {'yes' if keep else 'no':>13} {table['expected'][name]:>12} "
                     f"{bound:>9}  {','.join(FAMILIES.get(name, [])) or '-'}")
    total = sum(table["expected"].values())
    protected = sum(table["expected"][name] for name, _, keep in table["phases"] if keep)
    lines.append(f"  nominal total {total} min ({total / 60:.1f} h); never-dropped {protected} min")
    lines.append("  drop order (lowest priority first, minutes saved): " +
                 ", ".join(f"{item} {saving}" for item, saving in table["drops"]))
    dropped, after = simulate_start_drops(profile, hours)
    lines.append(f"  a fresh {hours:g} h session drops at its start: "
                 f"{', '.join(dropped) or 'nothing'} -> {after:.0f} min ({after / 60:.1f} h)")
    return "\n".join(lines)


# ---- the session ----


class Campaign150(Planner, c4.Checkpoint4):
    def __init__(self, results: Path, jdk: Path, dry_run: bool, profile: str,
                 only: set[str] | None = None, end_by: float | None = None,
                 sf10_wait_minutes: int = SF10_WAIT_MINUTES):
        register()
        super().__init__(results, jdk, dry_run, profile, only, end_by)
        self.current: Cell | None = None
        self.java_override: Path | None = None
        self.sf10_wait_minutes = sf10_wait_minutes

    def run(self) -> int:
        if self.dry:
            print(plan_text(self.profile_name), flush=True)
        self.results.mkdir(parents=True, exist_ok=True)
        kit.write_json(self.results / "campaign.json", {
            "profile": self.profile_name, "dryRun": self.dry, "recorded": kit.now(),
            "plan": profile_table(self.profile_name), "sessionHours": SESSION_HOURS})
        code = None
        try:
            code = super().run()
            return code
        finally:
            self.write_done(code)

    def write_done(self, code: int | None) -> None:
        """`<results>.DONE`: how the session ended and the java processes still running (a host
        is stopped only when the marker exists and lists none)."""
        try:
            found = subprocess.run(["pgrep", "-a", "-x", "java"], capture_output=True, text=True,
                                   timeout=30, check=False).stdout.split("\n")
        except (OSError, subprocess.TimeoutExpired):
            found = ["pgrep failed"]
        status = "finished" if code == 0 else "stopped" if code == 1 else "crashed"
        record = {
            "status": status, "exitCode": code, "at": kit.now(),
            "stopped": self.state.get("stopped"), "drops": self.state.get("drops"),
            "phases": {name: record.get("status")
                       for name, record in self.state.get("phases", {}).items()},
            "javaProcesses": [line for line in found if line.strip() and "<defunct>" not in line],
            # Zombies (exited, unreaped) hold no CPU or memory; listed apart.
            "defunctJava": sum(1 for line in found if "<defunct>" in line)}
        # The copy travels with `fetch-checkpoint`; the marker beside the results is the one the
        # stop rule reads, written last.
        kit.write_json(self.results / "DONE.json", record)
        kit.write_json(self.results.with_name(self.results.name + ".DONE"), record)

    # ---- drops and fits ----

    def plan_drops(self, current: str) -> None:
        """Drops items in the profile's order while the expected seconds of the pending phases,
        from `current` on, exceed the time left; a resumed phase counts only its unfinished
        cells, and a dropped part's cells no longer count."""
        if self.dry:
            return
        names = phase_names(self.profile_name)
        pending = [name for name in names[names.index(current):]
                   if not self.finished(name) and not self.dropped(name)
                   and (self.only is None or name in self.only)]

        def needed() -> float:
            return sum(phase_estimate(self.profile_name, name, self, self.step_finished)
                       for name in pending if not self.dropped(name))

        left = self.remaining() + kit.DROP_SLACK_SECONDS
        protected = {name for name, keep in ROLES[self.profile_name]["phases"] if keep}
        required = needed()
        for item in ROLES[self.profile_name]["drops"]:
            if required <= left:
                break
            phase = owner(self.profile_name, item)
            if self.dropped(item) or phase not in pending or item in protected:
                continue
            self.state["drops"].append(item)
            required = needed()
            self.log(f"budget: {int(left)} s left for {int(required)} s after dropping {item}")
        self.save()

    def fits(self, name: str, queries: Path, modes: int, options: list[str], out: Path) -> bool:
        """As the kit for steady and load cells; repeated-cold, series and profiled cells use
        twice their estimate, since their windows are not runner windows."""
        cell = self.current
        if cell is None or cell.kind in ("steady", "load") or self.dry:
            return super().fits(name, queries, modes, options, out)
        if self.deadline is None or self.step_finished(name):
            return True
        longest, left = cell.window_seconds(), self.deadline - time.time()
        if longest <= left:
            return True
        self.log(f"step {name}: skipped, it can take {int(longest)} s and the phase has "
                 f"{int(left)} s left")
        kit.write_json(out.with_suffix(".skipped.json"),
                       {"reason": "does not fit the phase", "longestSeconds": longest,
                        "leftSeconds": round(left, 1)})
        return False

    def java_path(self) -> str:
        return str(self.java_override / "bin/java") if self.java_override else \
            super().java_path()

    def cpus(self, threads: int) -> list[int]:
        """D7.6: 8 workers on one logical CPU of each of the 8 cores (core 0's second thread, so
        CPU 0 stays with the controller), 16 on every logical CPU; the kit's placement below."""
        cores = self.placement["cores"]
        if threads == 16:
            return self.placement["allCpus"]
        if threads == 8:
            if len(cores) < 8:
                return [core[0] for core in cores]
            return [core[0] for core in cores[1:8]] + [cores[0][-1]]
        return super().cpus(threads)

    # ---- cells ----

    def run_cells(self, cells: list[Cell]) -> None:
        reported = set()
        for cell in cells:
            if cell.part and self.dropped(cell.part):
                if cell.part not in reported:
                    self.log(f"{cell.phase}: part {cell.part} dropped for the session budget")
                    reported.add(cell.part)
                continue
            self.execute(cell)

    def dry_names(self, cell: Cell) -> tuple[str, ...]:
        available = names_of(cell.source, True) if cell.source in SOURCES else ("q03h",)
        wanted = cell.names or available
        chosen = [name for name in wanted if name in available][:1]
        return tuple(chosen or available[:1])

    def query_file(self, cell: Cell, names: tuple[str, ...]) -> Path:
        if cell.source == "q03h":
            source = self.q03h_queries()
        else:
            source = DRY_SOURCES.get(cell.source, SOURCES[cell.source]) if self.dry else \
                SOURCES[cell.source]
        wanted = names or names_of(cell.source, self.dry)
        label = "-".join(wanted) if len(wanted) <= 2 else \
            hashlib.sha1(",".join(wanted).encode()).hexdigest()[:12]
        return self.subset(f"{cell.source}-{label}", source, wanted)

    def q03h_queries(self) -> Path:
        """q03 and q03h (q03 on post 32484) as one query file."""
        text = (base.LDBC_QUERY_DIR / "q03.cypher").read_text()
        changed, count = re.subn(r"\{ID: \d+\}", "{ID: %d}" % Q03H_POST, text)
        if count != 1:
            raise RuntimeError("q03.cypher no longer names one post ID; q03h cannot be derived")
        path = self.results / "queries" / "q03h-source.queries.json"
        kit.write_json(path, {"schema": "ladybug4j.benchmark-queries/1", "queries": [
            {"name": "q03h", "cypher": changed.strip()},
            {"name": "q03", "path": str(base.LDBC_QUERY_DIR / "q03.cypher")}]})
        return path

    def execute(self, cell: Cell) -> None:
        data = DRY_STAND_INS.get(cell.dataset) if self.dry else cell.dataset
        out = self.results / cell.out
        if data is None:
            self.log(f"step {cell.step}: no dry-run stand-in for {cell.dataset}, skipped")
            return
        if cell.requires and not Path(cell.requires).is_file():
            self.log(f"step {cell.step}: skipped, {cell.requires} is missing")
            kit.write_json(out.with_suffix(".skipped.json"),
                           {"reason": f"missing {cell.requires}"})
            return
        java = None
        if cell.java == "graal":
            java = None if self.dry else self.graal_home()
            if java is None:
                self.log(f"step {cell.step}: skipped, no GraalVM"
                         f"{' in a dry run' if self.dry else ''}")
                return
        if cell.kind == "async" and not base.ASYNC_PROFILER.is_file():
            kit.write_json(self.results / cell.phase / f"{cell.dataset}-async-absent.json",
                           {"reason": f"no {base.ASYNC_PROFILER}"})
            return
        names = self.dry_names(cell) if self.dry else cell.names
        queries = self.query_file(cell, names)
        options = cell.options(self.dry)
        self.record_cell(cell, data, names, options)
        db = dataset(data)
        cpus = self.placement[cell.cpus] if cell.cpus else self.cpus(cell.threads)
        timeout = min(cell.timeout_seconds(), 24 * 3600.0)
        self.current, self.java_override = cell, java
        try:
            if cell.kind == "profile":
                self.query_profile(cell, db, queries, names, cpus, timeout)
            elif cell.engine == "native":
                self.native_cell(cell.step, db, queries, cell.threads, options, out, cpus=cpus,
                                 timeout=timeout)
            else:
                if cell.kind == "async":
                    (self.results / cell.out).parent.mkdir(parents=True, exist_ok=True)
                self.bench(cell.step, db, queries, cell.engine, cell.threads, options, out,
                           cpus=cpus, timeout=timeout)
        finally:
            self.current, self.java_override = None, None

    def record_cell(self, cell: Cell, data: str, names, options: list[str]) -> None:
        meta = {**asdict(cell), "datasetRun": data, "namesRun": list(names),
                "options": options, "session": self.results.name,
                "profile": self.profile_name, "recorded": kit.now()}
        kit.write_json(self.results / "cells" / f"{cell.step}.json", meta)

    def query_profile(self, cell: Cell, db: Path, queries: Path, names, cpus, timeout) -> None:
        """Q16: QueryProfiler (the single-query profile command) on one query after `warmups`
        unrecorded runs, under the cell's CPUs; writes `<out>/<stamp>-profile/summary.json`."""
        if not db.is_file():
            self.log(f"step {cell.step}: skipped, no database {db}")
            return
        entry = json.loads(queries.read_text())["queries"][0]
        if "path" in entry:
            text = Path(entry["path"]).read_text()
        else:
            text = entry["cypher"]
        query = self.results / cell.out / "query.cypher"
        query.parent.mkdir(parents=True, exist_ok=True)
        query.write_text(text)
        command = [self.java_path(), *jvm_options(), "-cp", str(attribution.bench_jar()),
                   PROFILER_MAIN, "--db", str(db), "--query", f"@{query}", "--codegen",
                   cell.engine, "--warmups", str(2 if self.dry else cell.warmups),
                   "--settings", str(JFC), "--perf-dir", str(self.results / cell.out)]
        self.step(cell.step, command, min(timeout, 1800.0), cpus=cpus)

    # ---- phases: build and datasets ----

    def phase_build(self) -> None:
        super().phase_build()
        if self.profile_name == "campaign150-a":
            # The committed distributable jar, the image's JVM reference (`jvm-head`).
            self.step("build-main-fat-jar", ["./gradlew", "--no-daemon", "--console=plain",
                                             ":main:fatJar"], 1800, required=True)

    def profile_datasets(self) -> list[str]:
        names = {name for phase in phase_names(self.profile_name)
                 for name in c2.PHASE_DATASETS.get(phase, [])}
        ordered = [name for name in c2.DATASET_BUILDS if name in names]
        return ordered + (["ldbc-sf10"] if "ldbc-sf10" in names else [])

    def phase_datasets(self) -> None:
        """Builds the datasets the profile reads that are missing, except LDBC SF10, which is
        built separately on its host: the phase waits for its build record, bounded, and stops
        the session when it does not appear."""
        for name in c2.DRY_DATASETS if self.dry else self.profile_datasets():
            if name == "ldbc-sf10":
                self.wait_for_sf10()
            elif dataset(name).is_file():
                self.log(f"dataset {name}: present")
            elif name in c2.DATASET_BUILDS:
                arguments, timeout = c2.DATASET_BUILDS[name]
                self.step(f"dataset-{name}", [sys.executable, str(kit.DATASETS_PY), *arguments],
                          timeout)

    def wait_for_sf10(self) -> None:
        started = time.time()
        limit = started + self.sf10_wait_minutes * 60
        announced = 0.0
        while not (SF10_RECORD.is_file() and dataset("ldbc-sf10").is_file()):
            now = time.time()
            if now >= min(limit, self.deadline - 60):
                raise kit.SessionStop(
                    f"LDBC SF10 is not ready after waiting {int((now - started) / 60)} min: no "
                    f"{SF10_RECORD}; build it with `datasets.py ldbc --scale 10` and start the "
                    "session again")
            if now - announced >= 600:
                self.log(f"dataset ldbc-sf10: waiting for {SF10_RECORD}")
                announced = now
            time.sleep(60)
        kit.write_json(self.results / "sf10-build-record.json", kit.read_json(SF10_RECORD))
        self.log("dataset ldbc-sf10: present")

    # ---- phases: campaign150-a ----

    def phase_cold_grid(self) -> None:
        self.run_cells(self.plan_cold_grid())

    def phase_breakeven(self) -> None:
        self.run_cells(self.plan_breakeven())

    def phase_q17_fork_states(self) -> None:
        jfc = self.results / "diag" / "jit.jfc"
        jfc.parent.mkdir(parents=True, exist_ok=True)
        jfc.write_text(c4.JIT_JFC)
        self.run_cells(self.plan_q17_fork_states())
        for mode in ("interpreted", "eager"):
            directory = self.results / "q17" / "logged" / mode
            if directory.is_dir():
                kit.write_json(directory / "q17-forks.json", fork_logs(
                    directory, base.read(self.results / "q17/logged/round-1" /
                                         f"{mode}-logged-t1.json")))
                self.finish_directory(directory)

    def phase_graal_jit(self) -> None:
        if not self.dry and self.ensure_graal() is not None:
            facts = self.results / "graal-jit" / "graal-flags.txt"
            facts.parent.mkdir(parents=True, exist_ok=True)
            self.step("graal-flags", [str(GRAAL_HOME / "bin/java"), "-XX:+PrintFlagsFinal",
                                      "-version"], 120, stdout=facts)
        self.run_cells(self.plan_graal_jit())

    def phase_load_mode(self) -> None:
        self.run_cells(self.plan_load_mode())

    def phase_memory_pressure(self) -> None:
        self.run_cells(self.plan_memory_pressure())

    def phase_avx(self) -> None:
        self.run_cells(self.plan_avx())

    def graal_home(self) -> Path | None:
        return GRAAL_HOME if (GRAAL_HOME / "bin/java").is_file() else None

    def ensure_graal(self) -> Path | None:
        """GraalVM Community 25.0.2 (design D7.3), verified against its published SHA-256."""
        if (GRAAL_HOME / "bin/native-image").is_file():
            return GRAAL_HOME
        downloads = Path.home() / "downloads"
        downloads.mkdir(parents=True, exist_ok=True)
        archive = downloads / "graalvm-community-jdk-25.0.2_linux-x64_bin.tar.gz"
        checksum = archive.with_name(archive.name + ".sha256")
        self.step("graal-download", ["curl", "-fsSL", "--retry", "3", "-o", str(archive),
                                     GRAAL_URL], 1800)
        self.step("graal-checksum", ["curl", "-fsSL", "--retry", "3", "-o", str(checksum),
                                     GRAAL_URL + ".sha256"], 300)
        if not archive.is_file() or not checksum.is_file():
            self.log("graalvm: download failed")
            return None
        expected = checksum.read_text().split()[0] if checksum.read_text().split() else ""
        actual = base.file_sha256(archive)
        kit.write_json(self.results / "graalvm.json", {"url": GRAAL_URL, "sha256": actual,
                                                       "expected": expected})
        if actual != expected:
            self.log(f"graalvm: checksum {actual} differs from the published {expected}")
            return None
        GRAAL_HOME.mkdir(parents=True, exist_ok=True)
        self.step("graal-extract", ["tar", "-xzf", str(archive), "-C", str(GRAAL_HOME),
                                    "--strip-components=1"], 900)
        return GRAAL_HOME if (GRAAL_HOME / "bin/native-image").is_file() else None

    def phase_image(self) -> None:
        """Q2 (design D4): the interpreter-only native image of the spike's driver, built from a
        scratch copy of the tree with the step-5 edit, against the same driver on the Temurin JVM
        over the scratch jar and the committed jar; every run pinned to the four-core CPUs."""
        out = self.results / "image"
        out.mkdir(parents=True, exist_ok=True)
        # Outside the repository: checkFormat reads every `src/**/*.java` below it.
        scratch = Path(tempfile.gettempdir()) / f"c150-aotsrc-dry-{os.getpid()}" if self.dry \
            else Path.home() / "c150-aotsrc"
        copied = self.step("image-scratch-copy", ["rsync", "-a", "--delete", *SCRATCH_EXCLUDES,
                                                  f"{kit.REPO}/", f"{scratch}/"], 1800)
        if not copied and not (scratch / MEMORY_SOURCES.relative_to(kit.REPO)).is_dir():
            kit.write_json(out / "image-absent.json", {"reason": "the scratch copy failed"})
            return
        try:
            kit.write_json(out / "scratch-edits.json", scratch_edits(scratch))
        finally:
            if self.dry:
                shutil.rmtree(scratch, ignore_errors=True)
        if self.dry:
            self.image_dry_run(out)
            return
        self.step("image-packages", ["sudo", "-n", "env", "DEBIAN_FRONTEND=noninteractive",
                                     "apt-get", "install", "-y", "-q", "--no-install-recommends",
                                     "gcc", "zlib1g-dev", "time"], 1200)
        graal = self.ensure_graal()
        if graal is None:
            kit.write_json(out / "image-absent.json", {"reason": "GraalVM is not available"})
            return
        self.step("image-scratch-jar", ["bash", "-c", f"cd {scratch} && ./gradlew --no-daemon "
                                        "--console=plain -q :main:fatJar"], 1800)
        jars = sorted((scratch / "main/build/libs").glob("ladybug4j-*-all.jar"))
        heads = sorted((kit.REPO / "main/build/libs").glob("ladybug4j-*-all.jar"))
        if len(jars) != 1:
            kit.write_json(out / "image-absent.json", {"reason": f"scratch jars {jars}"})
            return
        classes = out / "classes"
        classes.mkdir(parents=True, exist_ok=True)
        flags = jvm_options()
        self.step("image-javac", [str(graal / "bin/javac"), "-cp", str(jars[0]), "-d",
                                  str(classes), str(DRIVER)], 600)
        config = out / "reachability"
        classpath = f"{jars[0]}:{classes}"
        ldbc = query_paths("ldbc", names_of("ldbc"))
        temporal_a = query_paths("temporal", temporal("a"))
        self.step("image-agent-ldbc", [str(graal / "bin/java"), *flags,
                                       f"-agentlib:native-image-agent=config-output-dir={config}",
                                       "-cp", classpath, "AotDriver",
                                       str(dataset("ldbc-sf0.1")), "3", *ldbc], 1800)
        self.step("image-agent-temporal", [str(graal / "bin/java"), *flags,
                                           f"-agentlib:native-image-agent=config-merge-dir={config}",
                                           "-cp", classpath, "AotDriver",
                                           str(dataset("temporal-medium")), "1", *temporal_a],
                  3600)
        binary = out / "aotdriver"
        self.step("image-build", [str(graal / "bin/native-image"), "--no-fallback", *flags,
                                  *IMAGE_FLAGS, f"-H:ConfigurationFileDirectories={config}",
                                  "-cp", classpath, "-o", str(binary), "AotDriver"], 5400)
        if not binary.is_file():
            kit.write_json(out / "image-absent.json", {"reason": "native-image wrote no binary; "
                                                       "see logs/image-build.log"})
            return
        temurin = str(self.jdk / "bin/java")
        prefixes = {"image": [str(binary)],
                    "jvm-scratch": [temurin, *flags, "-cp", classpath, "AotDriver"],
                    "jvm-head": [temurin, *flags, "-cp", f"{heads[0]}:{classes}", "AotDriver"]
                    if len(heads) == 1 else None}
        # Native rows of the same queries, for the row check of every driver run.
        for data, source, names, workload in (("ldbc-sf1", "ldbc", names_of("ldbc"), "ldbc-sf1"),
                                              ("temporal-medium", "temporal", temporal("a"),
                                               "temporal-medium-a")):
            self.execute(Cell(phase="image", step=f"image-{data}-native-rows",
                              out=f"image/{data}-native-rows.json", dataset=data, source=source,
                              names=names, engine="native", threads=4, workload=workload,
                              kind="cold", forks=1, config="rows", questions=("Q2",)))
        for run in self.image_runs():
            if run["part"] and self.dropped(run["part"]):
                continue
            prefix = prefixes[run["variant"]]
            if prefix is None:
                continue
            runs_dir = out / "runs"
            runs_dir.mkdir(parents=True, exist_ok=True)
            paths = query_paths(run["source"], run["names"])
            self.step(run["name"], ["/usr/bin/time", "-v", "-o",
                                    str(runs_dir / f"{run['name']}.time"), *prefix,
                                    str(dataset(run["dataset"])), str(IMAGE_WARM_RUNS), *paths],
                      max(1800.0, 4 * run["seconds"]), cpus=self.cpus(4),
                      stdout=runs_dir / f"{run['name']}.log")
        kit.write_json(out / "image-runs.json", image_results(out))

    def image_dry_run(self, out: Path) -> None:
        """The dry run's image check: the scratch edit above, then the driver compiled with the
        session JDK against the bench jar and run once on the JVM over SF0.1 q01."""
        classes = out / "classes"
        classes.mkdir(parents=True, exist_ok=True)
        jar = attribution.bench_jar()
        self.step("image-javac", [str(self.jdk / "bin/javac"), "-cp", str(jar), "-d",
                                  str(classes), str(DRIVER)], 600)
        runs_dir = out / "runs"
        runs_dir.mkdir(parents=True, exist_ok=True)
        self.step("image-ldbc-sf0.1-jvm-head-r1",
                  [str(self.jdk / "bin/java"), *jvm_options(), "-cp", f"{jar}:{classes}",
                   "AotDriver", str(dataset("ldbc-sf0.1")), "2", *query_paths("ldbc", ("q01",))],
                  600, cpus=self.cpus(4), stdout=runs_dir / "image-ldbc-sf0.1-jvm-head-r1.log")
        kit.write_json(out / "image-runs.json", image_results(out))

    # ---- phases: campaign150-b ----

    def phase_ldbc_sf1_r1(self) -> None:
        self.run_cells(self.plan_ldbc_sf1_r1())

    def phase_ldbc_sf1_r2(self) -> None:
        self.run_cells(self.plan_ldbc_sf1_r2())

    def phase_lsqb_sf1(self) -> None:
        self.run_cells(self.plan_lsqb_sf1())

    def phase_fanout_modes(self) -> None:
        self.run_cells(self.plan_fanout_modes())

    def phase_vector_capacity(self) -> None:
        self.run_cells(self.plan_vector_capacity())

    def phase_adaptive_threshold(self) -> None:
        self.run_cells(self.plan_adaptive_threshold())

    def phase_attribution_sf1(self) -> None:
        self.run_cells(self.plan_attribution_sf1())
        if self.dry:
            return
        # Q15: the worker-build share (setup and queue parts) from the change 104.6 attribution.
        out = self.results / "attribution-sf1" / "attribution"
        q03h = self.results / "queries" / "q03h.cypher"
        q03h.parent.mkdir(parents=True, exist_ok=True)
        q03h.write_text(json.loads(self.q03h_queries().read_text())["queries"][0]["cypher"])
        attribution.run_phase(self.step, self.java_path(), out, self.placement, runs=1000,
                              database=dataset("ldbc-sf1"),
                              queries=[("q03h", q03h), ("q03", base.LDBC_QUERY_DIR / "q03.cypher")],
                              settings=[attribution.SETTINGS[0], attribution.SETTINGS[2]],
                              prefix="attribution-sf1")
        attribution.table(out, str(self.jdk / "bin/jfr"))

    def phase_best_of(self) -> None:
        self.run_cells(self.plan_best_of())

    # ---- phases: campaign150-c ----

    def phase_temporal_c(self) -> None:
        self.run_cells(self.plan_temporal_c())

    def phase_temporal_a(self) -> None:
        self.run_cells(self.plan_temporal_a())

    def phase_temporal_b(self) -> None:
        self.run_cells(self.plan_temporal_b())

    def phase_temporal_large(self) -> None:
        self.run_cells(self.plan_temporal_large())

    def phase_profiles_c(self) -> None:
        self.run_cells(self.plan_profiles_c())
        for path in sorted((self.results / "profiles-c").rglob("*.collapsed")):
            if shutil.which("zstd") and path.stat().st_size > 50_000_000:
                subprocess.run(["zstd", "-q", "--rm", "-f", str(path)], timeout=600, check=False)

    def phase_crossover(self) -> None:
        self.run_cells(self.plan_crossover())

    def phase_best_of_temporal(self) -> None:
        self.run_cells(self.plan_best_of_temporal())

    # ---- phases: campaign150-d ----

    def phase_ldbc_sf10_r1(self) -> None:
        self.run_cells(self.plan_ldbc_sf10_r1())

    def phase_ldbc_sf10_r2(self) -> None:
        self.run_cells(self.plan_ldbc_sf10_r2())

    def phase_attribution_sf10(self) -> None:
        self.run_cells(self.plan_attribution_sf10())

    def phase_ldbc_sf10_t1(self) -> None:
        self.run_cells(self.plan_ldbc_sf10_t1())


@lru_cache(maxsize=None)
def jvm_options() -> tuple[str, ...]:
    """The engine's required JVM options, as the runner's workers get them."""
    return tuple(line.strip() for line in JVM_OPTIONS.read_text().splitlines() if line.strip())


def query_paths(source: str, names) -> list[str]:
    """The `.cypher` files of `names` in query file `source` (the image driver reads files)."""
    path = SOURCES[source]
    entries = {entry["name"]: entry for entry in json.loads(path.read_text())["queries"]}
    return [str((path.parent / entries[name]["path"]).resolve()) for name in names]


def scratch_edits(root: Path) -> dict:
    """Design D4 step 5 on the scratch copy `root`: `Arena.ofShared()` becomes `Arena.ofAuto()`
    and the closes of those arenas are removed. Refuses the repository itself, and fails when the
    sources no longer hold the spike's four shared arenas and five closes."""
    root = root.resolve()
    if root == kit.REPO.resolve() or kit.REPO.resolve() in [root, *root.parents]:
        raise RuntimeError(f"the scratch edit refuses {root}: it is the repository")
    directory = root / MEMORY_SOURCES.relative_to(kit.REPO)
    shared = closes = 0
    per_file = {}
    for name in SCRATCH_FILES:
        path = directory / name
        text = path.read_text()
        found = text.count("Arena.ofShared()")
        text = text.replace("Arena.ofShared()", "Arena.ofAuto()")
        text, removed = SCRATCH_CLOSE.subn(r"\1// scratch AOT image: automatic arena, no close",
                                           text)
        path.write_text(text)
        per_file[name] = {"sharedArenas": found, "closesRemoved": removed}
        shared += found
        closes += removed
    if (shared, closes) != (SCRATCH_SHARED_SITES, SCRATCH_CLOSE_SITES):
        raise RuntimeError(f"scratch edit found {shared} shared arenas and {closes} closes, "
                           f"expected {SCRATCH_SHARED_SITES} and {SCRATCH_CLOSE_SITES}")
    return {"root": str(root), "files": per_file}


def fork_logs(directory: Path, document: dict | None) -> dict:
    """Q17: the logged forks of one mode in run order (compilation logs and JIT recordings sorted
    by modification time, the runner's fork-indexed recordings by name) beside each fork's
    median, with the slowest and the fastest fork named."""
    entry = (base.entries(document).get("q12") or {})
    medians = (entry.get("warm") or {}).get("forkMedianNanos") or []
    logs = sorted(directory.glob("compilation-*.log*"), key=lambda path: path.stat().st_mtime)
    jit = sorted(directory.glob("jit-*.jfr*"), key=lambda path: path.stat().st_mtime)
    recordings = sorted((directory / "jfr").glob("*-f*.jfr*")) if (directory / "jfr").is_dir() \
        else []
    forks = []
    for index, median in enumerate(medians):
        forks.append({"fork": index + 1, "medianNanos": median,
                      "compilationLog": logs[index].name if index < len(logs) else None,
                      "jitRecording": jit[index].name if index < len(jit) else None,
                      "recording": next((path.name for path in recordings
                                         if f"-f{index + 1}.jfr" in path.name), None)})
    ranked = sorted((fork for fork in forks if fork["medianNanos"]),
                    key=lambda fork: fork["medianNanos"])
    return {"forks": forks, "fastest": ranked[0]["fork"] if ranked else None,
            "slowest": ranked[-1]["fork"] if ranked else None,
            "logsMatchForks": len(logs) == len(medians)}


# ---- image results (Q2) ----

DRIVER_LINE = re.compile(r"^(?P<file>\S+)\.cypher rows=(?P<rows>\d+) prepare_ms (?P<prepare>[\d.]+) "
                         r"first_ms (?P<first>[\d.]+) warm_median_ms (?P<median>[\d.]+) "
                         r"warm_min_ms (?P<min>[\d.]+)$")
OPEN_LINE = re.compile(r"^open_ms ([\d.]+)$")
TIME_FIELDS = {"Elapsed (wall clock) time (h:mm:ss or m:ss)": "wall",
               "Maximum resident set size (kbytes)": "peakRssKb", "Exit status": "exitStatus"}


def wall_seconds(text: str) -> float:
    parts = [float(part) for part in text.split(":")]
    seconds = 0.0
    for part in parts:
        seconds = seconds * 60 + part
    return seconds


def image_results(out: Path) -> dict:
    """Every driver run under `out/runs`: open time, per query rows, prepare, first and warm
    times, and the process's wall time, peak RSS and exit status from `/usr/bin/time -v`."""
    runs = {}
    for log in sorted((out / "runs").glob("*.log")):
        run = {"open_ms": None, "queries": {}}
        for line in log.read_text(errors="replace").splitlines():
            line = line.strip()
            if OPEN_LINE.match(line):
                run["open_ms"] = float(OPEN_LINE.match(line).group(1))
            match = DRIVER_LINE.match(line)
            if match:
                run["queries"][match["file"]] = {
                    "rows": int(match["rows"]), "prepare_ms": float(match["prepare"]),
                    "first_ms": float(match["first"]), "warm_median_ms": float(match["median"]),
                    "warm_min_ms": float(match["min"])}
        timing = log.with_suffix(".time")
        if timing.is_file():
            for line in timing.read_text(errors="replace").splitlines():
                key, _, value = line.strip().rpartition(": ")
                if key in TIME_FIELDS:
                    field_name = TIME_FIELDS[key]
                    run[field_name] = wall_seconds(value) if field_name == "wall" else int(value)
        runs[log.stem] = run
    return runs


# ---- index and report (design D3.9) ----


def session_cells(root: Path) -> list[dict]:
    """The cell index of one fetched session, each cell with its result document."""
    cells = []
    for path in sorted((root / "cells").glob("*.json")):
        meta = base.read(path)
        if not meta:
            continue
        meta["session"] = root.name
        target = root / meta["out"]
        meta["document"] = base.read(target) if target.suffix == ".json" else None
        meta["skipped"] = base.read(target.with_suffix(".skipped.json")) \
            if target.suffix == ".json" else None
        cells.append(meta)
    return cells


def write_campaign_index(root: Path) -> dict:
    """`campaign-index.json`: every recorded cell with its scope and its outcome counts, plus the
    diagnostic index of `diag/`."""
    rows = []
    for cell in session_cells(root):
        document = cell.pop("document")
        statuses = {}
        if document:
            for entry in document.get("queries") or document.get("runs") or []:
                statuses[entry.get("status")] = statuses.get(entry.get("status"), 0) + 1
        rows.append({key: cell.get(key) for key in (
            "phase", "step", "out", "dataset", "datasetRun", "engine", "java", "threads", "kind",
            "forks", "series", "clients", "config", "round", "part", "questions")} |
            {"statuses": statuses, "written": document is not None,
             "partial": bool(document and document.get("partial")),
             "skipped": (cell.get("skipped") or {}).get("reason")})
    index = {"session": root.name, "cells": rows,
             "diagnostics": c4.write_index(root) if (root / "diag").is_dir() else None}
    kit.write_json(root / "campaign-index.json", index)
    return index


def stable(root: Path) -> bool | None:
    verdict = base.read(root / "stability.json")
    return None if verdict is None else bool(verdict.get("stable"))


def entry_stats(entry: dict) -> dict:
    warm = entry.get("warm") or {}
    median, p95 = warm.get("medianNanos"), warm.get("p95Nanos")
    forks = [value for value in warm.get("forkMedianNanos") or [] if value]
    return {"median": median, "spread": (p95 - median) / median if median and p95 else None,
            "forks": forks or ([median] if median else [])}


def combine(entries: list[dict]) -> dict:
    """One query's entries over rounds: the median of every fork median, the largest spread, the
    slowest over the fastest fork median."""
    stats = [entry_stats(entry) for entry in entries if entry.get("status") == "ok"]
    forks = [value for stat in stats for value in stat["forks"]]
    spreads = [stat["spread"] for stat in stats if stat["spread"] is not None]
    return {"medianMs": statistics.median(forks) / 1e6 if forks else None,
            "spread": max(spreads) if spreads else None,
            "forkSpread": max(forks) / min(forks) if len(forks) > 1 else None,
            "forks": len(forks), "rounds": len(stats),
            "statuses": sorted({entry.get("status") for entry in entries}),
            "rows": next((entry.get("rows") for entry in entries if entry.get("rows") is not None),
                         None),
            "checksum": next((entry.get("unorderedChecksum") for entry in entries
                              if entry.get("unorderedChecksum")), None)}


def label(java: dict, native: dict | None, is_stable: bool | None) -> str:
    """The noise label of a number (perf-harness "Noise rule for recorded numbers"): noisy when
    the session is not stable or either side's spread exceeds the configured spread; otherwise
    `fork-spread` when the forks differ by more than the configured flag, else ok."""
    spreads = [java.get("spread")] + ([native.get("spread")] if native else [])
    if is_stable is False or any(value is not None and value > SPREAD for value in spreads):
        return "noisy"
    if is_stable is None:
        return "unverified"
    forks = [java.get("forkSpread")] + ([native.get("forkSpread")] if native else [])
    if any(value is not None and value > FORK_SPREAD_FLAG for value in forks):
        return "fork-spread"
    return "ok"


def measures(sessions: list[Path]) -> list[dict]:
    """Every steady cell's queries, combined over rounds, keyed by session, phase, dataset,
    engine, JVM, workers and configuration."""
    groups: dict[tuple, dict] = {}
    for root in sessions:
        is_stable = stable(root)
        for cell in session_cells(root):
            document = cell.get("document")
            if cell.get("kind") != "steady" or not document:
                continue
            key = (root.name, cell["phase"], cell["datasetRun"], cell["engine"], cell["java"],
                   cell["threads"], cell["config"])
            group = groups.setdefault(key, {"entries": {}, "stable": is_stable,
                                            "settings": document.get("settings") or {},
                                            "rounds": set()})
            group["rounds"].add(cell.get("round"))
            for entry in document.get("queries") or []:
                group["entries"].setdefault(entry["name"], []).append(entry)
    rows = []
    for (session, phase, data, engine, java, threads, config), group in groups.items():
        for name, entries in sorted(group["entries"].items()):
            rows.append({"session": session, "phase": phase, "dataset": data, "engine": engine,
                         "java": java, "threads": threads, "config": config, "query": name,
                         "stable": group["stable"], "windows": windows_of(group["settings"]),
                         **combine(entries)})
    return rows


def windows_of(settings: dict) -> str:
    def seconds(key):
        value = settings.get(key)
        return f"{value / 1e9:g}s" if isinstance(value, (int, float)) else "-"
    return (f"warm-up {seconds('warmupMinNanos')}-{seconds('warmupMaxNanos')}, "
            f"runs {settings.get('runs')}, measure {seconds('measureMinNanos')}-"
            f"{seconds('measureMaxNanos')}")


def pair_native(rows: list[dict]) -> tuple[list[dict], list[dict]]:
    """Ladybug4j rows with their same-phase native row (same session, dataset, workers and query;
    the same configuration where native has one, such as a buffer-pool size): the ratio, the
    cross-check and the label. Mismatches are returned apart and appear in no ratio."""
    natives = {}
    for row in rows:
        if row["engine"] == "native":
            natives[(row["session"], row["phase"], row["dataset"], row["threads"], row["config"],
                     row["query"])] = row
    paired, mismatches = [], []
    for row in rows:
        if row["engine"] == "native":
            continue
        key = (row["session"], row["phase"], row["dataset"], row["threads"])
        native = natives.get(key + (row["config"], row["query"])) or \
            natives.get(key + ("default", row["query"]))
        result = dict(row)
        if native is None:
            result.update(nativeMs=None, ratio=None, check="unpaired", label="unpaired")
        elif (native["rows"], native["checksum"]) != (row["rows"], row["checksum"]):
            mismatches.append({"session": row["session"], "phase": row["phase"],
                               "dataset": row["dataset"], "query": row["query"],
                               "engine": row["engine"], "threads": row["threads"],
                               "config": row["config"],
                               "native": [native["rows"], native["checksum"]],
                               "ladybug4j": [row["rows"], row["checksum"]]})
            continue
        else:
            ratio = row["medianMs"] / native["medianMs"] \
                if row["medianMs"] and native["medianMs"] else None
            result.update(nativeMs=native["medianMs"], ratio=ratio, check="matches native",
                          label=label(row, native, row["stable"]))
        paired.append(result)
    return paired, mismatches


def summarize_groups(rows: list[dict], keys: tuple[str, ...], value: str = "ratio") -> list[dict]:
    groups: dict[tuple, list[dict]] = {}
    for row in rows:
        if row.get(value) is not None:
            groups.setdefault(tuple(row[key] for key in keys), []).append(row)
    summaries = []
    for key, members in sorted(groups.items(), key=lambda item: tuple(map(str, item[0]))):
        values = sorted(row[value] for row in members)
        worst = sorted(members, key=lambda row: -row[value])[:3]
        summaries.append({**dict(zip(keys, key)), "queries": len(values),
                          "geomean": base.geomean(values), "median": values[len(values) // 2],
                          "min": values[0], "max": values[-1],
                          "noisy": sum(1 for row in members if row.get("label") == "noisy"),
                          "worst": ", ".join(f"{row['query']} {row[value]:.2f}" for row in worst)})
    return summaries


def mode_ratios(rows: list[dict], numerator: dict, denominator: dict,
                match: tuple[str, ...] = ("session", "phase", "dataset", "threads", "query"),
                tag: str = "") -> list[dict]:
    """Ladybug4j against Ladybug4j: rows matching `numerator` divided by the row matching
    `denominator` on the `match` fields, labelled as their noisier side."""
    def selected(row, spec):
        return all(row.get(key) == value for key, value in spec.items())
    lower = {tuple(row[key] for key in match): row for row in rows if selected(row, denominator)}
    result = []
    for row in rows:
        if not selected(row, numerator):
            continue
        other = lower.get(tuple(row[key] for key in match))
        if other is None or other is row or not row["medianMs"] or not other["medianMs"]:
            continue
        same = (row["rows"], row["checksum"]) == (other["rows"], other["checksum"])
        result.append({**{key: row[key] for key in match}, "engine": row["engine"],
                       "config": row["config"], "java": row["java"],
                       "baseline": f"{other['engine']}/{other['config']}/{other['java']}",
                       "ratio": row["medianMs"] / other["medianMs"] if same else None,
                       "check": "same result" if same else "result differs",
                       "forks": f"{row['forks']}/{other['forks']}", "windows": row["windows"],
                       "label": label(row, other, row["stable"]) + tag})
    return result


def cold_rows(sessions: list[Path]) -> list[dict]:
    """Q1: per cold cell and query, the medians over every cold process of the start-to-ready
    phases, beside native's spawn-to-exit at the same workers and page cache."""
    groups: dict[tuple, list[dict]] = {}
    for root in sessions:
        for cell in session_cells(root):
            document = cell.get("document")
            if cell.get("kind") != "cold" or not document or cell["phase"] != "cold-grid":
                continue
            key = (root.name, cell["datasetRun"], cell["engine"], cell["threads"], cell["config"])
            for entry in document.get("queries") or []:
                groups.setdefault(key + (entry["name"],), []).extend(
                    record for record in entry.get("cold") or [] if record)
    fields = ("processStartToOpenNanos", "openNanos", "prepareNanos", "firstBatchNanos",
              "firstExecutionNanos", "totalNanos", "spawnToExitNanos")
    rows = []
    for (session, data, engine, threads, config, name), records in sorted(
            groups.items(), key=lambda item: tuple(map(str, item[0]))):
        row = {"session": session, "dataset": data, "engine": engine, "threads": threads,
               "config": config, "query": name, "repeats": len(records)}
        for field_name in fields:
            values = [record[field_name] for record in records
                      if isinstance(record.get(field_name), (int, float))]
            row[field_name.replace("Nanos", "Ms")] = statistics.median(values) / 1e6 \
                if values else None
            if field_name == "spawnToExitNanos" and len(values) > 1:
                ordered = sorted(values)
                p95 = ordered[min(len(ordered) - 1, math.ceil(0.95 * len(ordered)) - 1)]
                median = statistics.median(ordered)
                row["spread"] = (p95 - median) / median if median else None
        rows.append(row)
    natives = {(row["session"], row["dataset"], row["threads"], row["config"], row["query"]): row
               for row in rows if row["engine"] == "native"}
    for row in rows:
        if row["engine"] == "native":
            continue
        cache = "page-cache-dropped" if row["config"] == "page-cache-dropped" else "base"
        native = natives.get((row["session"], row["dataset"], row["threads"], cache,
                              row["query"]))
        if native and native.get("spawnToExitMs") and row.get("spawnToExitMs"):
            row["nativeSpawnToExitMs"] = native["spawnToExitMs"]
            row["ratio"] = row["spawnToExitMs"] / native["spawnToExitMs"]
        row["label"] = "noisy" if (row.get("spread") or 0) > SPREAD else "ok"
    return rows


def breakeven_rows(sessions: list[Path]) -> list[dict]:
    """Q1 break-even: per series cell and query, the cumulative time from process start (start to
    open, open, prepare, the first execution, then every timed execution) as the median over
    forks, against native's; the first execution count at which Ladybug4j's cumulative time is
    at most native's, and the formula (cold difference / warm difference, warm = the median of
    the last half of the series)."""
    groups: dict[tuple, dict] = {}
    for root in sessions:
        for cell in session_cells(root):
            document = cell.get("document")
            if cell.get("kind") != "series" or not document:
                continue
            for entry in document.get("queries") or []:
                if entry.get("status") != "ok":
                    continue
                curves = []
                for cold, series in zip(entry.get("cold") or [], entry.get("series") or []):
                    if not cold or not series or not series.get("nanos"):
                        continue
                    start = sum(cold.get(key) or 0 for key in (
                        "processStartToOpenNanos", "openNanos", "prepareNanos",
                        "firstExecutionNanos"))
                    total, curve = start, [start]
                    for value in series["nanos"]:
                        total += value
                        curve.append(total)
                    curves.append({"curve": curve, "start": start, "series": series["nanos"]})
                key = (root.name, cell["datasetRun"], cell["threads"], entry["name"])
                groups.setdefault(key, {})[cell["engine"]] = curves
    rows = []
    for (session, data, threads, name), engines in sorted(groups.items()):
        native = engines.get("native")
        for engine, curves in engines.items():
            if engine == "native" or not curves or not native:
                continue
            mine, theirs = median_curve(curves), median_curve(native)
            length = min(len(mine), len(theirs))
            crossing = next((n for n in range(length) if mine[n] <= theirs[n]), None)
            warm_java, warm_native = warm_median(curves), warm_median(native)
            cold_java = statistics.median(c["start"] for c in curves)
            cold_native = statistics.median(c["start"] for c in native)
            formula = (cold_java - cold_native) / (warm_native - warm_java) \
                if warm_native > warm_java else None
            rows.append({"session": session, "dataset": data, "threads": threads, "query": name,
                         "engine": engine, "forks": f"{len(curves)}/{len(native)}",
                         "executions": length - 1, "coldMs": cold_java / 1e6,
                         "nativeColdMs": cold_native / 1e6, "warmMs": warm_java / 1e6,
                         "nativeWarmMs": warm_native / 1e6,
                         "breakEvenExecutions": crossing,
                         "formulaExecutions": formula if formula is None or formula >= 0 else 0,
                         "verdict": "from the first execution" if crossing == 0 else
                         "within the series" if crossing is not None else
                         "beyond the series" if formula is not None else "never (warm slower)"})
    return rows


def warm_median(curves: list[dict]) -> float:
    """The median over forks of each fork's median over the last half of its series."""
    return statistics.median(statistics.median(curve["series"][len(curve["series"]) // 2:])
                             for curve in curves)


def median_curve(curves: list[dict]) -> list[float]:
    length = min(len(curve["curve"]) for curve in curves)
    return [statistics.median(curve["curve"][index] for curve in curves) for index in range(length)]


def load_rows(sessions: list[Path]) -> list[dict]:
    """Q7 load mode: per cell, throughput, the median and the worst query p99 latency, peak RSS
    and the per-query checksum check against native at the same clients."""
    rows = []
    for root in sessions:
        cells = [cell for cell in session_cells(root) if cell.get("kind") == "load"
                 and cell["phase"] == "load-mode" and cell.get("document")]
        natives = {}
        for cell in cells:
            if cell["engine"] == "native":
                natives[(cell["datasetRun"], cell["clients"])] = cell["document"]
        for cell in cells:
            run = ((cell["document"].get("runs") or [{}])[0])
            queries = run.get("queries") or []
            latency = [query["latency"] for query in queries if query.get("latency")]
            # A query that completed no execution in the window has no latency figures.
            medians = [l["medianNanos"] for l in latency if l.get("medianNanos") is not None]
            p99s = [l["p99Nanos"] for l in latency if l.get("p99Nanos") is not None]
            native_run = ((natives.get((cell["datasetRun"], cell["clients"])) or {})
                          .get("runs") or [{}])[0]
            reference = {query["name"]: query for query in native_run.get("queries") or []}
            differs = [query["name"] for query in queries if query["name"] in reference and
                       (query.get("rows"), query.get("unorderedChecksum")) !=
                       (reference[query["name"]].get("rows"),
                        reference[query["name"]].get("unorderedChecksum"))]
            rows.append({"session": root.name, "dataset": cell["datasetRun"],
                         "clients": cell["clients"], "engine": cell["engine"],
                         "threads": cell["threads"], "status": run.get("status"),
                         "executionsPerSecond": run.get("executionsPerSecond"),
                         "nativeExecutionsPerSecond": native_run.get("executionsPerSecond"),
                         "medianP50Ms": statistics.median(medians) / 1e6 if medians else None,
                         "worstP99Ms": max(p99s) / 1e6 if p99s else None,
                         "peakRssMb": (run.get("peakRssBytes") or 0) / 2 ** 20 or None,
                         "resultsDiffer": differs})
    return rows


def collapsed_shares(path: Path, patterns: dict[str, str]) -> dict:
    """The share of CPU samples of one collapsed-stack file whose stack has a frame matching each
    pattern."""
    totals = dict.fromkeys(patterns, 0)
    compiled = {name: re.compile(pattern) for name, pattern in patterns.items()}
    samples = 0
    for line in path.read_text(errors="replace").splitlines():
        stack, _, count = line.rpartition(" ")
        if not count.isdigit():
            continue
        samples += int(count)
        for name, pattern in compiled.items():
            if pattern.search(stack):
                totals[name] += int(count)
    return {"samples": samples, **{name: (value / samples if samples else None)
                                   for name, value in totals.items()}}


# Frame patterns of the profile shares (Q12, Q14); a share is the fraction of the fork's CPU
# samples, startup and warm-up included, whose stack holds a matching frame.
SHARE_PATTERNS = {
    "storageDecode": r"ladybug4j[/.]storage[/.][^;]*(?:[Dd]ecod|[Uu]npack|[Rr]ead)",
    "extend": r"ladybug4j[/.][^;]*Extend",
    "temporalAdjacency": r"ladybug4j[/.][^;]*Temporal[^;]*Adjacen",
    "stringKernels": r"ladybug4j[/.][^;]*(?:String|Ascii|Utf8)[^;]*(?:Kernel|Compar|Contain)",
    "vectorApi": r"jdk[/.]incubator[/.]vector",
}


def profile_share_rows(sessions: list[Path]) -> list[dict]:
    rows = []
    for root in sessions:
        directory = root / "profiles-c"
        for path in sorted(directory.rglob("*.collapsed")) if directory.is_dir() else []:
            relative = path.relative_to(directory)
            rows.append({"session": root.name, "dataset": relative.parts[0],
                         "setting": relative.parts[1], "query": path.name.rsplit("-", 1)[0],
                         **collapsed_shares(path, SHARE_PATTERNS)})
    return rows


def profiler_rows(sessions: list[Path]) -> list[dict]:
    """Q16: per profiled execution (QueryProfiler `summary.json`), the shares of the execution
    by operator type (an operator's time includes its pipeline inputs) and the prepare time."""
    rows = []
    for root in sessions:
        for summary in sorted(root.glob("attribution-*/profiles/*/*/*-profile/summary.json")):
            data = base.read(summary) or {}
            total = data.get("queryNanos") or 0
            operators = sorted(data.get("operators") or [], key=lambda op: -op["timeNanos"])
            rows.append({"session": root.name, "phase": summary.parts[-6],
                         "setting": summary.parts[-4], "query": summary.parts[-3],
                         "executionMs": total / 1e6 if total else None,
                         "prepareMs": sum(phase["nanos"] for phase in data.get("phases") or [])
                         / 1e6, "rows": data.get("rows"),
                         "operators": ", ".join(
                             f"{op['operatorType']} {op['timeNanos'] / total:.0%}"
                             for op in operators[:5]) if total else ""})
    return rows


def codegen_rows(sessions: list[Path]) -> list[dict]:
    """Q9: per compiled-mode steady cell and query, the cold phase's compile time and generated
    regions (median over forks) and the cold first-batch time beside the interpreted cell's."""
    found: dict[tuple, dict] = {}
    for root in sessions:
        for cell in session_cells(root):
            document = cell.get("document")
            if cell.get("kind") != "steady" or not document or cell["config"] != "default":
                continue
            for entry in document.get("queries") or []:
                key = (root.name, cell["phase"], cell["datasetRun"], cell["threads"],
                       entry["name"])
                facts = found.setdefault(key, {})
                colds = [record.get("firstBatchNanos") for record in entry.get("cold") or []
                         if record and record.get("firstBatchNanos")]
                compiles = [(fork or {}).get("cold", {}).get("compileNanos")
                            for fork in entry.get("codegen") or []]
                regions = [len((fork or {}).get("cold", {}).get("generatedRegions") or [])
                           for fork in entry.get("codegen") or []]
                facts.setdefault(cell["engine"], {"firstBatch": [], "compile": [], "regions": []})
                facts[cell["engine"]]["firstBatch"] += colds
                facts[cell["engine"]]["compile"] += [value for value in compiles if value]
                facts[cell["engine"]]["regions"] += regions
    rows = []
    for (session, phase, data, threads, name), engines in sorted(found.items()):
        interpreted = engines.get("interpreted", {}).get("firstBatch") or []
        for engine in ("eager", "adaptive"):
            facts = engines.get(engine)
            if not facts or not (facts["compile"] or facts["firstBatch"]):
                continue
            rows.append({"session": session, "phase": phase, "dataset": data, "threads": threads,
                         "query": name, "engine": engine,
                         "compileMs": statistics.median(facts["compile"]) / 1e6
                         if facts["compile"] else None,
                         "regions": statistics.median(facts["regions"])
                         if facts["regions"] else None,
                         "coldFirstBatchMs": statistics.median(facts["firstBatch"]) / 1e6
                         if facts["firstBatch"] else None,
                         "interpretedColdFirstBatchMs": statistics.median(interpreted) / 1e6
                         if interpreted else None})
    return rows


def image_rows(sessions: list[Path]) -> list[dict]:
    """Q2: per query set, query and driver variant, the medians over rounds of open, prepare,
    first and warm times, with the rows checked against the other variants and native."""
    rows = []
    for root in sessions:
        out = root / "image"
        if not (out / "runs").is_dir():
            continue
        runs = image_results(out)
        natives = {}
        for data in ("ldbc-sf1", "temporal-medium", "ldbc-sf0.1"):
            document = base.read(out / f"{data}-native-rows.json")
            natives[data] = {entry["name"]: entry.get("rows")
                             for entry in (document or {}).get("queries") or []}
        grouped: dict[tuple, list[dict]] = {}
        for name, run in runs.items():
            parts = name.split("-")
            variant = next((v for v in ("jvm-scratch", "jvm-head", "image")
                            if f"-{v}-r" in name), None)
            if variant is None:
                continue
            data = name[len("image-"):name.index(f"-{variant}-r")]
            for query, facts in run["queries"].items():
                grouped.setdefault((data, query, variant), []).append(
                    {**facts, "open_ms": run.get("open_ms"), "wall": run.get("wall"),
                     "peakRssKb": run.get("peakRssKb"), "exitStatus": run.get("exitStatus"),
                     "round": parts[-1]})
        for (data, query, variant), facts in sorted(grouped.items()):
            rows_seen = {fact["rows"] for fact in facts}
            native = natives.get(data, {}).get(query)
            rows.append({"session": root.name, "dataset": data, "query": query,
                         "variant": variant, "rounds": len(facts),
                         "openMs": statistics.median(f["open_ms"] for f in facts
                                                     if f["open_ms"] is not None)
                         if any(f["open_ms"] is not None for f in facts) else None,
                         "prepareMs": statistics.median(f["prepare_ms"] for f in facts),
                         "firstMs": statistics.median(f["first_ms"] for f in facts),
                         "warmMedianMs": statistics.median(f["warm_median_ms"] for f in facts),
                         "rows": sorted(rows_seen)[0] if len(rows_seen) == 1 else None,
                         "check": "rows differ between rounds" if len(rows_seen) > 1 else
                         "unchecked (no native rows)" if native is None else
                         "rows match native" if native in rows_seen else "rows differ from native"})
    return rows


def q17_rows(sessions: list[Path]) -> list[dict]:
    rows = []
    for root in sessions:
        for mode in ("interpreted", "eager"):
            document = base.read(root / "q17/plain/round-1" / f"{mode}-t1.json")
            entry = base.entries(document).get("q12")
            if not entry or not (entry.get("warm") or {}).get("forkMedianNanos"):
                continue
            forks = sorted(value / 1e6 for value in entry["warm"]["forkMedianNanos"] if value)
            fast = forks[0]
            slow = [value for value in forks if value > FORK_SPREAD_FLAG * fast]
            logged = base.read(root / "q17/logged" / mode / "q17-forks.json") or {}
            rows.append({"session": root.name, "mode": mode, "forks": len(forks),
                         "fastestMs": fast, "slowestMs": forks[-1],
                         "slowForks": len(slow), "slowRule": f"> {FORK_SPREAD_FLAG} x fastest",
                         "forkMediansMs": ", ".join(f"{value:.2f}" for value in forks),
                         "loggedSlowest": logged.get("slowest"),
                         "loggedFastest": logged.get("fastest")})
    return rows


def attribution_rows(sessions: list[Path]) -> list[dict]:
    """Q15: the change 104.6 split of q03h and q03 per setting (medians, microseconds)."""
    rows = []
    for root in sessions:
        table = base.read(root / "attribution-sf1/attribution/attribution.json") or {}
        for key, row in sorted(table.items()):
            if row.get("status") != "ok":
                rows.append({"session": root.name, "setting": key, "status": row.get("status")})
                continue
            median = row["median"]
            setup = median.get("joinSetup", 0) + median.get("rootSetup", 0)
            rows.append({"session": root.name, "setting": key, "status": "ok",
                         "wallUs": median["wall"] / 1e3, "setupUs": setup / 1e3,
                         "setupShare": setup / median["wall"] if median["wall"] else None,
                         "explained": row.get("explained")})
    return rows


def phase_filter(rows, phases, **fields):
    return [row for row in rows if row["phase"] in phases
            and all(row.get(key) == value for key, value in fields.items())]


SCOPE = ("session", "dataset", "engine", "java", "threads", "config")
MAIN_PHASES = {"ldbc-sf1": ("ldbc-sf1-r1", "ldbc-sf1-r2"),
               "fanout": ("fanout-modes",), "lsqb-sf1": ("lsqb-sf1",),
               "temporal-medium": ("temporal-a", "temporal-b"),
               "ldbc-sf10": ("ldbc-sf10-r1", "ldbc-sf10-r2", "ldbc-sf10-t1")}


def report(sessions: list[Path]) -> dict:
    """The per-question tables (design D1 ids) from fetched sessions."""
    rows = measures(sessions)
    paired, mismatches = pair_native(rows)
    stability = {root.name: stable(root) for root in sessions}
    main = {phase for phases in MAIN_PHASES.values() for phase in phases}
    q3 = [row for row in paired if row["phase"] in main and row["engine"] == "interpreted"
          and row["config"] == "default" and row["java"] == "temurin"]
    q4 = []
    for engine in ("eager", "adaptive"):
        q4 += mode_ratios([row for row in rows if row["phase"] in main],
                          {"engine": engine, "config": "default", "java": "temurin"},
                          {"engine": "interpreted", "config": "default", "java": "temurin"})
    best = [row for row in paired if row["phase"] in ("best-of", "best-of-temporal")]
    defaults = {(row["session"], row["dataset"], row["threads"], row["query"]): row["ratio"]
                for row in q3 if row["phase"] in ("ldbc-sf1-r1", "fanout-modes", "lsqb-sf1",
                                                  "temporal-a", "temporal-b")}
    for row in best:
        row["defaultRatio"] = defaults.get((row["session"], row["dataset"], row["threads"],
                                            row["query"]))
    graal = mode_ratios([row for row in rows if row["phase"] == "graal-jit"],
                        {"java": "graal"}, {"java": "temurin", "config": "default"},
                        ("session", "dataset", "threads", "query", "engine"))
    avx = mode_ratios([row for row in rows if row["phase"] == "avx"], {"config": "avx2"},
                      {"engine": "interpreted", "config": "default"})
    memory = mode_ratios([row for row in rows if row["phase"] == "memory-pressure"
                          and row["engine"] != "native"], {"engine": "interpreted"},
                         {"config": "budget-default"},
                         ("session", "phase", "dataset", "threads", "query"))
    crossover = mode_ratios([row for row in rows if row["phase"] == "crossover"],
                            {"engine": "eager"}, {"engine": "interpreted"})
    thresholds = mode_ratios([row for row in rows if row["phase"] == "adaptive-threshold"],
                             {"engine": "adaptive"}, {"config": "threshold-10000"})
    capacities = mode_ratios([row for row in rows if row["phase"] == "vector-capacity"],
                             {"engine": "interpreted"}, {"config": "vc-2048"})
    oracle: dict[tuple, dict] = {}
    for row in [row for row in rows if row["phase"] == "vector-capacity" and row["medianMs"]]:
        key = (row["session"], row["dataset"], row["threads"], row["query"])
        if key not in oracle or row["medianMs"] < oracle[key]["medianMs"]:
            oracle[key] = row
    tables = {
        "Q1": {"cold": cold_rows(sessions), "breakEven": breakeven_rows(sessions)},
        "Q2": {"image": image_rows(sessions)},
        "Q3": {"rows": q3, "summary": summarize_groups(q3, ("session", "phase", "dataset",
                                                             "threads"))},
        "Q4": {"rows": q4, "summary": summarize_groups(q4, ("session", "phase", "dataset",
                                                             "threads", "engine"))},
        "Q5": {"rows": best, "summary": summarize_groups(best, ("session", "phase", "dataset")),
               "choices": {root.name: base.read(root / phase / "choice.json")
                           for root in sessions for phase in ("best-of", "best-of-temporal")
                           if (root / phase / "choice.json").is_file()}},
        "Q6": {"rows": [row for row in paired if row["dataset"] == "ldbc-sf10"],
               "summary": summarize_groups([row for row in paired
                                            if row["dataset"] == "ldbc-sf10"],
                                           ("session", "phase", "engine", "threads"))},
        "Q7": {"graal": graal, "graalSummary": summarize_groups(graal, ("session", "dataset",
                                                                         "engine", "threads")),
               "load": load_rows(sessions), "memory": memory,
               "memoryNative": phase_filter(paired, ("memory-pressure",)),
               "avx": avx, "avxSummary": summarize_groups(avx, ("session", "dataset")),
               "crossover": crossover},
        "Q8": {"rows": [row for row in paired if row["phase"] == "temporal-c" or
                        (row["phase"] == "temporal-large" and row["query"].startswith("c"))]},
        "Q9": {"rows": codegen_rows(sessions)},
        "Q10": {"rows": thresholds, "summary": summarize_groups(thresholds, ("session",
                                                                             "config"))},
        "Q11": {"rows": capacities,
                "summary": summarize_groups(capacities, ("session", "dataset", "threads",
                                                         "config")),
                "oracle": [{"session": key[0], "dataset": key[1], "threads": key[2],
                            "query": key[3], "best": row["config"], "medianMs": row["medianMs"]}
                           for key, row in sorted(oracle.items())]},
        "Q12": {"rows": [row for row in profile_share_rows(sessions)
                         if row["dataset"] == "temporal-medium"]},
        "Q13": {"rows": [row for row in paired if row["phase"] == "temporal-b"]},
        "Q14": {"rows": [row for row in profile_share_rows(sessions)
                         if row["dataset"] != "temporal-medium"]},
        "Q15": {"timing": [row for row in paired if row["phase"] == "attribution-sf1"],
                "attribution": attribution_rows(sessions)},
        "Q16": {"rows": profiler_rows(sessions)},
        "Q17": {"rows": q17_rows(sessions)},
    }
    return {"sessions": {root.name: {"stable": stability[root.name],
                                     "profile": (base.read(root / "campaign.json") or {})
                                     .get("profile")} for root in sessions},
            "noiseRule": {"spread": SPREAD, "medianDrift": DRIFT,
                          "forkSpreadFlag": FORK_SPREAD_FLAG},
            "mismatches": mismatches, "questions": tables}


TITLES = {
    "Q1": "Startup and cold start; break-even executions",
    "Q2": "Interpreter-only AOT image (GraalVM native-image) against the JVM",
    "Q3": "Warm interpreted Ladybug4j against native",
    "Q4": "Interpreted against compiled (eager, adaptive), per query",
    "Q5": "Best Ladybug4j configuration against native (confirmation forks, design D6)",
    "Q6": "LDBC SF10",
    "Q7": "Research cells: Graal JIT, load mode, memory pressure, AVX2, crossover maps",
    "Q8": "Class C enumerate-then-filter against native",
    "Q9": "Compile time and time to first generated batch",
    "Q10": "codegen.adaptiveBatchThreshold sweep (against the in-phase 10000)",
    "Q11": "execution.vectorCapacity sweep (against the in-phase 2048)",
    "Q12": "Decode and extend share (async-profiler, collapsed stacks)",
    "Q13": "b01/b02 sibling plans against native",
    "Q14": "String-filter share (async-profiler, collapsed stacks)",
    "Q15": "q03h/q03 against native, with the worker-build share",
    "Q16": "Phase attribution of single profiled executions (QueryProfiler)",
    "Q17": "LDBC q12 fork states",
}
SCOPE_NOTES = {
    "Q1": "Cold processes (`--cold-repeats`, two rounds of 10) per configuration; medians over "
          "processes in ms; ratio = spawn-to-exit / native's at the same workers and page cache. "
          "Break-even from `--series 200` forks at 4 workers: the first execution count at which "
          "Ladybug4j's cumulative time from process start is at most native's.",
    "Q2": "One driver process per query set, variant and round, pinned to the four-core CPUs; "
          "medians over rounds in ms. The image is built from a scratch tree whose shared arenas "
          "are automatic ones (design D4 step 5): not a shippable form.",
    "Q3": "Ratio = Ladybug4j warm median / native warm median, same session, phase and workers, "
          "steady-state windows; medians pool every fork median over the rounds.",
    "Q4": "Ratio = compiled-mode median / interpreted median, same session, phase and workers.",
    "Q5": "Chosen on the round-1, Q11, fan-out and LSQB cells; measured on fresh forks in a later "
          "phase; the default ratio is interpreted at the same workers from the main grid.",
    "Q7": "Graal: GraalVM CE 25.0.2 runner and workers against Temurin, same mode. AVX: "
          "`-XX:UseAVX=2` against the default. Memory: budget against no budget, and against "
          "native with a buffer pool of the same size. Crossover: eager / interpreted.",
    "Q10": "Context: the native ratios of these queries are in Q3 (LDBC SF1, one worker).",
    "Q11": "Context: the native ratios of these queries are in Q3; the oracle is the best "
           "capacity per query.",
    "Q12": "Shares of the CPU samples of one profiled fork (startup and warm-up included) whose "
           "stack holds a matching frame; patterns in `SHARE_PATTERNS`.",
    "Q14": "As Q12.",
    "Q16": "One recorded execution after unrecorded warm-ups; operator times include their "
           "pipeline inputs.",
}


def number(value, digits: int = 2) -> str:
    if isinstance(value, bool) or value is None:
        return "-" if value is None else str(value)
    if isinstance(value, float):
        return f"{value:.{digits}f}"
    return str(value)


def markdown_table(rows: list[dict], columns: list[str], limit: int = 400) -> list[str]:
    if not rows:
        return ["(no cells)", ""]
    lines = ["| " + " | ".join(columns) + " |", "|" + "---|" * len(columns)]
    for row in rows[:limit]:
        lines.append("| " + " | ".join(number(row.get(column)) for column in columns) + " |")
    if len(rows) > limit:
        lines.append(f"| ... {len(rows) - limit} more rows in the JSON |" + " |" *
                     (len(columns) - 1))
    return lines + [""]


COLUMNS = {
    ("Q1", "cold"): ["session", "dataset", "query", "engine", "threads", "config", "repeats",
                     "processStartToOpenMs", "openMs", "prepareMs", "firstBatchMs",
                     "firstExecutionMs", "spawnToExitMs", "nativeSpawnToExitMs", "ratio",
                     "spread", "label"],
    ("Q1", "breakEven"): ["session", "dataset", "query", "engine", "threads", "forks",
                          "coldMs", "nativeColdMs", "warmMs", "nativeWarmMs",
                          "breakEvenExecutions", "formulaExecutions", "verdict"],
    ("Q2", "image"): ["session", "dataset", "query", "variant", "rounds", "openMs", "prepareMs",
                      "firstMs", "warmMedianMs", "rows", "check"],
    "paired": ["session", "phase", "dataset", "query", "engine", "java", "threads", "config",
               "forks", "medianMs", "nativeMs", "ratio", "spread", "forkSpread", "label"],
    "ratios": ["session", "phase", "dataset", "query", "threads", "engine", "config", "java",
               "baseline", "forks", "ratio", "check", "label"],
}


HIDDEN = {"stable", "windows", "statuses", "checksum"}


def report_markdown(result: dict) -> str:
    lines = ["# Change 150-0 campaign report", "",
             f"Noise rule: noisy when the session is not stable or a side's (p95 - median) / "
             f"median exceeds {SPREAD}; `fork-spread` when the slowest fork median exceeds the "
             f"fastest by more than {FORK_SPREAD_FLAG}x; `unverified` when the session has no "
             "stability verdict. No decision rests on a noisy number.", "",
             "| Session | Profile | Stable |", "|---|---|---|"]
    for name, facts in result["sessions"].items():
        lines.append(f"| {name} | {facts['profile']} | {number(facts['stable'])} |")
    lines += ["", "## Results that differ from native (excluded from every table)", ""]
    lines += markdown_table(result["mismatches"], ["session", "phase", "dataset", "query",
                                                   "engine", "threads", "config", "native",
                                                   "ladybug4j"])
    for qid, tables in result["questions"].items():
        lines += [f"## {qid}. {TITLES[qid]}", ""]
        if qid in SCOPE_NOTES:
            lines += [SCOPE_NOTES[qid], ""]
        for name, rows in tables.items():
            if not isinstance(rows, list):
                lines += [f"### {name}", "", "```json", json.dumps(rows, indent=1)[:4000], "```",
                          ""]
                continue
            lines += [f"### {name}", ""]
            columns = COLUMNS.get((qid, name))
            if columns is None and rows:
                keys = list(rows[0])
                if "baseline" in keys:
                    columns = COLUMNS["ratios"]
                elif "nativeMs" in keys:
                    columns = COLUMNS["paired"] + (["defaultRatio"]
                                                   if "defaultRatio" in keys else [])
                else:
                    columns = [key for key in keys if key not in HIDDEN]
            lines += markdown_table(rows, columns or [])
    return "\n".join(lines) + "\n"


# ---- self-tests (run by the offline check) ----


def profile_problems() -> list[str]:
    """The 124.10 checks applied to the campaign profiles, plus the campaign's own: handlers and
    plans, unique steps and outputs, drop items that remove something, worker counts (1, 4, 8,
    and 16 only on LDBC SF1, design D7.6), legal runner options, existing query names, the
    never-dropped phases within the session, and the drop order sufficient for 28 h."""
    register()
    problems = [problem for problem in c2.profile_problems()
                if problem.startswith("campaign150-") and "has no handler" not in problem]
    for profile, role in ROLES.items():
        names = phase_names(profile)
        planner = Planner.standalone(profile)
        steps, outs = set(), set()
        for name in names:
            if not hasattr(Campaign150, "phase_" + name.replace("-", "_")):
                problems.append(f"{profile}: phase {name} has no handler")
            cells = planner.plan(name)
            if cells is None:
                if name not in FIXED_MINUTES and name not in ("image",):
                    problems.append(f"{profile}: phase {name} has neither a plan nor a fixed time")
                continue
            for cell in cells:
                problems += cell_problems(profile, cell, steps, outs)
        for item in role["drops"]:
            if owner(profile, item) is None:
                problems.append(f"{profile}: drop item {item} removes nothing")
            if item in [phase for phase, keep in role["phases"] if keep]:
                problems.append(f"{profile}: drop item {item} is a never-dropped phase")
        for tag in role["tags"]:
            if tag not in role["drops"]:
                problems.append(f"{profile}: tag {tag} is not in the drop order")
        parts = {cell.part for name in names for cell in planner.plan(name) or [] if cell.part}
        parts |= {run["part"] for run in planner.image_runs() if run["part"]} \
            if "image" in names else set()
        for part in parts - set(role["drops"]):
            problems.append(f"{profile}: part {part} is not in the drop order")
        table = profile_table(profile)
        protected = sum(table["expected"][name] for name, _, keep in table["phases"] if keep)
        if protected > SESSION_HOURS * 60:
            problems.append(f"{profile}: never-dropped phases expect {protected} min, over "
                            f"{SESSION_HOURS} h")
        _, after = simulate_start_drops(profile)
        if after > SESSION_HOURS * 60 + kit.DROP_SLACK_SECONDS / 60:
            problems.append(f"{profile}: the drop order leaves {after:.0f} min, over "
                            f"{SESSION_HOURS} h")
        dry = Planner.standalone(profile, dry=True)
        for name in names:
            for cell in dry.plan(name) or []:
                if cell.dataset not in DRY_STAND_INS:
                    problems.append(f"{profile}: cell {cell.step} has no dry-run stand-in")
    return problems


def cell_problems(profile: str, cell: Cell, steps: set, outs: set) -> list[str]:
    problems = []
    if cell.step in steps:
        problems.append(f"{profile}: step {cell.step} appears twice")
    if cell.out in outs:
        problems.append(f"{profile}: output {cell.out} is written twice")
    steps.add(cell.step)
    outs.add(cell.out)
    if cell.threads not in (1, 4, 8, 16):
        problems.append(f"{profile}: {cell.step} runs {cell.threads} workers")
    if cell.threads == 16 and cell.dataset != "ldbc-sf1":
        problems.append(f"{profile}: {cell.step} runs 16 workers off LDBC SF1 (design D7.6)")
    if cell.source in SOURCES:
        known = set(names_of(cell.source))
        missing = [name for name in cell.names if name not in known]
        if missing:
            problems.append(f"{profile}: {cell.step} names unknown queries {missing}")
    if not cell.questions:
        problems.append(f"{profile}: {cell.step} names no question")
    for dry in (False, True):
        options = cell.options(dry)
        flags = [value for value in options if value.startswith("--")]
        if "--cold-repeats" in flags and "--forks" in flags:
            problems.append(f"{profile}: {cell.step} gives --forks with --cold-repeats")
        if ("--cold-repeats" in flags or "--series" in flags) and any(
                flag in flags for flag in ("--warmup-min", "--warmup-max", "--runs",
                                           "--measure-min", "--measure-max", "--window")):
            problems.append(f"{profile}: {cell.step} gives warm options with a cold or series "
                            "run")
        if "--clients" in flags and "--drop-page-cache" in flags:
            problems.append(f"{profile}: {cell.step} drops the page cache in load mode")
        if cell.engine == "native" and ("--memory-budget" in flags or "--jvm-arg" in flags
                                        or "--engine-option" in flags):
            problems.append(f"{profile}: {cell.step} gives Ladybug4j options to native")
        if cell.engine != "native" and "--buffer-pool" in flags:
            problems.append(f"{profile}: {cell.step} gives --buffer-pool to Ladybug4j")
    if cell.kind == "steady":
        options = cell.options(False)
        values = dict(zip(options, options[1:]))
        if values.get("--warmup-min") != c2.MEASURE[1] or values.get("--runs") != c2.MEASURE[5] \
                or values.get("--measure-min") != c2.MEASURE[7]:
            problems.append(f"{profile}: timing cell {cell.step} does not use the steady-state "
                            "windows")
    return problems


def report_self_test() -> list[str]:
    """The planner, the best-of choice and the report on a small recorded sample, offline."""
    problems = []

    def expect(condition, message):
        if not condition:
            problems.append(f"campaign150 self-test: {message}")

    def entry(name, rows, checksum, forks, spread=0.01, status="ok", cold=None, series=None,
              codegen=None):
        median = statistics.median(forks) if forks else None
        return {"name": name, "status": status, "rows": rows, "unorderedChecksum": checksum,
                "cold": cold, "series": series, "codegen": codegen,
                "warm": {"medianNanos": median, "p95Nanos": median * (1 + spread),
                         "forkMedianNanos": forks} if status == "ok" and forks else None}

    def document(*queries, settings=None):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": list(queries),
                "settings": settings or {"warmupMinNanos": 20_000_000_000, "runs": 30}}

    with tempfile.TemporaryDirectory() as temporary:
        root = Path(temporary) / "c150-b"
        planner = Planner.standalone("campaign150-b", root)

        def write(cell: Cell, doc: dict | None):
            kit.write_json(root / "cells" / f"{cell.step}.json",
                           {**asdict(cell), "datasetRun": cell.dataset,
                            "namesRun": list(cell.names), "extra": list(cell.extra)})
            if doc is not None:
                kit.write_json(root / cell.out, doc)

        kit.write_json(root / "stability.json", {"stable": True})
        grid = {(cell.engine, cell.threads): cell for cell in planner.plan_ldbc_sf1_r1()}
        # q01 matches native everywhere; q02's eager result differs from native; q03 is noisy.
        samples = {
            ("native", 1): [entry("q01", 1, "a", [1e6, 1e6]), entry("q02", 2, "b", [2e6, 2e6]),
                            entry("q03", 3, "c", [1e6, 1e6])],
            ("interpreted", 1): [entry("q01", 1, "a", [2e6, 2e6]),
                                 entry("q02", 2, "b", [4e6, 4.2e6]),
                                 entry("q03", 3, "c", [3e6, 3e6], spread=0.2)],
            ("eager", 1): [entry("q01", 1, "a", [1.5e6, 1.5e6]),
                           entry("q02", 2, "x", [1e6, 1e6]), entry("q03", 3, "c", [5e6, 5e6])],
            ("native", 4): [entry("q01", 1, "a", [0.5e6, 0.5e6])],
            ("adaptive", 4): [entry("q01", 1, "a", [0.4e6, 0.4e6])],
        }
        for key, queries in samples.items():
            write(grid[key], document(*queries))
        vector = {(cell.config, cell.threads): cell for cell in planner.plan_vector_capacity()
                  if cell.dataset == "ldbc-sf1"}
        write(vector[("vc-2048", 1)], document(entry("q01", 1, "a", [2e6, 2e6])))
        write(vector[("vc-4096", 1)], document(entry("q01", 1, "a", [1.2e6, 1.2e6])))
        choice = choose_best([root / "ldbc-sf1/round-1", root / "vector-capacity/ldbc-sf1/round-1"])
        expect(choice.get("q01", {}).get("threads") == 4 and
               choice["q01"]["mode"] == "adaptive", f"q01's best is adaptive t4, got {choice}")
        expect(choice.get("q02", {}).get("mode") == "interpreted",
               "q02's eager cell differs from native and must not be chosen")
        cells = planner.plan_best_of()
        confirm = [cell for cell in cells if cell.dataset == "ldbc-sf1"]
        expect(any(cell.engine == "adaptive" and cell.threads == 4 and "q01" in cell.names
                   for cell in confirm), "best-of confirms q01 adaptive at 4 workers")
        expect(any(cell.engine == "native" and cell.threads == 4 for cell in confirm),
               "best-of runs native at the chosen worker count")
        expect(len({cell.round for cell in confirm}) == 2, "best-of runs two rounds")
        vc_only = choose_best([root / "vector-capacity/ldbc-sf1/round-1"])
        expect(vc_only.get("q01", {}).get("extra") ==
               ["--engine-option", "execution.vectorCapacity=4096"],
               f"a vector-capacity choice keeps its engine option, got {vc_only.get('q01')}")
        # A cold cell, its native and a series pair.
        cold = {cell.config + cell.engine: cell for cell in planner_cold(root)}
        record = {"processStartToOpenNanos": 300e6, "openNanos": 250e6, "prepareNanos": 300e6,
                  "firstBatchNanos": 70e6, "firstExecutionNanos": 80e6, "totalNanos": 630e6,
                  "spawnToExitNanos": 1200e6}
        native_record = dict(record, processStartToOpenNanos=60e6, openNanos=20e6,
                             spawnToExitNanos=120e6)
        write(cold["baseinterpreted"], document(entry("q01", 1, "a", [], cold=[record] * 10)))
        write(cold["basenative"], document(entry("q01", 1, "a", [], cold=[native_record] * 10)))
        series_cells = {cell.engine: cell for cell in Planner.standalone(
            "campaign150-a", root).plan_breakeven() if cell.out.startswith("breakeven/ldbc")}
        java_series = [{"nanos": [5e6] * 2 + [1e6] * 198}] * 3
        native_series = [{"nanos": [2e6] * 200}] * 3
        java_cold = [{"processStartToOpenNanos": 300e6, "openNanos": 200e6, "prepareNanos": 50e6,
                      "firstExecutionNanos": 10e6}] * 3
        native_cold = [{"processStartToOpenNanos": 60e6, "openNanos": 20e6, "prepareNanos": 1e6,
                        "firstExecutionNanos": 2e6}] * 3
        write(series_cells["interpreted"], document(entry("q01", 1, "a", [1e6] * 3,
                                                          cold=java_cold, series=java_series)))
        write(series_cells["native"], document(entry("q01", 1, "a", [2e6] * 3, cold=native_cold,
                                                     series=native_series)))
        result = report([root])
        q3 = {(row["query"], row["threads"]): row for row in result["questions"]["Q3"]["rows"]}
        expect(abs((q3.get(("q01", 1)) or {}).get("ratio", 0) - 2.0) < 1e-9,
               f"Q3 q01 at one worker is 2.0, got {q3.get(('q01', 1))}")
        expect((q3.get(("q03", 1)) or {}).get("label") == "noisy", "Q3 labels q03 noisy")
        expect(any(row["query"] == "q02" and row["engine"] == "eager"
                   for row in result["mismatches"]), "the q02 eager mismatch is listed")
        expect(not any(row["query"] == "q02" and row["engine"] == "eager"
                       for row in result["questions"]["Q4"]["rows"] if row["ratio"]),
               "the q02 eager mismatch appears in no Q4 ratio")
        q4 = {(row["query"], row["engine"]): row for row in result["questions"]["Q4"]["rows"]}
        expect(abs(q4.get(("q01", "eager"), {}).get("ratio", 0) - 0.75) < 1e-9,
               "Q4 q01 eager / interpreted is 0.75")
        q11 = result["questions"]["Q11"]["rows"]
        expect(any(row["config"] == "vc-4096" and abs(row["ratio"] - 0.6) < 1e-9 for row in q11),
               "Q11 vc-4096 / vc-2048 is 0.6")
        q1 = [row for row in result["questions"]["Q1"]["cold"] if row["engine"] != "native"]
        expect(q1 and abs(q1[0].get("ratio", 0) - 10.0) < 1e-9,
               f"Q1 spawn-to-exit ratio is 10, got {q1}")
        breakeven = result["questions"]["Q1"]["breakEven"]
        # Start 560 ms against 83 ms; 1 ms against 2 ms warm: native's lead of 477 ms is gone
        # after about 485 executions, beyond the 200 of the series.
        expect(breakeven and breakeven[0]["breakEvenExecutions"] is None and
               breakeven[0]["verdict"] == "beyond the series" and
               abs(breakeven[0]["formulaExecutions"] - 477.0) < 1e-6,
               f"Q1 break-even beyond the series at 477 by the formula, got {breakeven}")
        text = report_markdown(result)
        expect("## Q3." in text and "noisy" in text and "| q01 |" in text,
               "the markdown lists Q3 with labels")
        index = write_campaign_index(root)
        expect(len(index["cells"]) >= 10 and all("questions" in row for row in index["cells"]),
               "the campaign index lists every recorded cell with its questions")
        # Image driver output and /usr/bin/time.
        runs = root / "image" / "runs"
        runs.mkdir(parents=True)
        (runs / "image-ldbc-sf1-image-r1.log").write_text(
            "INFO: noise\nopen_ms 15.335\nq01.cypher rows=1 prepare_ms 59.038 first_ms 21.946 "
            "warm_median_ms 3.035 warm_min_ms 2.843\n")
        (runs / "image-ldbc-sf1-image-r1.time").write_text(
            "\tElapsed (wall clock) time (h:mm:ss or m:ss): 0:06.07\n"
            "\tMaximum resident set size (kbytes): 448076\n\tExit status: 0\n")
        kit.write_json(root / "image" / "ldbc-sf1-native-rows.json",
                       document(entry("q01", 1, "a", [], cold=[record])))
        parsed = image_results(root / "image")["image-ldbc-sf1-image-r1"]
        expect(parsed["open_ms"] == 15.335 and parsed["queries"]["q01"]["warm_median_ms"] == 3.035
               and abs(parsed["wall"] - 6.07) < 1e-9 and parsed["peakRssKb"] == 448076,
               f"the image log parses, got {parsed}")
        rows = image_rows([root])
        expect(rows and rows[0]["check"] == "rows match native", f"image rows checked: {rows}")
        # Collapsed stacks.
        stacks = root / "profiles-c" / "temporal-medium" / "eager-t1"
        stacks.mkdir(parents=True)
        (stacks / "a01_window_sum_1pct-123.collapsed").write_text(
            "java/lang/Thread.run;io/github/semyonsinchenko/ladybug4j/processor/RelExtend.next;"
            "io/github/semyonsinchenko/ladybug4j/storage/ColumnReader.decode 30\n"
            "java/lang/Thread.run;io/github/semyonsinchenko/ladybug4j/processor/RelExtend.next 50\n"
            "java/lang/Thread.run;other 20\n")
        shares = profile_share_rows([root])
        expect(shares and abs(shares[0]["extend"] - 0.8) < 1e-9
               and abs(shares[0]["storageDecode"] - 0.3) < 1e-9,
               f"collapsed shares 0.8 extend, 0.3 decode, got {shares}")
        # Q17 fork logs map to forks in run order.
        logged = root / "q17-logs"
        logged.mkdir()
        for index, pid in enumerate((300, 100, 200)):
            path = logged / f"compilation-{pid}.log"
            path.write_text("x")
            stamp = 1_000_000 + index
            os.utime(path, (stamp, stamp))
        forks = fork_logs(logged, document(entry("q12", 1, "a", [6.5e6, 15e6, 7e6])))
        expect(forks["slowest"] == 2 and forks["fastest"] == 1 and
               forks["forks"][1]["compilationLog"] == "compilation-100.log",
               f"Q17 maps logs by time, got {forks}")
    # The scratch edit refuses the repository and finds the spike's sites in a copy.
    try:
        scratch_edits(kit.REPO)
        problems.append("campaign150 self-test: the scratch edit accepted the repository")
    except RuntimeError:
        pass
    with tempfile.TemporaryDirectory() as temporary:
        target = Path(temporary) / MEMORY_SOURCES.relative_to(kit.REPO)
        target.mkdir(parents=True)
        for name in SCRATCH_FILES:
            shutil.copyfile(MEMORY_SOURCES / name, target / name)
        try:
            edits = scratch_edits(Path(temporary))
            expect(sum(f["closesRemoved"] for f in edits["files"].values()) ==
                   SCRATCH_CLOSE_SITES, "the scratch edit removes the five closes")
            expect("Arena.ofShared()" not in (target / "MemoryOwner.java").read_text(),
                   "the scratch edit leaves no shared arena")
        except RuntimeError as failure:
            problems.append(f"campaign150 self-test: {failure}")
        expect("Arena.ofShared()" in (MEMORY_SOURCES / "MemoryOwner.java").read_text(),
               "the committed sources keep their shared arenas")
    # Drop planning on the static plan: dropped parts no longer count.
    planner = Planner.standalone("campaign150-b")
    before = phase_estimate("campaign150-b", "vector-capacity", planner)
    planner.state["drops"].append("vector-capacity:fanout")
    after = phase_estimate("campaign150-b", "vector-capacity", planner)
    expect(after < before, "a dropped part lowers its phase's estimate")
    return problems


def planner_cold(root: Path) -> list[Cell]:
    """The SF1 base cells of the cold grid, round 1 (the self-test's sample)."""
    cells = Planner.standalone("campaign150-a", root).plan_cold_grid()
    return [cell for cell in cells if cell.dataset == "ldbc-sf1" and cell.round == 1
            and cell.threads == 4 and cell.config == "base"]


def main() -> int:
    parser = argparse.ArgumentParser(description="change 150-0 measurement campaign")
    parser.add_argument("command", nargs="?", default="run",
                        choices=["run", "plan", "check", "index", "report", "restore-idle"])
    parser.add_argument("--profile", choices=sorted(ROLES))
    parser.add_argument("--results", type=Path, nargs="+")
    parser.add_argument("--out", type=Path)
    parser.add_argument("--jdk", type=Path, default=kit.DEFAULT_JDK)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--only", help="comma-separated phase names to run (testing only)")
    parser.add_argument("--end-by", help="UTC time the session must end by, such as "
                                         "2026-11-28T06:00:00Z; caps every phase")
    parser.add_argument("--hours", type=float, default=SESSION_HOURS,
                        help="plan: the session length the drop simulation assumes")
    parser.add_argument("--sf10-wait-minutes", type=int, default=SF10_WAIT_MINUTES)
    args = parser.parse_args()
    if args.command == "plan":
        for profile in [args.profile] if args.profile else sorted(ROLES):
            print(plan_text(profile, args.hours))
            print()
        return 0
    if args.command == "check":
        problems = profile_problems() + report_self_test()
        print("\n".join(problems) or "campaign profiles and report consistent")
        return 1 if problems else 0
    if args.command == "report":
        if not args.results:
            parser.error("report needs --results")
        result = report(args.results)
        out = args.out or args.results[0]
        kit.write_json(out / "campaign150-report.json", result)
        (out / "campaign150-report.md").write_text(report_markdown(result))
        print(f"report written to {out / 'campaign150-report.md'}")
        return 0
    if args.command == "index":
        if not args.results:
            parser.error("index needs --results")
        index = write_campaign_index(args.results[0])
        print(f"{len(index['cells'])} cells indexed")
        return 0
    if args.command == "restore-idle":
        c2.IdleControl(args.results[0], True, print).restore("restore-by-operator")
        return 0
    if not args.profile or not args.results:
        parser.error("run needs --profile and --results")
    only = set(args.only.split(",")) if args.only else None
    end_by = None
    if args.end_by:
        end_by = datetime.fromisoformat(args.end_by.replace("Z", "+00:00")).timestamp()
    return Campaign150(args.results[0].resolve(), args.jdk, args.dry_run, args.profile, only,
                       end_by, args.sf10_wait_minutes).run()


if __name__ == "__main__":
    sys.exit(main())
