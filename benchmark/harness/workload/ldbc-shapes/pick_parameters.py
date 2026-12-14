#!/usr/bin/env python3
"""Picks the parameters of the LDBC-shaped query set for one built LDBC database, natively.

The rule is the same at every scale, so a query's work grows with the data: `person` is the
person with the 100th-highest `knows` degree and `person2` the one with the 1,000th (ties broken
by ID); `firstName` is the most frequent first name (ties broken by name). The values are written
into `parameters.json` beside this file under the dataset name, for the matrix driver to
substitute into the `{{name}}` placeholders of the query texts.

    pick_parameters.py --dataset ldbc-snb-sf1 [--db <database>]
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
sys.path.insert(0, str(REPO / "benchmark/harness/datasets"))

import datasets  # noqa: E402

PARAMETERS = HERE / "parameters.json"
QUERIES = {
    "person": "MATCH (p:Person)-[:knows]-(:Person) RETURN p.ID, count(*) AS d "
              "ORDER BY d DESC, p.ID SKIP 99 LIMIT 1;",
    "person2": "MATCH (p:Person)-[:knows]-(:Person) RETURN p.ID, count(*) AS d "
               "ORDER BY d DESC, p.ID SKIP 999 LIMIT 1;",
    "firstName": "MATCH (p:Person) RETURN p.firstName, count(*) AS n "
                 "ORDER BY n DESC, p.firstName LIMIT 1;",
}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--dataset", required=True)
    parser.add_argument("--db", type=Path)
    args = parser.parse_args()
    db = args.db or datasets.DATASETS / args.dataset / "db"
    answers = datasets.native_answers(db, list(QUERIES.values()))
    values = {name: str(rows[0][0]) for name, rows in zip(QUERIES, answers)}
    document = json.loads(PARAMETERS.read_text()) if PARAMETERS.exists() else {}
    document[args.dataset] = values
    PARAMETERS.write_text(json.dumps(dict(sorted(document.items())), indent=2) + "\n")
    print(json.dumps({args.dataset: values}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
