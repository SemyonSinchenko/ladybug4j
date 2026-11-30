# Proposal

Depends on: 135-22-spike-compile-cost-and-tiering (archived: the trigger policies measured);
135-25-decide-night-spike-findings (design D5); 151-measure-temporal-thesis-gate. Added by the maintainer
on 2026-11-23 from change 135.25. Runs before change 136, whose stages use this trigger.

## Why

The adaptive compile trigger requests a region's compilation after 10,000 evaluated batches (main spec
`codegen/query-specific-simd`, "Adaptive compile trigger"). A compile pays off after 25,000-100,000
batches where the per-batch gain is positive, and the per-batch cost differs by an order of magnitude
between shapes, so a fixed batch count fits none of them. Change 135.22 D2 measured, adaptive /
interpreted: batch constant temporal 0.800, typed medium 0.982, LDBC SF1 1.245; measured interpreted
time per region (200 ms budget) 0.800, 0.983, 1.088. A 50 ms budget and a sampled per-batch cost policy
were worse. On typed large, first execution / interpreted was 1.102 with the constant and 1.034 with
measured time.

## What Changes

- **Measured-time trigger:** a region requests its compilation once its measured interpreted time,
  summed over every execution of its prepared statement including the running one, reaches the time
  budget (default 200 ms). The batch-count threshold is removed, not kept as an alias.
- **Exact runtime facts only:** the time is the region's own measured evaluation time, taken per batch
  or per morsel with one clock read pair outside the inner loop, accumulated in worker-local primitives
  and merged at morsel boundaries; no estimate, statistic or sampled cost.
- **Unchanged:** a cached stage still starts generated; prepare never compiles; an execution never
  waits for a compilation; the morsel-boundary switch and the background compile service.
- **Tests:** short query never compiles, long execution requests exactly one compilation, time
  accumulates over executions, cached stage, prepare does not compile; deterministic through an
  injectable clock in tests; allocation-budget test for the timed loop.
- **Measurement (AWS):** adaptive / interpreted with the new trigger against the batch constant in the
  same session, on LDBC SF1, typed medium and large, temporal medium; LDBC with at least four forks per
  cell, or compared by fork state (change 135.25 D1).

## Gate

Kept when LDBC SF1 improves beyond the noise rule and no other cell set regresses beyond it; the budget
value is the measured best of {50, 200, 500} ms on the same cells.

## Non-goals

- The compile backend (change 151.1).
- Per-shape cost models or runtime learning.
- Hash, aggregate and top-k stages (change 136 uses this trigger).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`: "Adaptive compile trigger" (time budget instead of batch threshold),
  "Code generation explain report" and "Generated stage profile counters" (measured time reported).

## Impact

`codegen`, `processor` (time accounting at morsel boundaries), `main` (database options; the threshold is a codegen option today, not a contract constant), the remote
kit (measurement cells).
