#!/usr/bin/env python3
"""The growth of per-execution setup between two data scales (change 135.5), stdlib only.

Reads two benchmark result files of the same query file, the smaller scale first, and prints per
query the ratio (larger / smaller) of the setup facts per execution — heap allocated, memory owners,
context switches — beside the ratio of morsels claimed, of rows returned and of the median time:

    python3 benchmark/harness/remote/setup_growth.py small.json large.json [--json out.json]

A setup ratio above the morsel ratio marks setup that grows faster than the morsels the query
claims. Facts are taken from the first fork of each query; a query whose rows differ between the
scales ran different work, and its row ratio says so.
"""

from __future__ import annotations

import argparse
import json
import sys

FACTS = (
    ("heap", "heapAllocatedBytesPerExecution"),
    ("owners", "ownersPerExecution"),
    ("switches", "contextSwitchesPerExecution"),
    ("morsels", "morselsPerExecution"),
)


def load(path: str) -> dict[str, dict]:
    with open(path, encoding="utf-8") as handle:
        return {query["name"]: query for query in json.load(handle)["queries"]}


def fact(query: dict, key: str) -> float | None:
    memory = query.get("memory") or []
    if not memory or memory[0] is None:
        return None
    value = memory[0].get(key)
    return None if value is None else float(value)


def ratio(small: float | None, large: float | None) -> float | None:
    if small is None or large is None or small == 0:
        return None
    return large / small


def growth(small: dict[str, dict], large: dict[str, dict]) -> list[dict]:
    rows = []
    for name, first in small.items():
        second = large.get(name)
        if second is None or first.get("status") != "ok" or second.get("status") != "ok":
            continue
        row = {"query": name, "rows": [first.get("rows"), second.get("rows")]}
        for label, key in FACTS:
            row[label] = ratio(fact(first, key), fact(second, key))
        row["time"] = ratio(first["warm"]["medianNanos"], second["warm"]["medianNanos"])
        rows.append(row)
    return rows


def show(value: float | None) -> str:
    return "     -" if value is None else f"{value:6.2f}"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Growth of per-execution setup between scales.")
    parser.add_argument("small")
    parser.add_argument("large")
    parser.add_argument("--json", help="also write the table as JSON")
    args = parser.parse_args(argv)
    rows = growth(load(args.small), load(args.large))
    print("query    heap owners switches morsels   time  rows")
    for row in rows:
        print(
            f"{row['query']:6} {show(row['heap'])} {show(row['owners'])} {show(row['switches'])}"
            f"   {show(row['morsels'])} {show(row['time'])}  {row['rows'][0]}/{row['rows'][1]}"
        )
    if args.json:
        with open(args.json, "w", encoding="utf-8") as handle:
            json.dump(rows, handle, indent=1)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
