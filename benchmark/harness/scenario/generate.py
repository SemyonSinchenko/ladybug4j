#!/usr/bin/env python3
"""The scenario dataset of change 006: one graph for the workloads beyond joins, stdlib only.

One node table `Account` and one relationship table `Transfer` (schema in SCHEMA). Sixteen hub
accounts (ids 0-15, `hub = true`) send `hubEdges` transfers each; every other account sends 1 to
15 (8 on average). Targets are uniform over all accounts. Every value comes from one seeded
`random.Random`, row by row, and no floating-point value reaches an output byte (DOUBLE columns
are written as exact decimal text of integers), so the CSV files are byte-identical on every run.

Columns that steer selectivity: `Transfer.u` is uniform over [0, 1,000,000), so `u < 100` keeps
10^-4 of the transfers; `Account.risk` is uniform over [0, 100). `Account.seen`, `seq` and `level`
follow load order (account id plus a small deterministic jitter, no random draw), so their segment
statistics can prune node groups. Every other column feeds the
expression, string, boolean and projection families of the query file (see `queries()`); each
query names the mechanism it stresses in the query file's `stresses` field.

    generate.py csv --scale <small|medium> --out <dir>   write Account.csv and Transfer.csv
    generate.py queries                                   rewrite the committed query file
"""

from __future__ import annotations

import argparse
import json
import random
import sys
from datetime import date, datetime, timedelta
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
QUERIES = REPO / "benchmark/harness/workload/scenario/scenario.queries.json"
MECHANISMS = QUERIES.with_name("scenario.mechanisms.json")
SEED = 6_2026_12_13
SCALES = {"small": {"accounts": 100_000, "hubEdges": 25_000},
          "medium": {"accounts": 2_000_000, "hubEdges": 250_000}}
HUBS = 16
U_RANGE = 1_000_000
KINDS = ("retail", "gold", "business", "private", "student", "merchant", "charity", "public")
CITIES = ("Amsterdam", "Berlin", "Zürich", "São Paulo", "Kraków", "Москва", "東京", "Århus",
          "Málaga", "İstanbul", "Reykjavík", "Łódź", "Köln", "Genève", "Montréal", "Bogotá",
          "Oslo", "Lisboa", "Praha", "Wien", "Dublin", "Madrid", "Paris", "London", "Roma",
          "Seoul", "Lima", "Quito", "Cairo", "Dakar", "Accra", "Nairobi", "Toronto", "Chicago",
          "Boston", "Denver", "Austin", "Seattle", "Miami", "Phoenix", "Sydney", "Perth",
          "Hobart", "Auckland", "Mumbai", "Pune", "Delhi", "Chennai", "Dhaka", "Hanoi",
          "Manila", "Jakarta", "Bangkok", "Taipei", "Ōsaka", "Saint-Étienne", "Nürnberg",
          "Göteborg", "Tromsø", "Kyiv", "Tbilisi", "Yerevan", "Baku", "Almaty")
MEMOS = ("invoice", "refund", "salary", "rent", "gift card", "crypto exchange", "loan",
         "dividend", "fee", "transfer", "payroll", "insurance", "tax", "tuition", "donation",
         "subscription")
LETTERS = "abcdefghijklmnopqrstuvwxyz"
EPOCH = datetime(1970, 1, 1)
TS_START = int((datetime(2024, 1, 1) - EPOCH).total_seconds())
TS_SPAN = 366 * 86_400
DATE_START = date(2010, 1, 1)
DATE_SPAN = 5_478

SCHEMA = """\
CREATE NODE TABLE Account(id INT64, hub BOOLEAN, kind STRING, name STRING, city STRING, risk INT32, \
score DOUBLE, balance DECIMAL(18, 2), big INT128, opened DATE, p1 INT64, p2 INT64, p3 INT64, \
p4 INT64, p5 STRING, p6 DOUBLE, p7 DATE, p8 INT64, seen DOUBLE, seq INT128, level DECIMAL(38, 3), \
PRIMARY KEY(id));
CREATE REL TABLE Transfer(FROM Account TO Account, u INT64, cents INT64, amount DECIMAL(18, 2), \
fee DOUBLE, ts TIMESTAMP, channel INT8, flags INT32, memo STRING);
"""


def money(cents: int) -> str:
    return f"{cents // 100}.{cents % 100:02d}"


def thousandths(value: int) -> str:
    return f"{value // 1000}.{value % 1000:03d}"


def load_order_columns(account: int) -> str:
    """`seen` (about account / 2), `seq` (about account * 10^20) and `level` (about account): load
    order plus a jitter below one step, from the account id alone so the random stream and every
    other column stay unchanged."""
    jitter = (account * 7919) % 1000
    return (f"{thousandths(account * 500 + jitter // 2)}|{account * 10**20 + jitter}|"
            f"{thousandths(account * 1000 + jitter)}")


def generate(scale: str, out: Path) -> dict:
    """Writes Account.csv and Transfer.csv into `out`; returns the row counts."""
    if scale not in SCALES:
        raise ValueError(f"unknown scale {scale!r}; scales: {', '.join(SCALES)}")
    accounts, hub_edges = SCALES[scale]["accounts"], SCALES[scale]["hubEdges"]
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(SEED)
    r = rng.randrange
    dates = [(DATE_START + timedelta(days=d)).isoformat() for d in range(DATE_SPAN)]
    transfers = 0
    with (out / "Account.csv").open("w", newline="\n", encoding="utf-8") as nodes:
        for account in range(accounts):
            name = "".join(LETTERS[r(26)] for _ in range(10)) + f"-{account}"
            p5 = "".join(LETTERS[r(26)] for _ in range(8))
            big = r(-10**30, 10**30)
            nodes.write(f"{account}|{'true' if account < HUBS else 'false'}|{KINDS[r(8)]}|{name}|"
                        f"{CITIES[r(len(CITIES))]}|{r(100)}|{thousandths(r(1000))}|"
                        f"{money(r(10**9))}|{big}|{dates[r(DATE_SPAN)]}|{r(10**12)}|{r(10**12)}|"
                        f"{r(10**12)}|{r(10**12)}|{p5}|{thousandths(r(10**6))}|"
                        f"{dates[r(DATE_SPAN)]}|{r(10**9)}|{load_order_columns(account)}\n")
    with (out / "Transfer.csv").open("w", newline="\n", encoding="utf-8") as edges:
        for source in range(accounts):
            degree = hub_edges if source < HUBS else 1 + r(15)
            for _ in range(degree):
                cents = r(100, 10 ** (3 + r(6)))
                memo = "" if r(10) < 3 else f"{MEMOS[r(len(MEMOS))]} {r(10000)}"
                ts = EPOCH + timedelta(seconds=TS_START + r(TS_SPAN))
                edges.write(f"{source}|{r(accounts)}|{r(U_RANGE)}|{cents}|{money(cents)}|"
                            f"{thousandths(r(50_000))}|{ts:%Y-%m-%d %H:%M:%S}|{r(4)}|{r(2**31)}|"
                            f"{memo}\n")
                transfers += 1
    return {"Account": accounts, "Transfer": transfers}


def copy_statements(csv_dir: Path) -> str:
    return "".join(f"COPY {table} FROM '{csv_dir / f'{table}.csv'}' (DELIM='|', HEADER=false);\n"
                   for table in ("Account", "Transfer"))


# Always-true conjuncts over transfer columns, by construction of the generator; the predicate
# depth ladder puts the selective conjunct last, so an engine pays for every conjunct before it
# unless it reorders them.
TRUE_CONJUNCTS = ("t.cents >= 0", "t.flags >= 0", "t.channel < 4", "t.fee >= 0.0",
                  "t.u >= 0", "t.ts > timestamp('2000-01-01 00:00:00')", "t.amount >= 0.00",
                  "t.cents + t.flags >= 0", "t.fee * 2.0 + 1.0 > 0.0", "t.u % 1000003 >= 0",
                  "t.cents * 3 - t.cents * 2 >= 0", "t.flags % 7 < 7", "t.channel >= 0",
                  "t.ts < timestamp('2030-01-01 00:00:00')", "t.cents <> -1")
HUB = "MATCH (h:Account)-[t:Transfer]->(b:Account) WHERE h.hub AND "
ALL_T = "MATCH (a:Account)-[t:Transfer]->(b:Account) WHERE "
NODES = "MATCH (a:Account) WHERE "


def queries() -> list[dict]:
    result = []

    def add(name: str, stresses: str, cypher: str) -> None:
        result.append({"name": name, "stresses": stresses, "cypher": cypher})

    for label, bound in (("1e-4", 100), ("1e-3", 1000), ("1e-2", 10_000), ("1e-1", 100_000)):
        for depth in (1, 4, 16):
            conjuncts = list(TRUE_CONJUNCTS[:depth - 1]) + [f"t.u < {bound}"]
            add(f"hub-sparse-{label}-d{depth:02d}",
                "hub extend with a sparse edge filter: decode, predicate evaluation per edge, "
                "conjunct order",
                HUB + " AND ".join(conjuncts) + " RETURN count(*), sum(t.cents)")
    add("hub-project-1e-4", "late materialization: ten properties after a 10^-4 edge filter",
        HUB + "t.u < 100 RETURN b.name, b.city, b.p1, b.p2, b.p3, b.p4, b.p5, b.p6, b.p7, b.p8, "
              "t.memo, t.ts")
    add("hub-topk", "top-k after a hub extend",
        "MATCH (h:Account)-[t:Transfer]->(b:Account) WHERE h.hub RETURN b.id, t.cents "
        "ORDER BY t.cents DESC, b.id LIMIT 10")
    add("edge-aml-math", "AML arithmetic on every edge: integer and double predicates",
        ALL_T + "t.cents >= 900000 AND t.cents < 1000000 AND t.fee * t.cents / 100.0 > 4000.0 "
                "RETURN count(*)")
    add("edge-aml-decimal", "DECIMAL arithmetic on every edge",
        ALL_T + "t.amount * CAST(1.08 AS DECIMAL(3, 2)) - t.amount * CAST(0.015 AS DECIMAL(4, 3)) "
                "> CAST(95000 AS DECIMAL(18, 2)) RETURN count(*)")
    add("edge-deep-int", "deep integer expression on every edge",
        ALL_T + "((t.cents * 7 + t.flags % 13) * 3 - t.u % 11) % 1000 < 5 RETURN count(*)")
    add("edge-case-sum", "CASE with arithmetic arms, summed over every edge",
        "MATCH (a:Account)-[t:Transfer]->(b:Account) RETURN sum(CASE WHEN t.channel = 0 THEN "
        "t.cents WHEN t.channel = 1 THEN t.cents / 2 WHEN t.channel = 2 THEN t.flags % 1000 "
        "ELSE t.u END)")
    add("edge-group-channel", "grouping on every edge, small group count",
        "MATCH (a:Account)-[t:Transfer]->(b:Account) RETURN t.channel, count(*), sum(t.cents), "
        "max(t.u) ORDER BY t.channel")
    add("edge-group-city", "grouping a 10 % edge filter by a UTF-8 source property",
        ALL_T + "t.u < 100000 RETURN a.city, count(*), max(t.cents) ORDER BY a.city")
    add("aml-relay", "two-hop relay: time order, time window and amount ratio across edges",
        "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account) "
        "WHERE a.risk >= 99 AND NOT a.hub AND NOT b.hub AND t1.u < 100000 AND t2.ts > t1.ts "
        "AND t2.ts - t1.ts < INTERVAL('30 days') AND t2.cents * 100 >= t1.cents * 50 "
        "AND t2.cents < t1.cents RETURN count(*)")
    add("node-deep-int", "deep integer expression over a node scan",
        NODES + "((a.risk * 3 + a.p1 % 11) * 2 - a.p2 % 5) % 97 < 10 RETURN count(*)")
    add("node-double", "double arithmetic over a node scan",
        NODES + "a.score * a.score + a.p6 / 3000.0 > 0.75 RETURN count(*)")
    add("node-decimal", "DECIMAL arithmetic over a node scan",
        NODES + "a.balance * CAST(1.07 AS DECIMAL(3, 2)) - CAST(3.50 AS DECIMAL(18, 2)) "
                "> CAST(9000000 AS DECIMAL(18, 2)) RETURN count(*)")
    add("node-int128-filter", "INT128 modulo over a node scan",
        NODES + "a.big % 1000003 < 1000 RETURN count(*)")
    add("node-int128-sum", "INT128 arithmetic and sum over a node scan",
        "MATCH (a:Account) RETURN sum(a.big * 3 + 7)")
    add("node-int128-div", "INT128 division over a node scan",
        NODES + "a.big / 1000000007 > 0 RETURN count(*)")
    add("node-case", "CASE with arithmetic arms over a node scan",
        "MATCH (a:Account) RETURN sum(CASE WHEN a.risk > 90 THEN a.p1 % 100 WHEN a.risk > 50 "
        "THEN a.p2 % 10 ELSE 1 END)")
    add("node-bool", "boolean OR/AND/NOT mix over a node scan",
        NODES + "(a.risk < 5 OR a.kind = 'gold') AND (a.p1 % 2 = 0 OR a.score > 0.9) "
                "AND NOT a.hub RETURN count(*)")
    add("edge-bool-null", "three-valued logic over a nullable string on every edge",
        ALL_T + "(t.memo IS NULL OR t.memo STARTS WITH 'refund') AND t.channel <> 3 "
                "RETURN count(*)")
    add("str-contains-unique", "CONTAINS over unique ASCII strings",
        NODES + "a.name CONTAINS 'qz' RETURN count(*)")
    add("str-prefix-unique", "STARTS WITH over unique ASCII strings",
        NODES + "a.name STARTS WITH 'ab' RETURN count(*)")
    add("str-eq-utf8", "equality over a UTF-8, dictionary-heavy column",
        NODES + "a.city = 'Zürich' RETURN count(*)")
    add("str-lower-utf8", "lower() and CONTAINS over a UTF-8 column",
        NODES + "lower(a.city) CONTAINS 'ö' RETURN count(*)")
    add("str-regex", "regular expression over unique ASCII strings",
        NODES + "a.name =~ 'ab.*7$' RETURN count(*)")
    add("str-edge-contains", "CONTAINS over a nullable edge string",
        ALL_T + "t.memo CONTAINS 'crypto' RETURN count(*)")
    add("node-project", "late materialization: twelve properties after a 10^-5 node filter",
        NODES + "a.p8 % 100000 = 7 RETURN a.name, a.city, a.p1, a.p2, a.p3, a.p4, a.p5, a.p6, "
                "a.p7, a.balance, a.big, a.opened")
    # score is uniform over 0.000..0.999, so `score > c` keeps about 1 - c of the nodes.
    for percent, bound in ((90, "0.1"), (50, "0.5"), (25, "0.75"), (10, "0.9"), (1, "0.99")):
        add(f"node-pass-{percent:02d}",
            f"node filter keeping about {percent} % of the nodes, three projected columns it does "
            "not read: owned predicates against sampled ones",
            NODES + f"a.score > {bound} RETURN sum(a.p1), sum(a.p2), sum(a.p3)")
    # seen, seq and level follow load order, so these keep the first 2,000 accounts (10^-3 of
    # medium) and their segment statistics prove every later node group irrelevant.
    zone = "segment statistics prune node groups: {} bounds"
    add("node-zone-double-1e-3", zone.format("DOUBLE"),
        NODES + "a.seen < 1000.0 RETURN count(*), sum(a.p1)")
    add("node-zone-double-5e-1", zone.format("DOUBLE") + ", half the node groups",
        NODES + "a.seen >= 500000.0 RETURN count(*), sum(a.p1)")
    add("node-zone-int128-1e-3", zone.format("INT128"),
        NODES + "a.seq < 200000000000000000000000 RETURN count(*), sum(a.p1)")
    add("node-zone-decimal-1e-3", zone.format("DECIMAL(38, 3)"),
        NODES + "a.level < CAST(2000 AS DECIMAL(38, 3)) RETURN count(*), sum(a.p1)")
    # risk (INT32, uniform over [0, 100)) and balance (DECIMAL(18, 2), below 10^7) compared with
    # integer literals bind as comparisons of a widening cast of the property; their bounds prove
    # every node group irrelevant once the comparison reaches the zone maps uncast (change 088).
    # Neither column follows load order, so these show the hint, not partial pruning.
    cast = "a widening cast of the property compared with a constant past its bounds: {} statistics"
    add("node-zone-cast-int32-none", cast.format("INT32"),
        NODES + "a.risk >= 100 RETURN count(*), sum(a.p1)")
    add("node-zone-cast-decimal-none", cast.format("DECIMAL(18, 2)"),
        NODES + "a.balance > 10000000 RETURN count(*), sum(a.p1)")
    # Shapes change 078 bounds (fusion candidates C24, C25, C45 and partial fusion): each keeps
    # half the accounts and aggregates, so the result stays small and the region is the cost.
    add("fuse-string-output", "a string-producing projection over half the nodes",
        NODES + "a.score > 0.5 RETURN max(concat(upper(a.city), '-', a.kind))")
    add("fuse-list-output", "a list built per row over half the nodes",
        NODES + "a.score > 0.5 RETURN sum(size([a.p1, a.p2, a.p1 + a.p2]))")
    add("fuse-struct-output", "a struct built and read per row over half the nodes",
        NODES + "a.score > 0.5 RETURN sum(struct_extract({x: a.p1 * 3, y: a.p2}, 'x'))")
    add("fuse-repeated-call", "one expression in a filter and in the aggregate above it",
        NODES + "(a.p1 * 3 + a.p2 % 7) % 2 = 1 RETURN sum(a.p1 * 3 + a.p2 % 7)")
    add("fuse-partial-regex", "a regex beside fusable arithmetic in one filter",
        NODES + "a.name =~ 'a.*' AND (a.p1 * 3 + a.p2) % 7 = 0 RETURN sum(a.p8 * 3 + a.p1)")
    return result


def write_queries() -> Path:
    """Writes the query file and, beside it, the mechanism each query stresses."""
    QUERIES.parent.mkdir(parents=True, exist_ok=True)
    entries = queries()
    document = {"schema": "ladybug4j.benchmark-queries/1",
                "queries": [{"name": q["name"], "cypher": q["cypher"]} for q in entries]}
    QUERIES.write_text(json.dumps(document, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    MECHANISMS.write_text(json.dumps({q["name"]: q["stresses"] for q in entries}, indent=2) + "\n",
                          encoding="utf-8")
    return QUERIES


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    csv = commands.add_parser("csv")
    csv.add_argument("--scale", required=True, choices=sorted(SCALES))
    csv.add_argument("--out", type=Path, required=True)
    commands.add_parser("queries")
    args = parser.parse_args()
    if args.command == "csv":
        print(json.dumps(generate(args.scale, args.out)))
    else:
        print(f"wrote {write_queries().relative_to(REPO)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
