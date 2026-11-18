#!/usr/bin/env python3
"""The change 135 fourth performance checkpoint: profiles `checkpoint4-a` (LDBC),
`checkpoint4-b` (typed experiment) and `checkpoint4-c` (LSQB, temporal, code generation, kernels)
on three instances, built on the change 124.15 kit (checkpoint3.py).

    checkpoint4.py --profile checkpoint4-a --results ~/session-135-checkpoint4-a [--end-by ...]
    checkpoint4.py index --results <results>
    checkpoint4.py report --results <results a> <results b> <results c>

Every timing cell pairs Ladybug4j with native on the same dataset and host, interleaved; no earlier
Ladybug4j tree is measured (design D2). The diagnostic phases (`diag-*`, design D4) run profiled
forks that are never timing cells, one query per fork, and list every file they write in
`diagnostics.json` (the diagnostic index).
"""

from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import checkpoint as base  # noqa: E402
import checkpoint2 as c2  # noqa: E402
import checkpoint3 as c3  # noqa: E402
import scale_map  # noqa: E402
import session as kit  # noqa: E402

DRY = base.DRY

NATIVE_PROFILE = kit.REPO / "benchmark/harness/datasets/native_profile.py"
STRING_FACTS = kit.REPO / "benchmark/harness/remote/string_facts.py"
# One profiled fork per query: long enough for C2 to settle, short enough for 30 queries.
QUICK = ["--forks", "1", "--warmup-min", "3s", "--warmup-max", "10s", "--runs", "10",
         "--measure-max", "15s", "--fork-timeout", "600s"]
# One cold execution per fork; the 10 s measurement cap keeps the fit check's worst case (every
# fork using its whole window) within the phase, where COLD's 60 s made every cell skip.
# Profiled forks (async-profiler, native `perf record`) measure up to 20000 runs (where the
# series starts sampling) rather than 10: a 10-run window of a sub-millisecond query holds a
# dozen samples.
PROFILED = [value if previous != "--runs" else "20000"
            for previous, value in zip(["", *QUICK], QUICK)]
COLD_FORKS = ["--forks", "2", *[value if previous != "--measure-max" else "10s"
                                  for previous, value in zip(["", *base.COLD], base.COLD)]]
DIAG_KINDS = ("jit", "async-cpu", "async-wall")
# The JIT events the JDK `profile` settings leave off or threshold away (design D4).
JIT_JFC = """<?xml version="1.0" encoding="UTF-8"?>
<configuration version="2.0" label="ladybug4j-jit">
  <event name="jdk.Compilation"><setting name="enabled">true</setting>
    <setting name="threshold">0 ms</setting></event>
  <event name="jdk.CompilationFailure"><setting name="enabled">true</setting></event>
  <event name="jdk.CompilerInlining"><setting name="enabled">true</setting></event>
  <event name="jdk.Deoptimization"><setting name="enabled">true</setting>
    <setting name="stackTrace">true</setting></event>
  <event name="jdk.CodeCacheFull"><setting name="enabled">true</setting></event>
  <event name="jdk.CompilerStatistics"><setting name="enabled">true</setting>
    <setting name="period">1000 ms</setting></event>
  <event name="jdk.CodeCacheStatistics"><setting name="enabled">true</setting>
    <setting name="period">5 s</setting></event>
</configuration>
"""
# Kernels with a Vector API or SIMD-block path and their scalar counterpart (former 148).
KERNEL_JMH = ("StringKernelBenchmark|VectorIdHashBenchmark|KernelLoopBenchmark|"
              "CompareToBitmaskBenchmark")

PROFILES = {
    "checkpoint4-a": {
        "phases": [("build", 50, True), ("datasets", 30, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("gaps-a4", 240, True), ("cold-modes", 50, True),
                   ("calibration-2", 25, True), ("diag-a", 260, True), ("idle", 60, False),
                   ("jvm", 90, False), ("cold-warm", 60, False), ("jmh-a", 100, False),
                   ("memory", 150, False), ("repeat-a", 20, True),
                   ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("memory", 80), ("jmh-a:t4", 38), ("jvm", 30), ("cold-warm", 35),
                  ("idle", 8)],
        "trees": {},
    },
    "checkpoint4-b": {
        "phases": [("build", 40, True), ("datasets", 60, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("coverage-b3", 70, True), ("typed4", 420, True),
                   ("fanout", 45, False), ("calibration-2", 25, True), ("diag-b", 180, True),
                   ("profiles-b", 90, False), ("memory-large", 50, False),
                   ("typed-large-repeat", 40, False), ("idle-b", 75, False),
                   ("repeat-b", 20, True), ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("idle-b", 65), ("typed-large-repeat", 30), ("memory-large", 40),
                  ("profiles-b:medium", 30), ("fanout:t4", 12)],
        "trees": {},
    },
    "checkpoint4-c": {
        "phases": [("build", 40, True), ("datasets", 60, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("lsqb-temporal4", 360, True),
                   ("codegen3", 150, False), ("calibration-2", 25, True), ("diag-c", 120, True),
                   ("kernels", 90, False), ("micro-jmh", 130, False),
                   ("string-facts", 40, False), ("repeat-b", 20, True),
                   ("calibration-closing", 15, True)],
        # The 7-worker half of the never-dropped lsqb-temporal4 drops as a tag of its own.
        "tags": ["lsqb-t7"],
        "drops": [("lsqb-t7", 100), ("micro-jmh", 76), ("kernels:perfasm", 30),
                  ("codegen3:adaptive", 80)],
        "trees": {},
    },
}
EXPECTED = {
    "checkpoint4-a": {"build": 5, "datasets": 1, "calibration-1": 3, "shared-cell-1": 4,
                      "gaps-a4": 190, "cold-modes": 35, "calibration-2": 3, "diag-a": 210,
                      "idle": 8, "jvm": 30, "cold-warm": 35, "jmh-a": 76, "memory": 80,
                      "repeat-a": 10, "calibration-closing": 3},
    "checkpoint4-b": {"build": 5, "datasets": 1, "calibration-1": 3, "shared-cell-1": 4,
                      "coverage-b3": 45, "typed4": 370, "fanout": 25, "calibration-2": 3,
                      "diag-b": 140, "profiles-b": 60, "memory-large": 40,
                      "typed-large-repeat": 30, "idle-b": 65, "repeat-b": 5,
                      "calibration-closing": 3},
    "checkpoint4-c": {"build": 5, "datasets": 1, "calibration-1": 3, "shared-cell-1": 4,
                      "lsqb-temporal4": 320, "codegen3": 135, "calibration-2": 3, "diag-c": 90,
                      "kernels": 60, "micro-jmh": 76, "string-facts": 20, "repeat-b": 5,
                      "calibration-closing": 3},
}
FAMILIES = {"gaps-a4": ["FC1", "EM1", "TH1"], "cold-modes": ["CG1", "TH1"],
            "diag-a": ["DG1"], "typed4": ["PR1", "PR2", "CG1", "TH1", "TH2"],
            "diag-b": ["DG1"], "lsqb-temporal4": ["PR1", "PR5", "TH1", "TH2"],
            "diag-c": ["DG1"], "kernels": ["DG1", "CG3"], "string-facts": ["DG1"]}
PHASE_DATASETS = {
    "gaps-a4": ["ldbc-sf0.1", "ldbc-sf1"], "cold-modes": ["ldbc-sf0.1", "ldbc-sf1"],
    "diag-a": ["ldbc-sf0.1", "ldbc-sf1"],
    "typed4": ["types-small", "types-medium", "types-large"],
    "diag-b": ["types-medium", "types-large"],
    "lsqb-temporal4": ["lsqb-sf1", "temporal-medium", "temporal-large"],
    "diag-c": ["lsqb-sf1", "temporal-medium"], "kernels": [],
    "string-facts": ["ldbc-sf1", "lsqb-sf1", "temporal-medium", "types-medium"],
}


def register() -> None:
    """Makes the change 135 profiles known to the 124.15, 124.10 and 124.1 tables."""
    c3.register()
    for name in PROFILES:
        c2.PROFILES.setdefault(name, PROFILES[name])
        c2.EXPECTED.setdefault(name, EXPECTED[name])
    for phase, families in FAMILIES.items():
        c2.FAMILIES.setdefault(phase, families)
    for phase, names in PHASE_DATASETS.items():
        c2.PHASE_DATASETS.setdefault(phase, names)


class Checkpoint4(c3.Checkpoint3):
    def __init__(self, results: Path, jdk: Path, dry_run: bool, profile: str,
                 only: set[str] | None = None, end_by: float | None = None):
        register()
        super().__init__(results, jdk, dry_run, profile, only, end_by)

    # ---- timing phases: Ladybug4j against native, one session (design D2, D3) ----

    def phase_gaps_a4(self) -> None:
        """TH1: native, interpreted, eager and adaptive at SF0.1 1/2/4/7 and SF1 1/4/7 workers;
        two forks at one worker, adaptive at 1 and 4 workers, eager wherever 124.15 ran it."""
        out = self.results / "gaps-a"
        plan = [("sf0.1", 1)] if self.dry else [("sf0.1", 1), ("sf0.1", 2), ("sf0.1", 4),
                                                 ("sf0.1", 7), ("sf1", 1), ("sf1", 4), ("sf1", 7)]
        for order, (scale, threads) in enumerate(plan):
            forks = 2 if threads == 1 else 1
            modes = ["interpreted"]
            if scale == "sf0.1" or threads == 1:
                modes.append("eager")
            if threads in (1, 4):
                modes.append("adaptive")
            self.engines(f"gaps-{scale}", c2.dataset(f"ldbc-{scale}"), c2.LDBC_QUERIES,
                         self.wide_or(threads),
                         self.cell_options(["--forks", str(forks), *c2.MEASURE]),
                         out / scale, tuple(modes), True, order)

    def phase_cold_modes(self) -> None:
        """Former 146, cold: the first execution of every LDBC query in a fresh process, per mode,
        native beside it, SF0.1 at 1 and 4 workers and SF1 at 1 worker, two forks."""
        out = self.results / "cold-modes"
        plan = [("sf0.1", 1)] if self.dry else [("sf0.1", 1), ("sf0.1", 4), ("sf1", 1)]
        for order, (scale, threads) in enumerate(plan):
            self.engines(f"cold-{scale}", c2.dataset(f"ldbc-{scale}"), c2.LDBC_QUERIES, threads,
                         self.cell_options(COLD_FORKS), out / scale,
                         ("interpreted", "eager", "adaptive"), True, order)

    def phase_typed4(self) -> None:
        """TH1, TH2: the 124.15 typed experiment plus adaptive at `medium` and `large` core, one
        worker, with native beside it."""
        self.phase_typed3()
        if self.dry:
            return
        out = self.results / "typed"
        for order, scale in enumerate(("medium", "large")):
            self.typed_scale(scale, "-core", [(1, ("adaptive",), False)], out / scale)

    def phase_lsqb_temporal4(self) -> None:
        """TH1, TH2, former 146 class A: LSQB short and temporal `medium` and `large`, native and
        interpreted at 1 and 7 workers (124.15), then temporal `medium` in eager and adaptive at 1
        and 4 workers, warm and cold."""
        self.phase_lsqb_temporal()
        if self.dry:
            return
        temporal = self.temporal_runnable()
        if temporal is None:
            return
        out = self.results / "lsqb-temporal" / "temporal-medium-modes"
        options = ["--forks", "1", *c2.MEASURE]
        for order, threads in enumerate((1, 4)):
            self.engines("temporal-medium-modes", c2.dataset("temporal-medium"), temporal,
                         threads, options, out, ("interpreted", "eager", "adaptive"), True, order)
        self.engines("temporal-medium-cold", c2.dataset("temporal-medium"), temporal, 1,
                     COLD_FORKS, out / "cold", ("interpreted", "eager", "adaptive"), True, 0)

    def plan_drops(self, current: str) -> None:
        """As 124.1, but a resumed phase counts the minutes the session state says are left
        (`expectedRemaining`), not its whole expected time: a resume would otherwise drop every
        droppable item for phases that are nearly done."""
        expected = base.EXPECTED[self.profile_name]
        saved = dict(expected)
        expected.update(self.state.get("expectedRemaining", {}))
        try:
            super().plan_drops(current)
        finally:
            expected.clear()
            expected.update(saved)

    def temporal_runnable(self) -> Path | None:
        """As 124.15, but a profile without a coverage phase (C) first runs temporal `medium` once
        in Ladybug4j, so its temporal cells pair native only with queries Ladybug4j runs."""
        coverage = self.results / "coverage" / "temporal-medium-interpreted.json"
        if not coverage.is_file() and not self.dry:
            once = ["--forks", "1", *base.COLD[:-2], "--fork-timeout", "900s"]
            self.bench("coverage-temporal-medium-interpreted", c2.dataset("temporal-medium"),
                       c2.TEMPORAL_QUERIES, "interpreted", 1, once, coverage, timeout=5400)
        return super().temporal_runnable()

    def dropped(self, item: str) -> bool:
        # The 124.15 handler drops its 7-worker half under its own phase name.
        if item == "lsqb-temporal:t7":
            return super().dropped("lsqb-t7")
        return super().dropped(item)

    # ---- diagnostic phases (design D4) ----

    def phase_diag_a(self) -> None:
        """DG1 on LDBC: every query at SF0.1 and SF1 one worker, interpreted: JIT recording and
        compilation log, async-profiler CPU/allocation/lock and wall; eager at SF0.1 the JIT and
        CPU kinds; SF0.1 four workers wall and CPU. Native: per-operator profiles, `perf record`
        per query, `perf stat` over the set beside Ladybug4j."""
        sf01, sf1 = c2.dataset("ldbc-sf0.1"), c2.dataset("ldbc-sf1")
        names = query_names(c2.LDBC_QUERIES)
        if self.dry:
            self.diagnose("ldbc-sf0.1", sf01, c2.LDBC_QUERIES, names[:1], "interpreted", 1,
                          DIAG_KINDS)
            self.native_diagnostics("ldbc-sf0.1", sf01, c2.LDBC_QUERIES, names[:1], 1)
            self.perf_stat("ldbc-sf0.1", sf01, self.subset("dry-one", c2.LDBC_QUERIES,
                                                            names[:1]), 1)
            write_index(self.results)
            return
        self.native_diagnostics("ldbc-sf0.1", sf01, c2.LDBC_QUERIES, names, 1)
        self.diagnose("ldbc-sf0.1", sf01, c2.LDBC_QUERIES, names, "interpreted", 1, DIAG_KINDS)
        self.native_diagnostics("ldbc-sf1", sf1, c2.LDBC_QUERIES, names, 1)
        self.diagnose("ldbc-sf1", sf1, c2.LDBC_QUERIES, names, "interpreted", 1, DIAG_KINDS)
        self.diagnose("ldbc-sf0.1", sf01, c2.LDBC_QUERIES, names, "eager", 1,
                      ("jit", "async-cpu"))
        self.diagnose("ldbc-sf0.1", sf01, c2.LDBC_QUERIES, names, "interpreted", 4,
                      ("async-wall", "async-cpu"))
        self.perf_stat("ldbc-sf0.1", sf01, c2.LDBC_QUERIES, 1)
        self.perf_stat("ldbc-sf1", sf1, c2.LDBC_QUERIES, 1)
        write_index(self.results)

    def phase_diag_b(self) -> None:
        """DG1 on the typed experiment: per scale (`medium`, `large`) the 15 worst and 10 best
        core queries by interpreted / native at one worker, interpreted and eager, JIT and CPU
        kinds; native per-operator profiles of every core query and `perf record` of the chosen
        ones."""
        scales = [("tiny", c2.dataset("types-tiny"))] if self.dry else \
            [("medium", c2.dataset("types-medium")), ("large", c2.dataset("types-large"))]
        for scale, db in scales:
            queries = c2.TYPES_QUERIES / f"types-{scale}-core.queries.json"
            if not queries.is_file() or not db.is_file():
                continue
            directory = self.results / "typed" / scale / "core"
            chosen = self.chosen(directory / "native-t1.json", directory / "interpreted-t1.json",
                                 queries, 15, 10)
            label = f"types-{scale}"
            self.native_profile(label, db, queries, query_names(queries), 1)
            self.native_perf_record(label, db, queries, chosen, 1)
            for mode in ("interpreted", "eager"):
                self.diagnose(label, db, queries, chosen, mode, 1, ("jit", "async-cpu"),
                              c2.TYPED[2:])
        write_index(self.results)

    def phase_diag_c(self) -> None:
        """DG1 on LSQB short and temporal `medium`: per query interpreted (and eager on temporal)
        JIT and CPU kinds, wall for interpreted; native per-operator profiles and `perf record`."""
        sets = []
        temporal = self.temporal_runnable()
        if temporal is not None:
            sets.append(("temporal-medium", c2.dataset("temporal-medium"), temporal,
                         ("interpreted", "eager")))
        if not self.dry:
            sets.append(("lsqb-sf1", c2.dataset("lsqb-sf1"),
                         self.lsqb(scale_map.LSQB_SHORT, "short"), ("interpreted",)))
        for label, db, queries, modes in sets:
            names = query_names(queries)[:1] if self.dry else query_names(queries)
            self.native_diagnostics(label, db, queries, names, 1)
            for mode in modes:
                kinds = DIAG_KINDS if mode == "interpreted" else ("jit", "async-cpu")
                self.diagnose(label, db, queries, names, mode, 1, kinds)
        write_index(self.results)

    def phase_kernels(self) -> None:
        """Former 148: the Vector API kernels and SIMD blocks against their scalar loops (JMH,
        smoke preset, GC profiler), then the same with `perfasm` for the hot-region assembly."""
        out = self.results / "kernels"
        include = "KernelLoopBenchmark" if self.dry else KERNEL_JMH
        params = "shape=lt-filter;form=ALL;selectivity=50;nulls=0" if self.dry else ""
        self.gradle_jmh("kernels-smoke", include, params, out / "smoke", self.cpus(1),
                        timeout=1800 if self.dry else 3 * 3600)
        if self.dry or self.dropped("kernels:perfasm"):
            return
        absent = perfasm_absent(self.jdk)
        if absent:
            kit.write_json(out / "perfasm-absent.json", {"reason": absent})
            return
        self.gradle_jmh_profiled("kernels-perfasm", include, out / "perfasm", self.cpus(1),
                                 "perfasm:intelSyntax=true;top=5", timeout=2 * 3600)

    def phase_string_facts(self) -> None:
        """Formers 149, 150: per string column of each workload, the ASCII share of its values and
        its repetition (rows / distinct values), through native."""
        out = self.results / "string-facts"
        names = ["ldbc-sf0.1"] if self.dry else ["ldbc-sf1", "lsqb-sf1", "temporal-medium",
                                                 "types-medium"]
        for name in names:
            db = c2.dataset(name)
            if not db.is_file():
                continue
            self.step(f"string-facts-{name}",
                      [sys.executable, str(STRING_FACTS), "--db", str(db),
                       "--out", str(out / f"{name}.json")], 1800)

    # ---- diagnostic helpers ----

    def chosen(self, native: Path, java: Path, queries: Path, worst: int, best: int) -> list[str]:
        """The `worst` highest and `best` lowest Ladybug4j / native ratios; every query when no
        pair of cells exists."""
        nat, lb = base.medians(base.read(native)), base.medians(base.read(java))
        ratios = sorted((lb[q] / nat[q], q) for q in lb if q in nat and nat[q] > 0)
        if not ratios:
            names = query_names(queries)
            return names[:1] if self.dry else names
        picked = [q for _, q in ratios[-worst:]] + [q for _, q in ratios[:best]]
        return sorted(set(picked))

    def diagnose(self, label: str, db: Path, queries: Path, names: list[str], mode: str,
                 threads: int, kinds, windows: list[str] | None = None) -> None:
        """One profiled fork per query and kind under `diag/<label>/<mode>-t<threads>/<kind>/`;
        these forks are never timing cells."""
        if not db.is_file():
            self.log(f"diag {label}: no database {db}, skipped")
            return
        jfc = self.results / "diag" / "jit.jfc"
        jfc.parent.mkdir(parents=True, exist_ok=True)
        jfc.write_text(JIT_JFC)
        for kind in kinds:
            if kind.startswith("async") and not base.ASYNC_PROFILER.is_file():
                kit.write_json(self.results / "diag" / label / f"{kind}-absent.json",
                               {"reason": f"no {base.ASYNC_PROFILER}"})
                continue
            for name in names:
                directory = self.results / "diag" / label / f"{mode}-t{threads}" / kind / name
                directory.mkdir(parents=True, exist_ok=True)
                one = self.subset(f"diag-{label}-{name}", queries, [name])
                options = DRY if self.dry else [*QUICK[:2], *(windows or QUICK[2:])]
                step = f"diag-{label}-{mode}-t{threads}-{kind}-{name}"
                if kind.startswith("async") and not self.dry:
                    options = long_runs(options)
                    step += "-full-window"
                    # Only before a run: a resumed session skips finished steps, whose recordings
                    # are the ones to keep.
                    if not self.step_finished(step):
                        for stale in directory.glob(f"{kind}-*.jfr*"):
                            stale.unlink()
                self.bench(step, db, one, mode,
                           threads, [*options, *diagnostic_flags(kind, directory, jfc)],
                           directory / "result.json", timeout=900)
                self.finish_directory(directory)

    def finish_directory(self, directory: Path) -> None:
        recordings = directory / "jfr"
        if recordings.is_dir():
            self.summarize_recordings(recordings)
        for path in list(directory.glob("*.jfr")) + list(directory.glob("*.log")):
            if path.name.startswith("jit-") and path.suffix == ".jfr":
                with path.with_suffix(".views.txt").open("w") as text:
                    for view in ("compiler-statistics", "deoptimizations-by-reason",
                                 "deoptimizations-by-site", "longest-compilations",
                                 "compiler-phases"):
                        text.write(f"===== {view}\n")
                        text.flush()
                        subprocess.run([str(self.jdk / "bin/jfr"), "view", "--width", "200",
                                        view, str(path)], stdout=text,
                                       stderr=subprocess.STDOUT, timeout=300, check=False)
            if shutil.which("zstd"):
                subprocess.run(["zstd", "-q", "-T0", "--rm", "-f", str(path)], timeout=600,
                               check=False)

    def native_diagnostics(self, label: str, db: Path, queries: Path, names: list[str],
                           threads: int) -> None:
        self.native_profile(label, db, queries, names, threads)
        self.native_perf_record(label, db, queries, names, threads)

    def native_profile(self, label: str, db: Path, queries: Path, names: list[str],
                       threads: int) -> None:
        """Native's per-operator `PROFILE` text of each query (design D4)."""
        if not db.is_file():
            return
        subset = self.subset(f"native-profile-{label}", queries, names)
        out = self.results / "diag" / label / f"native-t{threads}" / "profile"
        self.step(f"diag-{label}-native-profile-t{threads}",
                  [sys.executable, str(NATIVE_PROFILE), "--db", str(db), "--queries", str(subset),
                   "--threads", str(threads), "--cpus", ",".join(map(str, self.cpus(threads))),
                   "--warmup", "1" if self.dry else "5", "--out", str(out)], 5400)

    def native_perf_record(self, label: str, db: Path, queries: Path, names: list[str],
                           threads: int) -> None:
        """`perf record` of the native runner per query, with its flat `perf report`."""
        perf = shutil.which("perf")
        out = self.results / "diag" / label / f"native-t{threads}" / "perf-record"
        if not perf:
            kit.write_json(out / "perf-absent.json", {"reason": "perf not installed"})
            return
        for name in names:
            one = self.subset(f"diag-{label}-{name}", queries, [name])
            data = out / f"{name}.perf.data"
            self.native_cell(f"diag-{label}-native-perf-{name}-full-window", db, one, threads,
                             DRY if self.dry else PROFILED, out / f"{name}.json",
                             wrap=[perf, "record", "-g", "-F", "999", "-o", str(data), "--"])
            if data.is_file():
                with data.with_suffix(".txt").open("w") as text:
                    # Flat self time by library and symbol; the call graphs stay in the data.
                    subprocess.run([perf, "report", "-i", str(data), "--stdio", "--no-children",
                                    "-g", "none", "--sort", "dso,sym", "--percent-limit", "0.2"],
                                   stdout=text,
                                   stderr=subprocess.DEVNULL, timeout=900, check=False)
                subprocess.run(["zstd", "-q", "--rm", "-f", str(data)], timeout=600,
                               check=False)

    def perf_stat(self, label: str, db: Path, queries: Path, threads: int) -> None:
        """Hardware counters over the whole query set, native and interpreted (design D4)."""
        perf = shutil.which("perf")
        out = self.results / "diag" / label / "perf-stat"
        if not perf:
            kit.write_json(out / "perf-absent.json", {"reason": "perf not installed"})
            return
        out.mkdir(parents=True, exist_ok=True)
        options = DRY if self.dry else QUICK
        for engine in ("native", "interpreted"):
            stat = out / f"{engine}-t{threads}.txt"
            wrap = [perf, "stat", "-e", base.PERF_EVENTS, "-x", ",", "-o", str(stat), "--"]
            if engine == "native":
                self.native_cell(f"diag-{label}-perf-stat-native-t{threads}", db, queries,
                                 threads, options, out / f"native-t{threads}.json", wrap=wrap)
            else:
                self.bench(f"diag-{label}-perf-stat-interpreted-t{threads}", db, queries,
                           "interpreted", threads, options,
                           out / f"interpreted-t{threads}.json", wrap=wrap)

    def gradle_jmh_profiled(self, name: str, include: str, out: Path, cpus: list[int],
                            profiler: str, timeout: float) -> None:
        gradle = ["./gradlew", "--no-daemon", "--console=plain", "jmh", "-Ppreset=smoke",
                  f"-Pinclude={include}", f"-Pprof={profiler}"]
        perf = kit.REPO / "build/perf"
        before = set(perf.glob("*-jmh")) if perf.is_dir() else set()
        self.step(name, gradle, timeout, cpus=cpus)
        for run in sorted(set(perf.glob("*-jmh")) - before):
            shutil.copytree(run, out / run.name, dirs_exist_ok=True)


def long_runs(options: list[str]) -> list[str]:
    """`options` with the run count raised so the measurement window, not the run count, ends
    a profiled fork."""
    return [value if previous != "--runs" else "20000"
            for previous, value in zip(["", *options], options)]


def diagnostic_flags(kind: str, directory: Path, jfc: Path) -> list[str]:
    """The runner options of one diagnostic kind (design D4)."""
    if kind == "jit":
        return ["--jfr", str(directory / "jfr"),
                "--jvm-arg", f"-XX:StartFlightRecording=name=jit,settings={jfc},"
                             f"filename={directory}/jit-%p.jfr",
                "--jvm-arg", "-XX:+UnlockDiagnosticVMOptions",
                "--jvm-arg", "-XX:+LogCompilation",
                "--jvm-arg", f"-XX:LogFile={directory}/compilation-%p.log"]
    agent = {"async-cpu": "event=cpu,interval=1ms,alloc=256k,lock=1ms",
             "async-wall": "event=wall,interval=5ms"}[kind]
    return ["--jvm-arg", f"-agentpath:{base.ASYNC_PROFILER}=start,{agent},jfr,"
                         f"file={directory}/{kind}-%p.jfr"]


def perfasm_absent(jdk: Path) -> str | None:
    if not shutil.which("perf"):
        return "perf not installed"
    if not any((jdk / "lib" / sub / "hsdis-amd64.so").is_file() for sub in ("server", ".")):
        return f"no hsdis-amd64.so in {jdk / 'lib'}"
    return None


def query_names(queries: Path) -> list[str]:
    return [entry["name"] for entry in json.loads(queries.read_text())["queries"]]


def write_index(results: Path) -> dict:
    """The diagnostic index: every file under `diag/` by label, engine and mode, workers, kind and
    query (design D4), plus the absent kinds with their reasons."""
    root = results / "diag"
    files, absent = [], []
    for path in sorted(root.rglob("*")) if root.is_dir() else []:
        if not path.is_file():
            continue
        relative = path.relative_to(root)
        if path.name.endswith("-absent.json"):
            absent.append({"path": str(relative), **(c2.read(path) or {})})
            continue
        parts = relative.parts
        entry = {"path": str(relative), "bytes": path.stat().st_size, "label": parts[0]}
        if len(parts) >= 4 and "-t" in parts[1]:
            engine, _, threads = parts[1].rpartition("-t")
            entry.update(engine=engine, threads=int(threads) if threads.isdigit() else None,
                         kind=parts[2])
            if engine != "native" and len(parts) >= 5:
                entry["query"] = parts[3]
            elif engine == "native":
                entry["query"] = path.name.split(".")[0]
        elif len(parts) >= 2:
            entry["kind"] = parts[1]
        files.append(entry)
    index = {"files": files, "absent": absent}
    kit.write_json(results / "diagnostics.json", index)
    return index


def profile_problems() -> list[str]:
    """The 124.10 checks applied to the change 135 profiles."""
    register()
    problems = [problem for problem in c2.profile_problems() if problem.startswith("checkpoint4-")
                and "has no handler" not in problem]
    problems += [f"{name}: phase {phase} has no handler" for name, profile in PROFILES.items()
                 for phase, _, _ in profile["phases"]
                 if not hasattr(Checkpoint4, "phase_" + phase.replace("-", "_"))]
    for name, profile in PROFILES.items():
        protected = sum(EXPECTED[name][phase] for phase, _, keep in profile["phases"] if keep)
        if protected > 12 * 60:
            problems.append(f"{name}: never-dropped phases expect {protected} minutes, over 12 h")
    return problems


# ---- the report (design D3) ----

MODES = ("interpreted", "eager", "adaptive")
TYPED_SHAPES = ("filter-10", "scan", "expr", "group", "extend")
# Workloads measured at more than one scale, per worker count: the scale label and the result
# directory relative to a session's results (design D3's constant-overhead fit).
SCALE_SERIES = {
    "ldbc": [("sf0.1", "gaps-a/sf0.1"), ("sf1", "gaps-a/sf1")],
    # Typed `small` runs every query at one worker (`all`) and the core at 4 and the widest.
    "typed": [("small", "typed/small/core"), ("small", "typed/small/all"),
              ("medium", "typed/medium/core"), ("large", "typed/large/core")],
    "temporal": [("medium", "lsqb-temporal/temporal-medium"),
                 ("large", "lsqb-temporal/temporal-large")],
}


def query_class(name: str) -> str:
    """The typed experiment's shape, the temporal query's family, or the query itself."""
    for shape in TYPED_SHAPES:
        if name.endswith("-" + shape):
            return shape
    if name[:1] in "ab" and name[1:3].isdigit():
        return "temporal-" + name[0] + ("-control" if name.endswith("_ctl") else "")
    return "ldbc" if name.startswith("q") and name[1:].isdigit() else "other"


def ratio_rows(roots: list[Path]) -> list[dict]:
    """Per query, Ladybug4j / native warm medians of every cell pair in one directory: a
    `native-t<N>.json` beside an `<mode>-t<N>.json` of the same session (design D2)."""
    rows = []
    for root in roots:
        for native in sorted(root.rglob("native-t*.json")):
            if "workers" in native.parts or "diag" in native.relative_to(root).parts:
                continue
            threads = native.stem.split("-t", 1)[1]
            nat = base.medians(base.read(native))
            for mode in MODES:
                java = native.with_name(f"{mode}-t{threads}.json")
                lb = base.medians(base.read(java))
                for name in sorted(set(nat) & set(lb)):
                    if nat[name] > 0:
                        rows.append({"session": root.name,
                                     "cell": str(native.parent.relative_to(root)),
                                     "threads": int(threads), "mode": mode, "query": name,
                                     "class": query_class(name), "nativeMs": nat[name] / 1e6,
                                     "ladybug4jMs": lb[name] / 1e6,
                                     "ratio": lb[name] / nat[name]})
    return rows


def summarize(values: list[float]) -> dict:
    ordered = sorted(values)
    return {"queries": len(ordered), "median": ordered[len(ordered) // 2] if ordered else None,
            "geomean": base.geomean(ordered) if ordered else None,
            "min": ordered[0] if ordered else None, "max": ordered[-1] if ordered else None}


def scale_fits(roots: list[Path], rows: list[dict]) -> list[dict]:
    """Per workload, worker count, mode and query measured at two or more scales: the least-squares
    fit of t_ladybug4j = a + b * t_native, so a constant overhead (a, ms) is told apart from a
    per-row factor (b); `grows` when the ratio at the largest scale exceeds the smallest by 20 %."""
    by_cell = {}
    for row in rows:
        by_cell[(row["cell"], row["threads"], row["mode"], row["query"])] = row
    fits = []
    for workload, series in SCALE_SERIES.items():
        keys = {(threads, mode, query) for cell, threads, mode, query in by_cell
                if cell in {path for _, path in series}}
        for threads, mode, query in sorted(keys):
            points = []
            for scale, path in series:
                row = by_cell.get((path, threads, mode, query))
                if row is not None and scale not in [known for known, _ in points]:
                    points.append((scale, row))
            if len(points) < 2:
                continue
            xs = [row["nativeMs"] for _, row in points]
            ys = [row["ladybug4jMs"] for _, row in points]
            mean_x, mean_y = sum(xs) / len(xs), sum(ys) / len(ys)
            spread = sum((x - mean_x) ** 2 for x in xs)
            slope = sum((x - mean_x) * (y - mean_y) for x, y in zip(xs, ys)) / spread \
                if spread > 0 else None
            offset = mean_y - slope * mean_x if slope is not None else None
            first, last = points[0][1]["ratio"], points[-1][1]["ratio"]
            fits.append({"workload": workload, "threads": threads, "mode": mode, "query": query,
                         "class": query_class(query), "scales": [scale for scale, _ in points],
                         "ratios": [row["ratio"] for _, row in points],
                         "offsetMs": offset, "slope": slope, "grows": last > 1.2 * first})
    return fits


def thesis(roots: list[Path]) -> dict:
    rows = ratio_rows(roots)
    classes = {}
    for row in rows:
        classes.setdefault(row["cell"], set()).add(row["class"])
    groups = {}
    for row in rows:
        groups.setdefault((row["cell"], row["threads"], row["mode"]), []).append(row)
        if len(classes[row["cell"]]) > 1:
            groups.setdefault((row["cell"] + " / " + row["class"], row["threads"], row["mode"]),
                              []).append(row)
    tables = []
    for (cell, threads, mode), members in sorted(groups.items()):
        ordered = sorted(members, key=lambda row: row["ratio"])
        tables.append({"cell": cell, "threads": threads, "mode": mode,
                       **summarize([row["ratio"] for row in members]),
                       "worst": [(row["query"], row["ratio"]) for row in ordered[-5:][::-1]],
                       "best": [(row["query"], row["ratio"]) for row in ordered[:3]]})
    return {"rows": rows, "tables": tables, "fits": scale_fits(roots, rows)}


def thesis_markdown(result: dict) -> str:
    def number(value, digits=2):
        return f"{value:.{digits}f}" if isinstance(value, (int, float)) else "-"

    lines = ["# Fourth checkpoint: Ladybug4j against native (change 135)", "",
             "Ratio = Ladybug4j warm median / native warm median, same session and host.", "",
             "| Cell | Workers | Mode | Queries | Median | Geomean | Min | Max | Worst | Best |",
             "|---|---:|---|---:|---:|---:|---:|---:|---|---|"]
    for table in result["tables"]:
        lines.append(f"| {table['cell']} | {table['threads']} | {table['mode']} | "
                     f"{table['queries']} | {number(table['median'])} | "
                     f"{number(table['geomean'])} | {number(table['min'])} | "
                     f"{number(table['max'])} | "
                     f"{', '.join(f'{q} {number(r)}' for q, r in table['worst'])} | "
                     f"{', '.join(f'{q} {number(r)}' for q, r in table['best'])} |")
    lines += ["", "## Constant overhead or growth (t_ladybug4j = a + b * t_native across scales)",
              "", "| Workload | Workers | Mode | Class | Queries | Median a ms | Median b | "
                  "Growing |", "|---|---:|---|---|---:|---:|---:|---:|"]
    groups = {}
    for fit in result["fits"]:
        groups.setdefault((fit["workload"], fit["threads"], fit["mode"], fit["class"]),
                          []).append(fit)
    for (workload, threads, mode, klass), fits in sorted(groups.items()):
        offsets = sorted(fit["offsetMs"] for fit in fits if fit["offsetMs"] is not None)
        slopes = sorted(fit["slope"] for fit in fits if fit["slope"] is not None)
        lines.append(f"| {workload} | {threads} | {mode} | {klass} | {len(fits)} | "
                     f"{number(offsets[len(offsets) // 2] if offsets else None, 3)} | "
                     f"{number(slopes[len(slopes) // 2] if slopes else None)} | "
                     f"{sum(fit['grows'] for fit in fits)} |")
    growing = [fit for fit in result["fits"] if fit["grows"]]
    lines += ["", "## Queries whose ratio grows with scale", "",
              "| Workload | Workers | Mode | Query | Scales | Ratios | a ms | b |",
              "|---|---:|---|---|---|---|---:|---:|"]
    for fit in sorted(growing, key=lambda fit: -fit["ratios"][-1])[:80]:
        lines.append(f"| {fit['workload']} | {fit['threads']} | {fit['mode']} | {fit['query']} | "
                     f"{' / '.join(fit['scales'])} | "
                     f"{' / '.join(number(r) for r in fit['ratios'])} | "
                     f"{number(fit['offsetMs'], 3)} | {number(fit['slope'])} |")
    return "\n".join(lines) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description="change 135 fourth checkpoint session")
    parser.add_argument("command", nargs="?", default="run",
                        choices=["run", "index", "restore-idle", "check", "report"])
    parser.add_argument("--profile", choices=sorted(PROFILES))
    parser.add_argument("--results", type=Path, nargs="+")
    parser.add_argument("--jdk", type=Path, default=kit.DEFAULT_JDK)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--only", help="comma-separated phase names to run (testing only)")
    parser.add_argument("--end-by", help="UTC time the session must end by, such as "
                                         "2026-11-17T14:00:00Z; caps every phase")
    args = parser.parse_args()
    if args.command == "check":
        problems = profile_problems()
        print("\n".join(problems) or "profiles consistent")
        return 1 if problems else 0
    if args.command == "report":
        result = thesis(args.results)
        kit.write_json(args.results[0] / "thesis.json", result)
        (args.results[0] / "thesis.md").write_text(thesis_markdown(result))
        print(f"report written to {args.results[0] / 'thesis.md'}")
        return 0
    if args.command == "index":
        index = write_index(args.results[0])
        print(f"{len(index['files'])} files, {len(index['absent'])} absent kinds")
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
    return Checkpoint4(args.results[0], args.jdk, args.dry_run, args.profile, only,
                       end_by).run()


if __name__ == "__main__":
    sys.exit(main())
