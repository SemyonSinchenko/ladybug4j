# Proposal

Depends on: 135-run-fourth-performance-checkpoint (temporal `large` finding, session report item 8).
Confirmed by the maintainer on 2026-11-17 ("100% check"). Rescoped by the agent on 2026-11-19, under
the maintainer's away authorization, after the check found the finding to be a measurement error
(design D0).

## Why

Change 135 reported Ladybug4j at 0.64x native on temporal `medium` and 5.37x on temporal `large`
(one worker), with native's time growing only 1.4-2.6x from `medium` to `large`. This change was to
explain why native avoids that growth.

The check of the checkpoint's own data (design D0) shows the `large` numbers paired the wrong cells:
- native's one-worker and seven-worker cells wrote their fork outcomes into one shared `workers/`
  directory, under the same file names;
- the seven-worker cell ran later and overwrote the one-worker outcomes;
- the cut cells' per-query outcomes, which the checkpoint read, were native at seven workers
  against Ladybug4j at one worker.

With the one-worker native times from the cell's own log:
- both engines grow 8.6-11x from `medium` to `large`;
- each query's Ladybug4j/native ratio is about the same at both scales;
- the geometric mean at `large` is 1.09 over the 11 queries both engines finished.

There is no scaling anomaly to explain. The defects are in the harness.

## What Changes

- **Record the correction** (design D0) with the corrected per-query table.
- **Fork outcomes per result file:** both runners keep fork outcomes in `workers/<result name>/`,
  so cells side by side cannot overwrite each other (spec delta).
- **Cut cells keep finished queries:** when the kit cuts a runner cell, it writes a partial result
  from the forks that finished (spec delta).
- Dropped: the native and Ladybug4j profiles at both scales and the decimal-arithmetic isolation
  (former D1-D3), whose premise was the scaling anomaly. Native's slow `DECIMAL` arithmetic, the
  remaining part of the `medium` win, is already recorded by change 135's typed experiment.

## Non-goals

- Performance changes.

## Capabilities

### Modified Capabilities

- `benchmark/perf-harness`: fork outcomes per result file; cut cells keep finished queries.

## Impact

- `benchmark` (`BenchmarkRunner` work directory, its test), `benchmark/harness/datasets/native_runner.py`,
  `benchmark/harness/remote` (`session.salvage_cut_cell` and its callers).
