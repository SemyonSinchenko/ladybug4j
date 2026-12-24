# Proposal

Draft stub from change 106 (2026-12-24); the maintainer places it in the order table.

Depends on: 106-expand-several-bound-nodes-per-chained-extend-batch.

## Why

106 shares the decode of chained extends of one flat bound node (bound runs) but keeps one output batch per bound
node: LSQB SF1 q4 still pushes 68,411 single-parent batches through three extends, a projection and the count
aggregate, and the windowed fused extend below them serves 801,541 parents one at a time. Decisions 124.12 D4, 129 D2
and 135.1 call a multi-parent output batch (dependent factorization groups, a per-row parent index into the bound
group) the most important open structural item. Open only if 106's gate leaves q4 above 2.0 of native.

## What Changes

- Attribute q4 after 106: the share of per-output-batch work (operator calls, selection publication, tuple counting,
  aggregate updates) against neighbour decode, on AWS at 1 and 8 workers.
- If it pays: a dependent group form (child group carries a parent index into a flat-able parent group) for the
  operators a count or a projection over chained extends needs first (extend, projection, simple aggregate), with
  every other operator flattening it explicitly and counted.

## Impact

`common` (factorization state), `processor` (extend, projection, aggregate), `planner` (factorization of chained
extends).
