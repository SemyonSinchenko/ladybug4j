#!/usr/bin/env python3
"""The scale map (phase 13) and the server view (phase 14) of change 104.7, stdlib only.

Session phases 13 and 14 call `run_scale_map` and `run_server_view`; their reports come from
`scale_report` and `server_report`, which can also run alone over fetched results:

    python3 benchmark/harness/remote/scale_map.py scale-report --out <dir>
    python3 benchmark/harness/remote/scale_map.py server-report --out <dir>

Phase 13 (design D4) measures every dataset with the native runner and the benchmark jar, one fork
per query file and setting, in tiers ordered so that a phase overrun cuts the tail: the core grid
(1, 4, and W threads; Ladybug4j interpreted), the change 104.6 attribution, the 2-thread settings,
the eager settings, and temporal large. W is the placement's widest setting: one thread per
logical CPU of cores 1 up to 8 (7 on an 8-core instance). LSQB q2 and q4 run in every setting; q1,
q3, and q5-q9 run under the long-query policy only (3 runs without warm-up, 1 and W threads, a
30-minute process limit).

Phase 14 runs the load mode of both runners: two mixes (the 30 LDBC queries on SF1, LSQB q2 and q4
on LSQB SF1), 1, 2, 4, 8, and 16 clients, and three per-query worker policies (1, 4, and every
measured CPU), with 30 s of warm-up and 60 s of measurement per cell.
"""

from __future__ import annotations

import argparse
import json
import math
import statistics
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
DATASETS = REPO / ".build-cache/datasets"
WORKLOAD = REPO / "benchmark/harness/workload"
NATIVE_RUNNER = REPO / "benchmark/harness/datasets/native_runner.py"
LDBC_QUERIES = WORKLOAD / "ldbc-regression.queries.json"
LSQB_DIR = WORKLOAD / "lsqb"
TEMPORAL_QUERIES = WORKLOAD / "temporal/temporal.queries.json"
# The temporal queries Ladybug4j runs (the dry run of 2026-11-03: the other 32 are unsupported);
# the grid measures these, and one Ladybug4j cell records the status of all 34.
TEMPORAL_SUPPORTED = ["a02_window_count_10pct_ctl", "a05_velocity_7d_ctl"]
LSQB_SHORT = ["q2", "q4"]
LSQB_LONG = ["q1", "q3", "q5", "q6", "q7", "q8", "q9"]
MEASURE = ["--forks", "1", "--warmup-min", "20s", "--warmup-max", "60s", "--runs", "30",
           "--measure-min", "5s", "--measure-max", "60s", "--fork-timeout", "900s"]
LONG = ["--forks", "1", "--warmup-min", "0s", "--warmup-max", "1ms", "--window", "1",
        "--runs", "3", "--measure-max", "30m", "--fork-timeout", "1800s"]
CLIENTS = [1, 2, 4, 8, 16]
LOAD = ["--load-warmup", "30s", "--load-measure", "60s", "--fork-timeout", "900s", "--seed", "1"]
# A dry run (the laptop checks of tasks 3.2 and 3.3): SF0.1 and temporal tiny, short settings.
DRY_MEASURE = ["--forks", "1", "--warmup-min", "0s", "--warmup-max", "1s", "--runs", "3",
               "--measure-max", "5s", "--fork-timeout", "300s"]
DRY_CLIENTS = [1, 2]
DRY_LOAD = ["--load-warmup", "1s", "--load-measure", "3s", "--fork-timeout", "300s", "--seed", "1"]


def datasets() -> dict[str, Path]:
    return {"ldbc-sf0.1": DATASETS / "ldbc-snb-sf0.1/db", "ldbc-sf1": DATASETS / "ldbc-snb-sf1/db",
            "lsqb-sf1": DATASETS / "hf-lsqb-sf1/db",
            "temporal-tiny": DATASETS / "temporal-tiny/db",
            "temporal-medium": DATASETS / "temporal-medium/db",
            "temporal-large": DATASETS / "temporal-large/db"}


def lsqb_file(out: Path, names: list[str], label: str) -> Path:
    """A query file of the vendored LSQB queries `names`."""
    path = out / f"lsqb-{label}.queries.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"schema": "ladybug4j.benchmark-queries/1", "queries": [
        {"name": f"lsqb-{name}", "path": str(LSQB_DIR / f"{name}.cypher")} for name in names]},
        indent=2) + "\n")
    return path


def temporal_file(out: Path) -> Path:
    """A query file of the temporal queries Ladybug4j supports."""
    path = out / "temporal-supported.queries.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    folder = TEMPORAL_QUERIES.parent
    path.write_text(json.dumps({"schema": "ladybug4j.benchmark-queries/1", "queries": [
        {"name": name, "path": str(folder / f"{name}.cypher")} for name in TEMPORAL_SUPPORTED]},
        indent=2) + "\n")
    return path


def cpus_for(placement: dict, threads: int) -> list[int]:
    if threads == len(placement["wide"]):
        return placement["wide"]
    key = {1: "single", 2: "coldPath", 4: "four"}[threads]
    return placement[key]


def bench(java: str, jar: Path, db: Path, queries: Path, threads: int, mode: str,
          cpus: list[int], options: list[str], out: Path) -> list[str]:
    return [java, "--add-modules", "jdk.incubator.vector", "-jar", str(jar), "--db", str(db),
            "--queries", str(queries), "--modes", mode, "--threads", str(threads),
            "--cpus", ",".join(map(str, cpus)), *options, "--out", str(out)]


def native(db: Path, queries: Path, threads: int, cpus: list[int], options: list[str],
           out: Path) -> list[str]:
    return [sys.executable, str(NATIVE_RUNNER), "--db", str(db), "--queries", str(queries),
            "--threads", str(threads), "--cpus", ",".join(map(str, cpus)), *options,
            "--out", str(out)]


def scale_plan(out: Path, java: str, jar: Path, placement: dict,
               dry: bool = False) -> list[tuple[str, list[str]]]:
    """Every step of phase 13 in run order: (step name, command); a dry run covers SF0.1 and
    temporal tiny with short settings and no LSQB or temporal large."""
    short = lsqb_file(out, LSQB_SHORT, "short")
    long = lsqb_file(out, LSQB_LONG, "long")
    temporal = temporal_file(out)
    files = {"ldbc-sf0.1": LDBC_QUERIES, "ldbc-sf1": LDBC_QUERIES, "lsqb-sf1": short,
             "temporal-tiny": temporal, "temporal-medium": temporal, "temporal-large": temporal}
    dbs = datasets()
    core = ["ldbc-sf0.1", "temporal-tiny"] if dry else \
        ["ldbc-sf0.1", "ldbc-sf1", "lsqb-sf1", "temporal-medium"]
    measure = DRY_MEASURE if dry else MEASURE
    wide = len(placement["wide"])
    steps = []

    def cell(dataset: str, engine: str, threads: int, queries: Path = None,
             options: list[str] = None, label: str = "") -> None:
        options = options or measure
        queries = queries or files[dataset]
        name = f"scale-{dataset}{label}-{engine}-t{threads}"
        result = out / "grid" / f"{dataset}{label}" / f"{engine}-t{threads}.json"
        cpus = cpus_for(placement, threads)
        if engine == "native":
            command = native(dbs[dataset], queries, threads, cpus, options, result)
        else:
            command = bench(java, jar, dbs[dataset], queries, threads, engine, cpus, options,
                            result)
        steps.append((name, command))

    for dataset in core:
        for threads in (1, 4, wide):
            cell(dataset, "native", threads)
            cell(dataset, "interpreted", threads)
    if not dry:
        for threads in (1, wide):
            cell("lsqb-sf1", "native", threads, long, LONG, "-long")
            cell("lsqb-sf1", "interpreted", threads, long, LONG, "-long")
        cell("temporal-medium", "interpreted", 1, TEMPORAL_QUERIES, LONG, "-status")
    steps.append(("attribution", []))
    for dataset in core:
        cell(dataset, "native", 2)
        cell(dataset, "interpreted", 2)
    for dataset in core:
        for threads in (1, wide):
            cell(dataset, "eager", threads)
    if not dry:
        for threads in (1, 4, wide):
            cell("temporal-large", "native", threads)
            cell("temporal-large", "interpreted", threads)
    return steps


def run_scale_map(session, dry: bool = False) -> None:
    """Phase 13: the grid in tier order, the attribution after the core grid, then the report."""
    import attribution

    out = session.results / "scale-map"
    jar = attribution.bench_jar()
    for name, command in scale_plan(out, session.java, jar, session.placement, dry):
        if name == "attribution":
            run_scale_attribution(session, out / "attribution", dry)
            continue
        Path(command[command.index("--out") + 1]).parent.mkdir(parents=True, exist_ok=True)
        session.step(name, command, 5400 if "-long-" in name else 2400, controller=True)
    scale_report(out)


def run_scale_attribution(session, out: Path, dry: bool = False) -> None:
    import attribution

    settings = attribution.SETTINGS + [attribution.wide_setting(session.placement)]
    dbs = datasets()
    if dry:
        attribution.run_phase(session.step, session.java, out / "ldbc-sf0.1", session.placement,
                              runs=50, warmup_min="1s", warmup_max="2s",
                              database=dbs["ldbc-sf0.1"],
                              queries=attribution.ldbc_queries(["q03"]), settings=settings,
                              prefix="attribution-ldbc-sf0.1")
        attribution.table(out / "ldbc-sf0.1", str(session.jdk / "bin/jfr"))
        return
    for dataset in ("ldbc-sf0.1", "ldbc-sf1"):
        attribution.run_phase(session.step, session.java, out / dataset, session.placement,
                              database=dbs[dataset], settings=settings,
                              prefix=f"attribution-{dataset}")
    attribution.run_phase(session.step, session.java, out / "lsqb-sf1", session.placement,
                          runs=30, database=dbs["lsqb-sf1"],
                          queries=[(f"lsqb-{name}", LSQB_DIR / f"{name}.cypher")
                                   for name in LSQB_SHORT],
                          settings=settings, prefix="attribution-lsqb-sf1")
    for dataset in ("ldbc-sf0.1", "ldbc-sf1", "lsqb-sf1"):
        if (out / dataset).is_dir():
            attribution.table(out / dataset, str(session.jdk / "bin/jfr"))


def server_plan(out: Path, java: str, jar: Path, placement: dict,
                dry: bool = False) -> list[tuple[str, list[str]]]:
    """Every step of phase 14: per mix, policy, and client count, the native and the Java load
    run, alternating which engine runs first; a dry run uses the interactive mix on SF0.1 with 1
    and 2 clients and short times."""
    cpus = placement["server"]
    dbs = datasets()
    mixes = {"interactive": (dbs["ldbc-sf0.1"], LDBC_QUERIES)} if dry else {
        "interactive": (dbs["ldbc-sf1"], LDBC_QUERIES),
        "analytic": (dbs["lsqb-sf1"], lsqb_file(out, LSQB_SHORT, "short"))}
    steps = []
    order = 0
    for mix, (db, queries) in mixes.items():
        for policy in ((1, len(cpus)) if dry else (1, 4, len(cpus))):
            for clients in (DRY_CLIENTS if dry else CLIENTS):
                cell = out / mix / f"w{policy}-c{clients}"
                load = ["--clients", str(clients), *(DRY_LOAD if dry else LOAD)]
                java_run = bench(java, jar, db, queries, policy, "interpreted", cpus, load,
                                 cell / "java.json")
                native_run = native(db, queries, policy, cpus, load, cell / "native.json")
                pair = [(f"server-{mix}-w{policy}-c{clients}-java", java_run),
                        (f"server-{mix}-w{policy}-c{clients}-native", native_run)]
                steps += pair if order % 2 == 0 else pair[::-1]
                order += 1
    return steps


def capped_plan(out: Path, java: str, jar: Path, placement: dict) -> list[tuple[str, list[str]]]:
    """Phase 16: the server view with one worker per query on a pool of every measured CPU. In both
    engines the thread count belongs to the database, so phase 14's 1-worker cells serialize all
    clients on one thread; here the pool stays at every measured CPU, and each query is capped at
    one worker (Ladybug4j --one-worker-per-pipeline, native --threads-per-query 1)."""
    cpus = placement["server"]
    pool = len(cpus)
    dbs = datasets()
    mixes = {"interactive": (dbs["ldbc-sf1"], LDBC_QUERIES),
             "analytic": (dbs["lsqb-sf1"], lsqb_file(out, LSQB_SHORT, "short"))}
    steps = []
    order = 0
    for mix, (db, queries) in mixes.items():
        for clients in CLIENTS:
            cell = out / mix / f"q1-c{clients}"
            load = ["--clients", str(clients), *LOAD]
            java_run = bench(java, jar, db, queries, pool, "interpreted", cpus,
                             ["--one-worker-per-pipeline", *load], cell / "java.json")
            native_run = native(db, queries, pool, cpus, ["--threads-per-query", "1", *load],
                                cell / "native.json")
            pair = [(f"capped-{mix}-c{clients}-java", java_run),
                    (f"capped-{mix}-c{clients}-native", native_run)]
            steps += pair if order % 2 == 0 else pair[::-1]
            order += 1
    return steps


def run_capped_view(session) -> None:
    """Phase 16: every capped load cell, then the report."""
    import attribution

    out = session.results / "server-view-per-query"
    for name, command in capped_plan(out, session.java, attribution.bench_jar(),
                                     session.placement):
        Path(command[command.index("--out") + 1]).parent.mkdir(parents=True, exist_ok=True)
        session.step(name, command, 1200, controller=True)
    server_report(out)


def run_server_view(session, dry: bool = False) -> None:
    """Phase 14: every load cell, then the report."""
    import attribution

    out = session.results / "server-view"
    for name, command in server_plan(out, session.java, attribution.bench_jar(),
                                     session.placement, dry):
        Path(command[command.index("--out") + 1]).parent.mkdir(parents=True, exist_ok=True)
        session.step(name, command, 1200, controller=True)
    server_report(out)


# ---- reports ----


def read(path: Path) -> dict | None:
    try:
        return json.loads(path.read_text())
    except (OSError, json.JSONDecodeError):
        return None


def geomean(values: list[float]) -> float | None:
    values = [value for value in values if value and value > 0]
    return math.exp(statistics.fmean(math.log(value) for value in values)) if values else None


def scale_report(out: Path) -> dict:
    """Per dataset and query: median warm time per engine, mode, and thread count, correctness
    against native, and the summary tables of design D5."""
    grid = {}
    for document_path in sorted((out / "grid").glob("*/*.json")):
        document = read(document_path)
        if not document:
            continue
        dataset = document_path.parent.name
        cell = document_path.stem
        for entry in document["queries"]:
            row = grid.setdefault(dataset, {}).setdefault(entry["name"], {})
            warm = entry.get("warm") or {}
            row[cell] = {"status": entry["status"], "diagnosticId": entry.get("diagnosticId"),
                         "rows": entry.get("rows"), "checksum": entry.get("unorderedChecksum"),
                         "medianNanos": warm.get("medianNanos"), "p95Nanos": warm.get("p95Nanos"),
                         "runs": warm.get("runs")}
    summary = {}
    for dataset, queries in grid.items():
        mismatches = []
        for name, cells in queries.items():
            reference = next((cell for key, cell in sorted(cells.items())
                              if key.startswith("native") and cell["status"] == "ok"), None)
            for key, cell in cells.items():
                if reference and not key.startswith("native") and cell["status"] == "ok" and \
                        (cell["rows"], cell["checksum"]) != (reference["rows"],
                                                             reference["checksum"]):
                    mismatches.append(f"{name} {key}")
                    cell["mismatch"] = True
        line = {"queries": len(queries), "mismatches": mismatches}
        present = sorted({int(key.rsplit("-t", 1)[1]) for cells in queries.values()
                          for key in cells})
        for engine in ("interpreted", "eager"):
            for threads in present:
                ratios, speedups = [], []
                for cells in queries.values():
                    ours, theirs = cells.get(f"{engine}-t{threads}"), cells.get(f"native-t{threads}")
                    one = cells.get(f"{engine}-t1")
                    if ours and theirs and ours["medianNanos"] and theirs["medianNanos"] and \
                            not ours.get("mismatch"):
                        ratios.append(ours["medianNanos"] / theirs["medianNanos"])
                    if ours and one and ours["medianNanos"] and one["medianNanos"]:
                        speedups.append(one["medianNanos"] / ours["medianNanos"])
                if ratios:
                    line[f"{engine}-t{threads}"] = {
                        "measured": len(ratios), "gapToNativeGeomean": geomean(ratios),
                        "speedupOver1Geomean": geomean(speedups)}
        summary[dataset] = line
    report = {"grid": grid, "summary": summary}
    out.mkdir(parents=True, exist_ok=True)
    (out / "scale-map.json").write_text(json.dumps(report, indent=2) + "\n")
    (out / "scale-map.md").write_text(scale_markdown(report))
    return report


def scale_markdown(report: dict) -> str:
    lines = ["Gap to native: geometric mean of Ladybug4j median / native median over the queries "
             "both measured; speedup: geometric mean of the 1-thread median / this median.", "",
             "| Dataset | Setting | Queries measured | Gap to native | Speedup over 1 |",
             "|---|---|---|---|---|"]
    for dataset, line in report["summary"].items():
        for key, value in line.items():
            if isinstance(value, dict):
                gap = value["gapToNativeGeomean"]
                speed = value["speedupOver1Geomean"]
                lines.append(f"| {dataset} | {key} | {value['measured']} | "
                             f"{gap:.2f} | {speed:.2f} |" if gap and speed else
                             f"| {dataset} | {key} | {value['measured']} | - | - |")
        if line["mismatches"]:
            lines.append(f"| {dataset} | MISMATCH | {', '.join(line['mismatches'])} | | |")
    lines += ["", "Per query, median ms (status when not measured):", ""]
    for dataset, queries in report["grid"].items():
        cells = sorted({key for row in queries.values() for key in row})
        lines += [f"### {dataset}", "", "| Query | " + " | ".join(cells) + " |",
                  "|---|" + "---|" * len(cells)]
        for name, row in queries.items():
            values = []
            for key in cells:
                cell = row.get(key)
                if not cell:
                    values.append("")
                elif cell["medianNanos"]:
                    values.append(f"{cell['medianNanos'] / 1e6:.3f}" +
                                  (" (mismatch)" if cell.get("mismatch") else ""))
                else:
                    values.append(cell["diagnosticId"] or cell["status"])
            lines.append(f"| {name} | " + " | ".join(values) + " |")
        lines.append("")
    return "\n".join(lines) + "\n"


def server_report(out: Path) -> dict:
    """Per mix, policy, and client count: throughput and latency percentiles of both engines;
    a native cell is harness-bound when a client spent more than 5 % of the measurement time
    reading and checking results."""
    rows = []
    cells = [path for path in out.glob("*/[wq]*-c*") if path.is_dir()]
    cells.sort(key=lambda path: (path.parent.name,
                                 *(int(part[1:]) for part in path.name.split("-"))))
    for cell in cells:
        mix = cell.parent.name
        policy, clients = (int(part[1:]) for part in cell.name.split("-"))
        row = {"mix": mix, "policy": policy, "clients": clients}
        for engine in ("java", "native"):
            document = read(cell / f"{engine}.json")
            if not document:
                row[engine] = None
                continue
            run = document["runs"][0]
            measure = document["settings"]["measureNanos"]
            latencies = [entry["latency"] for entry in run.get("queries") or []
                         if entry.get("latency") and entry["latency"]["medianNanos"]]
            harness = run.get("verificationNanos")
            row[engine] = {
                "status": run["status"], "executionsPerSecond": run.get("executionsPerSecond"),
                "processCpuNanos": run.get("processCpuNanos"),
                "medianNanosGeomean": geomean([entry["medianNanos"] for entry in latencies]),
                "p99NanosGeomean": geomean([entry["p99Nanos"] for entry in latencies]),
                "harnessBound": bool(harness) and max(harness) > 0.05 * measure,
            }
        rows.append(row)
    out.mkdir(parents=True, exist_ok=True)
    (out / "server-view.json").write_text(json.dumps(rows, indent=2) + "\n")
    lines = ["Executions per second over the measurement; latency: geometric mean over the mix's "
             "queries of each query's median and p99, ms.", "",
             "| Mix | Workers per query | Clients | Ladybug4j exec/s | native exec/s | "
             "Ladybug4j median | native median | Ladybug4j p99 | native p99 | Status |",
             "|---|---|---|---|---|---|---|---|---|---|"]
    for row in rows:
        java, nat = row.get("java") or {}, row.get("native") or {}

        def number(value, scale=1.0, digits=1):
            return "-" if value is None else f"{value / scale:.{digits}f}"

        status = f"{java.get('status', '-')}/{nat.get('status', '-')}" + \
            (", native harness-bound" if nat.get("harnessBound") else "")
        lines.append(
            f"| {row['mix']} | {row['policy']} | {row['clients']} | "
            f"{number(java.get('executionsPerSecond'))} | {number(nat.get('executionsPerSecond'))} | "
            f"{number(java.get('medianNanosGeomean'), 1e6, 3)} | "
            f"{number(nat.get('medianNanosGeomean'), 1e6, 3)} | "
            f"{number(java.get('p99NanosGeomean'), 1e6, 3)} | "
            f"{number(nat.get('p99NanosGeomean'), 1e6, 3)} | {status} |")
    (out / "server-view.md").write_text("\n".join(lines) + "\n")
    return {"rows": rows}


class LocalSession:
    """The parts of the session a dry run needs: bounded steps with stdin from /dev/null."""

    def __init__(self, results: Path, jdk: Path, placement: dict):
        self.results, self.jdk, self.placement = results, jdk, placement
        self.java = str(jdk / "bin/java")

    def step(self, name: str, command: list[str], timeout: float, controller: bool = False):
        import subprocess

        log = self.results / "logs" / f"{name}.log"
        log.parent.mkdir(parents=True, exist_ok=True)
        with log.open("w") as stream:
            stream.write(" ".join(command) + "\n")
            stream.flush()
            try:
                code = subprocess.run(command, cwd=REPO, stdin=subprocess.DEVNULL, stdout=stream,
                                      stderr=stream, timeout=timeout).returncode
            except subprocess.TimeoutExpired:
                code = "timeout"
        print(f"{name}: {code}", flush=True)
        return code == 0


def cpu_list(text: str) -> list[int]:
    return [int(part) for part in text.split(",")]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("scale-report", "server-report"):
        command = commands.add_parser(name)
        command.add_argument("--out", required=True, type=Path)
    for name in ("dry-scale", "dry-server"):
        command = commands.add_parser(name, help="a shortened laptop run of the phase")
        command.add_argument("--out", required=True, type=Path)
        command.add_argument("--jdk", required=True, type=Path)
        command.add_argument("--single", required=True, type=cpu_list)
        command.add_argument("--two", required=True, type=cpu_list)
        command.add_argument("--four", required=True, type=cpu_list)
        command.add_argument("--wide", required=True, type=cpu_list)
    args = parser.parse_args()
    if args.command in ("dry-scale", "dry-server"):
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        placement = {"single": args.single, "coldPath": args.two, "four": args.four,
                     "wide": args.wide, "server": args.wide}
        session = LocalSession(args.out.resolve(), args.jdk, placement)
        if args.command == "dry-scale":
            run_scale_map(session, dry=True)
            print((args.out.resolve() / "scale-map/scale-map.md").read_text(), end="")
        else:
            run_server_view(session, dry=True)
            print((args.out.resolve() / "server-view/server-view.md").read_text(), end="")
        return 0
    if args.command == "scale-report":
        print(scale_markdown(scale_report(args.out.resolve())), end="")
    else:
        server_report(args.out.resolve())
        print((args.out.resolve() / "server-view.md").read_text(), end="")
    return 0


if __name__ == "__main__":
    sys.exit(main())
