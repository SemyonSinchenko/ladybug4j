# Proposal

Draft stub from change 013-3 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-3-rewrite-aggregation-and-counting (candidates C5, C10, C11, C17 and C37, deferred there).

## Why

013-3 measured the aggregate and count plan rewrites with an upper bound first (C35, C36) and kept two opt-in rules.
Five candidates of its list have no number yet, and each needs an execution change or a cost decision rather than a
plan rewrite over existing operators:

- C5, aggregates below extends: neighbour aggregates evaluated inside the extend; a grouped reachable count. 013-3's
  `COUNT_EXTEND_CHAIN` trees cover the keyless count only.
- C10, batched DISTINCT input: one tuple per batch into DISTINCT, as native. Never measured.
- C11, accumulate and aggregate input without one-row batches: LDBC q12's aggregate received 3,229 batches of one
  row after a FLATTEN before the probe (seen while profiling change 136); q30 SF0.1 eager -28 % from factorized
  accumulate, SF1 unchanged.
- C17, an EXISTENCE operator instead of Aggregate, Limit(1) and MultiplicityReducer. Never measured.
- C37, eager aggregation below joins: bi04 (country x tag counts), scenario `edge-group-city`. 013-3's
  `AggregateKeysByNodeId` already halves bi04 (0.66-0.68 on/off); an eager pre-aggregation would act on the rows
  left after it.

## What Changes

1. For each candidate, an upper bound first (a hand-written plan or a forced operator on the queries named above),
   on the 005 matrix scope (AWS c7i, C1E/C6 off, 1 and 8 workers, warm, HEAD-vs-HEAD noise cell).
2. The candidates that pass their upper bound land as opt-in rules or operator changes with result-digest equality,
   allocation-budget tests and their measurements; the rest are recorded as rejected with their coverage.
