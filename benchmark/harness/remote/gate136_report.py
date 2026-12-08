#!/usr/bin/env python3
"""Summarizes the change 136 gate (design D10) from the runner outputs gate136.sh writes.

    gate136_report.py <g136-A dir> <g136-B dir> <g136-C dir>

For every Ladybug4j output file (one per workload and scale) it prints, per operation family, the
geometric means of eager/interpreted and adaptive/interpreted warm medians and, where a native output
exists for the same queries, each mode to native and the per-row slope ``b`` of
``t_ladybug4j = a + b * t_native`` (least squares over the family's queries). It lists every query
whose checksum differs between modes or from native, and flags the D10 rules: an adaptive geometric
mean above 1.05 on any workload, and a family whose eager steady state on typed large is slower than
interpreted beyond 5 %.
"""

from __future__ import annotations

import json
import math
import sys
from pathlib import Path

NOISE = 1.05
FAMILIES = ("group", "agg", "distinct", "topk")


def family(name: str) -> str:
    for suffix in FAMILIES:
        if name.endswith("-" + suffix):
            return suffix
    if name.startswith("q"):
        return "ldbc"
    return "temporal-" + ("control" if name.endswith("_ctl") else "a")


def load(path: Path) -> dict[tuple[str, str], dict]:
    cells = {}
    for query in json.loads(path.read_text())["queries"]:
        cells[(query["name"], query["mode"])] = query
    return cells


def median(cell: dict | None) -> float | None:
    if not cell or cell.get("status") != "ok" or not cell.get("warm"):
        return None
    return cell["warm"]["medianNanos"]


def checksum(cell: dict) -> str | None:
    return cell.get("checksum") if cell.get("orderStable") else cell.get("unorderedChecksum")


def geomean(values: list[float]) -> float | None:
    values = [v for v in values if v and v > 0]
    return math.exp(sum(math.log(v) for v in values) / len(values)) if values else None


def slope(pairs: list[tuple[float, float]]) -> float | None:
    if len(pairs) < 2:
        return None
    n = len(pairs)
    mx = sum(x for x, _ in pairs) / n
    my = sum(y for _, y in pairs) / n
    sxx = sum((x - mx) ** 2 for x, _ in pairs)
    return None if sxx == 0 else sum((x - mx) * (y - my) for x, y in pairs) / sxx


def fmt(value: float | None) -> str:
    return "-" if value is None else f"{value:.3f}"


def report(path: Path, native_path: Path | None, flags: list[str]) -> None:
    cells = load(path)
    native = load(native_path) if native_path and native_path.is_file() else {}
    names = sorted({name for name, _ in cells})
    print(f"\n## {path.parent.name}/{path.stem}")
    mismatches = []
    by_family: dict[str, list[str]] = {}
    for name in names:
        by_family.setdefault(family(name), []).append(name)
        sums = {mode: checksum(cells[(name, mode)]) for mode in ("interpreted", "eager", "adaptive")
                if (name, mode) in cells and cells[(name, mode)].get("status") == "ok"}
        if (name, "native") in native and native[(name, "native")].get("status") == "ok":
            sums["native"] = checksum(native[(name, "native")])
        if len(set(sums.values())) > 1:
            mismatches.append(f"{name}: {sums}")
    print("family | n | eager/interp | adaptive/interp | interp/native | eager/native | b eager")
    for fam, members in sorted(by_family.items()):
        eager, adaptive, interp_native, eager_native, pairs = [], [], [], [], []
        for name in members:
            i = median(cells.get((name, "interpreted")))
            e = median(cells.get((name, "eager")))
            a = median(cells.get((name, "adaptive")))
            n = median(native.get((name, "native")))
            if i and e:
                eager.append(e / i)
            if i and a:
                adaptive.append(a / i)
            if n and i:
                interp_native.append(i / n)
            if n and e:
                eager_native.append(e / n)
                pairs.append((n, e))
        g_eager, g_adaptive = geomean(eager), geomean(adaptive)
        print(f"{fam} | {len(members)} | {fmt(g_eager)} | {fmt(g_adaptive)} | "
              f"{fmt(geomean(interp_native))} | {fmt(geomean(eager_native))} | {fmt(slope(pairs))}")
        if g_adaptive and g_adaptive > NOISE:
            flags.append(f"adaptive regression: {path.stem} {fam} {g_adaptive:.3f}")
        if "large" in path.stem and g_eager and g_eager > NOISE:
            flags.append(f"losing family on typed large: {fam} eager/interpreted {g_eager:.3f}")
    print("checksum mismatches:", "none" if not mismatches else "")
    for line in mismatches:
        print("  " + line)
        flags.append("checksum mismatch: " + line)


def main(argv: list[str]) -> int:
    flags: list[str] = []
    for directory in map(Path, argv[1:]):
        for path in sorted(directory.glob("*.json")):
            stem = path.stem
            if stem.endswith("-native") or not (path.parent / f"{stem}.log").is_file():
                continue
            report(path, path.parent / f"{stem}-native.json", flags)
    print("\n## D10 rules")
    print("\n".join(flags) if flags else "no flag")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
