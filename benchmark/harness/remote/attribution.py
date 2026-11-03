#!/usr/bin/env python3
"""The attribution phase of change 104.6 (design D2 and D3), stdlib only.

Runs q01, q03, q08, and q09 through the bench jar with the ladybug4j JFR events and the JVM
handshake log, in four settings, and splits each query's wall time into named parts:

    1-worker          --threads 1 on one CPU
    1-worker-4-idle   --threads 4 --one-worker-per-pipeline on four CPUs (idle scheduler threads)
    4-workers         --threads 4 on four CPUs
    4-workers-1-cpu   --threads 4 on one CPU

Session phase 12 calls `run_phase`; on a machine without the session's placement the module runs
alone:

    python3 benchmark/harness/remote/attribution.py run --out <dir> --single 1 --four 1,2,3,4
    python3 benchmark/harness/remote/attribution.py table --out <dir>

The parts of one measured execution, all from the `ladybug4j.Query`, `ladybug4j.PipelineTask`, and
`ladybug4j.TaskWorker` events of that execution:

    wall         the query event's duration: Connection.execute to the end of production
    callerCpu    the calling thread's CPU time over that span (callerCpuNanos)
    resultWait   the calling thread's waits for result batches (resultWaitNanos)
    joinWait     per dependency pipeline, from the submission of its last-ending worker to the end
                 of its task: the calling thread waits for the workers there (Task.await)
    rest         wall - callerCpu - resultWait - joinWait: the calling thread neither on CPU nor
                 waiting for workers, such as preemption; a few microseconds negative where the
                 caller's CPU work is also inside a wait: waking up and taking the hand-off's lock
                 before a wait is closed, and merging profiles inside the join window

joinWait splits exactly into the last-ending worker's queue wait, setup, and work, and the join gap
from that worker's end to the end of its task. The streamed root pipeline's critical path, from
the first submission of its last-ending worker to the end of production, splits exactly into that
worker's queue waits, setup, work, the production end (from its last segment's end to the end of
production), and parked time between its segments; it overlaps resultWait and callerCpu, so it
explains resultWait rather than adding to wall. Handshake time is the mean per execution of the
whole process (cold, warm-up, and measured runs), from the log's CloseScopedMemory completions; it
is spent on CPU inside the other parts.

Only the last `warm.runs` query events of a process, its measured runs, are attributed. The bench
wall median of the same process includes the drain and close after production ended. Each query
and setting also runs once without the recording and the log (`unrecorded/`), so the table shows
what recording costs.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import statistics
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
QUERIES = ["q01", "q03", "q08", "q09"]
QUERY_DIR = REPO / "benchmark/harness/workload/queries"
SETTINGS_FILE = REPO / "benchmark/perf/ladybug4j.jfc"
DATABASE = REPO / ".build-cache/datasets/ldbc-snb-sf0.1/db"
EVENTS = "ladybug4j.Query,ladybug4j.PipelineTask,ladybug4j.TaskWorker"
RUNS = 1000
# At least the JMH `full` preset's warm-up (5 x 2 s): the bench's stability rule alone stopped some
# AWS runs after 1-2 s, before C2 had settled (2026-11-03).
WARMUP_MIN = "10s"
WARMUP_MAX = "30s"
# (setting, --threads, extra runner options, placement key)
SETTINGS = [
    ("1-worker", 1, [], "single"),
    ("1-worker-4-idle", 4, ["--one-worker-per-pipeline"], "four"),
    ("4-workers", 4, [], "four"),
    ("4-workers-1-cpu", 4, [], "single"),
]
def wide_setting(placement: dict) -> tuple:
    """Change 104.7: the widest setting, one worker per CPU of the placement's "wide" list (one
    logical CPU of each of cores 1 up to 8)."""
    workers = len(placement["wide"])
    return (f"{workers}-workers", workers, [], "wide")
PARTS = ["callerCpu", "resultWait", "joinWait", "rest"]
JOIN_PARTS = ["joinQueue", "joinSetup", "joinWork", "joinGap"]
ROOT_PARTS = ["rootQueue", "rootSetup", "rootWork", "rootParked", "productionEnd"]
CLOSE = re.compile(r'"CloseScopedMemory".*completion time: (\d+) ns')


# ---- running ----


def bench_jar() -> Path:
    jars = sorted((REPO / "benchmark/build/libs").glob("ladybug4j-*-bench.jar"))
    if len(jars) != 1:
        raise RuntimeError(f"expected one benchmark jar, found {[jar.name for jar in jars]}")
    return jars[0]


def bench_command(java: str, directory: Path, query: str, path: Path, threads: int,
                  extra: list[str], cpus: list[int], runs: int, warmup_min: str, warmup_max: str,
                  recorded: bool, database: Path = DATABASE) -> list[str]:
    """One fork of query `query` (its text at `path`) in one setting into `directory`, recording
    when `recorded`."""
    queries = directory / "queries.json"
    queries.write_text(json.dumps({"schema": "ladybug4j.benchmark-queries/1", "queries": [
        {"name": query, "path": str(path)}]}) + "\n")
    return [java, "--add-modules", "jdk.incubator.vector", "-jar", str(bench_jar()),
            "--db", str(database), "--queries", str(queries), "--threads", str(threads), *extra,
            "--cpus", ",".join(map(str, cpus)), "--forks", "1", "--runs", str(runs),
            "--warmup-min", warmup_min, "--warmup-max", warmup_max, "--measure-max", "120s",
            "--fork-timeout", "600s",
            *(["--jvm-arg", f"-XX:StartFlightRecording=settings={SETTINGS_FILE},"
                            f"filename={directory / 'recording.jfr'},dumponexit=true",
               "--jvm-arg", f"-Xlog:handshake=debug:file={directory / 'handshake.log'}:uptime"
                            ":filecount=0"] if recorded else []),
            "--out", str(directory / "result.json")]


def ldbc_queries(names: list[str] = QUERIES) -> list[tuple[str, Path]]:
    return [(name, QUERY_DIR / f"{name}.cypher") for name in names]


def run_phase(step, java: str, out: Path, placement: dict, runs: int = RUNS,
              warmup_min: str = WARMUP_MIN, warmup_max: str = WARMUP_MAX,
              database: Path = DATABASE, queries: list[tuple[str, Path]] | None = None,
              settings: list[tuple] | None = None, prefix: str = "attribution") -> None:
    """Runs every setting and query through `step(name, command, timeout, controller=True)`: the
    bench runner pins its fork to the setting's CPUs itself. Defaults: change 104.6's queries and
    settings over LDBC SF0.1."""
    for setting, threads, extra, key in settings or SETTINGS:
        if placement.get(key) is None:
            raise RuntimeError(f"the placement has no {key!r} CPUs for setting {setting}")
        for query, path in queries or ldbc_queries():
            directory = out / setting / query
            (directory / "unrecorded").mkdir(parents=True, exist_ok=True)
            step(f"{prefix}-{setting}-{query}",
                 bench_command(java, directory, query, path, threads, extra, placement[key],
                               runs, warmup_min, warmup_max, True, database),
                 900, controller=True)
            step(f"{prefix}-{setting}-{query}-unrecorded",
                 bench_command(java, directory / "unrecorded", query, path, threads, extra,
                               placement[key], runs, warmup_min, warmup_max, False, database),
                 900, controller=True)


def run_alone(out: Path, java: str, placement: dict, runs: int, warmup_min: str,
              warmup_max: str, database: Path, queries: list[tuple[str, Path]],
              settings: list[tuple]) -> None:
    def step(name, command, timeout, controller=False):
        log = out / "logs" / f"{name}.log"
        log.parent.mkdir(parents=True, exist_ok=True)
        print(f"{name}: start", flush=True)
        with log.open("w") as stream:
            stream.write(" ".join(command) + "\n")
            stream.flush()
            try:
                code = subprocess.run(command, cwd=REPO, stdin=subprocess.DEVNULL, stdout=stream,
                                      stderr=stream, timeout=timeout).returncode
            except subprocess.TimeoutExpired:
                code = "timeout"
        print(f"{name}: {code}", flush=True)
    run_phase(step, java, out, placement, runs, warmup_min, warmup_max, database, queries,
              settings)


# ---- analysis ----


def nanos_of_instant(text: str) -> int:
    """Epoch nanoseconds of an ISO instant such as 2026-11-03T08:30:41.522122961Z."""
    from datetime import datetime, timezone
    base, _, fraction = text.rstrip("Z").partition(".")
    seconds = datetime.fromisoformat(base).replace(tzinfo=timezone.utc).timestamp()
    return int(seconds) * 1_000_000_000 + int((fraction + "000000000")[:9])


def nanos_of_duration(text) -> int:
    """Nanoseconds of an ISO duration such as PT0.000004985S; JFR prints only seconds here."""
    if isinstance(text, (int, float)):
        return int(text)
    match = re.fullmatch(r"PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)(?:\.(\d+))?S)?", text)
    if not match:
        raise ValueError(f"unexpected duration {text}")
    hours, minutes, whole, fraction = match.groups()
    seconds = int(hours or 0) * 3600 + int(minutes or 0) * 60 + int(whole or 0)
    return seconds * 1_000_000_000 + int(((fraction or "") + "000000000")[:9])


def read_events(jfr: str, recording: Path) -> list[dict]:
    output = subprocess.run([jfr, "print", "--events", EVENTS, "--json", str(recording)],
                            stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=600,
                            check=True).stdout
    events = []
    for event in json.loads(output)["recording"]["events"]:
        values = event["values"]
        start = nanos_of_instant(values["startTime"])
        entry = {"type": event["type"].removeprefix("ladybug4j."), "start": start,
                 "end": start + nanos_of_duration(values["duration"])}
        for key, value in values.items():
            if key.endswith("Nanos"):
                entry[key] = nanos_of_duration(value)
            elif key in ("executionId", "pipelineId", "workerIndex", "workers", "pipelines"):
                entry[key] = value
        events.append(entry)
    return events


def attribute(query: dict, tasks: list[dict], workers: list[dict]) -> dict:
    """The parts of one execution (see the module documentation)."""
    wall = query["end"] - query["start"]
    parts = {"wall": wall, "callerCpu": query["callerCpuNanos"],
             "resultWait": query["resultWaitNanos"]}
    for name in JOIN_PARTS + ROOT_PARTS + ["joinWait"]:
        parts[name] = 0
    root = max(task["pipelineId"] for task in tasks) if tasks else -1
    by_pipeline: dict[int, list[dict]] = {}
    for worker in workers:
        by_pipeline.setdefault(worker["pipelineId"], []).append(worker)
    for task in tasks:
        if task["pipelineId"] == root:
            continue
        group = by_pipeline.get(task["pipelineId"], [])
        if not group:
            continue
        last = max(group, key=lambda worker: worker["end"])
        submitted = last["start"] - last["queuedNanos"]
        parts["joinWait"] += task["end"] - submitted
        parts["joinQueue"] += last["queuedNanos"]
        parts["joinSetup"] += last["setupNanos"]
        parts["joinWork"] += last["end"] - last["start"] - last["setupNanos"]
        parts["joinGap"] += task["end"] - last["end"]
    segments = by_pipeline.get(root, [])
    if segments:
        last_end = max(segments, key=lambda segment: segment["end"])
        mine = [s for s in segments if s["workerIndex"] == last_end["workerIndex"]]
        mine.sort(key=lambda segment: segment["start"])
        first_submitted = mine[0]["start"] - mine[0]["queuedNanos"]
        span = query["end"] - first_submitted
        parts["rootQueue"] = sum(s["queuedNanos"] for s in mine)
        parts["rootSetup"] = sum(s["setupNanos"] for s in mine)
        parts["rootWork"] = sum(s["end"] - s["start"] for s in mine) - parts["rootSetup"]
        parts["productionEnd"] = query["end"] - last_end["end"]
        parts["rootParked"] = (span - parts["rootQueue"] - parts["rootSetup"] - parts["rootWork"]
                               - parts["productionEnd"])
    parts["rest"] = wall - parts["callerCpu"] - parts["resultWait"] - parts["joinWait"]
    parts["workers"] = query.get("workers", 0)
    return parts


def handshakes(log: Path, executions: int) -> dict:
    closes, nanos = 0, 0
    if log.is_file():
        with log.open() as lines:
            for line in lines:
                match = CLOSE.search(line)
                if match:
                    closes += 1
                    nanos += int(match.group(1))
    return {"closesPerExecution": closes / max(executions, 1),
            "handshakeNanosPerExecution": nanos / max(executions, 1)}


def analyze(directory: Path, jfr: str) -> dict:
    """One row: the medians of every part over the measured executions of one process."""
    result = json.loads((directory / "result.json").read_text())["queries"][0]
    row = {"status": result["status"]}
    if result["status"] != "ok":
        return row
    warm = result["warm"]
    executions = (sum(entry.get("runs", 1) for entry in result["cold"])
                  + sum(entry["runs"] for entry in result["warmup"]) + warm["runs"])
    events = read_events(jfr, directory / "recording.jfr")
    queries = sorted((e for e in events if e["type"] == "Query"), key=lambda e: e["start"])
    measured = queries[-warm["runs"]:]
    ids = {query["executionId"] for query in measured}
    tasks: dict[int, list[dict]] = {}
    workers: dict[int, list[dict]] = {}
    for event in events:
        if event.get("executionId") not in ids:
            continue
        if event["type"] == "PipelineTask":
            tasks.setdefault(event["executionId"], []).append(event)
        elif event["type"] == "TaskWorker":
            workers.setdefault(event["executionId"], []).append(event)
    rows = [attribute(query, tasks.get(query["executionId"], []),
                      workers.get(query["executionId"], [])) for query in measured]
    names = ["wall"] + PARTS + JOIN_PARTS + ROOT_PARTS
    median = {name: statistics.median(r[name] for r in rows) for name in names}
    mean = {name: statistics.fmean(r[name] for r in rows) for name in names}
    # Each execution's own sums: the join and root splits are exact by construction.
    join_mismatch = max(abs(r["joinWait"] - sum(r[p] for p in JOIN_PARTS)) for r in rows)
    negative_rest = sum(1 for r in rows if r["rest"] < 0)
    unrecorded = directory / "unrecorded" / "result.json"
    if unrecorded.is_file():
        plain = json.loads(unrecorded.read_text())["queries"][0]
        if plain["status"] == "ok":
            row["unrecordedBenchWallMedian"] = plain["warm"]["medianNanos"]
    row.update({
        "executions": len(rows),
        "eventsMissing": warm["runs"] - len(rows),
        "benchWallMedian": warm["medianNanos"],
        "median": median,
        "meanShare": {name: mean[name] / mean["wall"] for name in PARTS},
        "explained": 1 - median["rest"] / median["wall"],
        "joinSplitMaxMismatch": join_mismatch,
        "executionsWithNegativeRest": negative_rest,
        "minRest": min(r["rest"] for r in rows),
        "maxWorkers": max(r["workers"] for r in rows),
        **handshakes(directory / "handshake.log", executions),
    })
    return row


def table(out: Path, jfr: str) -> dict:
    """One row per setting and query directory under `out` that holds a result."""
    rows = {}
    for directory in sorted(out.glob("*/*/result.json")):
        directory = directory.parent
        rows[f"{directory.parent.name}/{directory.name}"] = analyze(directory, jfr)
    (out / "attribution.json").write_text(json.dumps(rows, indent=2) + "\n")
    (out / "attribution.md").write_text(markdown(rows))
    return rows


def markdown(rows: dict) -> str:
    us = lambda nanos: f"{nanos / 1000:.1f}"
    lines = ["Medians in µs per measured execution; explained = 1 - rest / wall (medians).", "",
             "| Setting / query | unrecorded bench wall | bench wall | wall | callerCpu | resultWait | joinWait | rest | "
             "explained | join queue/setup/work/gap | root queue/setup/work/parked/end | "
             "closes | handshake |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for key, row in rows.items():
        if row["status"] != "ok":
            lines.append(f"| {key} | {row['status']} |" + " |" * 12)
            continue
        m = row["median"]
        lines.append(
            f"| {key} | {us(row.get('unrecordedBenchWallMedian', float('nan')))} | "
            f"{us(row['benchWallMedian'])} | {us(m['wall'])} | {us(m['callerCpu'])} | "
            f"{us(m['resultWait'])} | {us(m['joinWait'])} | {us(m['rest'])} | "
            f"{row['explained']:.0%} | {'/'.join(us(m[p]) for p in JOIN_PARTS)} | "
            f"{'/'.join(us(m[p]) for p in ROOT_PARTS)} | {row['closesPerExecution']:.1f} | "
            f"{us(row['handshakeNanosPerExecution'])} |")
    return "\n".join(lines) + "\n"


def query_file(path: Path) -> list[tuple[str, Path]]:
    """The (name, path) entries of a benchmark query file whose entries name paths."""
    document = json.loads(path.read_text())
    return [(entry["name"], (path.parent / entry["path"]).resolve())
            for entry in document["queries"]]


def cpu_list(text: str) -> list[int]:
    return [int(part) for part in text.split(",")]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run", help="run every setting and query, then the table")
    run.add_argument("--out", required=True, type=Path)
    run.add_argument("--single", required=True, type=cpu_list, help="the 1-CPU list, such as 1")
    run.add_argument("--four", required=True, type=cpu_list, help="the 4-CPU list, such as 1,2,3,4")
    run.add_argument("--wide", type=cpu_list,
                     help="the widest CPU list (up to 8); adds a setting with one worker per CPU")
    run.add_argument("--db", type=Path, default=DATABASE, help="the database (default LDBC SF0.1)")
    run.add_argument("--queries", type=Path,
                     help="a benchmark query file with paths (default q01, q03, q08, q09)")
    run.add_argument("--runs", type=int, default=RUNS)
    run.add_argument("--warmup-min", default=WARMUP_MIN)
    run.add_argument("--warmup-max", default=WARMUP_MAX)
    report = commands.add_parser("table", help="the table of recorded runs")
    report.add_argument("--out", required=True, type=Path)
    for command in (run, report):
        command.add_argument("--jdk", type=Path, default=Path(os.environ.get("JAVA_HOME", "")))
    args = parser.parse_args()
    jfr = str(args.jdk / "bin/jfr")
    out = args.out.resolve()
    if args.command == "run":
        placement = {"single": args.single, "four": args.four, "wide": args.wide}
        settings = SETTINGS + ([wide_setting(placement)] if args.wide else [])
        run_alone(out, str(args.jdk / "bin/java"), placement, args.runs,
                  args.warmup_min, args.warmup_max, args.db.resolve(),
                  query_file(args.queries) if args.queries else ldbc_queries(), settings)
    print(markdown(table(out, jfr)), end="")
    return 0


if __name__ == "__main__":
    sys.exit(main())
