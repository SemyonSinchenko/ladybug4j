#!/usr/bin/env python3
"""Retired instructions of the measured executions per query, Ladybug4j or native (changes 135.1, 135.3).

    instructions.py --engine java|native --db <db> --queries <file> --out <result.json>
                    [--jar <bench jar>] [--java <java>] [--threads N] [--cpus LIST]
                    [--dataset fanout|types-medium|types-large|...]

Each query runs in its own runner invocation, one fork, under `perf stat --delay=-1 --control
fifo:...`; the benchmark worker enables the counters around its measured executions only (Java:
system property ladybug4j.bench.perfControl; native: LADYBUG4J_PERF_CONTROL). The result lists, per
query, instructions and cycles per measured execution and, where the dataset fixes them, per edge
and per bound node: the fan-out ladder (bucket d holds 2^20 edges and 2^20 / d sources; two-hop
queries get no per-edge figure) and the typed `-extend` shape (every edge of the typed graph,
its bound nodes the typed nodes); and per input row for the typed `-group`, `-agg`, `-topk` and
`-distinct` shapes, which each read every typed node (changes 135.3, 135.13). Without perf or the
counters the result records the reason.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
NATIVE_RUNNER = REPO / "benchmark/harness/datasets/native_runner.py"
DATASET_MANIFEST = REPO / "benchmark/harness/datasets/datasets-manifest.json"
WINDOWS = ["--warmup-min", "30s", "--warmup-max", "45s", "--runs", "30", "--measure-max", "15s",
           "--fork-timeout", "900s"]
FANOUT_EDGES = 1 << 20


def counters_absent() -> str | None:
    perf = shutil.which("perf")
    if not perf:
        return "perf not installed"
    probe = subprocess.run([perf, "stat", "-e", "instructions", "-x", ",", "--", "true"],
                           capture_output=True, text=True, timeout=60)
    if probe.returncode != 0 or "not supported" in probe.stderr or "<not" in probe.stderr:
        return "instruction counter unavailable: " + probe.stderr.strip()[:200]
    return None


def units(dataset: str | None, name: str) -> tuple[float | None, float | None, float | None]:
    """(edges, bound nodes, input rows) one execution of `name` reads, where the dataset fixes them."""
    if dataset == "fanout":
        match = re.match(r"d(\d+)-(count|sum|filter-10)$", name)
        if match:
            degree = int(match.group(1))
            return float(FANOUT_EDGES), FANOUT_EDGES / degree, None
        return None, None, None
    if dataset and dataset.startswith("types-"):
        scales = json.loads(DATASET_MANIFEST.read_text())["types"]["scales"]
        scale = scales.get(dataset.removeprefix("types-"))
        if scale and name.endswith("-extend"):
            return float(scale["edges"]), float(scale["nodes"]), None
        if scale and name.endswith(("-group", "-agg", "-topk", "-distinct")):
            return None, None, float(scale["nodes"])
    return None, None, None


def one_query(args, entry: dict, work: Path) -> dict:
    queries = work / "q.json"
    source = json.loads(args.queries.read_text())
    if "path" in entry:
        entry = {**entry, "path": str((args.queries.parent / entry["path"]).resolve())}
    queries.write_text(json.dumps({"schema": source["schema"], "queries": [entry]}))
    control, ack = work / "ctl", work / "ack"
    for fifo in (control, ack):
        if fifo.exists():
            fifo.unlink()
        os.mkfifo(fifo)
    stat = work / "stat.txt"
    result = work / "result.json"
    common = ["--db", str(args.db), "--queries", str(queries), "--threads", str(args.threads),
              "--forks", "1", *WINDOWS, "--out", str(result)]
    if args.cpus:
        common += ["--cpus", args.cpus]
    env = dict(os.environ)
    if args.engine == "native":
        command = [sys.executable, str(NATIVE_RUNNER), *common]
        env["LADYBUG4J_PERF_CONTROL"] = f"{control},{ack}"
    else:
        command = [args.java, "--add-modules", "jdk.incubator.vector", "-jar", str(args.jar),
                   "--modes", "interpreted", *common,
                   "--jvm-arg", f"-Dladybug4j.bench.perfControl={control},{ack}"]
    perf = [shutil.which("perf"), "stat", "--delay=-1", "--control", f"fifo:{control},{ack}",
            "-e", "instructions,cycles", "-x", ",", "-o", str(stat), "--"]
    run = subprocess.run(perf + command, env=env, capture_output=True, text=True, timeout=1800)
    record = {"name": entry["name"], "exit": run.returncode}
    counts = {}
    if stat.is_file():
        for line in stat.read_text().splitlines():
            fields = line.split(",")
            if len(fields) > 2 and fields[0].strip().isdigit():
                counts[fields[2]] = int(fields[0])
    document = json.loads(result.read_text()) if result.is_file() else {}
    query = (document.get("queries") or [{}])[0]
    runs = (query.get("warm") or {}).get("runs") or 0
    record.update(status=query.get("status"), message=query.get("message"), runs=runs,
                  rows=query.get("rows"),
                  instructions=counts.get("instructions"), cycles=counts.get("cycles"))
    if runs and counts.get("instructions"):
        per = counts["instructions"] / runs
        record["instructionsPerExecution"] = per
        record["cyclesPerExecution"] = counts.get("cycles", 0) / runs
        edges, nodes, rows = units(args.dataset, entry["name"])
        record["instructionsPerEdge"] = per / edges if edges else None
        record["instructionsPerBoundNode"] = per / nodes if nodes else None
        record["instructionsPerInputRow"] = per / rows if rows else None
    else:
        record["error"] = (run.stderr or "")[-400:]
    return record


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--engine", choices=["java", "native"], required=True)
    parser.add_argument("--db", type=Path, required=True)
    parser.add_argument("--queries", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--jar", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--threads", type=int, default=1)
    parser.add_argument("--cpus")
    parser.add_argument("--dataset")
    args = parser.parse_args()
    if args.engine == "java" and not args.jar:
        parser.error("--engine java needs --jar")
    absent = counters_absent()
    document = {"engine": args.engine, "dataset": args.dataset, "queries": []}
    if absent:
        document["absent"] = absent
    else:
        entries = json.loads(args.queries.read_text())["queries"]
        with tempfile.TemporaryDirectory() as directory:
            for entry in entries:
                document["queries"].append(one_query(args, entry, Path(directory)))
                print(json.dumps(document["queries"][-1]), flush=True)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(document, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
