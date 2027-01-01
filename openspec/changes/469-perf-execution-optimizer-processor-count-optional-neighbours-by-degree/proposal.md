# Proposal: Count optional neighbours by degree in the extension

Status: draft stub, from the review of lance-csr issues and pull requests #324-#358 (2026-12-27..30),
filed after the maintainer shared the benchmark results with that project. Not implemented;
unplaced. Upstream idea: lance-csr #340 (optional/plain degree histogram 1.65-1.85x -> about 1.0x
there). Updated on 2027-01-01 (consolidation): changes 433 and 495 (`AggregateOptionalMatches`, on
by default) changed the baseline plan after this draft's evidence was taken; the pipeline counts
below predate them and must be re-taken.

## Why

Verified on `fixtures/native-v49/optimizer/benchmark-small-db` (explain, 2026-12-30, before 433):

- `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WITH a, count(b) AS d RETURN d, count(*) AS n`
  planned 7 pipelines: an accumulate of `a`, a keys-only aggregate, two hash-join builds over the
  extension and a `LEFT` hash-join probe before the per-`a` aggregate.
- The same query with a plain `MATCH` plans 3 pipelines (scan, extend, aggregate).

Since 433/495 an aggregate over a node-ID `LEFT` hash join whose aggregates are counts of build-side
variables aggregates the build by the join keys and merges above the join (a partial `COUNT` of a
node ID becomes `COUNT_STAR` over the factorized list; aggregates that are all `COUNT_STAR` are left
alone). `count(b)` is not `COUNT_STAR`, so this query should now take that form: a partial aggregate
of the extension by `a`, still behind a `LEFT` hash join with its accumulate and build (unverified
on the current tree). `DegreeCounts` (opt-in) and the count-chain rewrites (`COUNT_EXTEND_CHAIN`,
optional hops ending at a leaf) do not cover it; change 433 (its item 4) recorded that
`DegreeCounts` does not reach through the correlated leg's hash join.

## What Changes (candidate)

1. Re-take the explain and a smoke timing on the current tree; close the change if the 433 form
   already costs about what the plain `MATCH` does.
2. Otherwise: an optional extension under an aggregate keyed by bound-side values, whose only reads
   of the neighbour or relationship are `count(b)`, `count(b._ID)` or `count(r)`, plans as the
   bound scan plus an extension in degree mode that emits every bound row with its visible degree,
   zero included (masked degree when the extension carries a neighbour label check or owned
   predicates).
3. `count(*)` (one per unmatched row), `count(DISTINCT ...)` and counts of other properties keep
   today's plan.
4. Decide with the measurement whether this joins `DegreeCounts` as one rule, replaces the 433 form
   for these aggregates, and whether it can be default.

## Scope

`optimizer` (rule, beside `AggregateOptionalMatches` and `DegreeCounts`), `planner`, `processor`
(degree mode with zero rows). Unit tests against the default plan with empty, hub and masked bound
nodes at 1 and 4 workers; LDBC/FinBench queries with `OPTIONAL MATCH ... count` (FinBench
tsr2/tsr3, tcr7/9/10 shapes) and the optional-against-plain degree histogram of draft 500's shape
workload as the smoke measurement.
