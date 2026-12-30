# Proposal: Count optional neighbours in the extension

Status: draft stub, from the review of lance-csr issues and pull requests #324-#358 (2026-12-27..30), filed after the maintainer shared the benchmark results with that project. Not implemented; unplaced. Upstream idea: lance-csr #340 (optional/plain degree histogram 1.65-1.85x -> about 1.0x there).

## Why

Verified on `fixtures/native-v49/optimizer/benchmark-small-db` (explain, 2026-12-30):

- `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WITH a, count(b) AS d RETURN d, count(*) AS n`
  plans 7 pipelines: an accumulate of `a`, a keys-only aggregate, two hash-join builds over the
  extension and a `LEFT` hash-join probe before the per-`a` aggregate.
- The same query with a plain `MATCH` plans 3 pipelines (scan, extend, aggregate).

`DegreeCounts` (opt-in) and the count-chain rewrites (`COUNT_EXTEND_CHAIN`, optional hops ending
at a leaf) do not cover a `count(b)` per bound node over an optional extension.

## What Changes (candidate)

1. An optional extension under an aggregate keyed by bound-side values, whose only reads of the
   neighbour or relationship are `count(b)`, `count(b._ID)` or `count(r)`, plans as the bound
   scan plus an extension in degree mode that emits every bound row with its visible degree,
   zero included (masked degree when the extension carries a neighbour label check or owned
   predicates).
2. `count(*)` (one per unmatched row), `count(DISTINCT ...)` and counts of other properties keep
   today's plan.
3. Decide with the measurement whether this joins `DegreeCounts` as one rule and whether it can be
   default.

## Scope

`optimizer` (rule), `planner`, `processor` (degree mode with zero rows). Unit tests against the
default plan with empty, hub and masked bound nodes at 1 and 4 workers; LDBC/FinBench queries with
`OPTIONAL MATCH ... count` (FinBench tsr2/tsr3, tcr7/9/10 shapes) as the smoke measurement.
