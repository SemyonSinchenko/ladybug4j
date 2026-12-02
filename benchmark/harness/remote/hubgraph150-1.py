#!/usr/bin/env python3
"""The power-law graph of the change 150.1 regime gate (design D8, "Regime gate"), stdlib only.

The temporal workload draws Transfer sources from a Zipf distribution but targets uniformly, so
its hubs have many outgoing edges and walks almost never arrive at them. This graph draws both
endpoints from Zipf distributions (exponent 1.1, independent seeded rank permutations, each node
capped at 5 % of the accounts per side), so walks reach hubs at every level. It keeps the temporal
schema's Account and Transfer tables, so the class C queries run on it unchanged.

Timestamps are uniform over one year and amounts uniform over 1.00 to 20,000.00, as in the
temporal workload. Output is byte-identical for a given seed and size.

    hubgraph150-1.py <out dir> [accounts] [transfers]

writes account.csv, transfer.csv and build.cypher (schema, COPY, CHECKPOINT) into <out dir>.
"""

import bisect
import random
import sys
from datetime import datetime, timedelta
from pathlib import Path

SEED = 1501
ACCOUNTS = 300_000
TRANSFERS = 5_000_000
EXPONENT = 1.1
CAP_PERCENT = 5
EPOCH = datetime(2025, 1, 1)
YEAR_MICROS = 365 * 24 * 3600 * 1_000_000


def cumulative(count: int) -> list[float]:
    total = 0.0
    out = []
    for k in range(1, count + 1):
        total += 1.0 / k ** EXPONENT
        out.append(total)
    return out


def main() -> None:
    out = Path(sys.argv[1])
    accounts = int(sys.argv[2]) if len(sys.argv) > 2 else ACCOUNTS
    transfers = int(sys.argv[3]) if len(sys.argv) > 3 else TRANSFERS
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(SEED)
    sources = list(range(accounts))
    targets = list(range(accounts))
    rng.shuffle(sources)
    rng.shuffle(targets)
    weights = cumulative(accounts)
    top = weights[-1]
    cap = max(1, accounts * CAP_PERCENT // 100)
    out_degree = [0] * accounts
    in_degree = [0] * accounts

    def draw(ranked: list[int], degree: list[int]) -> int:
        while True:
            node = ranked[bisect.bisect_right(weights, rng.random() * top)]
            if degree[node] < cap:
                degree[node] += 1
                return node

    with open(out / "account.csv", "w") as f:
        for account in range(accounts):
            f.write(f"{account},{EPOCH.strftime('%Y-%m-%d %H:%M:%S')}\n")
    with open(out / "transfer.csv", "w") as f:
        for _ in range(transfers):
            source = draw(sources, out_degree)
            target = draw(targets, in_degree)
            ts = EPOCH + timedelta(microseconds=rng.randrange(YEAR_MICROS))
            cents = rng.randrange(100, 2_000_001)
            f.write(
                f"{source},{target},{ts.strftime('%Y-%m-%d %H:%M:%S.%f')},"
                f"{cents // 100}.{cents % 100:02d},USD,web\n"
            )
    (out / "build.cypher").write_text(
        "CREATE NODE TABLE Account(id INT64 PRIMARY KEY, createdAt TIMESTAMP);\n"
        "CREATE REL TABLE Transfer(FROM Account TO Account, ts TIMESTAMP, amount DECIMAL(18, 2),"
        " currency STRING, channel STRING);\n"
        f"COPY Account FROM '{(out / 'account.csv').resolve()}';\n"
        f"COPY Transfer FROM '{(out / 'transfer.csv').resolve()}';\n"
        "CHECKPOINT;\n:quit\n"
    )
    top_out = sorted(out_degree, reverse=True)[:5]
    top_in = sorted(in_degree, reverse=True)[:5]
    print(f"accounts {accounts} transfers {transfers} top out {top_out} top in {top_in}")


if __name__ == "__main__":
    main()
