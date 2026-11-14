#!/usr/bin/env python3
"""The typed experiment dataset of change 124.1 (design D13): generator and query files, stdlib only.

One node table `T` with a column per supported type family and one relationship table `E(FROM T TO
T)` with typed properties. Every value comes from one seeded `random.Random`, row by row, so a
scale's CSV is byte-identical on every run. Numeric and temporal values are uniform over fixed
ranges, so a filter's threshold is computed from the range; `sl` starts with the zero-padded row
ID, so its filters are exact.

    generate.py csv --scale tiny --out <dir>     write T.csv and E.csv
    generate.py queries                          rewrite the committed query files
"""

from __future__ import annotations

import argparse
import json
import random
import sys
from fractions import Fraction
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
QUERIES = REPO / "benchmark/harness/workload/types"
SEED = 1241
SCALES = {"tiny": (10_000, 4), "small": (1_000_000, 4), "medium": (10_000_000, 2),
          "large": (50_000_000, 2)}
# Scales with only the core query file: change 124.10 measures `large` on the core shapes only.
CORE_ONLY_SCALES = ("large",)
EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
DATE_BASE = date(1990, 1, 1)
DATE_DAYS = 365 * 35
TS_BASE = int(datetime(2000, 1, 1, tzinfo=timezone.utc).timestamp())
TS_SECONDS = 30 * 365 * 86400
STRINGS = [f"s{i:02d}" for i in range(100)]

# Integer columns: (name, Ladybug type, low inclusive, high exclusive).
INTEGERS = [("i8", "INT8", -100, 100), ("i16", "INT16", -30_000, 30_000),
            ("i32", "INT32", -1_000_000_000, 1_000_000_000),
            ("i64", "INT64", -10**15, 10**15), ("u8", "UINT8", 0, 200),
            ("u16", "UINT16", 0, 60_000), ("u32", "UINT32", 0, 4_000_000_000),
            ("u64", "UINT64", 0, 18 * 10**18), ("i128", "INT128", -10**30, 10**30)]
# Fractional columns: (name, type, low, high, decimals of the CSV text).
FRACTIONS = [("f", "FLOAT", -1000.0, 1000.0, 3), ("d", "DOUBLE", -1e6, 1e6, 6)]
# Decimals: (name, type, low integer, high integer, scale).
DECIMALS = [("dec18", "DECIMAL(18,4)", -10**12, 10**12, 4),
            ("dec38", "DECIMAL(38,10)", -10**25, 10**25, 10)]
NULLED = ["i64", "d", "dec18", "sl"]
NULL_FRACTION = 0.1

SCHEMA = (
    "CREATE NODE TABLE T(id INT64, bucket INT8, b BOOL, "
    + ", ".join(f"{name} {kind}" for name, kind, *_ in INTEGERS) + ", "
    + ", ".join(f"{name} {kind}" for name, kind, *_ in FRACTIONS) + ", "
    + ", ".join(f"{name} {kind}" for name, kind, *_ in DECIMALS) + ", "
    "dt DATE, ts TIMESTAMP, tsns TIMESTAMP_NS, ss STRING, sl STRING, li INT64[], arr DOUBLE[4], "
    "st STRUCT(a INT64, b STRING), mp MAP(STRING, INT64), i64n INT64, dn DOUBLE, "
    "dec18n DECIMAL(18,4), sln STRING, PRIMARY KEY(id));\n"
    "CREATE REL TABLE E(FROM T TO T, w INT64, x DOUBLE, ts TIMESTAMP, s STRING);\n")


def decimal_text(value: int, scale: int) -> str:
    sign = "-" if value < 0 else ""
    digits = str(abs(value)).rjust(scale + 1, "0")
    return f"{sign}{digits[:-scale]}.{digits[-scale:]}"


def fixed(value: float, digits: int) -> str:
    """`value` with `digits` decimals, never a negative zero: native v0.22.1 top-k keeps or drops a
    `-0.0` key depending on thread timing (its key encoder sorts it before every negative value, its
    boundary filter compares with IEEE `<`), so the data must not contain one."""
    text = f"{value:.{digits}f}"
    return text[1:] if text.startswith("-") and float(text) == 0 else text


def ts_text(seconds: int, nanos: int | None = None) -> str:
    text = (EPOCH + timedelta(seconds=seconds)).strftime("%Y-%m-%d %H:%M:%S")
    return text if nanos is None else f"{text}.{nanos:09d}"


def long_string(row: int, rng: random.Random) -> str:
    return f"{row:012d}-{rng.getrandbits(112):028x}"


def generate(scale: str, out: Path) -> dict:
    """Writes T.csv and E.csv for `scale` into `out`; returns the row counts."""
    nodes, degree = SCALES[scale]
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(SEED)
    rand, randrange = rng.random, rng.randrange
    with (out / "T.csv").open("w", newline="\n") as csv:
        for row in range(nodes):
            fields = [str(row), str(randrange(100)), "true" if rand() < 0.5 else "false"]
            fields += [str(randrange(low, high)) for _, _, low, high in INTEGERS]
            fields += [fixed(low + (high - low) * rand(), digits)
                       for _, _, low, high, digits in FRACTIONS]
            fields += [decimal_text(randrange(low, high), scale_)
                       for _, _, low, high, scale_ in DECIMALS]
            fields.append((DATE_BASE + timedelta(days=randrange(DATE_DAYS))).isoformat())
            fields.append(ts_text(TS_BASE + randrange(TS_SECONDS)))
            fields.append(ts_text(TS_BASE + randrange(TS_SECONDS), randrange(10**9)))
            fields.append(STRINGS[randrange(100)])
            fields.append(long_string(row, rng))
            fields.append("[" + ",".join(str(randrange(-1000, 1000))
                                         for _ in range(randrange(9))) + "]")
            fields.append("[" + ",".join(fixed(rand() * 2 - 1, 6) for _ in range(4)) + "]")
            fields.append(f"{{a: {randrange(-1000, 1000)}, b: s{randrange(1000):03d}}}")
            fields.append("{" + ", ".join(f"k{key}={randrange(-1000, 1000)}" for key in
                                          sorted(rng.sample(range(10), randrange(4)))) + "}")
            nulls = [rand() < NULL_FRACTION for _ in NULLED]
            fields.append("" if nulls[0] else str(randrange(-10**15, 10**15)))
            fields.append("" if nulls[1] else fixed(-1e6 + 2e6 * rand(), 6))
            fields.append("" if nulls[2] else decimal_text(randrange(-10**12, 10**12), 4))
            fields.append("" if nulls[3] else long_string(row, rng))
            csv.write("|".join(fields) + "\n")
    with (out / "E.csv").open("w", newline="\n") as csv:
        for source in range(nodes):
            for _ in range(degree):
                csv.write(f"{source}|{randrange(nodes)}|{randrange(-10**15, 10**15)}|"
                          f"{fixed(-1e6 + 2e6 * rand(), 6)}|"
                          f"{ts_text(TS_BASE + randrange(TS_SECONDS))}|"
                          f"{STRINGS[randrange(100)]}\n")
    return {"nodes": nodes, "edges": nodes * degree}


def copy_statements(csv_dir: Path) -> str:
    return (f"COPY T FROM '{csv_dir / 'T.csv'}' (DELIM='|', HEADER=false);\n"
            f"COPY E FROM '{csv_dir / 'E.csv'}' (DELIM='|', HEADER=false);\n")


# ---- queries ----


def fraction_point(low, high, p: float):
    """The point at fraction `p` of [low, high), exact for integer bounds."""
    if isinstance(low, int) and isinstance(high, int):
        part = Fraction(p).limit_denominator(1000)
        return low + (high - low) * part.numerator // part.denominator
    return low + (high - low) * p


def literal(column: str, p: float, nodes: int) -> str | None:
    """A literal `v` of `column`'s type with `column < v` selecting about fraction `p`."""
    for name, kind, low, high in INTEGERS:
        if name == column:
            return f"CAST({fraction_point(low, high, p)} AS {kind})"
    if column == "i64n":
        return str(fraction_point(-10**15, 10**15, p))
    for name, kind, low, high, _ in FRACTIONS:
        if name == column:
            return f"CAST({fraction_point(low, high, p):.3f} AS {kind})"
    if column == "dn":
        return f"{fraction_point(-1e6, 1e6, p):.3f}"
    for name, kind, low, high, scale in DECIMALS + [("dec18n", "DECIMAL(18,4)", -10**12,
                                                      10**12, 4)]:
        if name == column:
            # Whole units, cast from an integer: every threshold of these ranges is one.
            units = fraction_point(low, high, p) // 10**scale
            return f"CAST({units} AS {kind})"
    if column == "dt":
        return f"date('{(DATE_BASE + timedelta(days=int(DATE_DAYS * p))).isoformat()}')"
    if column == "ts":
        return f"timestamp('{ts_text(TS_BASE + int(TS_SECONDS * p))}')"
    if column == "tsns":
        return f"CAST('{ts_text(TS_BASE + int(TS_SECONDS * p), 0)}' AS TIMESTAMP_NS)"
    if column == "ss":
        return f"'{STRINGS[int(100 * p)]}'"
    if column in ("sl", "sln"):
        return f"'{int(nodes * p):012d}'"
    return None


NUMERIC = [name for name, *_ in INTEGERS] + [name for name, *_ in FRACTIONS] + \
    [name for name, *_ in DECIMALS] + ["i64n", "dn", "dec18n"]
TEMPORAL = ["dt", "ts", "tsns"]
STRING = ["ss", "sl", "sln"]
SCALAR = NUMERIC + TEMPORAL + STRING
CORE = ("scan", "filter-10", "expr", "group", "extend")
DECIMAL_COLUMNS = ("dec18", "dec38", "dec18n")
UNSIGNED = ("u8", "u16", "u32", "u64")
FLOATING = ("f", "d", "dn")


def expression(column: str, nodes: int) -> str | None:
    """A depth-4 predicate without overflow: modulo and range bounds for integers, arithmetic
    for fractional and decimal values, two bounds and an inequality for temporal values."""
    lo, hi = literal(column, 0.1, nodes), literal(column, 0.9, nodes)
    if column in [name for name, *_ in INTEGERS] + ["i64n"]:
        return f"n.{column} % 7 <> 3 AND n.{column} > {lo} AND n.{column} < {hi}"
    if column in ("f", "d", "dn"):
        return f"n.{column} * 2.0 + 1.0 > {lo} * 2.0 AND n.{column} - 3.0 < {hi}"
    if column in ("dec18", "dec38", "dec18n"):
        return f"n.{column} + n.{column} > {lo} AND n.{column} < {hi}"
    if column in TEMPORAL:
        return f"n.{column} > {lo} AND n.{column} < {hi} AND n.{column} <> {lo}"
    return None


def queries(scale: str) -> list[dict]:
    nodes, _ = SCALES[scale]
    found = []

    def add(name: str, cypher: str, shape: str) -> None:
        found.append({"name": name, "cypher": cypher, "shape": shape})

    for column in ["b", *SCALAR]:
        decimal = column in DECIMAL_COLUMNS
        if decimal:
            # v0.22.1 binds no count, min, max, or sum over DECIMAL (native Binder exception).
            add(f"{column}-scan", f"MATCH (n:T) WHERE n.{column} IS NOT NULL RETURN count(*)",
                "scan")
        else:
            add(f"{column}-scan", f"MATCH (n:T) RETURN count(n.{column})", "scan")
        if column == "b":
            add("b-filter-50", "MATCH (n:T) WHERE n.b = true RETURN count(*)", "filter-50")
            add("b-group", "MATCH (n:T) RETURN n.bucket, count(n.b) ORDER BY n.bucket", "group")
            continue
        for percent in (1, 10, 50):
            add(f"{column}-filter-{percent}",
                f"MATCH (n:T) WHERE n.{column} < {literal(column, percent / 100, nodes)} "
                "RETURN count(*)", f"filter-{percent}")
        predicate = expression(column, nodes)
        if predicate:
            add(f"{column}-expr", f"MATCH (n:T) WHERE {predicate} RETURN count(*)", "expr")
        add(f"{column}-topk", f"MATCH (n:T) RETURN n.{column} ORDER BY n.{column} LIMIT 10",
            "topk")
        if decimal:
            continue
        # A sum over an unsigned column is UINT128, which the result checksum does not define.
        summed = column in NUMERIC and column not in UNSIGNED
        aggregates = f"min(n.{column}), max(n.{column})" + (f", sum(n.{column})" if summed else "")
        add(f"{column}-agg", f"MATCH (n:T) RETURN {aggregates}", "agg")
        # A parallel floating-point sum depends on the order of addition, in native too; min and
        # max are exact in any order.
        if column in FLOATING:
            group = f"min(n.{column}), max(n.{column})"
        else:
            group = f"sum(n.{column})" if summed else f"max(n.{column})"
        add(f"{column}-group", f"MATCH (n:T) RETURN n.bucket, {group} ORDER BY n.bucket", "group")
        add(f"{column}-distinct", f"MATCH (n:T) RETURN count(DISTINCT n.{column})", "distinct")
    for column in ("li", "arr", "st", "mp"):
        add(f"{column}-scan", f"MATCH (n:T) RETURN count(n.{column})", "scan")
    add("li-nested-size", "MATCH (n:T) WHERE size(n.li) > 4 RETURN count(*)", "nested")
    add("li-nested-contains", "MATCH (n:T) WHERE list_contains(n.li, 7) RETURN count(*)",
        "nested")
    add("arr-nested-element", "MATCH (n:T) WHERE n.arr[1] < -0.8 RETURN count(*)", "nested")
    add("st-nested-field", "MATCH (n:T) WHERE n.st.a < -800 RETURN count(*)", "nested")
    add("mp-nested-lookup", "MATCH (n:T) WHERE size(map_extract(n.mp, 'k3')) > 0 "
        "RETURN count(*)", "nested")
    edge = {"w": str(fraction_point(-10**15, 10**15, 0.1)),
            "x": f"{fraction_point(-1e6, 1e6, 0.1):.3f}",
            "ts": f"timestamp('{ts_text(TS_BASE + int(TS_SECONDS * 0.1))}')",
            "s": f"'{STRINGS[10]}'"}
    for prop, value in edge.items():
        add(f"e{prop}-extend", f"MATCH (a:T)-[e:E]->(b:T) WHERE e.{prop} < {value} "
            "RETURN count(*)", "extend")
    return found


def threshold(column: str, p: float, nodes: int):
    """The Python value of `column`'s filter threshold at fraction `p`, comparable with the CSV
    text of that column as `parse` reads it (the offline selectivity check)."""
    for name, _, low, high in INTEGERS:
        if name == column:
            return fraction_point(low, high, p)
    if column == "i64n":
        return fraction_point(-10**15, 10**15, p)
    for name, _, low, high, _ in FRACTIONS:
        if name == column:
            return float(f"{fraction_point(low, high, p):.3f}")
    if column == "dn":
        return float(f"{fraction_point(-1e6, 1e6, p):.3f}")
    for name, _, low, high, scale in DECIMALS + [("dec18n", "", -10**12, 10**12, 4)]:
        if name == column:
            return Fraction(fraction_point(low, high, p) // 10**scale)
    if column == "dt":
        return (DATE_BASE + timedelta(days=int(DATE_DAYS * p))).isoformat()
    if column == "ts":
        return ts_text(TS_BASE + int(TS_SECONDS * p))
    if column == "tsns":
        return ts_text(TS_BASE + int(TS_SECONDS * p), 0)
    if column == "ss":
        return STRINGS[int(100 * p)]
    if column in ("sl", "sln"):
        return f"{int(nodes * p):012d}"
    raise KeyError(column)


def parse(column: str, text: str):
    """A CSV field of `column` as a value comparable with `threshold`; None for null."""
    if text == "":
        return None
    if column in [name for name, *_ in INTEGERS] + ["i64n"]:
        return int(text)
    if column in ("f", "d", "dn"):
        return float(text)
    if column in DECIMAL_COLUMNS:
        return Fraction(text)
    return text


def selectivity_problems(scale: str = "tiny") -> list[str]:
    """Generates `scale` into a scratch directory and checks every `filter-p` query's threshold
    against the generated values: the long string column selects exactly p of the nodes, every
    other column p of its non-null values within two percentage points."""
    import tempfile

    nodes, _ = SCALES[scale]
    columns = ["id", "bucket", "b", *(n for n, *_ in INTEGERS), *(n for n, *_ in FRACTIONS),
               *(n for n, *_ in DECIMALS), "dt", "ts", "tsns", "ss", "sl", "li", "arr", "st",
               "mp", "i64n", "dn", "dec18n", "sln"]
    with tempfile.TemporaryDirectory(prefix="types-selectivity-") as scratch:
        generate(scale, Path(scratch))
        values = {column: [] for column in SCALAR}
        with (Path(scratch) / "T.csv").open() as csv:
            for line in csv:
                fields = split_fields(line.rstrip("\n"))
                row = dict(zip(columns, fields))
                for column in SCALAR:
                    values[column].append(parse(column, row[column]))
    problems = []
    for column in SCALAR:
        present = [value for value in values[column] if value is not None]
        for percent in (1, 10, 50):
            limit = threshold(column, percent / 100, nodes)
            passed = sum(1 for value in present if value < limit)
            if column == "sl":
                if passed != nodes * percent // 100:
                    problems.append(f"types {scale}: {column}-filter-{percent} selects {passed} "
                                    f"rows, expected exactly {nodes * percent // 100}")
            elif abs(passed / len(present) - percent / 100) > 0.02:
                problems.append(f"types {scale}: {column}-filter-{percent} selects "
                                f"{passed / len(present):.4f} of non-null values, expected "
                                f"{percent / 100} within 0.02")
    return problems


def split_fields(line: str) -> list[str]:
    """Splits a T.csv line on '|' outside brackets and braces (nested values contain no '|')."""
    return line.split("|")


def write_queries() -> list[Path]:
    QUERIES.mkdir(parents=True, exist_ok=True)
    written = []
    for scale in SCALES:
        entries = queries(scale)
        for suffix, chosen in (("", entries), ("-core", [e for e in entries
                                                        if e["shape"] in CORE])):
            if suffix == "" and scale in CORE_ONLY_SCALES:
                continue
            path = QUERIES / f"types-{scale}{suffix}.queries.json"
            document = {"schema": "ladybug4j.benchmark-queries/1",
                        "queries": [{"name": e["name"], "cypher": e["cypher"]} for e in chosen]}
            path.write_text(json.dumps(document, indent=2) + "\n")
            written.append(path)
    return written


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    csv = commands.add_parser("csv")
    csv.add_argument("--scale", choices=sorted(SCALES), required=True)
    csv.add_argument("--out", type=Path, required=True)
    commands.add_parser("queries")
    args = parser.parse_args()
    if args.command == "csv":
        print(json.dumps(generate(args.scale, args.out)))
    else:
        for path in write_queries():
            print(f"wrote {path.relative_to(REPO)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
