#!/usr/bin/env python3
"""Native Ladybug's per-operator profile of every query in a query file, through the released
v0.22.1 `liblbug`: each query runs `--warmup` times plain, then once as `PROFILE <query>`, and the
profile text is written to `<out>/<query>.profile.txt`. Measurement only: these executions are
never timing cells.

    native_profile.py --db <database> --queries <file.queries.json> --threads N --out <dir>
                      [--warmup 5] [--cpus 0,1]

Queries with parameters are skipped, as in the native runner. Exit code 0 when every runnable query
wrote its profile, 1 when one failed (the failure is written next to it), 2 on invalid arguments.
"""

from __future__ import annotations

import argparse
import ctypes
import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import native_runner  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser(description="native per-operator profiles")
    parser.add_argument("--db", type=Path, required=True)
    parser.add_argument("--queries", type=Path, required=True)
    parser.add_argument("--threads", type=int, default=1)
    parser.add_argument("--cpus")
    parser.add_argument("--warmup", type=int, default=5)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    if args.cpus:
        os.sched_setaffinity(0, set(native_runner.cpu_list(args.cpus)))
    try:
        queries = native_runner.read_queries(args.queries)
        library = native_runner.pinned_library()
    except native_runner.Invalid as invalid:
        print(f"native_profile: {invalid}", file=sys.stderr)
        return 2
    args.out.mkdir(parents=True, exist_ok=True)
    native = native_runner.Native(str(library))
    native.lib.lbug_query_result_to_string.restype = ctypes.c_void_p
    native.open(str(args.db), args.threads, 0)
    failed = False
    index = {}
    try:
        for query in queries:
            name = query["name"]
            if query["parameters"]:
                index[name] = "skipped: parameters"
                continue
            try:
                native.prepare(query["cypher"])
                for _ in range(args.warmup):
                    _, result = native.execute()
                    native.lib.lbug_query_result_destroy(ctypes.byref(result))
                native.lib.lbug_prepared_statement_destroy(ctypes.byref(native.statement))
                native.statement = None
                native.prepare("PROFILE " + query["cypher"])
                nanos, result = native.execute()
                text = native.capi.string_result(
                    native.lib, native.lib.lbug_query_result_to_string(ctypes.byref(result)))
                native.lib.lbug_query_result_destroy(ctypes.byref(result))
                native.lib.lbug_prepared_statement_destroy(ctypes.byref(native.statement))
                native.statement = None
                (args.out / f"{name}.profile.txt").write_text(text)
                index[name] = {"profiledExecutionNanos": nanos}
            except RuntimeError as failure:
                failed = True
                index[name] = f"failed: {failure}"
                (args.out / f"{name}.failed.txt").write_text(str(failure))
            print(f"{name}: {index[name]}", flush=True)
    finally:
        native.close()
    (args.out / "index.json").write_text(json.dumps(index, indent=2) + "\n")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
