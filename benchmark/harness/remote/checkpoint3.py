#!/usr/bin/env python3
"""The change 124.15 third performance checkpoint: profiles `checkpoint3-a` and `checkpoint3-b` on
two instances, built on the change 124.10 kit (checkpoint2.py), and the report with the comparison
against a previous session (`report --previous`) and the fork spread of cells with two forks.

    checkpoint3.py --profile checkpoint3-a --results ~/session-124-15-checkpoint3-a [--end-by ...]
    checkpoint3.py report --out <results> [--previous <124.10 results of the same profile>]

The profiles keep the 124.10 phase handlers and replace four of them (design D2, D3): the tree
ladder over the trees after 124.10-124.12 and HEAD (`trees3`), coverage without temporal `medium`
native (`coverage-b3`), the typed experiment with a second one-worker interpreted fork at `small`
and `medium` (`typed3`), and codegen with the adaptive thresholds first (`codegen3`). The session
is bounded by `--end-by`, so the drop planner removes the droppable cells that no longer fit.
"""

from __future__ import annotations

import argparse
import json
import math
import sys
import tempfile
import time
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import checkpoint as base  # noqa: E402
import checkpoint2 as c2  # noqa: E402
import session as kit  # noqa: E402

# The trees after the archived changes 124.10 (committed), 124.11 and 124.12 (working-tree
# tarballs packed on instance A); HEAD carries 124.13 and 124.14, which changed no engine code
# after 124.13 (design D2).
TREES3 = {"t1210": "277451e", "t1211": "t1211", "t1212": "t1212"}
TREE_ORDER3 = ["t1210", "t1211", "t1212", "head"]
# The noise rule of the stability verdict, applied to the native shared cell across sessions.
CROSS_SESSION_NOISE = kit.harness_config.get("session.noise.medianDrift")
# The fork spread (slowest over fastest fork median) above which the report flags a query.
MAX_FORK_SPREAD = kit.harness_config.get("checkpoint.forkSpread.flagAbove")

PROFILES = {
    "checkpoint3-a": {
        "phases": [("build", 50, True), ("datasets", 30, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("gaps-a", 180, True), ("trees3", 140, False),
                   ("memory", 150, False), ("calibration-2", 25, True), ("execution", 160, False),
                   ("idle", 60, False), ("jvm", 90, False), ("cold-warm", 60, False),
                   ("recordings-a", 100, False), ("jmh-a", 100, False), ("repeat-a", 20, True),
                   ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("jvm:shenandoah", 12), ("jmh-a:t4", 38), ("memory:chunks", 15),
                  ("execution:sf1", 25), ("jmh-a", 38), ("recordings-a", 26), ("idle", 8)],
        "trees": TREES3,
    },
    "checkpoint3-b": {
        "phases": [("build", 40, True), ("datasets", 240, True), ("calibration-1", 25, True),
                   ("shared-cell-1", 15, True), ("coverage-b3", 70, True), ("typed3", 340, True),
                   ("fanout", 45, False), ("calibration-2", 25, True), ("codegen3", 150, False),
                   ("lsqb-temporal", 330, False), ("idle-b", 75, False),
                   ("memory-large", 50, False), ("micro-jmh", 130, False),
                   ("typed-large-repeat", 40, False), ("recordings-b", 60, False),
                   ("repeat-b", 20, True), ("calibration-closing", 15, True)],
        "tags": [],
        "drops": [("recordings-b", 41), ("typed-large-repeat", 30), ("micro-jmh", 76),
                  ("lsqb-temporal:t7", 100), ("fanout:t4", 12), ("codegen3:adaptive", 80),
                  ("memory-large", 40)],
        "trees": {},
    },
}
# Change 125: from the 124.15 phase and step times. A's datasets phase builds only what A reads
# (all present then); B's codegen3 runs its typed cells at the typed windows (about 18 minutes
# each) and its SF1 cells at the LDBC windows (about 8); lsqb-temporal is a lower bound (temporal
# `medium` took 77 minutes at 1 worker, temporal `large` hit the 60-minute step timeout);
# memory-large, micro-jmh, typed-large-repeat and recordings-b were dropped in 124.15 and keep
# their 124.10 times. B no longer fits one 15-hour session; change 135 splits it over two
# instances (maintainer decision 2026-11-15).
EXPECTED = {
    "checkpoint3-a": {"build": 5, "datasets": 1, "calibration-1": 3, "shared-cell-1": 4,
                      "gaps-a": 135, "trees3": 85, "memory": 80, "calibration-2": 3,
                      "execution": 90, "idle": 8, "jvm": 30, "cold-warm": 35,
                      "recordings-a": 30, "jmh-a": 76, "repeat-a": 10, "calibration-closing": 3},
    "checkpoint3-b": {"build": 5, "datasets": 1, "calibration-1": 3, "shared-cell-1": 4,
                      "coverage-b3": 45, "typed3": 310, "fanout": 25, "calibration-2": 3,
                      "codegen3": 135, "lsqb-temporal": 300, "idle-b": 65, "memory-large": 40,
                      "micro-jmh": 76, "typed-large-repeat": 30, "recordings-b": 41,
                      "repeat-b": 5, "calibration-closing": 3},
}
FAMILIES = {"trees3": ["TR1"], "coverage-b3": [], "typed3": ["PR1", "PR2", "CG1", "JT1"],
            "codegen3": ["CG1", "CG2"]}


def register() -> None:
    """Makes the 124.15 profiles known to the 124.10 and 124.1 tables the kit reads."""
    for name in PROFILES:
        c2.PROFILES.setdefault(name, PROFILES[name])
        c2.EXPECTED.setdefault(name, EXPECTED[name])
    for phase, families in FAMILIES.items():
        c2.FAMILIES.setdefault(phase, families)


class Checkpoint3(c2.Checkpoint2):
    def __init__(self, results: Path, jdk: Path, dry_run: bool, profile: str,
                 only: set[str] | None = None, end_by: float | None = None):
        register()
        super().__init__(results, jdk, dry_run, profile, only, end_by)

    def phase_trees3(self) -> None:
        """TR1: the trees after 124.10, 124.11, 124.12 and HEAD at SF0.1 1 and 4 workers and SF1
        1 worker, one round, the tree order alternating per cell."""
        out = self.results / "trees"
        cells = [("sf0.1", 1)] if self.dry else [("sf0.1", 1), ("sf0.1", 4), ("sf1", 1)]
        for order, (scale, threads) in enumerate(cells):
            labels = TREE_ORDER3 if order % 2 == 0 else TREE_ORDER3[::-1]
            for label in labels:
                jar = self.tree_jar(label)
                if jar is None:
                    self.log(f"trees3: tree {label} missing, skipped")
                    continue
                self.bench(f"trees-{scale}-{label}-t{threads}", c2.dataset(f"ldbc-{scale}"),
                           c2.LDBC_QUERIES, "interpreted", threads,
                           self.cell_options(["--forks", "1", *c2.MEASURE]),
                           out / "round-1" / scale / f"{label}-t{threads}.json", jar=jar)

    def phase_coverage_b3(self) -> None:
        """Every workload query once, Ladybug4j first, then native over what Ladybug4j ran;
        temporal `medium` without native, whose 37 minutes overran 124.10 (design D3)."""
        out = self.results / "coverage"
        once = ["--forks", "1", *base.COLD[:-2], "--fork-timeout", "900s"]
        sets = [("ldbc-sf0.1", c2.LDBC_QUERIES, True),
                ("fanout", c2.FANOUT_QUERIES, True)] if self.dry else [
            ("ldbc-sf1", c2.LDBC_QUERIES, True), ("lsqb-sf1", self.lsqb(base.LSQB_ALL, "all"), True),
            ("temporal-medium", c2.TEMPORAL_QUERIES, False),
            ("types-small", c2.TYPES_QUERIES / "types-small.queries.json", True),
            ("fanout", c2.FANOUT_QUERIES, True)]
        for name, queries, native in sets:
            self.bench(f"coverage-{name}-interpreted", c2.dataset(name), queries, "interpreted",
                       1, once, out / f"{name}-interpreted.json", timeout=5400)
            ran = self.runnable(name)
            if native and ran:
                self.native_cell(f"coverage-{name}-native", c2.dataset(name),
                                 base.subset(out / f"{name}-ran.queries.json", queries, ran), 1,
                                 once, out / f"{name}-native.json", timeout=5400)

    def phase_typed3(self) -> None:
        """PR1, PR2, CG1, JT1: the 124.10 typed experiment, plus a second one-worker interpreted
        fork at `small` (all queries) and `medium` (core), so the fork spread is visible."""
        self.phase_typed()
        if self.dry:
            return
        out = self.results / "typed"
        for scale, suffix, directory in (("small", "", "all"), ("medium", "-core", "core")):
            self.bench(f"typed-{scale}{suffix}-interpreted-t1-fork-2",
                       c2.dataset(f"types-{scale}"),
                       c2.TYPES_QUERIES / f"types-{scale}{suffix}.queries.json", "interpreted", 1,
                       c2.TYPED, out / scale / directory / "interpreted-t1-fork-2.json")

    def phase_codegen3(self) -> None:
        """CG2 first, the adaptive batch thresholds 124.10 never reached, then CG1's recorded
        eager and interpreted cells."""
        out = self.results / "codegen"
        typed = ("tiny", c2.TYPES_QUERIES / "types-tiny-core.queries.json") if self.dry else \
            ("medium", c2.TYPES_QUERIES / "types-medium-core.queries.json")
        cells = [(f"types-{typed[0]}", typed[1], "typed")] + (
            [] if self.dry else [("ldbc-sf1", c2.LDBC_QUERIES, "ldbc")])
        # Change 125 D3: the adaptive cells and their recorded baselines share the windows of the
        # dataset's kind (124.15 ran adaptive with the LDBC windows, 38 minutes per typed cell).
        if not self.dry and not self.dropped("codegen3:adaptive"):
            for name, queries, kind in cells:
                for threshold in c2.ADAPTIVE_THRESHOLDS:
                    self.bench(f"codegen-{name}-adaptive-{threshold}", c2.dataset(name),
                               queries, "adaptive", 1,
                               [*self.windows(kind), "--engine-option",
                                f"codegen.adaptiveBatchThreshold={threshold}"],
                               out / name / f"adaptive-{threshold}-t1.json")
        for name, queries, kind in cells:
            for mode in ("interpreted", "eager"):
                self.recorded(f"codegen-{name}-{mode}-t1", c2.dataset(name), queries, mode, 1,
                              out / name, self.windows(kind))


def profile_problems() -> list[str]:
    """The 124.10 checks applied to the 124.15 profiles."""
    register()
    # The 124.10 check looks for handlers on Checkpoint2; this one checks them on Checkpoint3.
    return [problem for problem in c2.profile_problems() if problem.startswith("checkpoint3-")
            and "has no handler" not in problem] \
        + [f"{name}: phase {phase} has no handler" for name, profile in PROFILES.items()
           for phase, _, _ in profile["phases"]
           if not hasattr(Checkpoint3, "phase_" + phase.replace("-", "_"))] \
        + datasets_self_test() + cells_self_test()


def cells_self_test() -> list[str]:
    """Change 125 D3: codegen3's adaptive cells use the windows of their recorded baselines, and a
    cell whose longest time does not fit what is left of its phase is skipped before it starts."""
    problems = []
    window_flags = ("--forks", "--warmup-min", "--warmup-max", "--runs", "--measure-max")
    saved = c2.dataset, base.attribution.bench_jar
    with tempfile.TemporaryDirectory() as directory:
        database = Path(directory) / "db"
        database.write_bytes(b"")
        c2.dataset = lambda name: database
        base.attribution.bench_jar = lambda: Path(directory) / "bench.jar"
        try:
            session = Checkpoint3(Path(directory) / "results", Path(directory) / "no-jdk", False,
                                  "checkpoint3-b")
            session.log = lambda message: None
            session.placement = {"single": [1], "four": [1, 2, 3, 4], "coldPath": [1, 2],
                                 "wide": [1, 2, 3, 4, 5, 6, 7]}
            started = {}

            def step(name, command, timeout, **_):
                started[name] = {flag: command[command.index(flag) + 1]
                                 for flag in window_flags if flag in command}
                return True

            session.step = step
            session.deadline = time.time() + 100 * 3600
            session.phase_codegen3()
            for name in ("types-medium", "ldbc-sf1"):
                cells = {cell: windows for cell, windows in started.items()
                         if cell.startswith(f"codegen-{name}-")}
                if len(cells) != 5 or len({tuple(w.items()) for w in cells.values()}) != 1:
                    problems.append(f"codegen3 {name}: the cells use different windows {cells}")
            # Typed medium core at the typed windows can take about 50 minutes; 10 are left.
            started.clear()
            session.deadline = time.time() + 600
            ran = session.bench("fit-check", database, c2.TYPES_QUERIES /
                                "types-medium-core.queries.json", "interpreted", 1,
                                session.windows("typed"), Path(directory) / "fit" / "cell.json")
            skipped = Path(directory) / "fit" / "cell.skipped.json"
            if ran or started or not skipped.is_file():
                problems.append("a cell longer than what is left of its phase starts")
            if base.longest_seconds(Path(directory) / "none.json", 1,
                                    ["--clients", "4", "--load-warmup", "20s",
                                     "--load-measure", "45s"]) != 70:
                problems.append("a load cell's longest time is not its warm-up and measurement")
        finally:
            c2.dataset, base.attribution.bench_jar = saved
    return problems


def datasets_self_test() -> list[str]:
    """Change 125 D2: profile A's `datasets` phase builds only the LDBC scales and temporal
    `small` its phases read; profile B's builds what B reads."""
    expected = {
        "checkpoint3-a": ["ldbc-sf0.1", "temporal-small", "ldbc-sf1"],
        "checkpoint3-b": ["ldbc-sf0.1", "temporal-small", "ldbc-sf1", "lsqb-sf1",
                          "temporal-medium", "temporal-large", "types-small", "types-medium",
                          "fanout", "types-large"]}
    problems = []
    saved = c2.dataset
    c2.dataset = lambda name: Path("/nonexistent") / name
    try:
        for profile, names in expected.items():
            with tempfile.TemporaryDirectory() as directory:
                session = Checkpoint3(Path(directory), Path(directory) / "no-jdk", False, profile)
                session.log = lambda message: None
                built = []
                session.step = lambda name, command, timeout, **_: built.append(name) or True
                session.phase_datasets()
            if built != [f"dataset-{name}" for name in names]:
                problems.append(f"{profile}: the datasets phase builds {built}, not {names}")
    finally:
        c2.dataset = saved
    return problems


# ---- the report (design D4, D5) ----


def tree_ladder(out: Path) -> dict:
    """TR1 over the 124.15 ladder: each tree against the one before it, and HEAD against 124.10."""
    pairs = [(f"{scale} t{t} {later}/{earlier}", f"trees/round-1/{scale}/{earlier}-t{t}.json",
              f"trees/round-1/{scale}/{later}-t{t}.json")
             for scale, t in (("sf0.1", 1), ("sf0.1", 4), ("sf1", 1))
             for earlier, later in [*zip(TREE_ORDER3, TREE_ORDER3[1:]), ("t1210", "head")]]
    return c2.ratio_table(out, pairs)


def fork_spread(out: Path) -> list[dict]:
    """D5: per query of every cell with a second fork, slowest over fastest fork median, flagged
    above MAX_FORK_SPREAD, with the storms of either fork."""
    rows = []
    for second in sorted(out.rglob("*-fork-2.json")):
        first = second.with_name(second.name.replace("-fork-2", ""))
        if not first.is_file():
            first = second.with_name(second.name.replace("-fork-2", "-fork-1"))
        documents = [c2.read(first), c2.read(second)]
        if not all(documents):
            continue
        entries = [c2.ok_entries(document) for document in documents]
        for name in sorted(set(entries[0]) & set(entries[1])):
            medians = [c2.median_ms(entry[name]) for entry in entries]
            if min(medians) <= 0:
                continue
            storms = []
            for entry in entries:
                for jit in entry[name].get("jit") or []:
                    storms += [f"{s.get('method')} x{s.get('topTierCount', s.get('count'))}"
                               for s in (jit or {}).get("recompilationStorm") or []]
            spread = max(medians) / min(medians)
            rows.append({"cell": str(second.relative_to(out)).replace("-fork-2", ""),
                         "query": name, "forksMs": medians, "spread": spread,
                         "flagged": spread > MAX_FORK_SPREAD, "storms": storms})
    return rows


def warm_geomean(document: dict | None, names: set[str]) -> float | None:
    values = [c2.median_ms(entry) for name, entry in c2.ok_entries(document).items()
              if name in names]
    return base.geomean(values) if values else None


def comparison(out: Path, previous: Path) -> dict:
    """D4: every result document at the same relative path in both sessions, as the geomean over
    common queries of new over previous warm medians; each Ladybug4j cell shows its directory's
    native ratio beside it. Noisy when either session was unstable or the native shared cell moved
    more than the noise rule between the sessions."""
    stable = [((c2.read(root / "stability.json") or {}).get("stable") is not False)
              for root in (out, previous)]
    shared = None
    for name in ("shared-cell-1/native-t1.json", "shared-cell-2/native-t1.json"):
        new, old = c2.read(out / name), c2.read(previous / name)
        if new and old:
            common = set(c2.ok_entries(new)) & set(c2.ok_entries(old))
            if common:
                shared = warm_geomean(new, common) / warm_geomean(old, common)
                break
    noisy = not all(stable) or shared is None or abs(shared - 1) > CROSS_SESSION_NOISE
    cells = {}
    for path in sorted(out.rglob("*.json")):
        relative = path.relative_to(out)
        if "workers" in relative.parts or relative.parts[0] in ("queries",) \
                or not (previous / relative).is_file():
            continue
        new, old = c2.read(path), c2.read(previous / relative)
        if not isinstance(new, dict) or not isinstance(old, dict) or "queries" not in new:
            continue
        common = set(c2.ok_entries(new)) & set(c2.ok_entries(old))
        if not common:
            continue
        new_value, old_value = warm_geomean(new, common), warm_geomean(old, common)
        cells[str(relative)] = {"queries": len(common), "newMs": new_value, "previousMs": old_value,
                                "ratio": new_value / old_value if old_value else None,
                                "windowsDiffer": base.window_difference(old, new)}
    for name, cell in cells.items():
        path = Path(name)
        if "native" not in path.name and "-" in path.name:
            # The native cell of the same setting: `interpreted-t4.json` -> `native-t4.json`.
            sibling = cells.get(str(path.with_name("native-" + path.name.split("-", 1)[1])))
            cell["nativeRatio"] = sibling["ratio"] if sibling else None
            # The change of the gap to native, which cancels a host's drift between sessions.
            cell["gapRatio"] = (cell["ratio"] / sibling["ratio"]
                                if sibling and sibling["ratio"] and cell["ratio"] else None)
        cell["noisy"] = noisy
    return {"stable": {"new": stable[0], "previous": stable[1]}, "sharedNativeRatio": shared,
            "noisy": noisy, "cells": cells}


def report(out: Path, previous: Path | None) -> dict:
    register()
    result = c2.report(out)
    result["treeLadder"] = tree_ladder(out)
    result["forkSpread"] = fork_spread(out)
    result["comparison"] = comparison(out, previous) if previous else None
    return result


def markdown(result: dict) -> str:
    def number(value, digits=3):
        return f"{value:.{digits}f}" if isinstance(value, (int, float)) else "-"

    lines = [c2.markdown(result).replace("# Second checkpoint report (change 124.10)",
                                         "# Third checkpoint report (change 124.15)", 1).rstrip(),
             "", "## Tree ladder (124.15)", "", "| Comparison | Queries | Ratio |",
             "|---|---:|---:|"]
    for label, value in result["treeLadder"].items():
        lines.append(f"| {label} | {value['queries']} | {number(value['geomean'])} |")
    lines += ["", "## Fork spread (slowest / fastest fork median)", "",
              "| Cell | Query | Forks ms | Spread | Flag | Storms |", "|---|---|---|---:|---|---|"]
    for row in sorted(result["forkSpread"], key=lambda row: -row["spread"])[:60]:
        lines.append(f"| {row['cell']} | {row['query']} | "
                     f"{' / '.join(number(value, 2) for value in row['forksMs'])} | "
                     f"{number(row['spread'], 2)} | {f'over {MAX_FORK_SPREAD}' if row['flagged'] else ''} | "
                     f"{'; '.join(row['storms']) or '-'} |")
    flagged = sum(row["flagged"] for row in result["forkSpread"])
    lines += ["", f"{flagged} of {len(result['forkSpread'])} queries over {MAX_FORK_SPREAD}."]
    compared = result.get("comparison")
    if compared:
        lines += ["", "## Against the previous session (geomean new / previous)", "",
                  f"Stable: {compared['stable']}; native shared cell new/previous "
                  f"{number(compared['sharedNativeRatio'])}; noisy: {compared['noisy']}", "",
                  "| Cell | Queries | New ms | Previous ms | Ratio | Native ratio | Gap ratio | "
                  "Label |", "|---|---:|---:|---:|---:|---:|---:|---|"]
        for name, cell in compared["cells"].items():
            lines.append(f"| {name} | {cell['queries']} | {number(cell['newMs'])} | "
                         f"{number(cell['previousMs'])} | {number(cell['ratio'])} | "
                         f"{number(cell.get('nativeRatio'))} | {number(cell.get('gapRatio'))} | "
                         f"{'noisy' if cell['noisy'] else 'fact'} |")
    return "\n".join(lines) + "\n"


def report_self_test() -> list[str]:
    """The comparison and fork-spread tables over a two-session fixture."""
    def entry(name, median):
        return {"name": name, "status": "ok", "rows": 1, "unorderedChecksum": "x",
                "warm": {"runs": 10, "medianNanos": median, "p95Nanos": median}}

    def doc(*queries):
        return {"schema": "ladybug4j.benchmark-result/1", "queries": list(queries)}

    stable = {"stable": True, "reasons": []}
    new = {"stability.json": stable,
           "shared-cell-1/native-t1.json": doc(entry("q01", 1_010_000)),
           "gaps-a/sf0.1/native-t1.json": doc(entry("q01", 1_000_000)),
           "gaps-a/sf0.1/interpreted-t1.json": doc(entry("q01", 2_000_000)),
           "typed/small/all/interpreted-t1.json": doc(entry("i64-filter-10", 8_000_000)),
           "typed/small/all/interpreted-t1-fork-2.json": doc(entry("i64-filter-10", 150_000_000)),
           "trees/round-1/sf0.1/t1210-t1.json": {**doc(entry("q01", 4_000_000)),
                                                 "settings": {"runs": 30, "window": 5}},
           "trees/round-1/sf0.1/head-t1.json": {**doc(entry("q01", 2_000_000)),
                                                "settings": {"runs": 10, "window": 5}}}
    old = {"stability.json": stable,
           "shared-cell-1/native-t1.json": doc(entry("q01", 1_000_000)),
           "gaps-a/sf0.1/native-t1.json": doc(entry("q01", 1_000_000)),
           "gaps-a/sf0.1/interpreted-t1.json": doc(entry("q01", 4_000_000))}
    problems = []

    def expect(condition, message):
        if not condition:
            problems.append(f"checkpoint3 report: {message}")

    with tempfile.TemporaryDirectory() as directory:
        roots = {"new": Path(directory) / "new", "old": Path(directory) / "old"}
        for label, files in (("new", new), ("old", old)):
            for name, content in files.items():
                path = roots[label] / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(json.dumps(content))
        try:
            result = report(roots["new"], roots["old"])
            text = markdown(result)
            (roots["old"] / "stability.json").write_text(json.dumps({"stable": False}))
            unstable = comparison(roots["new"], roots["old"])
        except Exception as failure:  # noqa: BLE001 - the check reports any crash as a problem
            return [f"checkpoint3 report: fails on the fixture: {type(failure).__name__}: "
                    f"{failure}"]
    cell = result["comparison"]["cells"].get("gaps-a/sf0.1/interpreted-t1.json") or {}
    expect(abs((cell.get("ratio") or 0) - 0.5) < 1e-9 and cell.get("nativeRatio") == 1.0
           and abs((cell.get("gapRatio") or 0) - 0.5) < 1e-9 and cell.get("noisy") is False,
           f"comparison cell {cell}")
    expect(all(value["noisy"] for value in unstable["cells"].values()),
           "an unstable previous session labels every cell noisy")
    spread = [row for row in result["forkSpread"] if row["query"] == "i64-filter-10"]
    expect(len(spread) == 1 and abs(spread[0]["spread"] - 18.75) < 1e-9 and spread[0]["flagged"],
           f"fork spread {spread}")
    ladder = result["treeLadder"].get("sf0.1 t1 head/t1210") or {}
    expect(abs((ladder.get("geomean") or 0) - 0.5) < 1e-9, f"tree ladder {ladder}")
    # Change 125 D3: a pair whose cells used different windows is flagged, and only that pair.
    expect(ladder.get("windowsDiffer") == ["runs"], f"tree ladder windows {ladder}")
    expect([path for path, _ in c2.window_flags(result)] == ["treeLadder / sf0.1 t1 head/t1210"],
           f"window flags {c2.window_flags(result)}")
    expect("- treeLadder / sf0.1 t1 head/t1210: runs" in text,
           "the markdown does not list the pair with different windows")
    for heading in ("## Tree ladder (124.15)", "## Fork spread", "## Against the previous session"):
        expect(heading in text, f"the markdown has no {heading} section")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description="change 124.15 third checkpoint session")
    parser.add_argument("command", nargs="?", default="run",
                        choices=["run", "report", "restore-idle"])
    parser.add_argument("--profile", choices=sorted(PROFILES))
    parser.add_argument("--results", type=Path)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--previous", type=Path,
                        help="the previous session's results of the same profile, to compare")
    parser.add_argument("--jdk", type=Path, default=kit.DEFAULT_JDK)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--only", help="comma-separated phase names to run (testing only)")
    parser.add_argument("--end-by", help="UTC time the session must end by, such as "
                                         "2026-11-15T06:30:00Z; caps every phase")
    args = parser.parse_args()
    if args.command == "report":
        out = args.out or args.results
        result = report(out, args.previous)
        kit.write_json(out / "report.json", result)
        (out / "report.md").write_text(markdown(result))
        print(f"report written to {out / 'report.md'}")
        return 0
    if args.command == "restore-idle":
        if not args.results:
            parser.error("restore-idle needs --results")
        c2.IdleControl(args.results, True, print).restore("restore-by-operator")
        return 0
    if not args.profile or not args.results:
        parser.error("run needs --profile and --results")
    only = set(args.only.split(",")) if args.only else None
    end_by = None
    if args.end_by:
        end_by = datetime.fromisoformat(args.end_by.replace("Z", "+00:00")).timestamp()
    return Checkpoint3(args.results, args.jdk, args.dry_run, args.profile, only, end_by).run()


if __name__ == "__main__":
    sys.exit(main())
