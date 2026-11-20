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
the configured idle states (`session.idle.disabledStates` of the harness configuration, C1E and C6)
for the measured cells, records the states before and after every phase, and restores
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
# The idle states a session disables for its measured cells, from the harness configuration.
SHALLOW_DISABLED = tuple(kit.harness_config.get("session.idle.disabledStates"))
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
# Change 125 design D3: the windows per cell kind. Both sides of a ratio the report computes take
# their windows from one entry; `recorded` serves cells that are no side of a ratio.
WINDOWS = {"ldbc": MEASURE, "typed": TYPED[2:], "recorded": base.RECORDED[2:]}
# The gate's LDBC cells: shorter than MEASURE, so six cells fit its 24 minutes (design D7).
GATE_LDBC = ["--forks", "1", "--warmup-min", "5s", "--warmup-max", "10s", "--runs", "10",
             "--measure-max", "30s", "--fork-timeout", "900s"]
# The committed tree of the archived change 124.10, the base of gate-124-11.
GATE_TREES = {"base1210": "277451e"}
GATE_FORKS = 5
# The tree of the archived change 124.11, packed from the working tree as t1211.tar.
GATE_124_12_TREES = {"base1211": "t1211"}
# Accept rule of gate-124-12 (design D6): ns per bound node at most this share of the base's.
GATE_124_12_NODE_COST = 0.75
# Accept rules of gate-124-11 (design D7).
GATE_MAX_FORK_SPREAD = 1.3
GATE_T4_TOLERANCE = 0.03
# The tree of the archived change 124.12, packed on instance A from the tree its gate ran.
GATE_124_13_TREES = {"base1212": "t1212"}
# The gate-124-13 LDBC cells: 30 queries in about three minutes per cell (design D4).
GATE_124_13_LDBC = ["--forks", "1", "--warmup-min", "3s", "--warmup-max", "6s", "--runs", "10",
                    "--measure-max", "15s", "--fork-timeout", "900s"]
GATE_124_13_LOAD = ["--clients", "4", "--load-warmup", "20s", "--load-measure", "45s",
                    "--fork-timeout", "900s", "--seed", "1"]
# Accept rule of gate-124-13 (design D4): at 4 and 7 workers at least 10 % faster.
GATE_124_13_SPEEDUP = 0.90
# Gate 124.14 (design D4) compared two scheduler implementations of one jar; its profile and the
# `scheduler.forkJoin` option were removed with the losing ForkJoinPool after the gate, and the
# report still reads the recorded result directories of both.
GATE_124_14_SCHEDULERS = ("executor", "forkjoin")
# Accept rule of gate-124-14: the pool wins by at least 5 % somewhere and loses nowhere beyond 3 %.
GATE_124_14_WIN = 0.95
# Change 126 (design D7): the committed tree before the change (HEAD of 2026-11-15; change 125
# changed only the kit), against the working tree with scan predicates.
GATE_126_TREES = {"base125": "93cdc12"}
GATE_126_CLASS_A = ["a01_window_sum_1pct", "a01_window_sum_1pct_ctl", "a02_window_count_10pct",
                    "a02_window_count_10pct_ctl", "a03_window_sum_50pct",
                    "a03_window_sum_50pct_ctl", "a04_structuring_daily",
                    "a04_structuring_daily_ctl", "a05_velocity_7d", "a05_velocity_7d_ctl",
                    "a06_risk_score_case", "a06_risk_score_case_ctl"]
# Accept rules of gate-126: q20 at SF1 at least halved, no geomean slower beyond the noise rule.
GATE_126_Q20 = 0.5
GATE_126_NOISE = 1.03
# Change 127 (design D5): the tree of the archived change 126, packed on instance A from the tree
# its gate ran, against the working tree with the one-row node lookup.
GATE_127_TREES = {"base126": "t126"}
# Accept rules of gate-127: the per-row cost of each fixed query at most halved, no geomean
# slower beyond the noise rule of gate-126.
GATE_127_FIXED = ["q17", "q03"]
GATE_127_PER_ROW = 0.5
# Change 128 (design D3): the 124.10 tree, whose worker counts the 124.13 rule regressed, for the
# typed and fan-out cells, and the tree of the archived change 127, packed on instance A from the
# tree its gate ran, for the LDBC cells.
GATE_128_TREES = {"base1210": "277451e", "base127": "t127"}
# Typed `small` core windows of gate-128: 92 queries; their longest time (1564 s) must fit the
# phase after the earlier cells.
GATE_128_TYPED = ["--forks", "1", "--warmup-min", "2s", "--warmup-max", "4s", "--runs", "10",
                  "--measure-max", "8s", "--fork-timeout", "300s"]
# The HEAD variant of the LDBC cells: the next candidate of design D2's rows per worker.
GATE_128_W64K = ["--engine-option", "scheduler.rowsPerWorker=65536"]
# Accept rules of gate-128: typed and fan-out within 5 % of 124.10, LDBC within the noise rule.
GATE_128_TYPED_TOLERANCE = 1.05
# Change 129 (design D6): the tree of the archived change 128, packed on instance A from the
# tree its gate ran, against the working tree with the cheaper one-row protocol.
GATE_129_TREES = {"base128": "t128"}
# Accept rule of gate-129: ns per bound node at most half the base's on the buckets where the
# per-batch protocol dominates (design D5); the higher degrees are reported only.
GATE_129_BUCKETS = ("d0001", "d0004", "d0016")
GATE_129_PER_NODE = 0.5
# Change 129.2 (design D2): the 129 tree, packed on instance A from the tree its gate ran.
GATE_129_2_TREES = {"base129": "t129"}
# Accept rule of gate-129-2: the fan-out ladder at one worker at most this geomean of the base's.
GATE_129_2_LADDER = 0.95
# Change 129.3 (design D4): the 129.2 tree, packed on instance A from the tree its gate ran.
GATE_129_3_TREES = {"base1292": "t1292"}
# The LDBC queries whose plans gain a secondary index scan (change 129.3, at SF0.1 and SF1).
GATE_129_3_INDEXED = ["q01", "q02", "q04", "q07", "q09", "q10", "q12", "q13", "q16", "q18", "q21",
                      "q23", "q24", "q25", "q26", "q27", "q28", "q29"]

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
    # Change 124.11 (design D7): at most one hour on one instance, the build included; the
    # committed tree of the archived change 124.10 against HEAD, interleaved per cell with the
    # first tree alternating.
    "gate-124-11": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 10, True),
                   ("gate-typed", 24, False), ("gate-ldbc", 26, False),
                   ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-ldbc:t4", 8)],
        "trees": GATE_TREES,
        "boundSeconds": 3600,
    },
    # Change 124.12 (design D6): at most one hour; the tree of the archived change 124.11 (a
    # working-tree tarball, uncommitted when the gate was written) against HEAD, native once.
    "gate-124-12": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 15, True),
                   ("gate-fanout", 20, False), ("gate-typed-extend", 8, False),
                   ("gate-ldbc", 20, False), ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-ldbc:t4", 8), ("gate-typed-extend", 6)],
        "trees": GATE_124_12_TREES,
        "boundSeconds": 3600,
    },
    # Change 126 (design D7): at most one hour; the tree before the change against HEAD on LDBC
    # SF1 (q20, q29 and the rest as a regression check) and the temporal class A queries.
    "gate-126": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 5, True),
                   ("gate-126-ldbc", 36, False), ("gate-126-temporal", 12, False),
                   ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-126-temporal", 10)],
        "trees": GATE_126_TREES,
        "boundSeconds": 3600,
    },
    # Change 127 (design D5): at most one hour; the 126 tree against HEAD on LDBC SF1 and SF0.1,
    # the two scales of the per-row fit.
    "gate-127": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 5, True),
                   ("gate-127-sf1", 36, False), ("gate-127-sf01", 16, False),
                   ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-127-sf01", 12)],
        "trees": GATE_127_TREES,
        "boundSeconds": 3600,
    },
    # Change 129 (design D6): at most one hour; the fan-out ladder, the typed extend shapes and LDBC,
    # the 128 tree against HEAD.
    "gate-129": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 5, True),
                   ("gate-129-fanout", 32, False), ("gate-129-typed-extend", 10, False),
                   ("gate-129-ldbc", 36, False), ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-129-typed-extend", 4)],
        "trees": GATE_129_TREES,
        "boundSeconds": 3600,
    },
    # Change 129.3 (design D4): at most one hour; LDBC SF1 then SF0.1 at 1 and 4 workers.
    "gate-129-3": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 5, True),
                   ("gate-129-3-sf1", 36, False), ("gate-129-3-sf01", 32, False),
                   ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-129-3-sf01", 14)],
        "trees": GATE_129_3_TREES,
        "boundSeconds": 3600,
    },
    # Change 129.2 (design D2): at most one hour; gate-129's cells, the 129 tree against HEAD.
    "gate-129-2": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 5, True),
                   ("gate-129-2-fanout", 32, False), ("gate-129-2-typed-extend", 10, False),
                   ("gate-129-2-ldbc", 36, False), ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-129-2-typed-extend", 4)],
        "trees": GATE_129_2_TREES,
        "boundSeconds": 3600,
    },
    # Change 128 (design D3): at most one hour; typed `small` core and the fan-out ladder at 4 and
    # 7 workers against 124.10, LDBC at 4 workers against 127 under both idle states.
    "gate-128": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 5, True),
                   ("gate-128-typed", 45, False), ("gate-128-fanout", 25, False),
                   ("gate-128-default", 25, False), ("gate-128-shallow", 20, False),
                   ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-128-fanout:t7", 7), ("gate-128-shallow", 8)],
        "trees": GATE_128_TREES,
        "boundSeconds": 3600,
    },
    # Change 124.13 (design D4): at most one hour; the 124.12 tree against HEAD on LDBC SF0.1,
    # shallow idle states at 1, 4 and 7 workers, default ones at 4 workers, and 4 clients.
    "gate-124-13": {
        "phases": [("gate-build", 15, True), ("gate-datasets", 5, True),
                   ("gate-shallow", 24, False), ("gate-default", 12, False),
                   ("gate-load", 10, False), ("calibration-closing", 6, True)],
        "tags": [],
        "drops": [("gate-shallow:t7", 7)],
        "trees": GATE_124_13_TREES,
        "boundSeconds": 3600,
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
    "gate-124-11": {"gate-build": 10, "gate-datasets": 1, "gate-typed": 22, "gate-ldbc": 24,
                    "calibration-closing": 3},
    "gate-124-12": {"gate-build": 5, "gate-datasets": 8, "gate-fanout": 16,
                    "gate-typed-extend": 4, "gate-ldbc": 16, "calibration-closing": 3},
    "gate-124-13": {"gate-build": 8, "gate-datasets": 1, "gate-shallow": 20, "gate-default": 10,
                    "gate-load": 8, "calibration-closing": 3},
    "gate-126": {"gate-build": 8, "gate-datasets": 1, "gate-126-ldbc": 33, "gate-126-temporal": 10,
                 "calibration-closing": 3},
    "gate-127": {"gate-build": 8, "gate-datasets": 1, "gate-127-sf1": 33, "gate-127-sf01": 12,
                 "calibration-closing": 3},
    "gate-128": {"gate-build": 3, "gate-datasets": 1, "gate-128-typed": 18, "gate-128-fanout": 14,
                 "gate-128-default": 12, "gate-128-shallow": 8, "calibration-closing": 3},
    "gate-129": {"gate-build": 3, "gate-datasets": 1, "gate-129-fanout": 22,
                 "gate-129-typed-extend": 4, "gate-129-ldbc": 18, "calibration-closing": 3},
    "gate-129-3": {"gate-build": 3, "gate-datasets": 1, "gate-129-3-sf1": 30, "gate-129-3-sf01": 14,
                   "calibration-closing": 3},
    "gate-129-2": {"gate-build": 3, "gate-datasets": 1, "gate-129-2-fanout": 22,
                   "gate-129-2-typed-extend": 4, "gate-129-2-ldbc": 18, "calibration-closing": 3},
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
    # JT1: the per-JVM compilation modes of change 124.11.
    "gate-typed": ["JT1"], "gate-ldbc": ["JT1", "TR1"],
    "gate-fanout": ["PR5"], "gate-typed-extend": ["PR1", "PR5"],
    # EM2 and EN1: the scheduler's hand-offs and their idle-state sensitivity (change 124.13).
    "gate-shallow": ["EM2"], "gate-default": ["EM2", "EN1"], "gate-load": ["EM3"],
    # PR1: per-row work, here decode work saved by scan predicates (change 126).
    "gate-126-ldbc": ["PR1"], "gate-126-temporal": ["PR1"],
    # PR1: per-row work, here the window decode a lookup saves (change 127).
    "gate-127-sf1": ["PR1"], "gate-127-sf01": ["PR1"],
    # EM2 and EN1: the worker count and its idle-state sensitivity (change 128).
    "gate-128-typed": ["EM2"], "gate-128-fanout": ["EM2", "PR5"],
    "gate-128-default": ["EM2", "EN1"], "gate-128-shallow": ["EM2"],
    # PR5: the per-bound-node cost of extend (change 129).
    "gate-129-fanout": ["PR5"], "gate-129-typed-extend": ["PR1", "PR5"], "gate-129-ldbc": ["PR1"],
    "gate-129-2-fanout": ["PR5"], "gate-129-2-typed-extend": ["PR1", "PR5"],
    "gate-129-2-ldbc": ["PR1"],
    # PR1: rows a secondary index scan does not read (change 129.3).
    "gate-129-3-sf1": ["PR1"], "gate-129-3-sf01": ["PR1"],
}


def profile_problems() -> list[str]:
    """The offline consistency check of both profiles, with the 124.1 rules, plus: every phase has
    a session handler, every measured phase names its families and the datasets it reads, the
    never-dropped phases' expected minutes fit the session bound, and no phase is expected to
    outlast its bound."""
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
            if "datasets" in phases and phase not in PHASE_DATASETS:
                problems.append(f"{name}: phase {phase} names no datasets it reads")
        for item, _ in profile["drops"]:
            stem = item.split(":")[0]
            if stem not in phases and stem not in profile.get("tags", []):
                problems.append(f"{name}: drop item {item} names no phase or tag")
            if stem in protected:
                problems.append(f"{name}: drop item {item} names a never-dropped phase")
        # Change 125: the never-dropped phases must fit the session bound, the drop order covers
        # the rest; no phase is expected to outlast its own bound.
        bound_seconds = profile.get("boundSeconds", SESSION_BOUND_SECONDS)
        if sum(EXPECTED[name][phase] for phase in protected if phase in EXPECTED[name]) * 60 > \
                bound_seconds:
            problems.append(f"{name}: the never-dropped phases' expected minutes exceed the "
                            "session bound")
        for phase, bound, _ in profile["phases"]:
            if EXPECTED[name].get(phase, 0) > bound:
                problems.append(f"{name}: phase {phase} is expected to outlast its bound")
    return problems


# Change 125 design D2: the datasets each phase reads, so a profile's `datasets` phase builds only
# what its phases read (124.15 profile A built temporal `medium` and `large` and typed `medium`,
# which only profile B reads, and overran its bound). A dry run reads the `tiny` stand-ins.
PHASE_DATASETS = {
    "build": [], "datasets": [],
    "calibration-1": ["temporal-small"], "calibration-2": ["temporal-small"],
    "calibration-closing": ["temporal-small"],
    "shared-cell-1": ["ldbc-sf0.1"], "repeat-a": ["ldbc-sf0.1"], "repeat-b": ["ldbc-sf0.1"],
    "gaps-a": ["ldbc-sf0.1", "ldbc-sf1"], "trees": ["ldbc-sf0.1", "ldbc-sf1"],
    "trees3": ["ldbc-sf0.1", "ldbc-sf1"], "memory": ["ldbc-sf0.1", "ldbc-sf1"],
    "execution": ["ldbc-sf0.1", "ldbc-sf1"], "recordings-a": ["ldbc-sf0.1", "ldbc-sf1"],
    "jvm": ["ldbc-sf0.1"], "cold-warm": ["ldbc-sf0.1"], "idle": ["ldbc-sf0.1"],
    "jmh-a": ["ldbc-sf0.1"], "micro-jmh": ["ldbc-sf0.1"],
    "coverage-b": ["ldbc-sf1", "lsqb-sf1", "temporal-medium", "types-small", "fanout"],
    "coverage-b3": ["ldbc-sf1", "lsqb-sf1", "temporal-medium", "types-small", "fanout"],
    "typed": ["types-small", "types-medium", "types-large"],
    "typed3": ["types-small", "types-medium", "types-large"],
    "fanout": ["fanout"], "profiles-b": ["types-small", "types-medium"],
    "codegen": ["types-medium", "ldbc-sf1"], "codegen3": ["types-medium", "ldbc-sf1"],
    "lsqb-temporal": ["lsqb-sf1", "temporal-medium", "temporal-large"],
    "recordings-b": ["types-medium", "ldbc-sf1"], "idle-b": ["types-small", "fanout"],
    "memory-large": ["types-large"], "typed-large-repeat": ["types-large"],
    "trees-typed": ["types-medium"],
}
DRY_DATASETS = ["ldbc-sf0.1", "temporal-tiny", "types-tiny", "fanout"]
# datasets.py arguments and step timeout per dataset, in build order. Typed `large` takes about
# 2.5 hours; maintainer decision 2026-11-13 builds it attended before a session, so it is
# normally present.
DATASET_BUILDS = {
    "ldbc-sf0.1": (["ldbc", "--scale", "0.1"], 1800),
    "temporal-tiny": (["temporal", "--scale", "tiny"], 600),
    "temporal-small": (["temporal", "--scale", "small"], 1800),
    "ldbc-sf1": (["ldbc", "--scale", "1"], 7200),
    "lsqb-sf1": (["hf", "lsqb-sf1"], 3600),
    "temporal-medium": (["temporal", "--scale", "medium"], 1800),
    "temporal-large": (["temporal", "--scale", "large"], 3600),
    "types-tiny": (["types", "--scale", "tiny"], 5400),
    "types-small": (["types", "--scale", "small"], 5400),
    "types-medium": (["types", "--scale", "medium"], 5400),
    "fanout": (["fanout"], 1800),
    "types-large": (["types", "--scale", "large"], 6 * 3600),
}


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
    """`states` with the SHALLOW_DISABLED states disabled on every CPU, the other flags unchanged."""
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
        changes in place, then disables the SHALLOW_DISABLED states."""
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
        bound = self.profile.get("boundSeconds", SESSION_BOUND_SECONDS)
        left = bound - (time.time() - self.state["startedEpoch"])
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

    def windows(self, kind: str, forks: int = 1) -> list[str]:
        """The runner options of a cell of `kind` (WINDOWS), or DRY in a dry run."""
        return DRY if self.dry else ["--forks", str(forks), *WINDOWS[kind]]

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
        """Builds exactly the datasets the profile's phases read (change 125 design D2)."""
        for name in profile_datasets(self.profile_name, self.dry):
            arguments, timeout = DATASET_BUILDS[name]
            if dataset(name).is_file():
                self.log(f"dataset {name}: present")
            elif name.startswith("types-") and not any(
                    (TYPES_QUERIES / f"{name}{suffix}.queries.json").is_file()
                    for suffix in ("", "-core")):
                self.log(f"dataset {name}: no typed query file yet, skipped")
            else:
                self.step(f"dataset-{name}", [sys.executable, str(kit.DATASETS_PY), *arguments],
                          timeout)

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
        cells = [(f"types-{typed[0]}", typed[1], "typed")] + ([] if self.dry else
                                                               [("ldbc-sf1", LDBC_QUERIES, "ldbc")])
        for name, queries, kind in cells:
            for mode in ("interpreted", "eager"):
                self.recorded(f"codegen-{name}-{mode}-t1", dataset(name), queries, mode, 1,
                              out / name, self.windows(kind))
        if self.dry or self.dropped("codegen:adaptive"):
            return
        for name, queries, kind in cells:
            for threshold in ADAPTIVE_THRESHOLDS:
                self.bench(f"codegen-{name}-adaptive-{threshold}", dataset(name), queries,
                           "adaptive", 1,
                           [*self.windows(kind), "--engine-option",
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


    # ---- gate-124-11 (change 124.11, design D7) ----

    def phase_gate_build(self) -> None:
        """HEAD's bench jar and the spike grid plan the closing calibration reads, the pinned
        liblbug, and the base tree's bench jar; without the kit's test and JMH-class steps, which
        a one-hour gate cannot afford."""
        if not self.step_finished("facts"):
            kit.write_json(self.results / "facts.json", kit.instance_facts(self.jdk))
            self.done_step("facts")
        gradle = ["./gradlew", "--no-daemon", "--console=plain"]
        self.step("build-jars", gradle + [":benchmark:fatJarWithBenchmark", ":spike:jmhJar"],
                  1800, required=True)
        self.step("fetch-liblbug",
                  [sys.executable, "-c", "import sys; sys.path.insert(0, 'tools'); "
                   "import lbug_oracle; print(lbug_oracle.oracle_library())"], 600, required=True)
        self.step("grid-plan", [self.java_path(), "--add-modules", "jdk.incubator.vector",
                                "--enable-native-access=ALL-UNNAMED", "-cp", str(kit.SPIKE_JAR),
                                f"{kit.SPIKE_PACKAGE}.GridPlan"], 300, required=True,
                  stdout=self.results / "grid-plan.json")
        if not self.dry:
            self.build_trees()

    def phase_gate_datasets(self) -> None:
        python = [sys.executable, str(kit.DATASETS_PY)]
        self.ensure_dataset("ldbc-sf0.1", python + ["ldbc", "--scale", "0.1"], 1800)
        if self.profile_name == "gate-124-13":
            return
        if self.profile_name in ("gate-126", "gate-127", "gate-128", "gate-129", "gate-129-2",
                                 "gate-129-3") and not self.dry:
            self.ensure_dataset("ldbc-sf1", python + ["ldbc", "--scale", "1"], 7200)
        temporal = "tiny" if self.dry else "small"
        self.ensure_dataset(f"temporal-{temporal}", python + ["temporal", "--scale", temporal],
                            1800)
        self.build_types("tiny" if self.dry else "small")
        if self.profile_name == "gate-124-12":
            self.ensure_fanout()

    def gate_trees(self) -> list[tuple[str, Path]]:
        """The base tree and HEAD, in that order, with their jars; a missing tree is skipped."""
        trees = []
        for label in [*self.profile["trees"], "head"]:
            jar = self.tree_jar(label)
            if jar is None:
                self.log(f"gate: tree {label} missing, skipped")
                continue
            trees.append((label, jar))
        return trees

    def phase_gate_typed(self) -> None:
        """JT1: the typed filters of types `small`, the placement that showed the per-JVM modes,
        at 1 worker on one CPU, interpreted; five single-fork cells per tree, interleaved."""
        out = self.results / "gate-typed"
        scale = "tiny" if self.dry else "small"
        source = TYPES_QUERIES / f"types-{scale}-core.queries.json"
        names = [query["name"] for query in json.loads(source.read_text())["queries"]
                 if "-filter-" in query["name"]]
        queries = self.subset(f"gate-typed-{scale}", source, names)
        trees = self.gate_trees()
        for fork in range(1, (1 if self.dry else GATE_FORKS) + 1):
            self.interleaved([
                lambda label=label, jar=jar: self.bench(
                    f"gate-typed-{label}-f{fork}", dataset(f"types-{scale}"), queries,
                    "interpreted", 1, self.cell_options(TYPED),
                    out / label / f"fork-{fork}.json", jar=jar)
                for label, jar in trees], fork)

    def phase_gate_ldbc(self) -> None:
        """JT1, TR1: LDBC SF0.1 at 1 worker on one CPU, two single-fork cells per tree, and at 4
        workers one cell per tree, interleaved."""
        out = self.results / "gate-ldbc"
        t1_forks = [(1, 1)] if self.profile_name == "gate-124-12" else [(1, 1), (1, 2)]
        plan = [(1, 1)] if self.dry else t1_forks + (
            [] if self.dropped("gate-ldbc:t4") else [(4, 1)])
        trees = self.gate_trees()
        for order, (threads, fork) in enumerate(plan):
            self.interleaved([
                lambda label=label, jar=jar: self.bench(
                    f"gate-ldbc-{label}-t{threads}-f{fork}", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                    "interpreted", threads, self.cell_options(GATE_LDBC),
                    out / label / f"t{threads}-fork-{fork}.json", jar=jar)
                for label, jar in trees], order)


    def phase_gate_fanout(self) -> None:
        """PR5: the fan-out ladder, interpreted, at 1 and 4 workers; native, the base tree and HEAD
        interleaved, the first alternating."""
        out = self.results / "gate-fanout"
        trees = self.gate_trees()
        for order, threads in enumerate((1,) if self.dry else (1, 4)):
            cells = [lambda threads=threads: self.native_cell(
                f"gate-fanout-native-t{threads}", dataset("fanout"), FANOUT_QUERIES, threads,
                self.cell_options(TYPED), out / f"native-t{threads}.json")]
            cells += [lambda label=label, jar=jar, threads=threads: self.bench(
                f"gate-fanout-{label}-t{threads}", dataset("fanout"), FANOUT_QUERIES,
                "interpreted", threads, self.cell_options(TYPED),
                out / f"{label}-t{threads}.json", jar=jar)
                for label, jar in trees]
            self.interleaved(cells, order)

    def phase_gate_typed_extend(self) -> None:
        """PR1, PR5: the typed extend shapes of types `small` at 1 worker, native and both trees."""
        out = self.results / "gate-typed-extend"
        scale = "tiny" if self.dry else "small"
        source = TYPES_QUERIES / f"types-{scale}-core.queries.json"
        names = [query["name"] for query in json.loads(source.read_text())["queries"]
                 if query["name"].endswith("-extend")]
        queries = self.subset(f"gate-typed-extend-{scale}", source, names)
        cells = [lambda: self.native_cell("gate-typed-extend-native-t1", dataset(f"types-{scale}"),
                                          queries, 1, self.cell_options(TYPED),
                                          out / "native-t1.json")]
        cells += [lambda label=label, jar=jar: self.bench(
            f"gate-typed-extend-{label}-t1", dataset(f"types-{scale}"), queries, "interpreted", 1,
            self.cell_options(TYPED), out / f"{label}-t1.json", jar=jar)
            for label, jar in self.gate_trees()]
        self.interleaved(cells, 0)

    # ---- gate-124-13 (change 124.13, design D4) ----

    def gate_ldbc_cells(self, label: str, threads: int, out: Path, order: int,
                        head_variants: list[tuple[str, list[str]]]) -> None:
        """One LDBC SF0.1 cell per tree at `threads` workers, interleaved with the first
        alternating; HEAD runs once per variant (a file suffix and its engine options)."""
        options = self.cell_options(GATE_124_13_LDBC)
        cells = []
        for tree, jar in self.gate_trees():
            variants = head_variants if tree == "head" else [("", [])]
            for suffix, extra in variants:
                cells.append(lambda tree=tree, jar=jar, suffix=suffix, extra=extra: self.bench(
                    f"{label}-{tree}{suffix}-t{threads}", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                    "interpreted", threads, [*options, *extra],
                    out / f"{tree}{suffix}" / f"t{threads}-fork-1.json", jar=jar))
        self.interleaved(cells, order)

    def gate_126_cells(self, label: str, db: Path, queries: Path, out: Path) -> None:
        """Both trees at 1 and 4 workers, interleaved with the first tree alternating per cell; a
        one-worker cell pools two forks, as one fork's JIT mode can double a query (124.15 H3)."""
        for order, threads in enumerate((1,) if self.dry else (1, 4)):
            options = self.cell_options(GATE_124_13_LDBC)
            if threads == 1 and not self.dry:
                options = ["--forks", "2", *options[2:]]
            self.interleaved([
                lambda tree=tree, jar=jar: self.bench(
                    f"{label}-{tree}-t{threads}", db, queries, "interpreted", threads, options,
                    out / tree / f"t{threads}-fork-1.json", jar=jar)
                for tree, jar in self.gate_trees()], order)

    def phase_gate_126_ldbc(self) -> None:
        """PR1: the LDBC regression set at SF1 (SF0.1 in a dry run), both trees."""
        scale = "sf0.1" if self.dry else "sf1"
        self.gate_126_cells("gate-126-ldbc", dataset(f"ldbc-{scale}"), LDBC_QUERIES,
                            self.results / "gate-126-ldbc" / scale)

    def phase_gate_126_temporal(self) -> None:
        """PR1: the class A temporal queries (change 103) at `small` (`tiny` in a dry run)."""
        scale = "tiny" if self.dry else "small"
        queries = self.subset("gate-126-class-a", TEMPORAL_QUERIES, GATE_126_CLASS_A)
        self.gate_126_cells("gate-126-temporal", dataset(f"temporal-{scale}"), queries,
                            self.results / "gate-126-temporal" / scale)

    def phase_gate_127_sf1(self) -> None:
        """PR1: the LDBC regression set at SF1 (SF0.1 in a dry run), both trees."""
        scale = "sf0.1" if self.dry else "sf1"
        self.gate_126_cells("gate-127-sf1", dataset(f"ldbc-{scale}"), LDBC_QUERIES,
                            self.results / "gate-127" / scale)

    def phase_gate_127_sf01(self) -> None:
        """PR1: the LDBC regression set at SF0.1, both trees: the small scale of the fit."""
        if self.dry:
            return
        self.gate_126_cells("gate-127-sf01", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                            self.results / "gate-127" / "sf0.1")

    def gate_128_cells(self, label: str, db: Path, queries: Path, threads: int,
                       options: list[str], cells: list[tuple[str, list[str]]], out: Path,
                       order: int) -> None:
        """One cell per (tree label, extra engine options), interleaved; a label ending in
        `-w64k` runs HEAD with those options."""
        jars = dict(self.gate_trees())
        runs = []
        for name, extra in cells:
            jar = jars.get(name.split("-")[0])
            if jar is None:
                continue
            runs.append(lambda name=name, extra=extra, jar=jar: self.bench(
                f"{label}-{name}-t{threads}", db, queries, "interpreted", threads,
                [*options, *extra], out / name / f"t{threads}-fork-1.json", jar=jar))
        self.interleaved(runs, order)

    def phase_gate_128_typed(self) -> None:
        """EM2: typed `small` core at 4 and 7 workers, 124.10 against HEAD (124.15 H4)."""
        scale = "tiny" if self.dry else "small"
        plan = (2,) if self.dry else (4, 7)
        for order, threads in enumerate(plan):
            self.gate_128_cells("gate-128-typed", dataset(f"types-{scale}"),
                                TYPES_QUERIES / f"types-{scale}-core.queries.json",
                                self.wide_or(threads), self.cell_options(GATE_128_TYPED),
                                [("base1210", []), ("head", [])],
                                self.results / "gate-128" / "typed", order)

    def phase_gate_128_fanout(self) -> None:
        """EM2, PR5: the fan-out ladder at 4 and 7 workers, 124.10 against HEAD."""
        plan = (2,) if self.dry else (4,) if self.dropped("gate-128-fanout:t7") else (4, 7)
        for order, threads in enumerate(plan):
            self.gate_128_cells("gate-128-fanout", dataset("fanout"), FANOUT_QUERIES,
                                self.wide_or(threads), self.cell_options(TYPED),
                                [("base1210", []), ("head", [])],
                                self.results / "gate-128" / "fanout", order)

    def phase_gate_128_default(self) -> None:
        """EM2, EN1: LDBC SF0.1 and SF1 at 4 workers under the default idle states, 127 against
        HEAD and, at SF0.1, HEAD at 64 k rows per worker; the shallow states are restored."""
        threads = 2 if self.dry else 4
        try:
            self.idle.apply_default()
            for order, (scale, cells) in enumerate([
                    ("sf0.1", [("base127", []), ("head", []), ("head-w64k", GATE_128_W64K)]),
                    ("sf1", [("base127", []), ("head", [])])]):
                if self.dry and scale == "sf1":
                    continue
                out = self.results / "gate-128" / "default" / scale
                self.write_label(out / f"t{threads}.idle.json", state="default")
                self.gate_128_cells(f"gate-128-default-{scale}", dataset(f"ldbc-{scale}"),
                                    LDBC_QUERIES, threads, self.cell_options(GATE_124_13_LDBC),
                                    cells, out, order)
        finally:
            self.idle.apply_shallow()

    def phase_gate_128_shallow(self) -> None:
        """EM2: LDBC SF1 at 4 workers under the shallow idle states (124.15: small SF1 sources
        spread over workers cost wake-ups there), 127 against HEAD at 16 k and 64 k."""
        scale = "sf0.1" if self.dry else "sf1"
        threads = 2 if self.dry else 4
        out = self.results / "gate-128" / "shallow" / scale
        self.write_label(out / f"t{threads}.idle.json", state="shallow")
        self.gate_128_cells("gate-128-shallow", dataset(f"ldbc-{scale}"), LDBC_QUERIES, threads,
                            self.cell_options(GATE_124_13_LDBC),
                            [("base127", []), ("head", []), ("head-w64k", GATE_128_W64K)], out, 0)

    def phase_gate_129_3_sf1(self) -> None:
        """PR1: the LDBC regression set at SF1 (SF0.1 in a dry run), both trees."""
        scale = "sf0.1" if self.dry else "sf1"
        self.gate_126_cells("gate-129-3-sf1", dataset(f"ldbc-{scale}"), LDBC_QUERIES,
                            self.results / "gate-129-3" / scale)

    def phase_gate_129_3_sf01(self) -> None:
        """PR1: the LDBC regression set at SF0.1, both trees."""
        if self.dry:
            return
        self.gate_126_cells("gate-129-3-sf01", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                            self.results / "gate-129-3" / "sf0.1")

    def gate_129_family(self) -> tuple[str, str]:
        """The results directory and base tree label of a gate-129 profile (129, 129.2)."""
        return self.profile_name, next(iter(self.profile["trees"]))

    def phase_gate_129_2_fanout(self) -> None:
        self.phase_gate_129_fanout()

    def phase_gate_129_2_typed_extend(self) -> None:
        self.phase_gate_129_typed_extend()

    def phase_gate_129_2_ldbc(self) -> None:
        self.phase_gate_129_ldbc()

    def phase_gate_129_fanout(self) -> None:
        """PR5: the fan-out ladder at 1 worker with native, the base tree and HEAD, and at 4 workers
        with both trees, interleaved."""
        root, base_label = self.gate_129_family()
        out = self.results / root / "fanout"
        for order, threads in enumerate((1,) if self.dry else (1, 4)):
            if threads == 1:
                self.native_cell(f"gate-129-fanout-native-t{threads}", dataset("fanout"),
                                 FANOUT_QUERIES, threads, self.cell_options(TYPED),
                                 out / "native" / f"t{threads}-fork-1.json")
            self.gate_128_cells("gate-129-fanout", dataset("fanout"), FANOUT_QUERIES, threads,
                                self.cell_options(TYPED), [(base_label, []), ("head", [])], out,
                                order)

    def phase_gate_129_typed_extend(self) -> None:
        """PR1, PR5: the typed extend shapes of types `small` at 1 worker, both trees."""
        scale = "tiny" if self.dry else "small"
        source = TYPES_QUERIES / f"types-{scale}-core.queries.json"
        names = [query["name"] for query in json.loads(source.read_text())["queries"]
                 if query["name"].endswith("-extend")]
        queries = self.subset(f"gate-129-typed-extend-{scale}", source, names)
        root, base_label = self.gate_129_family()
        self.gate_128_cells("gate-129-typed-extend", dataset(f"types-{scale}"), queries, 1,
                            self.cell_options(TYPED), [(base_label, []), ("head", [])],
                            self.results / root / "typed-extend", 0)

    def phase_gate_129_ldbc(self) -> None:
        """PR1: LDBC SF0.1 at 1 worker (two forks pooled) and 4 workers, and SF1 at 4 workers."""
        plan = [("sf0.1", 1)] if self.dry else [("sf0.1", 1), ("sf0.1", 4), ("sf1", 4)]
        root, base_label = self.gate_129_family()
        for order, (scale, threads) in enumerate(plan):
            options = self.cell_options(GATE_124_13_LDBC)
            if threads == 1 and not self.dry:
                options = ["--forks", "2", *options[2:]]
            self.gate_128_cells(f"gate-129-ldbc-{scale}", dataset(f"ldbc-{scale}"), LDBC_QUERIES,
                                threads, options, [(base_label, []), ("head", [])],
                                self.results / root / "ldbc" / scale, order)

    def phase_gate_shallow(self) -> None:
        """EM2: LDBC SF0.1 at 1, 4 and 7 workers under the session's shallow idle states."""
        out = self.results / "gate-shallow"
        plan = (1,) if self.dry else (1, 4) if self.dropped("gate-shallow:t7") else (1, 4, 7)
        for order, threads in enumerate(plan):
            self.write_label(out / f"t{threads}.idle.json", state="shallow")
            self.gate_ldbc_cells("gate-shallow", self.wide_or(threads), out, order, [("", [])])

    def phase_gate_default(self) -> None:
        """EM2, EN1: LDBC SF0.1 at 4 workers under the default idle states; the shallow states are
        restored afterwards. The gate's run also had HEAD with its spin off (`head-spin0`), a
        variant removed with the spin after the gate (design D3)."""
        out = self.results / "gate-default"
        threads = 2 if self.dry else 4
        variants = [("", [])]
        try:
            self.idle.apply_default()
            self.write_label(out / f"t{threads}.idle.json", state="default")
            self.gate_ldbc_cells("gate-default", threads, out, 1, variants)
        finally:
            self.idle.apply_shallow()

    def phase_gate_load(self) -> None:
        """EM3: 4 clients over LDBC SF0.1 with 1 and 4 workers per query, both trees."""
        out = self.results / "gate-load"
        warmup, measure = ("1s", "3s") if self.dry else ("20s", "45s")
        load = [*GATE_124_13_LOAD]
        load[load.index("--load-warmup") + 1] = warmup
        load[load.index("--load-measure") + 1] = measure
        cpus = self.placement["server"]
        for order, workers in enumerate((1,) if self.dry else (1, 4)):
            self.interleaved([
                lambda tree=tree, jar=jar: self.bench(
                    f"gate-load-{tree}-w{workers}", dataset("ldbc-sf0.1"), LDBC_QUERIES,
                    "interpreted", workers, load, out / f"w{workers}-c4" / f"{tree}.json",
                    jar=jar, cpus=cpus, timeout=1200)
                for tree, jar in self.gate_trees()], order)


def profile_datasets(profile: str, dry: bool = False) -> list[str]:
    """The datasets the phases of `profile` read, in DATASET_BUILDS order; a dry run reads the
    `tiny` stand-ins of DRY_DATASETS."""
    if dry:
        return DRY_DATASETS
    names = {name for phase, _, _ in PROFILES[profile]["phases"]
             for name in PHASE_DATASETS[phase]}
    return [name for name in DATASET_BUILDS if name in names]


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
                            "mismatches": len(compared["mismatches"]),
                            "windowsDiffer": compared["windowsDiffer"]}
    return table


def ratio_table(out: Path, pairs: list[tuple[str, str, str]]) -> dict:
    table = {}
    for label, first, second in pairs:
        a, b = read(out / first), read(out / second)
        if a and b:
            compared = base.ratio(a, b)
            table[label] = {"geomean": compared["geomean"], "queries": compared["queries"],
                            "windowsDiffer": compared["windowsDiffer"]}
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


def fanout_fit(out: Path, directory: str = "fanout") -> dict:
    """PR5: per query kind and mode, the least-squares line t(d) = a + c * n_d through the six
    buckets, n_d = 2^20 / d bound nodes: c is the cost per bound node (ns), a the rest (the scan
    and the 2^20 edges, equal in every bucket)."""
    fits = {}
    for path in sorted((out / directory).glob("*-t*.json")):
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
        # Runners before change 124.11 (design D5) read the main thread's switches only, and
        # record no threadsRead.
        facts[name]["mainThreadOnly"] = bool(process) and "threadsRead" not in process
    return facts


def sum_facts(facts: dict) -> dict:
    totals = {}
    for row in facts.values():
        for key, value in row.items():
            if key == "mainThreadOnly":
                totals[key] = totals.get(key, False) or value
            elif value is not None:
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


def storms(out: Path) -> list[dict]:
    """Every fork of every result document under `out` whose JIT facts name a recompilation
    storm (change 124.11, design D4), by cell, query, mode and fork."""
    rows = []
    for path in sorted(out.rglob("*.json")):
        if "workers" in path.parts:
            continue
        document = read(path)
        if not isinstance(document, dict) or not isinstance(document.get("queries"), list):
            continue
        for entry in document["queries"]:
            for fork, jit in enumerate(entry.get("jit") or [], 1):
                storm = (jit or {}).get("recompilationStorm") or []
                if storm:
                    rows.append({"cell": str(path.relative_to(out)), "query": entry.get("name"),
                                 "mode": entry.get("mode"), "fork": fork,
                                 "methods": [f"{item['method']} x{item['topTierCount']}"
                                             for item in storm]})
    return rows


def fork_medians(directory: Path, pattern: str) -> dict[str, list[float]]:
    """Query to the warm median (ms) of every single-fork document matching `pattern`."""
    medians: dict[str, list[float]] = {}
    for path in sorted(directory.glob(pattern)):
        for name, entry in ok_entries(read(path)).items():
            medians.setdefault(name, []).append(median_ms(entry))
    return medians


def gate_124_11(out: Path, storm_rows: list[dict]) -> dict | None:
    """The accept rules of gate-124-11 (design D7): per typed query the slowest over the fastest
    fork at most 1.3 on HEAD, no recompilation storm on HEAD, and LDBC SF0.1 at 1 worker not above
    the base and at 4 workers within 3 %. None when the results hold no gate cells."""
    typed_root, ldbc_root = out / "gate-typed", out / "gate-ldbc"
    if not typed_root.is_dir():
        # Every gate-124-11 session has typed cells; later gates reuse only gate-ldbc.
        return None
    base_label = next(iter(GATE_TREES))
    spreads = {}
    for label in [base_label, "head"]:
        per_query = {name: max(values) / min(values)
                     for name, values in fork_medians(typed_root / label, "fork-*.json").items()
                     if len(values) > 1 and min(values) > 0}
        spreads[label] = {"queries": len(per_query),
                          "maxSpread": max(per_query.values()) if per_query else None,
                          "over": sorted(name for name, value in per_query.items()
                                         if value > GATE_MAX_FORK_SPREAD),
                          "perQuery": per_query}
    ldbc = {}
    for threads in (1, 4):
        base_medians = fork_medians(ldbc_root / base_label, f"t{threads}-fork-*.json")
        head_medians = fork_medians(ldbc_root / "head", f"t{threads}-fork-*.json")
        common = sorted(set(base_medians) & set(head_medians))
        ratios = [statistics.median(head_medians[name]) / statistics.median(base_medians[name])
                  for name in common if statistics.median(base_medians[name]) > 0]
        ldbc[f"t{threads}"] = {"queries": len(ratios),
                               "geomeanHeadOverBase": base.geomean(ratios) if ratios else None}
    head_storms = [row for row in storm_rows if row["cell"].startswith("gate-")
                   and "/head/" in f"/{row['cell']}"]
    t1, t4 = ldbc["t1"]["geomeanHeadOverBase"], ldbc["t4"]["geomeanHeadOverBase"]
    checks = {
        "forkSpread": spreads["head"]["queries"] > 0 and not spreads["head"]["over"],
        "noStorm": not head_storms,
        "ldbcT1": t1 is not None and t1 <= 1.0,
        "ldbcT4": t4 is not None and abs(t4 - 1) <= GATE_T4_TOLERANCE,
    }
    return {"typedForkSpread": spreads, "ldbc": ldbc, "headStorms": head_storms,
            "checks": checks, "accepted": all(checks.values())}


def gate_124_12(out: Path) -> dict | None:
    """The accept rules of gate-124-12 (design D6): the fan-out cost per bound node of HEAD at 1
    worker at most 0.75 of the base's for every query kind, LDBC SF0.1 geomeans of HEAD within 3 %
    of the base at 1 and 4 workers, and every HEAD result equal to native's. None without gate
    cells."""
    fanout = out / "gate-fanout"
    if not fanout.is_dir():
        return None
    base_label = next(iter(GATE_124_12_TREES))
    fits = fanout_fit(out, "gate-fanout")
    node_cost = {}
    for key, fit in fits.items():
        engine, kind = key.split(" ", 1)
        if engine == "head-t1":
            base_fit = fits.get(f"{base_label}-t1 {kind}") or {}
            if fit["nsPerBoundNode"] and base_fit.get("nsPerBoundNode"):
                node_cost[kind] = {"head": fit["nsPerBoundNode"],
                                   "base": base_fit["nsPerBoundNode"],
                                   "ratio": fit["nsPerBoundNode"] / base_fit["nsPerBoundNode"]}
    ldbc = {}
    for threads in (1, 4):
        base_medians = fork_medians(out / "gate-ldbc" / base_label, f"t{threads}-fork-*.json")
        head_medians = fork_medians(out / "gate-ldbc" / "head", f"t{threads}-fork-*.json")
        ratios = [statistics.median(head_medians[name]) / statistics.median(base_medians[name])
                  for name in sorted(set(base_medians) & set(head_medians))
                  if statistics.median(base_medians[name]) > 0]
        ldbc[f"t{threads}"] = {"queries": len(ratios),
                               "geomeanHeadOverBase": base.geomean(ratios) if ratios else None}
    disagreements = []
    for directory in ("gate-fanout", "gate-typed-extend"):
        for native_path in sorted((out / directory).glob("native-t*.json")):
            native = ok_entries(read(native_path))
            head = ok_entries(read(native_path.with_name(
                native_path.name.replace("native", "head"))))
            for name in sorted(set(native) & set(head)):
                if (native[name].get("rows"), native[name].get("unorderedChecksum")) != (
                        head[name].get("rows"), head[name].get("unorderedChecksum")):
                    disagreements.append(f"{directory}/{native_path.stem} {name}")
    t1, t4 = ldbc["t1"]["geomeanHeadOverBase"], ldbc["t4"]["geomeanHeadOverBase"]
    checks = {
        "nodeCost": bool(node_cost) and all(value["ratio"] <= GATE_124_12_NODE_COST
                                            for value in node_cost.values()),
        "ldbcT1": t1 is not None and t1 <= 1 + GATE_T4_TOLERANCE,
        "ldbcT4": t4 is not None and t4 <= 1 + GATE_T4_TOLERANCE,
        "equalToNative": not disagreements,
    }
    return {"fits": fits, "nodeCost": node_cost, "ldbc": ldbc, "disagreements": disagreements,
            "checks": checks, "accepted": all(checks.values())}


def head_over_base(directory: Path, base_label: str, head_label: str, threads: int) -> dict:
    """The geomean over common queries of HEAD's warm median over the base's at `threads`."""
    base_medians = fork_medians(directory / base_label, f"t{threads}-fork-*.json")
    head_medians = fork_medians(directory / head_label, f"t{threads}-fork-*.json")
    ratios = [statistics.median(head_medians[name]) / statistics.median(base_medians[name])
              for name in sorted(set(base_medians) & set(head_medians))
              if statistics.median(base_medians[name]) > 0]
    return {"queries": len(ratios), "geomean": base.geomean(ratios) if ratios else None}


def gate_124_13(out: Path) -> dict | None:
    """The accept rules of gate-124-13 (design D4): at 1 worker no geomean regression beyond 3 %;
    at 4 and 7 workers HEAD at least 10 % faster, or within 3 % with a smaller default/shallow
    ratio at 4 workers; and under 4 clients no lower throughput than the base beyond 3 %. Also
    HEAD's spin against no spin under the default idle states. None without gate cells."""
    shallow, default = out / "gate-shallow", out / "gate-default"
    if not shallow.is_dir():
        return None
    base_label = next(iter(GATE_124_13_TREES))
    shallow_ratios = {f"t{threads}": head_over_base(shallow, base_label, "head", threads)
                      for threads in (1, 4, 7)}
    idle = {}
    for label in (base_label, "head"):
        idle[label] = head_over_base(out, f"gate-shallow/{label}", f"gate-default/{label}", 4)
    spin = head_over_base(default, "head-spin0", "head", 4)
    load = {}
    for cell in sorted((out / "gate-load").glob("w*-c4")):
        row = {}
        for label in (base_label, "head"):
            runs = (read(cell / f"{label}.json") or {}).get("runs") or []
            if runs:
                row[label] = runs[0].get("executionsPerSecond")
        if row.get(base_label) and row.get("head"):
            row["headOverBase"] = row["head"] / row[base_label]
        load[cell.name] = row
    t1 = shallow_ratios["t1"]["geomean"]
    base_idle, head_idle = idle[base_label]["geomean"], idle["head"]["geomean"]
    smaller_idle_ratio = base_idle is not None and head_idle is not None and head_idle < base_idle

    def faster(ratio):
        return ratio is not None and (ratio <= GATE_124_13_SPEEDUP
                                      or (ratio <= 1 + GATE_T4_TOLERANCE and smaller_idle_ratio))

    checks = {
        "t1": t1 is not None and t1 <= 1 + GATE_T4_TOLERANCE,
        "t4": faster(shallow_ratios["t4"]["geomean"]),
        "t7": faster(shallow_ratios["t7"]["geomean"]),
        "load": bool(load) and all(row.get("headOverBase") is not None
                                   and row["headOverBase"] >= 1 - GATE_T4_TOLERANCE
                                   for row in load.values()),
    }
    return {"shallow": shallow_ratios, "defaultOverShallow": idle, "spinOverNoSpin": spin,
            "load": load, "checks": checks, "accepted": all(checks.values())}


def gate_124_14(out: Path) -> dict | None:
    """The accept rule of gate-124-14 (design D4): the ForkJoinPool scheduler wins by at least
    5 % (geomean ForkJoinPool / executor at most 0.95) at 4 or 7 workers or in a load cell
    (throughput at least 1.05), and loses nowhere beyond 3 %. At 1 worker each query takes the
    smaller warm median of its two forks. None without gate cells."""
    root = out / "gate-schedulers"
    if not root.is_dir():
        return None

    def ratio(directory: Path, threads: int, best: bool = False) -> dict:
        medians = {}
        for name in GATE_124_14_SCHEDULERS:
            per_query = fork_medians(directory / name, f"t{threads}-fork-*.json")
            medians[name] = {query: (min(values) if best else statistics.median(values))
                             for query, values in per_query.items()}
        common = sorted(set(medians["executor"]) & set(medians["forkjoin"]))
        values = [medians["forkjoin"][q] / medians["executor"][q] for q in common
                  if medians["executor"][q] > 0]
        return {"queries": len(values), "geomean": base.geomean(values) if values else None}

    ldbc = {"t1": ratio(root, 1, best=True), "t4": ratio(root, 4), "t7": ratio(root, 7)}
    default = ratio(out / "gate-schedulers-default", 4)
    load = {}
    for cell in sorted((out / "gate-schedulers-load").glob("w*-c*")):
        row = {}
        for name in GATE_124_14_SCHEDULERS:
            for path in cell.glob(f"{name}/t*-fork-1.json"):
                runs = (read(path) or {}).get("runs") or []
                if runs:
                    row[name] = runs[0].get("executionsPerSecond")
        if row.get("executor") and row.get("forkjoin"):
            row["forkjoinOverExecutor"] = row["forkjoin"] / row["executor"]
        load[cell.name] = row
    latencies = [value["geomean"] for value in (*ldbc.values(), default)
                 if value["geomean"] is not None]
    throughputs = [row["forkjoinOverExecutor"] for row in load.values()
                   if row.get("forkjoinOverExecutor") is not None]
    wins = [value["geomean"] for key, value in ldbc.items()
            if key != "t1" and value["geomean"] is not None and value["geomean"] <= GATE_124_14_WIN]
    wins += [value for value in throughputs if value >= 1 / GATE_124_14_WIN]
    checks = {
        "win": bool(wins),
        "noLoss": bool(latencies) and all(value <= 1 + GATE_T4_TOLERANCE for value in latencies)
        and all(value >= 1 - GATE_T4_TOLERANCE for value in throughputs),
    }
    return {"ldbc": ldbc, "default": default, "load": load, "checks": checks,
            "forkJoinWins": all(checks.values())}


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
    result["storms"] = storms(out)
    result["gate"] = gate_124_11(out, result["storms"])
    result["gate12"] = gate_124_12(out)
    result["gate13"] = gate_124_13(out)
    result["gate14"] = gate_124_14(out)
    result["gate126"] = gate_126(out)
    result["gate127"] = gate_127(out)
    result["gate128"] = gate_128(out)
    result["gate129"] = gate_129(out)
    result["gate129_2"] = gate_129_2(out)
    result["gate129_3"] = gate_129_3(out)
    return result


def gate_126(out: Path) -> dict | None:
    """Gate 126 (design D7): HEAD over the base per cell, q20 at SF1, the five slowest queries."""
    base_label = next(iter(GATE_126_TREES))
    cells = {}
    for kind in ("gate-126-ldbc", "gate-126-temporal"):
        for directory in sorted((out / kind).glob("*")) if (out / kind).is_dir() else []:
            for threads in (1, 4):
                base_doc = read(directory / base_label / f"t{threads}-fork-1.json")
                head_doc = read(directory / "head" / f"t{threads}-fork-1.json")
                if not base_doc or not head_doc:
                    continue
                compared = base.ratio(base_doc, head_doc)
                slowest = sorted(compared["perQuery"].items(), key=lambda item: -item[1])[:5]
                # Scan predicates must not change a result: rows and checksum per query.
                base_entries, head_entries = ok_entries(base_doc), ok_entries(head_doc)
                # A query that ran on one side only differs too (gate run 3: q08 failed in HEAD).
                differ = sorted(name for name in set(base_entries) | set(head_entries)
                                if name not in base_entries or name not in head_entries
                                or (base_entries[name].get("rows"),
                                    base_entries[name].get("unorderedChecksum"))
                                != (head_entries[name].get("rows"),
                                    head_entries[name].get("unorderedChecksum")))
                cells[f"{kind} {directory.name} t{threads}"] = {
                    "queries": compared["queries"], "geomean": compared["geomean"],
                    "q20": compared["perQuery"].get("q20"), "slowest": slowest,
                    "resultsDiffer": differ, "windowsDiffer": compared["windowsDiffer"]}
    if not cells:
        return None
    q20 = [cell["q20"] for label, cell in cells.items() if " sf1 " in label and cell["q20"]]
    checks = {"q20Halved": bool(q20) and max(q20) <= GATE_126_Q20,
              "sameResults": not any(cell["resultsDiffer"] for cell in cells.values()),
              "noGeomeanSlower": all(cell["geomean"] is not None
                                     and cell["geomean"] <= GATE_126_NOISE
                                     for cell in cells.values())}
    return {"accepted": all(checks.values()), "checks": checks, "cells": cells}


def gate_127(out: Path) -> dict | None:
    """Gate 127 (design D5): HEAD over the base per cell, and per fixed query the per-row cost
    (SF1 minus SF0.1 median over the 0.9 scale difference) of HEAD over the base's; without the
    SF0.1 cell the SF1 medians' ratio, which overstates a per-row ratio below one."""
    base_label = next(iter(GATE_127_TREES))
    root = out / "gate-127"
    cells, docs = {}, {}
    for scale in ("sf1", "sf0.1"):
        for threads in (1, 4):
            pair = (read(root / scale / base_label / f"t{threads}-fork-1.json"),
                    read(root / scale / "head" / f"t{threads}-fork-1.json"))
            if not all(pair):
                continue
            docs[(scale, threads)] = pair
            compared = base.ratio(*pair)
            base_entries, head_entries = ok_entries(pair[0]), ok_entries(pair[1])
            differ = sorted(name for name in set(base_entries) | set(head_entries)
                            if name not in base_entries or name not in head_entries
                            or (base_entries[name].get("rows"),
                                base_entries[name].get("unorderedChecksum"))
                            != (head_entries[name].get("rows"),
                                head_entries[name].get("unorderedChecksum")))
            cells[f"{scale} t{threads}"] = {
                "queries": compared["queries"], "geomean": compared["geomean"],
                "slowest": sorted(compared["perQuery"].items(), key=lambda item: -item[1])[:5],
                "resultsDiffer": differ, "windowsDiffer": compared["windowsDiffer"]}
    if not cells:
        return None

    def median(doc: dict, name: str):
        entry = ok_entries(doc).get(name) or {}
        return (entry.get("warm") or {}).get("medianNanos")

    per_row = {}
    for threads in (1, 4):
        large = docs.get(("sf1", threads))
        if not large:
            continue
        small = docs.get(("sf0.1", threads))
        for name in GATE_127_FIXED:
            values = [median(doc, name) for doc in large]
            if None in values:
                continue
            if small and None not in (lows := [median(doc, name) for doc in small]):
                slopes = [(high - low) / 0.9 for high, low in zip(values, lows)]
                ratio = slopes[1] / slopes[0] if slopes[0] > 0 else None
                basis = "perRow"
            else:
                ratio, basis = values[1] / values[0], "sf1Median"
            per_row[f"{name} t{threads}"] = {"ratio": ratio, "basis": basis}
    checks = {"fixedHalved": len(per_row) == 2 * len(GATE_127_FIXED)
              and all(item["ratio"] is not None and item["ratio"] <= GATE_127_PER_ROW
                      for item in per_row.values()),
              "sameResults": not any(cell["resultsDiffer"] for cell in cells.values()),
              "noGeomeanSlower": all(cell["geomean"] is not None
                                     and cell["geomean"] <= GATE_126_NOISE
                                     for cell in cells.values())}
    return {"accepted": all(checks.values()), "checks": checks, "perRow": per_row,
            "cells": cells}


def gate_128(out: Path) -> dict | None:
    """Gate 128 (design D3): HEAD over 124.10 for typed `small` core and the fan-out ladder, HEAD
    over 127 for LDBC under each idle state, and HEAD at 64 k rows per worker over HEAD (D2)."""
    root = out / "gate-128"
    pairs = {}
    for kind, base_label in (("typed", "base1210"), ("fanout", "base1210")):
        for threads in (2, 4, 7):
            pairs[f"{kind} t{threads}"] = (root / kind / base_label / f"t{threads}-fork-1.json",
                                           root / kind / "head" / f"t{threads}-fork-1.json")
    for state in ("default", "shallow"):
        for scale in ("sf0.1", "sf1"):
            for threads in (2, 4):
                directory = root / state / scale
                pairs[f"ldbc {state} {scale} t{threads}"] = (
                    directory / "base127" / f"t{threads}-fork-1.json",
                    directory / "head" / f"t{threads}-fork-1.json")
                pairs[f"w64k {state} {scale} t{threads}"] = (
                    directory / "head" / f"t{threads}-fork-1.json",
                    directory / "head-w64k" / f"t{threads}-fork-1.json")
    cells = {}
    for label, (base_path, head_path) in pairs.items():
        base_doc, head_doc = read(base_path), read(head_path)
        if not base_doc or not head_doc:
            continue
        compared = base.ratio(base_doc, head_doc)
        base_entries, head_entries = ok_entries(base_doc), ok_entries(head_doc)
        differ = sorted(name for name in set(base_entries) | set(head_entries)
                        if name not in base_entries or name not in head_entries
                        or (base_entries[name].get("rows"),
                            base_entries[name].get("unorderedChecksum"))
                        != (head_entries[name].get("rows"),
                            head_entries[name].get("unorderedChecksum")))
        cells[label] = {
            "queries": compared["queries"], "geomean": compared["geomean"],
            "slowest": sorted(compared["perQuery"].items(), key=lambda item: -item[1])[:5],
            "resultsDiffer": differ, "windowsDiffer": compared["windowsDiffer"]}
    if not cells:
        return None

    def within(prefix: str, limit: float) -> bool:
        chosen = [cell for label, cell in cells.items() if label.startswith(prefix)]
        return bool(chosen) and all(cell["geomean"] is not None and cell["geomean"] <= limit
                                    for cell in chosen)

    checks = {"typedWithin": within("typed ", GATE_128_TYPED_TOLERANCE),
              "fanoutWithin": within("fanout ", GATE_128_TYPED_TOLERANCE),
              "ldbcNotSlower": within("ldbc ", GATE_126_NOISE),
              "sameResults": not any(cell["resultsDiffer"] for cell in cells.values())}
    return {"accepted": all(checks.values()), "checks": checks, "cells": cells}


def gate_129(out: Path, name: str = "gate-129", base_label: str = "base128") -> dict | None:
    """Gate 129 (design D6) and 129.2: per fan-out query HEAD over the base and over native, per
    fan-out and typed-extend cell and per LDBC cell the geomean of HEAD over the base."""
    root = out / name
    cells, per_query = {}, {}
    for kind in ("fanout", "typed-extend"):
        for threads in (1, 2, 4):
            pair = (read(root / kind / base_label / f"t{threads}-fork-1.json"),
                    read(root / kind / "head" / f"t{threads}-fork-1.json"))
            if all(pair):
                cells[f"{kind} t{threads}"] = pair
    for scale in ("sf0.1", "sf1"):
        for threads in (1, 2, 4):
            pair = (read(root / "ldbc" / scale / base_label / f"t{threads}-fork-1.json"),
                    read(root / "ldbc" / scale / "head" / f"t{threads}-fork-1.json"))
            if all(pair):
                cells[f"ldbc {scale} t{threads}"] = pair
    if not cells:
        return None
    report_cells = {}
    for label, (base_doc, head_doc) in cells.items():
        compared = base.ratio(base_doc, head_doc)
        base_entries, head_entries = ok_entries(base_doc), ok_entries(head_doc)
        differ = sorted(name for name in set(base_entries) | set(head_entries)
                        if name not in base_entries or name not in head_entries
                        or (base_entries[name].get("rows"),
                            base_entries[name].get("unorderedChecksum"))
                        != (head_entries[name].get("rows"),
                            head_entries[name].get("unorderedChecksum")))
        report_cells[label] = {
            "queries": compared["queries"], "geomean": compared["geomean"],
            "slowest": sorted(compared["perQuery"].items(), key=lambda item: -item[1])[:5],
            "resultsDiffer": differ, "windowsDiffer": compared["windowsDiffer"]}
        if label.startswith("fanout "):
            native = read(root / "fanout" / "native" / f"t{label[-1]}-fork-1.json")
            native_medians = base.medians(native) if native else {}
            for name, ratio in compared["perQuery"].items():
                per_query[f"{name} {label.split()[1]}"] = {
                    "headOverBase": ratio,
                    "headOverNative": (base.medians(head_doc).get(name, 0)
                                       / native_medians[name]) if native_medians.get(name) else None}
    fixed = [item["headOverBase"] for name, item in per_query.items()
             if name.startswith(GATE_129_BUCKETS)]
    checks = {"perNodeHalved": bool(fixed) and max(fixed) <= GATE_129_PER_NODE,
              "sameResults": not any(cell["resultsDiffer"] for cell in report_cells.values()),
              "ldbcNotSlower": all(cell["geomean"] is not None
                                   and cell["geomean"] <= GATE_126_NOISE
                                   for label, cell in report_cells.items()
                                   if label.startswith("ldbc "))}
    return {"accepted": all(checks.values()), "checks": checks, "perQuery": per_query,
            "cells": report_cells}


def gate_129_2(out: Path) -> dict | None:
    """Gate 129.2 (design D2): gate-129's table against the 129 tree; accepted when the fan-out
    ladder at one worker is at most GATE_129_2_LADDER of the base and nothing is slower."""
    result = gate_129(out, "gate-129-2", "base129")
    if result is None:
        return None
    ladder = result["cells"].get("fanout t1", {}).get("geomean")
    checks = {"ladderFaster": ladder is not None and ladder <= GATE_129_2_LADDER,
              "noCellSlower": all(cell["geomean"] is not None
                                  and cell["geomean"] <= GATE_126_NOISE
                                  for cell in result["cells"].values()),
              "sameResults": result["checks"]["sameResults"]}
    return {**result, "accepted": all(checks.values()), "checks": checks}


def gate_129_3(out: Path) -> dict | None:
    """Gate 129.3 (design D4): HEAD over the 129.2 tree per LDBC cell, and every query whose plan
    gains a secondary index scan faster at SF1."""
    base_label = next(iter(GATE_129_3_TREES))
    root = out / "gate-129-3"
    cells = {}
    indexed = {}
    for scale in ("sf1", "sf0.1"):
        for threads in (1, 4):
            pair = (read(root / scale / base_label / f"t{threads}-fork-1.json"),
                    read(root / scale / "head" / f"t{threads}-fork-1.json"))
            if not all(pair):
                continue
            compared = base.ratio(*pair)
            base_entries, head_entries = ok_entries(pair[0]), ok_entries(pair[1])
            differ = sorted(name for name in set(base_entries) | set(head_entries)
                            if name not in base_entries or name not in head_entries
                            or (base_entries[name].get("rows"),
                                base_entries[name].get("unorderedChecksum"))
                            != (head_entries[name].get("rows"),
                                head_entries[name].get("unorderedChecksum")))
            cells[f"{scale} t{threads}"] = {
                "queries": compared["queries"], "geomean": compared["geomean"],
                "slowest": sorted(compared["perQuery"].items(), key=lambda item: -item[1])[:5],
                "resultsDiffer": differ, "windowsDiffer": compared["windowsDiffer"]}
            if scale == "sf1":
                for name in GATE_129_3_INDEXED:
                    if name in compared["perQuery"]:
                        indexed[f"{name} t{threads}"] = compared["perQuery"][name]
    if not cells:
        return None
    checks = {"indexedFaster": bool(indexed) and all(ratio < 1.0 for ratio in indexed.values()),
              "sameResults": not any(cell["resultsDiffer"] for cell in cells.values()),
              "noGeomeanSlower": all(cell["geomean"] is not None
                                     and cell["geomean"] <= GATE_126_NOISE
                                     for cell in cells.values())}
    return {"accepted": all(checks.values()), "checks": checks, "indexed": indexed,
            "cells": cells}


def gate_129_lines(gate: dict | None, heading: str, number) -> list[str]:
    """The markdown section of a gate-129 family report, or nothing when it did not run."""
    if not gate:
        return []
    lines = ["", f"## {heading}", "", f"Accepted: {gate['accepted']} {gate['checks']}", "",
             "| Fan-out query | HEAD / base | HEAD / native |", "|---|---:|---:|"]
    for label, item in gate["perQuery"].items():
        lines.append(f"| {label} | {number(item['headOverBase'], 3)} | "
                     f"{number(item['headOverNative'], 2)} |")
    lines += ["", "| Cell | Queries | HEAD / base | Slowest | Results differ |",
              "|---|---:|---:|---|---|"]
    for label, cell in gate["cells"].items():
        slowest = ", ".join(f"{name} {ratio:.2f}" for name, ratio in cell["slowest"])
        lines.append(f"| {label} | {cell['queries']} | {number(cell['geomean'], 3)} | "
                     f"{slowest} | {', '.join(cell['resultsDiffer']) or '-'} |")
    return lines


def window_flags(value, path: str = "") -> list[tuple[str, list[str]]]:
    """Every pair in a report whose two cells used different windows: (its path in the report,
    the differing settings)."""
    found = []
    if isinstance(value, dict):
        if value.get("windowsDiffer"):
            found.append((path, value["windowsDiffer"]))
        for key, item in value.items():
            found += window_flags(item, f"{path} / {key}" if path else str(key))
    elif isinstance(value, list):
        for index, item in enumerate(value):
            found += window_flags(item, f"{path} [{index}]")
    return found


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
    lines += ["", "## Pairs with different windows (their ratios are not comparable)", ""]
    flagged = window_flags(result)
    lines += [f"- {path}: {', '.join(keys)}" for path, keys in flagged] or ["None."]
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
    lines += ["", "## Recompilation storms (methods compiled by C2 more than 10 times)", "",
              "| Cell | Query | Mode | Fork | Methods |", "|---|---|---|---:|---|"]
    for row in result.get("storms") or []:
        lines.append(f"| {row['cell']} | {row['query']} | {row['mode']} | {row['fork']} | "
                     f"{'; '.join(row['methods'])} |")
    if not result.get("storms"):
        lines.append("| none | | | | |")
    gate = result.get("gate")
    if gate:
        lines += ["", "## Gate 124.11", "", f"Accepted: {gate['accepted']} {gate['checks']}", "",
                  "| Tree | Typed queries | Max fork spread | Over 1.3 |", "|---|---:|---:|---|"]
        for label, spread in gate["typedForkSpread"].items():
            lines.append(f"| {label} | {spread['queries']} | {number(spread['maxSpread'])} | "
                         f"{', '.join(spread['over']) or '-'} |")
        lines += ["", "| LDBC SF0.1 | Queries | HEAD / base |", "|---|---:|---:|"]
        for label, value in gate["ldbc"].items():
            lines.append(f"| {label} | {value['queries']} | "
                         f"{number(value['geomeanHeadOverBase'], 3)} |")
    gate12 = result.get("gate12")
    if gate12:
        lines += ["", "## Gate 124.12", "", f"Accepted: {gate12['accepted']} {gate12['checks']}",
                  "", "| Fit | ns per bound node | Rest ms |", "|---|---:|---:|"]
        for label, fit in gate12["fits"].items():
            lines.append(f"| {label} | {number(fit['nsPerBoundNode'], 1)} | "
                         f"{number(fit['restMs'])} |")
        lines += ["", "| Kind | Base ns | HEAD ns | HEAD / base |", "|---|---:|---:|---:|"]
        for kind, value in gate12["nodeCost"].items():
            lines.append(f"| {kind} | {number(value['base'], 1)} | {number(value['head'], 1)} | "
                         f"{number(value['ratio'], 3)} |")
        lines += ["", "| LDBC SF0.1 | Queries | HEAD / base |", "|---|---:|---:|"]
        for label, value in gate12["ldbc"].items():
            lines.append(f"| {label} | {value['queries']} | "
                         f"{number(value['geomeanHeadOverBase'], 3)} |")
        lines += ["", f"Disagreements with native: {gate12['disagreements'] or 'none'}"]
    gate13 = result.get("gate13")
    if gate13:
        lines += ["", "## Gate 124.13", "", f"Accepted: {gate13['accepted']} {gate13['checks']}",
                  "", "| LDBC SF0.1, shallow idle states | Queries | HEAD / base |",
                  "|---|---:|---:|"]
        for label, value in gate13["shallow"].items():
            lines.append(f"| {label} | {value['queries']} | {number(value['geomean'], 3)} |")
        lines += ["", "| 4 workers | Queries | Ratio |", "|---|---:|---:|"]
        for label, value in gate13["defaultOverShallow"].items():
            lines.append(f"| {label} default / shallow | {value['queries']} | "
                         f"{number(value['geomean'], 3)} |")
        spin = gate13["spinOverNoSpin"]
        lines.append(f"| HEAD spin / no spin, default | {spin['queries']} | "
                     f"{number(spin['geomean'], 3)} |")
        lines += ["", "| Load, 4 clients | Base exec/s | HEAD exec/s | HEAD / base |",
                  "|---|---:|---:|---:|"]
        base_label = next(iter(GATE_124_13_TREES))
        for cell, row in gate13["load"].items():
            lines.append(f"| {cell} | {number(row.get(base_label), 1)} | "
                         f"{number(row.get('head'), 1)} | {number(row.get('headOverBase'), 3)} |")
    gate126 = result.get("gate126")
    if gate126:
        lines += ["", "## Gate 126", "", f"Accepted: {gate126['accepted']} {gate126['checks']}",
                  "", "| Cell | Queries | HEAD / base | q20 | Slowest | Results differ |",
                  "|---|---:|---:|---:|---|---|"]
        for label, cell in gate126["cells"].items():
            slowest = ", ".join(f"{name} {ratio:.2f}" for name, ratio in cell["slowest"])
            lines.append(f"| {label} | {cell['queries']} | {number(cell['geomean'], 3)} | "
                         f"{number(cell['q20'], 3)} | {slowest} | "
                         f"{', '.join(cell['resultsDiffer']) or '-'} |")
    gate127 = result.get("gate127")
    if gate127:
        lines += ["", "## Gate 127", "", f"Accepted: {gate127['accepted']} {gate127['checks']}",
                  "", "| Fixed query | HEAD / base per row | Basis |", "|---|---:|---|"]
        for label, item in gate127["perRow"].items():
            lines.append(f"| {label} | {number(item['ratio'], 3)} | {item['basis']} |")
        lines += ["", "| Cell | Queries | HEAD / base | Slowest | Results differ |",
                  "|---|---:|---:|---|---|"]
        for label, cell in gate127["cells"].items():
            slowest = ", ".join(f"{name} {ratio:.2f}" for name, ratio in cell["slowest"])
            lines.append(f"| {label} | {cell['queries']} | {number(cell['geomean'], 3)} | "
                         f"{slowest} | {', '.join(cell['resultsDiffer']) or '-'} |")
    gate128 = result.get("gate128")
    if gate128:
        lines += ["", "## Gate 128", "", f"Accepted: {gate128['accepted']} {gate128['checks']}",
                  "", "| Cell | Queries | HEAD / base | Slowest | Results differ |",
                  "|---|---:|---:|---|---|"]
        for label, cell in gate128["cells"].items():
            slowest = ", ".join(f"{name} {ratio:.2f}" for name, ratio in cell["slowest"])
            lines.append(f"| {label} | {cell['queries']} | {number(cell['geomean'], 3)} | "
                         f"{slowest} | {', '.join(cell['resultsDiffer']) or '-'} |")
    for key, heading in (("gate129", "Gate 129"), ("gate129_2", "Gate 129.2")):
        lines += gate_129_lines(result.get(key), heading, number)
    gate129_3 = result.get("gate129_3")
    if gate129_3:
        lines += ["", "## Gate 129.3", "",
                  f"Accepted: {gate129_3['accepted']} {gate129_3['checks']}", "",
                  "| Indexed query at SF1 | HEAD / base |", "|---|---:|"]
        for label, ratio in gate129_3["indexed"].items():
            lines.append(f"| {label} | {number(ratio, 3)} |")
        lines += ["", "| Cell | Queries | HEAD / base | Slowest | Results differ |",
                  "|---|---:|---:|---|---|"]
        for label, cell in gate129_3["cells"].items():
            slowest = ", ".join(f"{name} {ratio:.2f}" for name, ratio in cell["slowest"])
            lines.append(f"| {label} | {cell['queries']} | {number(cell['geomean'], 3)} | "
                         f"{slowest} | {', '.join(cell['resultsDiffer']) or '-'} |")
    gate14 = result.get("gate14")
    if gate14:
        lines += ["", "## Gate 124.14", "",
                  f"ForkJoinPool wins: {gate14['forkJoinWins']} {gate14['checks']}", "",
                  "| LDBC SF0.1 | Queries | ForkJoinPool / executor |", "|---|---:|---:|"]
        for label, value in {**gate14["ldbc"], "t4 default idle": gate14["default"]}.items():
            lines.append(f"| {label} | {value['queries']} | {number(value['geomean'], 3)} |")
        lines += ["", "| Load | Executor exec/s | ForkJoinPool exec/s | Ratio |",
                  "|---|---:|---:|---:|"]
        for cell, row in gate14["load"].items():
            lines.append(f"| {cell} | {number(row.get('executor'), 1)} | "
                         f"{number(row.get('forkjoin'), 1)} | "
                         f"{number(row.get('forkjoinOverExecutor'), 3)} |")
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
        "gate-typed/base1210/fork-1.json": doc(entry("i64-filter-10", 1, "f", 7_000_000)),
        "gate-typed/base1210/fork-2.json": doc(entry("i64-filter-10", 1, "f", 35_000_000)),
        "gate-typed/head/fork-1.json": doc(entry("i64-filter-10", 1, "f", 6_000_000)),
        "gate-typed/head/fork-2.json": doc({**entry("i64-filter-10", 1, "f", 6_600_000),
                                            "mode": "interpreted",
                                            "jit": [{"recompilationStorm": [
                                                {"method": "K::denseUF", "count": 12,
                                                 "topTierCount": 11}]}]}),
        "gate-ldbc/base1210/t1-fork-1.json": doc(entry("q01", 5, "aa", 2_000_000),
                                                 entry("q02", 5, "bb", 2_000_000)),
        "gate-ldbc/head/t1-fork-1.json": doc(entry("q01", 5, "aa", 1_000_000),
                                             entry("q02", 5, "bb", 2_000_000)),
        "gate-ldbc/base1210/t4-fork-1.json": doc(entry("q01", 5, "aa", 1_000_000)),
        "gate-ldbc/head/t4-fork-1.json": doc(entry("q01", 5, "aa", 1_020_000)),
        **{f"gate-fanout/{engine}-t1.json": doc(*[
            entry(f"d{d:04d}-count", 1, "x", 1_000_000 + per_node * (1 << 20) // d)
            for d in (1, 4, 16, 64, 256, 1024)])
           for engine, per_node in (("native", 50), ("base1211", 600), ("head", 300))},
        # With the 124.11 fixture's HEAD cell (q01 1 ms, q02 2 ms): geomean sqrt(0.5) at 1 worker.
        "gate-ldbc/base1211/t1-fork-1.json": doc(entry("q01", 5, "aa", 2_000_000),
                                                 entry("q02", 5, "bb", 2_000_000)),
        # Gate 124.13: HEAD 0.5x at 1 worker on q01 only, 0.8x at 4 and 7 workers; default
        # idle states double the base and raise HEAD by 1.5; 4 clients 10 % more throughput.
        **{f"gate-shallow/{label}/t{threads}-fork-1.json": doc(
            entry("q01", 5, "aa", median * (2 if threads == 1 and label == "base1212" else 1)),
            entry("q02", 5, "bb", 2_000_000))
           for threads in (1, 4, 7)
           for label, median in (("base1212", 1_000_000), ("head", 1_000_000))
           if not (threads > 1 and label == "head")},
        **{f"gate-shallow/head/t{threads}-fork-1.json": doc(entry("q01", 5, "aa", 800_000),
                                                            entry("q02", 5, "bb", 1_600_000))
           for threads in (4, 7)},
        "gate-default/base1212/t4-fork-1.json": doc(entry("q01", 5, "aa", 2_000_000),
                                                    entry("q02", 5, "bb", 4_000_000)),
        "gate-default/head/t4-fork-1.json": doc(entry("q01", 5, "aa", 1_200_000),
                                                entry("q02", 5, "bb", 2_400_000)),
        "gate-default/head-spin0/t4-fork-1.json": doc(entry("q01", 5, "aa", 1_500_000),
                                                      entry("q02", 5, "bb", 3_000_000)),
        "gate-load/w1-c4/base1212.json": {"runs": [{"executionsPerSecond": 100.0}]},
        "gate-load/w1-c4/head.json": {"runs": [{"executionsPerSecond": 110.0}]},
        # Gate 124.14: the pool 0.9x at 4 workers, equal elsewhere; at 1 worker the better fork.
        **{f"gate-schedulers/{name}/t{threads}-fork-{fork}.json": doc(
            entry("q01", 5, "aa", 900_000 if (name, threads) == ("forkjoin", 4)
                  else 3_000_000 if (name, fork) == ("forkjoin", 2) else 1_000_000))
           for name in ("executor", "forkjoin") for threads, fork in ((1, 1), (1, 2), (4, 1))},
        **{f"gate-schedulers-default/{name}/t4-fork-1.json": doc(entry("q01", 5, "aa", 1_000_000))
           for name in ("executor", "forkjoin")},
        "gate-schedulers-load/w1-c8/executor/t1-fork-1.json": {
            "runs": [{"executionsPerSecond": 100.0}]},
        "gate-schedulers-load/w1-c8/forkjoin/t1-fork-1.json": {
            "runs": [{"executionsPerSecond": 99.0}]},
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
        problems += gate_126_self_test(Path(directory) / "gate-126")
        problems += gate_127_self_test(Path(directory) / "gate-127")
        problems += gate_128_self_test(Path(directory) / "gate-128")
        problems += gate_129_self_test(Path(directory) / "gate-129")
        problems += gate_129_3_self_test(Path(directory) / "gate-129-3")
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
    expect(switches.get("voluntaryContextSwitches") == 2.0 and switches.get("mainThreadOnly"),
           f"context switches {switches} (a fixture without threadsRead is main-thread only)")
    storm_rows = result["storms"]
    expect(len(storm_rows) == 1 and storm_rows[0]["cell"] == "gate-typed/head/fork-2.json"
           and storm_rows[0]["fork"] == 1 and storm_rows[0]["methods"] == ["K::denseUF x11"],
           f"storms {storm_rows}")
    gate = result["gate"] or {}
    spread = (gate.get("typedForkSpread") or {})
    expect(abs((spread.get("base1210") or {}).get("maxSpread", 0) - 5.0) < 1e-9
           and (spread.get("base1210") or {}).get("over") == ["i64-filter-10"]
           and abs((spread.get("head") or {}).get("maxSpread", 0) - 1.1) < 1e-9,
           f"gate fork spreads {spread}")
    ldbc = gate.get("ldbc") or {}
    expect(abs((ldbc.get("t1") or {}).get("geomeanHeadOverBase", 0) - math.sqrt(0.5)) < 1e-9
           and abs((ldbc.get("t4") or {}).get("geomeanHeadOverBase", 0) - 1.02) < 1e-9,
           f"gate LDBC ratios {ldbc}")
    expect(gate.get("checks") == {"forkSpread": True, "noStorm": False, "ldbcT1": True,
                                  "ldbcT4": True} and gate.get("accepted") is False,
           f"gate checks {gate.get('checks')}")
    gate12 = result["gate12"] or {}
    cost = (gate12.get("nodeCost") or {}).get("count") or {}
    expect(abs(cost.get("ratio", 0) - 0.5) < 1e-6 and abs(cost.get("head", 0) - 300) < 1e-6,
           f"gate 124.12 node cost {cost}")
    expect(gate12.get("checks") == {"nodeCost": True, "ldbcT1": True, "ldbcT4": False,
                                    "equalToNative": True},
           f"gate 124.12 checks {gate12.get('checks')}")
    gate13 = result["gate13"] or {}
    shallow13 = gate13.get("shallow") or {}
    expect(abs((shallow13.get("t1") or {}).get("geomean", 0) - math.sqrt(0.5)) < 1e-9
           and abs((shallow13.get("t4") or {}).get("geomean", 0) - 0.8) < 1e-9,
           f"gate 124.13 shallow ratios {shallow13}")
    idle13 = gate13.get("defaultOverShallow") or {}
    expect(abs((idle13.get("base1212") or {}).get("geomean", 0) - 2.0) < 1e-9
           and abs((idle13.get("head") or {}).get("geomean", 0) - 1.5) < 1e-9,
           f"gate 124.13 default/shallow {idle13}")
    expect(abs((gate13.get("spinOverNoSpin") or {}).get("geomean", 0) - 0.8) < 1e-9,
           f"gate 124.13 spin {gate13.get('spinOverNoSpin')}")
    expect(abs(((gate13.get("load") or {}).get("w1-c4") or {}).get("headOverBase", 0) - 1.1)
           < 1e-9, f"gate 124.13 load {gate13.get('load')}")
    expect(gate13.get("checks") == {"t1": True, "t4": True, "t7": True, "load": True}
           and gate13.get("accepted") is True, f"gate 124.13 checks {gate13.get('checks')}")
    gate14 = result["gate14"] or {}
    expect(abs(((gate14.get("ldbc") or {}).get("t4") or {}).get("geomean", 0) - 0.9) < 1e-9
           and abs(((gate14.get("ldbc") or {}).get("t1") or {}).get("geomean", 0) - 1.0) < 1e-9,
           f"gate 124.14 ratios {gate14.get('ldbc')}")
    expect(gate14.get("checks") == {"win": True, "noLoss": True}
           and gate14.get("forkJoinWins") is True, f"gate 124.14 checks {gate14.get('checks')}")
    for heading in ("## Phases", "## Gap to native", "## Candidate problems",
                    "## Hypothesis families", "## Environment sensitivity",
                    "## Recompilation storms", "## Gate 124.11", "## Gate 124.12",
                    "## Gate 124.13", "## Gate 124.14"):
        expect(heading in text, f"the markdown has no {heading} section")
    return problems


def gate_126_self_test(root: Path) -> list[str]:
    """Gate 126's table over a fixture: q20 halved at SF1, the geomeans within the noise rule."""
    def doc(**medians):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": [
            {"name": name, "status": "ok", "warm": {"medianNanos": median}}
            for name, median in medians.items()]}

    for threads in (1, 4):
        for label, q20 in (("base125", 100), ("head", 40)):
            path = root / "gate-126-ldbc" / "sf1" / label / f"t{threads}-fork-1.json"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(doc(q01=100, q20=q20)))
    result = gate_126(root)
    if not result or not result["accepted"] or len(result["cells"]) != 2 \
            or abs(result["cells"]["gate-126-ldbc sf1 t1"]["q20"] - 0.4) > 1e-9:
        return [f"gate-126 report: {result}"]
    # A query that failed in HEAD only is a result difference.
    path = root / "gate-126-ldbc" / "sf1" / "head" / "t4-fork-1.json"
    path.write_text(json.dumps(doc(q20=40)))
    failed = gate_126(root)
    if failed["accepted"] or failed["cells"]["gate-126-ldbc sf1 t4"]["resultsDiffer"] != ["q01"]:
        return [f"gate-126 report: a query missing in HEAD is accepted: {failed}"]
    return []


def gate_127_self_test(root: Path) -> list[str]:
    """Gate 127's per-row ratios over a fixture: from both scales, and from SF1 alone."""
    def doc(**medians):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": [
            {"name": name, "status": "ok", "warm": {"medianNanos": median}}
            for name, median in medians.items()]}

    for threads in (1, 4):
        for scale, label, q17, q03 in (("sf1", "base126", 1000, 100), ("sf1", "head", 550, 60),
                                       ("sf0.1", "base126", 100, 10), ("sf0.1", "head", 100, 10)):
            path = root / "gate-127" / scale / label / f"t{threads}-fork-1.json"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(doc(q01=100, q17=q17, q03=q03)))
    result = gate_127(root)
    # q17: (550 - 100) / (1000 - 100) = 0.5; q03: (60 - 10) / (100 - 10) = 0.556.
    if not result or result["accepted"] or result["checks"] != {
            "fixedHalved": False, "sameResults": True, "noGeomeanSlower": True} \
            or abs(result["perRow"]["q17 t1"]["ratio"] - 0.5) > 1e-9 \
            or result["perRow"]["q03 t4"]["basis"] != "perRow":
        return [f"gate-127 report: {result}"]
    for threads in (1, 4):
        (root / "gate-127" / "sf0.1" / "head" / f"t{threads}-fork-1.json").unlink()
    alone = gate_127(root)
    if alone["perRow"]["q17 t4"] != {"ratio": 0.55, "basis": "sf1Median"}:
        return [f"gate-127 report without SF0.1: {alone}"]
    return []


def gate_128_self_test(root: Path) -> list[str]:
    """Gate 128's checks over a fixture: typed within 5 % of 124.10, LDBC within the noise rule,
    and the 64 k variant reported against HEAD without entering the checks."""
    def doc(**medians):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": [
            {"name": name, "status": "ok", "warm": {"medianNanos": median}}
            for name, median in medians.items()]}

    files = {"typed/base1210/t4-fork-1.json": doc(a=100, b=100),
             "typed/head/t4-fork-1.json": doc(a=104, b=104),
             "fanout/base1210/t4-fork-1.json": doc(a=100),
             "fanout/head/t4-fork-1.json": doc(a=90),
             "default/sf0.1/base127/t4-fork-1.json": doc(q01=100),
             "default/sf0.1/head/t4-fork-1.json": doc(q01=102),
             "default/sf0.1/head-w64k/t4-fork-1.json": doc(q01=200)}
    for name, content in files.items():
        (root / "gate-128" / name).parent.mkdir(parents=True, exist_ok=True)
        (root / "gate-128" / name).write_text(json.dumps(content))
    result = gate_128(root)
    if not result or not result["accepted"] or \
            abs(result["cells"]["w64k default sf0.1 t4"]["geomean"] - 200 / 102) > 1e-9:
        return [f"gate-128 report: {result}"]
    (root / "gate-128" / "typed/head/t4-fork-1.json").write_text(json.dumps(doc(a=110, b=110)))
    if gate_128(root)["checks"]["typedWithin"]:
        return ["gate-128 report: typed 10 % slower than 124.10 is accepted"]
    return []


def gate_129_self_test(root: Path) -> list[str]:
    """Gate 129's checks over a fixture: a degree-1 query halved passes, a degree-1024 query is
    reported only, and a degree-4 query at 0.6 fails."""
    def doc(**medians):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": [
            {"name": name.replace("_", "-"), "status": "ok", "warm": {"medianNanos": median}}
            for name, median in medians.items()]}

    files = {"fanout/base128/t1-fork-1.json": doc(d0001_count=100, d1024_count=100),
             "fanout/head/t1-fork-1.json": doc(d0001_count=40, d1024_count=90),
             "fanout/native/t1-fork-1.json": doc(d0001_count=20, d1024_count=10),
             "ldbc/sf0.1/base128/t4-fork-1.json": doc(q01=100),
             "ldbc/sf0.1/head/t4-fork-1.json": doc(q01=101)}
    for name, content in files.items():
        (root / "gate-129" / name).parent.mkdir(parents=True, exist_ok=True)
        (root / "gate-129" / name).write_text(json.dumps(content))
    result = gate_129(root)
    if not result or not result["accepted"] \
            or abs(result["perQuery"]["d0001-count t1"]["headOverNative"] - 2.0) > 1e-9:
        return [f"gate-129 report: {result}"]
    files["fanout/base128/t1-fork-1.json"] = doc(d0001_count=100, d0004_count=100)
    files["fanout/head/t1-fork-1.json"] = doc(d0001_count=40, d0004_count=60)
    for name in ("fanout/base128/t1-fork-1.json", "fanout/head/t1-fork-1.json"):
        (root / "gate-129" / name).write_text(json.dumps(files[name]))
    if gate_129(root)["checks"]["perNodeHalved"]:
        return ["gate-129 report: a degree-4 query at 0.6 of the base is accepted"]
    return []


def gate_129_3_self_test(root: Path) -> list[str]:
    """Gate 129.3's checks over a fixture: an indexed query faster and the rest within the noise
    rule pass; an indexed query no faster fails."""
    def doc(**medians):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": [
            {"name": name, "status": "ok", "warm": {"medianNanos": median}}
            for name, median in medians.items()]}

    for threads in (1, 4):
        for label, q29 in (("base1292", 100), ("head", 20)):
            path = root / "gate-129-3" / "sf1" / label / f"t{threads}-fork-1.json"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(doc(q05=100, q29=q29)))
    result = gate_129_3(root)
    if not result or not result["accepted"] or abs(result["indexed"]["q29 t4"] - 0.2) > 1e-9:
        return [f"gate-129-3 report: {result}"]
    path = root / "gate-129-3" / "sf1" / "head" / "t1-fork-1.json"
    path.write_text(json.dumps(doc(q05=100, q29=100)))
    if gate_129_3(root)["checks"]["indexedFaster"]:
        return ["gate-129-3 report: an indexed query no faster is accepted"]
    return []


def idle_self_test(root: Path) -> list[str]:
    """Idle states on a fake sysfs tree: recorded, made shallow, left changed by a stop, restored
    by the next start before it applies them again, and restored at the end."""
    problems = []
    names = ["POLL", "C1", *SHALLOW_DISABLED]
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
    if shallow_label != {"POLL": "none", "C1": "none", **{name: "all" for name in SHALLOW_DISABLED}}:
        problems.append(f"checkpoint2 idle: shallow states {shallow_label}")
    # The session is killed here: nothing restores. The next start must.
    second = IdleControl(results, True, lambda message: None, root / "sys", writer)
    second.start()
    events = [event["event"] for event in kit.read_json(results / "idle-record.json")["events"]]
    if events != ["apply-shallow", "restore-after-stop", "apply-shallow"]:
        problems.append(f"checkpoint2 idle: events after a stop {events}")
    second.restore()
    restored = summary(idle_states(root / "sys"))
    if restored != {name: "none" for name in names}:
        problems.append(f"checkpoint2 idle: restored states {restored}")
    if kit.read_json(results / "idle-record.json")["applied"]:
        problems.append("checkpoint2 idle: the record still says applied after the restore")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description="change 124.10 checkpoint session and the gates "
                                                 "built on its kit")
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
