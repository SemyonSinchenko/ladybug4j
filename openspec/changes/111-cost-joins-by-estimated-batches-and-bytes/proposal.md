# Proposal

Draft stub from change 100 (2026-12-23); the maintainer places it in the order table.

Depends on: 080-calibrate-cost-constants-from-measured-operator-costs, 100-cost-joins-by-batches-and-bytes (oracle
bound, design D3).

## Why

100 applied 080's per-batch and per-byte constants to exact operator counters of both plans of five forced-plan
pairs (AWS c7i host C, LDBC-shaped SF1 bi04, ic04, ic06, ic12 and LSQB SF1 q2, 1 and 8 workers, 2026-12-23). The
batch-and-byte form ranked all five in their measured order at both worker counts; native's terms misranked bi04
and called q2 a tie. On the current tree the default plan is already right for bi04, ic06 and ic12. It is wrong for
ic04 (alternative 0.45-0.55 of the default) and LSQB q2 (hash-join plan 0.94 and 0.82 of the intersection plan).
ic04's error comes from the default plan's cardinality estimates: native's terms rank it right on exact counters.

## What Changes

- Estimate each join's and extension's output batches (from cardinality, flatness, factorization and unique-key
  unflat probes) and payload bytes (key and payload widths), and cost them with 080's constants, as an opt-in cost
  profile; first check that the estimates rank the five pairs as the exact counters do.
- Attribute ic04's cardinality estimate error separately (which estimate is off, by how much).
- Gate: plan changes and timings over LDBC, LSQB and scenario at 1 and 8 workers against native-cost plans and
  native, noise cell; a default only with no query worse than the noise band.

## Impact

optimizer (cost model, batch and byte estimates), planner (payload widths).
