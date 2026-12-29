# Proposal: Aggregate before joins that only count

Status: draft stub, from the spill-suite analysis against DuckDB of 2026-12-29 (laptop, SNB
SF0.1, ladybug4j 86912b8b, DuckDB 2.0.1 with 16 threads). Part of the maintainer's fix batch;
not implemented.

## Why

The benchmark's spill suite (`queries/spill` of the ladybug4j-benchmark repository) has the shape
that the decision "Eager aggregation below a reducing join waits for a workload that has the
shape" (history/decisions.md) waited for. At SF1 under a 2 GiB cgroup DuckDB runs pl1 in 13 ms,
pl2 in 42 ms and j2 in 135 s; ladybug4j runs out of memory on pl1, takes 7 s on pl2 and hits the
memory limit on j2.

| Query | ladybug4j SF0.1 | DuckDB SF0.1 | What ladybug4j materializes |
|---|---|---|---|
| pl1 `MATCH (p) OPTIONAL MATCH (p)-[:KNOWS]-()<-[:HAS_CREATOR]-(m) WITH p, count(m)` | 123 ms | 5 ms | left-join build of 10.4 M flattened path rows, 250 MB |
| pl2 (2-hop KNOWS, `count(c)` per `a`) | 60 ms | 7 ms | left-join build of 1.57 M rows, 42 MB |
| j2 (`WITH a, m, count(*)` then a second MATCH on `(a, m)`, `count(*)` per `(a, m, tags)`) | 162 ms | (bench 95 ms) | build of the 2.6 M-row expansion, 317 MB |

DuckDB's plans:
- pl1 aggregates `HAS_CREATOR` per creator (286 K rows to 1,460) and the KNOWS edges per pair,
  joins the two small inputs and combines partial states (`EXPORT_STATE`, `combine_aggr`).
- pl2 streams the 1.57 M pairs into a 1,357-group hash aggregate and joins `Person` after it.

The SQL texts are hand-written in the aggregate-then-join shape, so part of DuckDB's plan is
given. But the split of `count(*)` through the inner join is DuckDB's own.

## What Changes (candidate)

- `OPTIONAL MATCH` followed by `WITH <outer keys>, <decomposable aggregates of the optional
  side>`: aggregate the optional pattern grouped by its join key, then left-join the outer rows
  with the aggregated side (`count` defaulting to 0). Nothing per path is built.
- A join whose one side is unique on the join keys (the output of an earlier `WITH` grouped by
  those keys) and whose aggregate is grouped by those keys: aggregate the other side by the keys
  before the join (j2).
- Counting through a chain (pl1): split `count`/`sum` into partial aggregates on both join
  inputs and multiply (eager aggregation proper). Decide this together with 407 item 5 and the
  410 audit (non-strict eager aggregation in a build).
- Factorized form, where it applies: `count(m)` per `p` over a factorized expansion is a sum of
  list sizes, so `DegreeCounts`-style counting may cover the one-hop and two-hop cases without
  enumeration.

## Gate

The spill suite at SF0.1 and SF1 under the benchmark's spill profile; the corpus digests; LDBC,
LSQB, BI and the custom suites for unchanged plans elsewhere.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (new rule or rules), `planner` (optional-match aggregation)

## Impact

Planner and optimizer; aggregate and hash-join operators unchanged.
