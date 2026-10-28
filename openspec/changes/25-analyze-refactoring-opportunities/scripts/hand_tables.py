"""Hand inventories copied into data/ after mechanical checks.

- scripts/judgments/oracle-implementations.tsv -> data/oracle-implementations.tsv
- scripts/judgments/contract-facts.tsv -> data/contract-facts.tsv

Every `path:line` (or `path:line-line`) reference must name an existing file and a line
inside it. For the contract facts, every constant of the source enums for logical types,
compression codecs, and index kinds must have a row (task 4.1).
"""

import os
import re

from shared import CHANGE_DIR, REPO, write_tsv

COMMAND = "python3 scripts/hand_tables.py"
JUDGMENTS = os.path.join(CHANGE_DIR, "scripts", "judgments")
REFERENCE_RE = re.compile(r"([\w./-]+\.java):(\d+)(?:-(\d+))?")
SOURCE = "src/main/java/io/github/semyonsinchenko/ladybug4j"

# (fact_id prefix, source file, regex for one constant or kind declaration)
COVERAGE = [
    ("TYPE-", f"common/{SOURCE}/common/types/LogicalTypeId.java", r"^\s{2}([A-Z][A-Z0-9_]*)\("),
    ("TYPE-PHYS-", f"common/{SOURCE}/common/types/PhysicalTypeId.java", r"^\s{2}([A-Z][A-Z0-9_]*)\("),
    ("CODEC-", f"storage/{SOURCE}/storage/Codecs.java", r"public static final int ([A-Z][A-Z0-9_]*) = \d+;"),
    ("INDEX-", f"storage/{SOURCE}/storage/IndexStorageInfo.java", r"^\s{2}record ([A-Z][a-z]+)\("),
    ("INDEX-CONSTRAINT-", f"storage/{SOURCE}/storage/IndexConstraintType.java", r"^\s{2}([A-Z][A-Z0-9_]*)\("),
    ("INDEX-DEFINITION-", f"storage/{SOURCE}/storage/IndexDefinitionType.java", r"^\s{2}([A-Z][A-Z0-9_]*)\("),
    ("INDEX-ACCESS-", f"storage/{SOURCE}/storage/IndexAccessMode.java", r"^\s{2}([A-Z][A-Z0-9_]*)\s*[,;(]?\s*$"),
]


def read_rows(name):
    with open(os.path.join(JUDGMENTS, name), encoding="utf-8") as source:
        lines = [line.rstrip("\n").split("\t") for line in source if not line.startswith("#") and line.strip()]
    return lines[0], lines[1:]


def line_count(path, cache={}):
    if path not in cache:
        full = os.path.join(REPO, path)
        if not os.path.isfile(full):
            cache[path] = None
        else:
            with open(full, encoding="utf-8") as source:
                cache[path] = sum(1 for _ in source)
    return cache[path]


def check_references(name, header, rows):
    problems = []
    for row in rows:
        if len(row) != len(header):
            problems.append(f"{name}: {len(row)} cells, expected {len(header)}: {row[:2]}")
            continue
        for cell in row:
            for path, first, last in REFERENCE_RE.findall(cell):
                count = line_count(path)
                end = int(last or first)
                if count is None:
                    problems.append(f"{name}: missing file {path}")
                elif not 1 <= int(first) <= end <= count:
                    problems.append(f"{name}: {path}:{first} outside 1..{count}")
    return problems


def check_coverage(rows, fact_column):
    problems = []
    fact_ids = {row[fact_column] for row in rows}
    for prefix, path, pattern in COVERAGE:
        with open(os.path.join(REPO, path), encoding="utf-8") as source:
            constants = re.findall(pattern, source.read(), re.MULTILINE)
        if not constants:
            problems.append(f"no constants found in {path}")
        for constant in constants:
            if f"{prefix}{constant}".upper() not in {f.upper() for f in fact_ids}:
                problems.append(f"contract-facts.tsv: no row {prefix}{constant} for {path}")
    return problems


def main():
    problems = []
    tables = {}
    for name in ("oracle-implementations.tsv", "contract-facts.tsv"):
        header, rows = read_rows(name)
        problems += check_references(name, header, rows)
        tables[name] = (header, rows)
    header, rows = tables["contract-facts.tsv"]
    problems += check_coverage(rows, header.index("fact_id"))
    if problems:
        raise SystemExit("\n".join(problems))
    for name, (header, rows) in tables.items():
        write_tsv(name, COMMAND, header, rows)


if __name__ == "__main__":
    main()
