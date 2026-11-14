#!/usr/bin/env python3
"""The fan-out ladder dataset of change 124.10 (design D5): generator and query file, stdlib only.

One source node table `F(id, bucket, payload)` whose nodes fall into six buckets of fixed
out-degree 1, 4, 16, 64, 256 and 1,024, one target node table `G(id, payload)`, and one
relationship table `E(FROM F TO G, weight)`. Every bucket has the same number of relationships
(2^20), so bucket `d` has 2^20 / d source nodes: the extend cost per bound node and per edge
separate across buckets. Source IDs are contiguous per bucket in ladder order; each relationship's
target and weight come from one seeded `random.Random`, edge by edge, so the CSV files are
byte-identical on every run. Weights are uniform over [0, 1000), so `weight < 100` selects about
10 % of a bucket's relationships.

    generate.py csv --out <dir>     write F.csv, G.csv and E.csv
    generate.py queries             rewrite the committed query file
"""

from __future__ import annotations

import argparse
import json
import random
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
QUERIES = REPO / "benchmark/harness/workload/fanout/fanout.queries.json"
SEED = 124_10
DEGREES = (1, 4, 16, 64, 256, 1024)
EDGES_PER_BUCKET = 1 << 20
TARGETS = 1 << 20
WEIGHTS = 1000
FILTER_WEIGHT = 100
PAYLOADS = 1_000_000_000

SCHEMA = """\
CREATE NODE TABLE F(id INT64, bucket INT64, payload INT64, PRIMARY KEY(id));
CREATE NODE TABLE G(id INT64, payload INT64, PRIMARY KEY(id));
CREATE REL TABLE E(FROM F TO G, weight INT64);
"""

# One template per query kind; {d} is the bucket's out-degree.
TEMPLATES = {
    "count": "MATCH (a:F)-[:E]->(b:G) WHERE a.bucket = {d} RETURN count(*)",
    "sum": "MATCH (a:F)-[e:E]->(b:G) WHERE a.bucket = {d} RETURN sum(e.weight)",
    "filter-10": f"MATCH (a:F)-[e:E]->(b:G) WHERE a.bucket = {{d}} AND e.weight < {FILTER_WEIGHT} "
                 "RETURN count(*)",
    "two-hop": "MATCH (a:F)-[:E]->(b:G)<-[:E]-(c:F) WHERE a.bucket = {d} RETURN count(*)",
}


def parameters(edges_per_bucket: int = EDGES_PER_BUCKET, targets: int = TARGETS) -> dict:
    return {"degrees": list(DEGREES), "edgesPerBucket": edges_per_bucket, "targets": targets,
            "weights": WEIGHTS, "filterWeight": FILTER_WEIGHT}


def counts(edges_per_bucket: int = EDGES_PER_BUCKET, targets: int = TARGETS) -> dict:
    """The table counts the parameters imply: F sources, G targets, E relationships."""
    return {"F": sum(edges_per_bucket // degree for degree in DEGREES), "G": targets,
            "E": edges_per_bucket * len(DEGREES)}


def generate(out: Path, edges_per_bucket: int = EDGES_PER_BUCKET,
             targets: int = TARGETS) -> dict:
    """Writes F.csv, G.csv and E.csv into `out`; returns the row counts. `edges_per_bucket` must be
    a multiple of the largest degree; reduced sizes serve the offline test."""
    if edges_per_bucket % DEGREES[-1] != 0:
        raise ValueError(f"{edges_per_bucket} edges per bucket is not a multiple of {DEGREES[-1]}")
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(SEED)
    randrange = rng.randrange
    with (out / "F.csv").open("w", newline="\n") as nodes, \
            (out / "E.csv").open("w", newline="\n") as edges:
        source = 0
        for degree in DEGREES:
            for _ in range(edges_per_bucket // degree):
                nodes.write(f"{source}|{degree}|{randrange(PAYLOADS)}\n")
                for _ in range(degree):
                    edges.write(f"{source}|{randrange(targets)}|{randrange(WEIGHTS)}\n")
                source += 1
    with (out / "G.csv").open("w", newline="\n") as nodes:
        for target in range(targets):
            nodes.write(f"{target}|{randrange(PAYLOADS)}\n")
    return counts(edges_per_bucket, targets)


def copy_statements(csv_dir: Path) -> str:
    return "".join(f"COPY {table} FROM '{csv_dir / f'{table}.csv'}' (DELIM='|', HEADER=false);\n"
                   for table in ("F", "G", "E"))


def queries() -> list[dict]:
    return [{"name": f"d{degree:04d}-{kind}", "cypher": template.format(d=degree)}
            for degree in DEGREES for kind, template in TEMPLATES.items()]


def write_queries() -> Path:
    QUERIES.parent.mkdir(parents=True, exist_ok=True)
    document = {"schema": "ladybug4j.benchmark-queries/1", "queries": queries()}
    QUERIES.write_text(json.dumps(document, indent=2) + "\n")
    return QUERIES


def out_degree_problems(csv_dir: Path, edges_per_bucket: int) -> list[str]:
    """Checks every source's out-degree against its bucket and each bucket's relationship count."""
    buckets = {}
    for line in (csv_dir / "F.csv").read_text().splitlines():
        source, degree, _ = line.split("|")
        buckets[int(source)] = int(degree)
    found = dict.fromkeys(buckets, 0)
    for line in (csv_dir / "E.csv").read_text().splitlines():
        found[int(line.split("|", 1)[0])] += 1
    problems = [f"fanout: source {source} of bucket {buckets[source]} has {degree} relationships"
                for source, degree in found.items() if degree != buckets[source]]
    for degree in DEGREES:
        total = sum(found[source] for source, bucket in buckets.items() if bucket == degree)
        if total != edges_per_bucket:
            problems.append(f"fanout: bucket {degree} has {total} relationships, not "
                            f"{edges_per_bucket}")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    csv = commands.add_parser("csv")
    csv.add_argument("--out", type=Path, required=True)
    commands.add_parser("queries")
    args = parser.parse_args()
    if args.command == "csv":
        print(json.dumps(generate(args.out)))
    else:
        print(f"wrote {write_queries().relative_to(REPO)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
