# Proposal

Draft stub from change 080 (2026-12-22); the maintainer places it in the order table.

Depends on: 080-calibrate-cost-constants-from-measured-operator-costs (design D2, D3).

## Why

080 profiled the 57 LDBC and LSQB SF1 queries (AWS c7i, 1 worker, interpreted, warm, one session) and fitted
per-operator constants. Per-row constants for native's cost terms vary by 300 to 1,100 times between operator
instances (p90/p10) and predict query time no better than native's weights (median miss 3.3 times, 16 to 18 of
55 queries within 2x). Per batch and per byte, the same operators are far more regular. A hash-join probe costs
423 ns per output batch (p90/p10 4), or 41 ns per probe row, output row and copied eight bytes (p90/p10 9). A
build costs 2.5 ns per join-table byte (p90/p10 12), and an extension 605 ns per batch (p90/p10 31).

## What Changes

- Candidate: estimate each join's and extension's output batches (from cardinality, flatness and factorization)
  and payload bytes (from key and payload widths), and cost them with per-batch and per-byte constants fitted from
  080's profiles; offered as an opt-in cost profile.
- First check: whether the candidate ranks the forced-plan pairs of 013-2 (bi04, ic04, ic06, ic12 at 8 workers,
  LSQB q2) in their measured order, where native's terms do not.
- Gate: plan changes and timings over LDBC, LSQB and scenario at 1 and 8 workers against native-cost plans and
  native, noise cell, four forks; a default only with no query worse than the noise band.

## Impact

optimizer (cost model, batch and byte estimates), planner (payload widths), benchmark (fitting from profiles).
