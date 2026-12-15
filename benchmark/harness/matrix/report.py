#!/usr/bin/env python3
"""Report of one or more matrix results directories (see matrix.py).

For every workload and worker count the report lists per query the native and Ladybug4j warm
medians (the median of the per-fork medians), their ratio, the slowest-to-fastest fork-median
ratio of each side, rows and checksum agreement with native, peak RSS and heap allocation per
execution. A ratio needs a native cell of the same workload and worker count from the same
results directory (one session) and equal order-insensitive checksums; a disagreement is listed
and kept out of every geomean. A noise cell (a cell that differs from another only by its label)
gives the same-session noise band. Queries are split by native's warm median into a fixed-cost
group (below `--fixed-below`, default 2 ms) and a data group, and every geomean is given for both:
a fixed-cost query measures per-execution setup, not work that grows with data. The fixed-cost
group also gets an engine-window geomean: Ladybug4j's time until production ended (from the runner's
phase split), which leaves out the client's Arrow import as native's execute-until-materialized
window does.

    report.py <results dir> [<results dir> ...] [--out <file.md>] [--json <file>] [--fixed-below 2ms]
"""

from __future__ import annotations

import argparse
import json
import math
import statistics
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import harness_config  # noqa: E402

SPREAD = harness_config.get("session.noise.spread")
DRIFT = harness_config.get("session.noise.medianDrift")
FORK_SPREAD_FLAG = harness_config.get("matrix.forkSpread.flagAbove")


def millis_text(value: str) -> float:
    text = value.strip()
    if text.endswith("ms"):
        return float(text[:-2])
    if text.endswith("s"):
        return float(text[:-1]) * 1000
    return float(text)


def geomean(values: list[float]) -> float | None:
    values = [v for v in values if v and v > 0]
    if not values:
        return None
    return math.exp(sum(math.log(v) for v in values) / len(values))


def load_cell(directory: Path) -> dict:
    cell = json.loads((directory / "cell.json").read_text())
    queries: dict[str, dict] = {}
    rounds = sorted(directory.glob("round-*.json"))
    rounds = [r for r in rounds if not r.name.endswith(".failed.json")]
    for path in rounds:
        try:
            document = json.loads(path.read_text())
        except json.JSONDecodeError:
            continue
        for entry in document.get("queries", []):
            record = queries.setdefault(entry["name"], {"forks": [], "rows": set(), "checksums": set(),
                                                        "statuses": [], "rss": [], "alloc": [], "p95": [],
                                                        "engine": []})
            record["statuses"].append(entry.get("status"))
            if entry.get("status") != "ok":
                continue
            warm = entry.get("warm") or {}
            record["forks"].extend(warm.get("forkMedianNanos") or [])
            # The engine window: per fork, the median time until production ended.
            for split in entry.get("phaseSplit") or []:
                produced = (split or {}).get("producedNanos")
                if produced:
                    record["engine"].append(statistics.median(produced))
            if warm.get("p95Nanos"):
                record["p95"].append(warm["p95Nanos"])
            record["rows"].add(entry.get("rows"))
            record["checksums"].add(entry.get("unorderedChecksum"))
            for memory in entry.get("memory") or []:
                if memory.get("peakRssBytes"):
                    record["rss"].append(memory["peakRssBytes"])
                if memory.get("heapAllocatedBytesPerExecution") is not None:
                    record["alloc"].append(memory["heapAllocatedBytesPerExecution"])
    return {"cell": cell, "queries": queries, "rounds": len(rounds)}


def summary(record: dict | None) -> dict | None:
    if not record or not record["forks"]:
        return None
    forks = record["forks"]
    median = statistics.median(forks)
    return {"median": median, "forks": len(forks),
            "runSpread": (statistics.median(record["p95"]) - median) / median
            if record["p95"] and median > 0 else None,
            "spread": max(forks) / min(forks) if min(forks) > 0 else None,
            "rows": sorted(r for r in record["rows"] if r is not None),
            "checksum": next(iter(record["checksums"])) if len(record["checksums"]) == 1 else None,
            "checksumsDiffer": len(record["checksums"]) > 1,
            "rss": statistics.median(record["rss"]) if record["rss"] else None,
            "alloc": statistics.median(record["alloc"]) if record["alloc"] else None,
            "engineMedian": statistics.median(record["engine"]) if record["engine"] else None,
            "statuses": sorted({s for s in record["statuses"] if s})}


def key_of(cell: dict) -> tuple:
    return (cell["workload"], int(cell["threads"]))


def variant_of(cell: dict) -> str:
    if cell["engine"] == "native":
        return "native"
    name = cell.get("mode", "interpreted")
    if cell.get("tree", "head") != "head":
        name += "@" + cell["tree"]
    for option, value in sorted(cell.get("engineOptions", {}).items()):
        name += f"[{option}={value}]"
    if cell.get("label"):
        name += "#" + cell["label"]
    return name


def build(results: list[Path], fixed_below_ms: float) -> dict:
    report = {"sessions": [], "groups": []}
    for root in results:
        cells = [load_cell(d) for d in sorted((root / "cells").glob("*")) if (d / "cell.json").exists()]
        report["sessions"].append({"root": str(root), "cells": len(cells)})
        groups: dict[tuple, dict] = {}
        for loaded in cells:
            groups.setdefault(key_of(loaded["cell"]), {})[variant_of(loaded["cell"])] = loaded
        for (workload, threads), variants in sorted(groups.items()):
            native = variants.get("native")
            names = sorted({q for v in variants.values() for q in v["queries"]})
            rows = []
            for name in names:
                base = summary(native["queries"].get(name)) if native else None
                row = {"query": name, "native": base, "variants": {}}
                for variant, loaded in sorted(variants.items()):
                    if variant == "native":
                        continue
                    own = summary(loaded["queries"].get(name))
                    entry = {"summary": own, "ratio": None, "problem": None}
                    if own is None:
                        statuses = loaded["queries"].get(name, {}).get("statuses", [])
                        entry["problem"] = "no ok fork" + (f" ({', '.join(sorted(set(map(str, statuses))))})"
                                                           if statuses else "")
                    elif base is None:
                        entry["problem"] = "unpaired"
                    elif own["checksumsDiffer"] or base["checksumsDiffer"]:
                        entry["problem"] = "checksum differs between forks"
                    elif own["checksum"] != base["checksum"] or own["rows"] != base["rows"]:
                        entry["problem"] = (f"disagrees with native: rows {own['rows']} vs {base['rows']}, "
                                            f"checksum {own['checksum']} vs {base['checksum']}")
                    else:
                        entry["ratio"] = own["median"] / base["median"]
                        if own.get("engineMedian"):
                            entry["engineRatio"] = own["engineMedian"] / base["median"]
                    row["variants"][variant] = entry
                row["group"] = (None if base is None else
                                "fixed" if base["median"] / 1e6 < fixed_below_ms else "data")
                rows.append(row)
            means = geomeans(rows)
            twins = [v for k, v in means.items() if "#noise / " in k]
            stable = None if not twins else all(abs(t["all"]["geomean"] - 1) <= DRIFT for t in twins)
            for row in rows:
                for entry in row["variants"].values():
                    entry["noisy"] = noisy(entry.get("summary"), row["native"], stable)
            report["groups"].append({"session": str(root), "workload": workload, "threads": threads,
                                     "variants": sorted(v for v in variants if v != "native"),
                                     "rounds": {v: l["rounds"] for v, l in variants.items()}, "rows": rows,
                                     "geomeans": means, "stable": stable})
    return report


def noisy(own: dict | None, base: dict | None, stable: bool | None) -> list[str]:
    """Why a ratio is labelled noisy under the harness noise rule; empty when it is not."""
    reasons = []
    if stable is False:
        reasons.append("unstable session")
    for side, summary in (("ladybug4j", own), ("native", base)):
        if not summary:
            continue
        if summary["runSpread"] is not None and summary["runSpread"] > SPREAD:
            reasons.append(f"{side} spread {summary['runSpread']:.2f}")
        if summary["spread"] is not None and summary["spread"] > FORK_SPREAD_FLAG:
            reasons.append(f"{side} fork spread {summary['spread']:.2f}")
    return reasons


def geomeans(rows: list[dict]) -> dict:
    result = {}
    variants = sorted({v for r in rows for v in r["variants"]})
    for variant in variants:
        values = {"all": [], "fixed": [], "data": [], "fixed, engine window": []}
        for row in rows:
            entry = row["variants"].get(variant, {})
            ratio = entry.get("ratio")
            if ratio:
                values["all"].append(ratio)
                if row["group"]:
                    values[row["group"]].append(ratio)
                if row["group"] == "fixed" and entry.get("engineRatio"):
                    values["fixed, engine window"].append(entry["engineRatio"])
        result[variant] = {k: {"geomean": geomean(v), "n": len(v)} for k, v in values.items()
                           if v or k != "fixed, engine window"}
    # Same-session noise: a labelled variant against its unlabelled twin; a variant with engine
    # options against the same tree and mode without them.
    for variant in variants:
        if "#" not in variant:
            continue
        twin = variant.split("#", 1)[0].split("[", 1)[0]
        if twin not in variants:
            continue
        pairs = []
        for row in rows:
            a = (row["variants"].get(variant) or {}).get("summary")
            b = (row["variants"].get(twin) or {}).get("summary")
            if a and b:
                pairs.append(a["median"] / b["median"])
        if pairs:
            result[f"{variant} / {twin}"] = {"all": {"geomean": geomean(pairs), "n": len(pairs),
                                                     "min": min(pairs), "max": max(pairs)}}
    return result


def ms(nanos: float | None) -> str:
    if nanos is None:
        return "-"
    value = nanos / 1e6
    return f"{value:.3f}" if value < 1 else f"{value:.2f}" if value < 100 else f"{value:.0f}"


def num(value: float | None, digits: int = 2) -> str:
    return "-" if value is None else f"{value:.{digits}f}"


def markdown(report: dict, fixed_below_ms: float) -> str:
    lines = ["# Matrix report", ""]
    lines.append(f"Fixed-cost group: native warm median below {fixed_below_ms:g} ms; data group: the rest. "
                 "Times are medians of per-fork medians in ms; spread is slowest/fastest fork median; "
                 "ratio is Ladybug4j/native from the same session; * marks a ratio the noise rule labels "
                 f"noisy (run spread above {SPREAD:g}, fork spread above {FORK_SPREAD_FLAG:g}, or an "
                 f"unstable session: noise twin geomean off 1 by more than {DRIFT:g}).")
    lines.append("")
    for group in report["groups"]:
        lines.append(f"## {group['workload']}, {group['threads']} worker(s)")
        lines.append("")
        verdict = {None: "no noise cell", True: "stable", False: "unstable"}[group["stable"]]
        lines.append(f"Session `{group['session']}` ({verdict}); rounds per variant: "
                     + ", ".join(f"{k} {v}" for k, v in sorted(group["rounds"].items())))
        lines.append("")
        for variant, values in group["geomeans"].items():
            parts = [f"{k} {num(v['geomean'])} (n={v['n']})" for k, v in values.items()]
            if "min" in values.get("all", {}):
                parts.append(f"range {num(values['all']['min'])}-{num(values['all']['max'])}")
            lines.append(f"- geomean {variant}: " + ", ".join(parts))
        lines.append("")
        header = ["query", "group", "rows", "native ms", "spread"]
        for variant in group["variants"]:
            header += [f"{variant} ms", "spread", "ratio"]
        header += ["RSS MB n/j", "alloc/exec KB"]
        lines.append("| " + " | ".join(header) + " |")
        lines.append("|" + "---|" * len(header))
        problems = []
        for row in group["rows"]:
            base = row["native"]
            cells = [row["query"], row["group"] or "-", ",".join(map(str, base["rows"])) if base else "-",
                     ms(base["median"]) if base else "-", num(base["spread"]) if base else "-"]
            rss_j, alloc = None, None
            for variant in group["variants"]:
                entry = row["variants"].get(variant) or {}
                own = entry.get("summary")
                ratio = num(entry.get("ratio"))
                if entry.get("ratio") and entry.get("noisy"):
                    ratio += "*"
                cells += [ms(own["median"]) if own else "-", num(own["spread"]) if own else "-", ratio]
                if entry.get("problem"):
                    problems.append(f"- {row['query']} {variant}: {entry['problem']}")
                if own and rss_j is None:
                    rss_j, alloc = own["rss"], own["alloc"]
            cells.append(f"{num(base['rss'] / 2**20 if base and base['rss'] else None, 0)}/"
                         f"{num(rss_j / 2**20 if rss_j else None, 0)}")
            cells.append(num(alloc / 1024 if alloc is not None else None, 1))
            lines.append("| " + " | ".join(cells) + " |")
        if problems:
            lines += ["", "Excluded from ratios:", *problems]
        lines.append("")
    return "\n".join(lines) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("results", nargs="+", type=Path)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--json", type=Path)
    parser.add_argument("--fixed-below", default="2ms")
    args = parser.parse_args()
    fixed = millis_text(args.fixed_below)
    report = build(args.results, fixed)
    text = markdown(report, fixed)
    if args.out:
        args.out.write_text(text, encoding="utf-8")
    else:
        sys.stdout.write(text)
    if args.json:
        args.json.write_text(json.dumps(report, indent=1, default=list) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
