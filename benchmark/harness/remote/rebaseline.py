#!/usr/bin/env python3
"""The change 135.10 native re-baseline: profiles `rebaseline-a` (LDBC SF0.1, fork states, string
kernels), `rebaseline-b` (LDBC SF1, fan-out ladder) and `rebaseline-c` (typed `medium` subset,
profiles of the grouping, aggregation, distinct and top-k queries, temporal `medium`), and
`rebaseline-d` (those operator queries on typed `large`, change 135.13), built on the change 135
kit (checkpoint4.py).

    rebaseline.py --profile rebaseline-a --results ~/session-135-10-rebaseline-a --end-by ...
    rebaseline.py check
    rebaseline.py report --results <a> <b> <c> [--previous <135 a> <135 b> <135 c>]

Every timing cell pairs native with Ladybug4j `interpreted`, interleaved on one host, with the
steady-state windows (`MEASURE`, design D1); profiled forks are never timing cells (design D3).
"""

from __future__ import annotations

import argparse
import sys
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import checkpoint as base  # noqa: E402
import checkpoint2 as c2  # noqa: E402
import checkpoint4 as c4  # noqa: E402
import session as kit  # noqa: E402

# Design D1: columns and shapes of the typed `medium` subset, plus every extend query.
TYPED_COLUMNS = ("i32", "i64", "u8", "d", "dec18", "dt", "ts", "ss", "sl")
TYPED_SHAPES = ("scan", "filter-10", "expr", "topk", "agg", "group", "distinct")
# Design D3: the shapes whose loops change 136 would generate.
PROFILED_SHAPES = ("group", "agg", "distinct", "topk")
# Design D4: the whole-fork states of change 135.6.2, and the string kernels' policy shapes.
FORK_STATES = (("q10", "interpreted"), ("q12", "adaptive"))
FORK_STATE_FORKS = 16
STRING_KERNELS = "StringKernelBenchmark"
# Change 135.12: the policy grid of `StringKernelBenchmark` (every selection form and null share),
# split across the three hosts by shape. The comparison is vector against scalar within one host.
STRING_GRID_SHAPES = {
    "rebaseline-a": ["EQUALS:8", "EQUALS:15", "EQUALS:16", "EQUALS:20", "EQUALS:32", "EQUALS:40",
                     "EQUALS:63", "EQUALS:64", "EQUALS:100", "EQUALS:128"],
    "rebaseline-b": ["CONTAINS:8:3", "CONTAINS:15:3", "CONTAINS:15:8", "CONTAINS:16:3",
                     "CONTAINS:32:3", "CONTAINS:32:12", "CONTAINS:63:3"],
    "rebaseline-c": ["CONTAINS:32:20", "CONTAINS:63:20", "CONTAINS:64:3", "CONTAINS:128:3",
                     "CONTAINS:128:12", "CONTAINS:64:20", "CONTAINS:128:20", "CONTAINS:128:40"],
}
# The steady-state windows the perf-harness requirement "Checkpoint timing cells use the
# steady-state windows" asks of every timing cell.
STEADY_WARMUP_MIN_NANOS = kit.harness_config.nanos("checkpoint.steady.warmupMinMillis")
STEADY_RUNS = kit.harness_config.get("checkpoint.steady.runs")
STEADY_MEASURE_MIN_NANOS = kit.harness_config.nanos("checkpoint.steady.measureMinMillis")
# A profiled fork warms up as a timing cell does, then samples up to 15 s of measured runs.
PROFILED_WINDOWS = [
    "--warmup-min", kit.harness_config.time_text("checkpoint.steady.warmupMinMillis"),
    "--warmup-max", "60s", "--runs", "20000",
    "--measure-min", kit.harness_config.time_text("checkpoint.steady.measureMinMillis"),
    "--measure-max", "15s", "--fork-timeout", "600s"]

# Change 135.18: the cells its first gate flagged (grouped SUM, extend predicates) and controls.
RECHECK_QUERIES = ("i32-group", "i64-group", "u8-group", "d-group", "ew-extend", "ex-extend",
                   "es-extend", "i64-agg", "i64-filter-10", "d-expr")

PROFILES = {
    "rebaseline-a": {
        "phases": [("build", 40, True), ("datasets", 30, True), ("calibration-1", 25, True),
                   ("ldbc-sf01", 240, True), ("fork-states", 75, False),
                   ("string-kernels", 75, False), ("calibration-closing", 15, True)],
        "tags": [], "drops": [("string-kernels", 15), ("fork-states", 30)], "trees": {},
    },
    "rebaseline-b": {
        "phases": [("build", 40, True), ("datasets", 120, True), ("calibration-1", 25, True),
                   ("ldbc-sf1", 270, True), ("fanout-r", 90, False),
                   ("string-kernels", 75, False), ("calibration-closing", 15, True)],
        "tags": [], "drops": [("string-kernels", 15), ("fanout-r", 35)], "trees": {},
    },
    "rebaseline-c": {
        "phases": [("build", 40, True), ("datasets", 60, True), ("calibration-1", 25, True),
                   ("typed-r", 200, True), ("profiles-r", 90, False), ("temporal-r", 120, False),
                   ("string-kernels", 75, False), ("calibration-closing", 15, True)],
        "tags": [], "drops": [("string-kernels", 15), ("temporal-r", 50), ("profiles-r", 45)],
        "trees": {},
    },
    # Change 135.18: the typed `medium` subset in the interpreted and eager modes against native,
    # one session per tree.
    "rebaseline-e": {
        "phases": [("build", 40, True), ("datasets", 60, True), ("calibration-1", 25, True),
                   ("typed-modes-r", 200, True), ("calibration-closing", 15, True)],
        "tags": [], "drops": [], "trees": {},
    },
    # Change 135.18: the queries its first gate flagged plus controls, interpreted and eager.
    "rebaseline-f": {
        "phases": [("build", 40, True), ("datasets", 60, True), ("calibration-1", 25, True),
                   ("typed-recheck-r", 150, True), ("calibration-closing", 15, True)],
        "tags": [], "drops": [], "trees": {},
    },
    # Change 135.13: the blocking operators on typed `large`, run as a second session on a host.
    "rebaseline-d": {
        "phases": [("build", 40, True), ("datasets", 60, True), ("calibration-1", 25, True),
                   ("typed-large-r", 120, True), ("calibration-closing", 15, True)],
        "tags": [], "drops": [], "trees": {},
    },
}
EXPECTED = {
    "rebaseline-a": {"build": 5, "datasets": 1, "calibration-1": 3, "ldbc-sf01": 120,
                     "fork-states": 30, "string-kernels": 45, "calibration-closing": 3},
    "rebaseline-b": {"build": 5, "datasets": 1, "calibration-1": 3, "ldbc-sf1": 150,
                     "fanout-r": 35, "string-kernels": 30, "calibration-closing": 3},
    "rebaseline-c": {"build": 5, "datasets": 1, "calibration-1": 3, "typed-r": 90,
                     "profiles-r": 45, "temporal-r": 50, "string-kernels": 35,
                     "calibration-closing": 3},
    "rebaseline-d": {"build": 5, "datasets": 1, "calibration-1": 3, "typed-large-r": 60,
                     "calibration-closing": 3},
    "rebaseline-e": {"build": 5, "datasets": 1, "calibration-1": 3, "typed-modes-r": 135,
                     "calibration-closing": 3},
    "rebaseline-f": {"build": 5, "datasets": 1, "calibration-1": 3, "typed-recheck-r": 100,
                     "calibration-closing": 3},
}
FAMILIES = {"ldbc-sf01": ["TH1"], "ldbc-sf1": ["TH1"], "fork-states": ["FC1"],
            "string-kernels": ["CG3"], "fanout-r": ["PR5", "TH1"], "typed-r": ["TH1", "TH2"],
            "profiles-r": ["DG1"], "temporal-r": ["TH1", "TH2"], "typed-large-r": ["TH1"],
            "typed-modes-r": ["TH1", "TH2"], "typed-recheck-r": ["TH1", "TH2"]}
PHASE_DATASETS = {"ldbc-sf01": ["ldbc-sf0.1"], "fork-states": ["ldbc-sf0.1"],
                  "string-kernels": [], "ldbc-sf1": ["ldbc-sf1"], "fanout-r": ["fanout"],
                  "typed-r": ["types-medium"], "profiles-r": ["types-medium"],
                  "temporal-r": ["temporal-medium"], "typed-large-r": ["types-large"],
                  "typed-modes-r": ["types-medium"], "typed-recheck-r": ["types-medium"]}


def register() -> None:
    """Makes the change 135.10 profiles known to the earlier kits' tables."""
    c4.register()
    for name in PROFILES:
        c2.PROFILES.setdefault(name, PROFILES[name])
        c2.EXPECTED.setdefault(name, EXPECTED[name])
    for phase, families in FAMILIES.items():
        c2.FAMILIES.setdefault(phase, families)
    for phase, names in PHASE_DATASETS.items():
        c2.PHASE_DATASETS.setdefault(phase, names)


def typed_subset(names: list[str]) -> list[str]:
    """The design D1 subset of the typed `medium` query names, in file order."""
    chosen = []
    for name in names:
        column, _, shape = name.partition("-")
        if (column in TYPED_COLUMNS and shape in TYPED_SHAPES) or shape == "extend":
            chosen.append(name)
    return chosen


class Rebaseline(c4.Checkpoint4):
    def __init__(self, results: Path, jdk: Path, dry_run: bool, profile: str,
                 only: set[str] | None = None, end_by: float | None = None):
        register()
        super().__init__(results, jdk, dry_run, profile, only, end_by)

    def engines(self, label: str, db: Path, queries: Path, threads: int, options: list[str],
                out: Path, modes: tuple[str, ...], native: bool, order: int,
                extra: list[str] | None = None) -> None:
        """As the 124.10 kit, but each cell's step bound is its longest possible time
        (`longest_seconds`) rather than one hour: a 60-fork cell under `MEASURE` takes about an
        hour."""
        longest = base.longest_seconds(queries, 1, options) or 0
        timeout = max(3600.0, longest + 600)
        cells = []
        if native:
            cells.append(lambda: self.native_cell(f"{label}-native-t{threads}", db, queries,
                                                  threads, options,
                                                  out / f"native-t{threads}.json",
                                                  timeout=timeout))
        for mode in modes:
            cells.append(lambda mode=mode: self.bench(
                f"{label}-{mode}-t{threads}", db, queries, mode, threads,
                [*options, *(extra or [])], out / f"{mode}-t{threads}.json", timeout=timeout))
        self.interleaved(cells, order)

    def steady(self, forks: int) -> list[str]:
        return self.cell_options(["--forks", str(forks), *c2.MEASURE])

    def typed_queries(self) -> Path:
        scale = "tiny" if self.dry else "medium"
        source = c2.TYPES_QUERIES / f"types-{scale}.queries.json"
        names = typed_subset(c4.query_names(source))
        return self.subset(f"typed-{scale}-rebaseline", source, names[:2] if self.dry else names)

    def typed_db(self) -> Path:
        return c2.dataset("types-tiny" if self.dry else "types-medium")

    # ---- timing phases (design D1) ----

    def ldbc(self, scale: str) -> None:
        out = self.results / "ldbc" / scale
        db = c2.dataset(f"ldbc-{scale}")
        queries = c2.LDBC_QUERIES
        if self.dry:
            queries = self.subset("dry-ldbc", queries, c4.query_names(queries)[:1])
        plan = [(1, 2)] if self.dry else [(1, 2), (4, 1)]
        for order, (threads, forks) in enumerate(plan):
            self.engines(f"ldbc-{scale}", db, queries, threads, self.steady(forks), out,
                         ("interpreted",), True, order)

    def phase_ldbc_sf01(self) -> None:
        """TH1: LDBC SF0.1, native and interpreted, one worker (two forks) and four (one)."""
        self.ldbc("sf0.1")

    def phase_ldbc_sf1(self) -> None:
        """TH1: LDBC SF1, native and interpreted, one worker (two forks) and four (one)."""
        self.ldbc("sf0.1" if self.dry else "sf1")

    def phase_fanout_r(self) -> None:
        """PR5: the fan-out ladder, native and interpreted, one worker."""
        queries = c2.FANOUT_QUERIES
        if self.dry:
            queries = self.subset("dry-fanout", queries, c4.query_names(queries)[:1])
        self.engines("fanout", c2.dataset("fanout"), queries, 1, self.steady(1),
                     self.results / "fanout", ("interpreted",), True, 0)

    def phase_typed_r(self) -> None:
        """TH1, TH2: the typed `medium` subset, native and interpreted, one worker."""
        self.engines("typed-medium", self.typed_db(), self.typed_queries(), 1, self.steady(1),
                     self.results / "typed" / "medium" / "rebaseline", ("interpreted",), True, 0)

    def phase_typed_modes_r(self) -> None:
        """TH1, TH2 (change 135.18): the typed `medium` subset, native, interpreted and eager, one
        worker."""
        self.engines("typed-medium", self.typed_db(), self.typed_queries(), 1, self.steady(1),
                     self.results / "typed" / "medium" / "modes", ("interpreted", "eager"), True,
                     0)

    def phase_typed_recheck_r(self) -> None:
        """TH1, TH2 (change 135.18): the typed `medium` queries its first gate flagged and
        controls, native, interpreted and eager, one worker."""
        scale = "tiny" if self.dry else "medium"
        source = c2.TYPES_QUERIES / f"types-{scale}.queries.json"
        names = [name for name in c4.query_names(source) if name in RECHECK_QUERIES]
        queries = self.subset(f"typed-{scale}-recheck", source, names[:2] if self.dry else names)
        self.engines("typed-medium", self.typed_db(), queries, 1, self.steady(1),
                     self.results / "typed" / "medium" / "recheck", ("interpreted", "eager"),
                     True, 0)

    def phase_typed_large_r(self) -> None:
        """TH1 (change 135.13): the grouping, aggregation, distinct and top-k queries of the typed
        subset on `large`, native and interpreted, one worker. The `large` workload has no top-k,
        aggregation or distinct query, and these query texts do not depend on the scale, so they
        come from the `medium` workload."""
        scale = "tiny" if self.dry else "large"
        source = c2.TYPES_QUERIES / f"types-{'tiny' if self.dry else 'medium'}.queries.json"
        names = [name for name in typed_subset(c4.query_names(source))
                 if name.partition("-")[2] in PROFILED_SHAPES]
        queries = self.subset(f"typed-{scale}-operators", source, names[:2] if self.dry else names)
        self.engines("typed-large", c2.dataset(f"types-{scale}"), queries, 1, self.steady(1),
                     self.results / "typed" / "large" / "operators", ("interpreted",), True, 0)

    def phase_temporal_r(self) -> None:
        """TH1, TH2: the temporal `medium` queries Ladybug4j runs, native and interpreted, one
        worker."""
        temporal = self.temporal_runnable()
        if temporal is None:
            self.log("temporal-r: no runnable temporal queries, skipped")
            return
        self.engines("temporal-medium", c2.dataset("temporal-medium"), temporal, 1,
                     self.steady(1), self.results / "temporal" / "medium", ("interpreted",),
                     True, 0)

    # ---- profiles and open items (design D3, D4) ----

    def phase_profiles_r(self) -> None:
        """DG1: async-profiler CPU recordings of the grouping, aggregation, distinct and top-k
        queries of the typed subset, interpreted, one worker, and native's per-operator profile
        of the same queries."""
        queries = self.typed_queries()
        names = [name for name in c4.query_names(queries)
                 if name.partition("-")[2] in PROFILED_SHAPES]
        if self.dry:
            names = names[:1] or c4.query_names(queries)[:1]
        db = self.typed_db()
        self.native_profile("types-medium", db, queries, names, 1)
        self.diagnose("types-medium", db, queries, names, "interpreted", 1, ("async-cpu",),
                      PROFILED_WINDOWS)
        c4.write_index(self.results)

    def phase_fork_states(self) -> None:
        """FC1: 16 plain forks each of q10 (interpreted) and q12 (adaptive), LDBC SF0.1, one
        worker, no counters or recordings (change 135.6.2's frequencies)."""
        out = self.results / "fork-states"
        forks = 2 if self.dry else FORK_STATE_FORKS
        for name, mode in FORK_STATES[:1] if self.dry else FORK_STATES:
            one = self.subset(f"fork-state-{name}", c2.LDBC_QUERIES, [name])
            self.bench(f"fork-states-{name}-{mode}", c2.dataset("ldbc-sf0.1"), one, mode, 1,
                       self.cell_options(["--forks", str(forks), *c2.MEASURE]),
                       out / f"{name}-{mode}-t1.json", timeout=forks * 300)

    def phase_string_kernels(self) -> None:
        """CG3: the string kernels against their scalar loops (JMH, grid preset, GC profiler) for
        this profile's share of `StringKernelPolicy`'s shapes (change 135.12)."""
        shapes = STRING_GRID_SHAPES[self.profile_name]
        params = ("shape=CONTAINS:8:3;form=ALL;nullPercent=0" if self.dry
                  else "shape=" + ",".join(shapes))
        self.gradle_jmh("string-kernels-grid", STRING_KERNELS, params,
                        self.results / "string-kernels", self.cpus(1),
                        timeout=1800 if self.dry else 5400, preset="grid")


# ---- report (design D2) ----


def short_windows(document: dict | None) -> bool:
    """Whether a result document was measured with windows shorter than the steady-state ones."""
    settings = (document or {}).get("settings") or {}
    return (settings.get("warmupMinNanos", 0) < STEADY_WARMUP_MIN_NANOS
            or settings.get("runs", 0) < STEADY_RUNS
            or settings.get("measureMinNanos", 0) < STEADY_MEASURE_MIN_NANOS)


def flagged_cells(roots: list[Path]) -> list[str]:
    """Every timing cell under `roots` whose windows are shorter than the steady-state ones."""
    flagged = []
    for root in roots:
        for path in sorted(root.rglob("*-t*.json")):
            relative = path.relative_to(root)
            if "diag" in relative.parts or "queries" in relative.parts:
                continue
            document = base.read(path)
            if document and document.get("schema", "").startswith("ladybug4j.benchmark-result") \
                    and short_windows(document):
                flagged.append(f"{root.name}/{relative}")
    return flagged


def shape_of(name: str) -> str:
    column, _, shape = name.partition("-")
    return shape if column in TYPED_COLUMNS or shape == "extend" else c4.query_class(name)


# The warm timing directories of this kit and of change 135's session, by dataset; any other
# directory (cold starts, memory budgets, profiles) is not compared.
WARM_CELLS = {"ldbc/sf0.1": "ldbc-sf0.1", "gaps-a/sf0.1": "ldbc-sf0.1",
              "ldbc/sf1": "ldbc-sf1", "gaps-a/sf1": "ldbc-sf1",
              "typed/medium/rebaseline": "typed-medium", "typed/medium/core": "typed-medium",
              "typed/medium/all": "typed-medium", "fanout": "fanout",
              "temporal/medium": "temporal-medium",
              "lsqb-temporal/temporal-medium": "temporal-medium"}


def dataset_key(cell: str) -> str | None:
    """The dataset of a warm timing directory, shared by this kit's and change 135's layouts;
    None for any other directory."""
    return WARM_CELLS.get(cell)


def comparison(current: list[dict], previous: list[dict]) -> list[dict]:
    """Per query and worker count, this session's ratio beside the previous session's (context:
    the previous windows differ, perf-harness "Checkpoint timing cells use the steady-state
    windows")."""
    earlier = {}
    for row in previous:
        if row["mode"] == "interpreted" and dataset_key(row["cell"]):
            earlier.setdefault((dataset_key(row["cell"]), row["query"], row["threads"]),
                               row["ratio"])
    rows = []
    for row in current:
        if row["mode"] != "interpreted":
            continue
        before = earlier.get((dataset_key(row["cell"]), row["query"], row["threads"]))
        rows.append({**row, "previousRatio": before,
                     "change": row["ratio"] / before if before else None})
    return rows


def report_markdown(result: dict) -> str:
    def number(value, digits=2):
        return f"{value:.{digits}f}" if isinstance(value, (int, float)) else "-"

    lines = ["# Native re-baseline (change 135.10)", "",
             "Ratio = Ladybug4j interpreted warm median / native warm median, same session and "
             "host. Previous = change 135's session (context: its typed and fan-out windows were "
             "shorter).", "",
             "| Cell | Workers | Shape | Queries | Geomean | Median | Previous geomean | "
             "Worst |", "|---|---:|---|---:|---:|---:|---:|---|"]
    for key, members in sorted(result["groups"].items()):
        cell, threads, shape = key.split("|")
        ratios = [row["ratio"] for row in members]
        before = [row["previousRatio"] for row in members if row["previousRatio"]]
        worst = sorted(members, key=lambda row: -row["ratio"])[:4]
        summary = c4.summarize(ratios)
        lines.append(f"| {cell} | {threads} | {shape} | {len(members)} | "
                     f"{number(summary['geomean'])} | {number(summary['median'])} | "
                     f"{number(base.geomean(before)) if before else '-'} | "
                     f"{', '.join(f'{row['query']} {number(row['ratio'])}' for row in worst)} |")
    lines += ["", "## Cells with windows shorter than the steady-state ones", ""]
    lines += [f"- {cell}" for cell in result["flagged"]] or ["- none"]
    return "\n".join(lines) + "\n"


def report(roots: list[Path], previous: list[Path]) -> dict:
    rows = comparison(c4.ratio_rows(roots), c4.ratio_rows(previous) if previous else [])
    groups = {}
    for row in rows:
        groups.setdefault(f"{row['cell']}|{row['threads']}|all", []).append(row)
        shape = shape_of(row["query"])
        if shape not in ("ldbc", "other"):
            groups.setdefault(f"{row['cell']}|{row['threads']}|{shape}", []).append(row)
    return {"rows": rows, "groups": groups, "flagged": flagged_cells(roots),
            "previousFlagged": flagged_cells(previous) if previous else []}


def profile_problems() -> list[str]:
    """The 124.10 checks applied to the change 135.10 profiles."""
    register()
    problems = [problem for problem in c2.profile_problems() if problem.startswith("rebaseline-")
                and "has no handler" not in problem]
    problems += [f"{name}: phase {phase} has no handler" for name, profile in PROFILES.items()
                 for phase, _, _ in profile["phases"]
                 if not hasattr(Rebaseline, "phase_" + phase.replace("-", "_"))]
    for name, profile in PROFILES.items():
        expected = sum(EXPECTED[name].values())
        if expected > 4 * 60:
            problems.append(f"{name}: phases expect {expected} minutes, over 4 h")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description="change 135.10 native re-baseline session")
    parser.add_argument("command", nargs="?", default="run",
                        choices=["run", "check", "report", "restore-idle"])
    parser.add_argument("--profile", choices=sorted(PROFILES))
    parser.add_argument("--results", type=Path, nargs="+")
    parser.add_argument("--previous", type=Path, nargs="*", default=[])
    parser.add_argument("--jdk", type=Path, default=kit.DEFAULT_JDK)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--only", help="comma-separated phase names to run (testing only)")
    parser.add_argument("--end-by", help="UTC time the session must end by, such as "
                                         "2026-11-20T02:00:00Z; caps every phase")
    args = parser.parse_args()
    if args.command == "check":
        problems = profile_problems()
        print("\n".join(problems) or "profiles consistent")
        return 1 if problems else 0
    if args.command == "report":
        result = report(args.results, args.previous)
        kit.write_json(args.results[0] / "rebaseline.json", result)
        (args.results[0] / "rebaseline.md").write_text(report_markdown(result))
        print(f"report written to {args.results[0] / 'rebaseline.md'}")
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
    return Rebaseline(args.results[0], args.jdk, args.dry_run, args.profile, only, end_by).run()


if __name__ == "__main__":
    sys.exit(main())
