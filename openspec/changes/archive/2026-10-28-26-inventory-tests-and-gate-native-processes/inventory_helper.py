#!/usr/bin/env python3
"""Throwaway helper for inventory.md (change 26, design D6); not project tooling.

    python3 inventory_helper.py list            # per class: fixture literals and loaders (JSON lines)
    python3 inventory_helper.py count           # class count, to compare with `find ... | wc -l`
    python3 inventory_helper.py verify inventory.md   # every class exactly once, no stale rows

Fixture use is found by grepping each test source for fixture-looking string literals and
for the shared fixture loaders, whose own fixture paths are listed in LOADERS.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]

# Shared loaders and the fixtures they read on behalf of their callers.
LOADERS = {
    "Fixtures": "fixtures/native-v47/<argument>",
    "FormatLedger": "fixtures/native-v47/format-ledger.json",
    "WalFixtures": "fixtures/native-v47/wal/",
    "BinderFixtures": "fixtures/native-v47/catalog/bench-schema-only-db, catalog-manifest.json, binder/",
    "BinderOracleRecords": "fixtures/native-v47/binder/expected.json",
    "PlannerFixtures": "benchmark/harness/workload/queries/, fixtures/native-v47/planner/",
    "OptimizerFixtureDatabase": "fixtures/native-v47/optimizer/",
    "PipelineFixture": "fixtures/native-v47/optimizer/benchmark-small-db, pipeline/",
    "OracleCorpus": "fixtures/native-v47/parser/",
    "ExpressionCases": "fixtures/native-v47/expression/expression-cases.tsv",
    "CatalogFixtures": "fixtures/native-v47/catalog/",
    "NodeScanFixtures": "fixtures/native-v47/node-scan/",
    "CsrFixtures": "fixtures/native-v47/csr-scan/",
    "IndexFixtures": "fixtures/native-v47/indexes/",
    "MidScaleFixtures": "fixtures/native-v47/mid-scale/",
    "OptimizerFixtures": "fixtures/native-v47/optimizer/benchmark-small-db",
    "PageAccessProbe": "fixtures/native-v47/mid-scale/",
    "BoundQueries": "fixtures/native-v47/catalog/bench-schema-only-db (through BinderFixtures)",
    "WalLedger": "fixtures/native-v47/wal/ (through WalFixtures)",
}
LITERAL = re.compile(r'"([^"\n]*)"')
FIXTURE_HINT = re.compile(
    r"native-v47|fixtures/|harness/|-db\b|-db/|\.bin$|manifest\.json|corpus\.yaml|expected\.json"
    r"|\.cypher|\.tsv$|^(catalog|node-scan|csr-scan|indexes|wal|header|primitives|databases"
    r"|mid-scale|optimizer|pipeline|planner|binder|parser|expression|string-kernels)/")
GOLDEN_HINT = re.compile(r"updateGoldens|golden", re.I)


def test_sources() -> list[Path]:
    found = []
    for path in sorted(REPO.glob("*/src/test/**/*Test.java")):
        if path.parts[len(REPO.parts)] in ("ladybug", ".build-cache"):
            continue
        found.append(path)
    return found


def class_name(path: Path) -> str:
    rel = path.relative_to(REPO)
    java = rel.parts.index("java")
    return ".".join(rel.parts[java + 1:])[: -len(".java")].removeprefix(
        "io.github.semyonsinchenko.ladybug4j.")


def describe(path: Path) -> dict:
    text = path.read_text()
    literals = sorted({m for m in LITERAL.findall(text) if FIXTURE_HINT.search(m)})
    loaders = sorted(name for name in LOADERS if re.search(rf"\b{name}\.", text))
    return {
        "subproject": path.relative_to(REPO).parts[0],
        "class": class_name(path),
        "fixtureLiterals": literals,
        "loaders": loaders,
        "golden": bool(GOLDEN_HINT.search(text)),
    }


def verify(inventory: Path) -> int:
    expected = {class_name(p) for p in test_sources()}
    # Only the per-subproject tables classify; later sections reference classes again.
    text = inventory.read_text()
    tables = text[text.index("## Per-subproject tables"):text.index("## Permanent compatibility suite")]
    rows = re.findall(r"^\| `([A-Za-z0-9_.$]+)` \|", tables, re.M)
    problems = []
    seen = {}
    for row in rows:
        seen[row] = seen.get(row, 0) + 1
    problems += [f"listed {n} times: {name}" for name, n in sorted(seen.items()) if n > 1]
    problems += [f"stale row, no such class: {name}" for name in sorted(set(seen) - expected)]
    problems += [f"missing from inventory: {name}" for name in sorted(expected - set(seen))]
    for problem in problems:
        print(problem)
    print(f"{len(expected)} classes, {len(rows)} rows, {len(problems)} problems")
    return 1 if problems else 0


def main() -> int:
    command = sys.argv[1:2]
    if command == ["list"]:
        for path in test_sources():
            print(json.dumps(describe(path)))
        return 0
    if command == ["count"]:
        print(len(test_sources()))
        return 0
    if command == ["verify"] and len(sys.argv) == 3:
        return verify(Path(sys.argv[2]))
    raise SystemExit(__doc__)


if __name__ == "__main__":
    sys.exit(main())
