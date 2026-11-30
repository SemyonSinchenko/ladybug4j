# Proposal

Depends on: 135-23-spike-execution-vector-capacity (archived: the execution vector capacity parameter,
the `capacityTest` task and the measurements); 135-25-decide-night-spike-findings (design D8);
151-measure-temporal-thesis-gate. Added by the maintainer on 2026-11-23 from change 135.25.

## Why

Change 135.23 D5 measured the capacity against 2,048: LDBC SF1 1,024 0.857 and 16,384 1.714; SF0.1
0.935 and 1.796; typed medium 1.057 and 0.957 (0.96-0.97 from 4,096 on); temporal 1.051 and 1.038;
fan-out 0.978 and 0.947 (fan-out `d1024` sums and filters 0.83-0.84 at 16,384). Pipelines that serve
bound nodes from an extend or a lookup get slower with every doubling above 2,048 and faster at 1,024
(q11 0.51, q21 0.49); fixed-width scan, filter and aggregate pipelines gain a little from wider batches.
No single default wins, so the default stays 2,048 and the choice moves to the pipeline.

## What Changes

- **Capacity per pipeline, decided once at mapping time from exact plan facts:**
  - 1,024 for a pipeline that serves bound nodes from an extend or a point lookup;
  - a wider capacity (4,096 or 8,192, chosen by the gate) for a pipeline of fixed-width scans, filters
    and aggregates without an extend or lookup;
  - the execution default (2,048) for every other pipeline.
  No estimate, statistic or runtime adaptation decides it.
- **Pipeline boundaries:** chunks passed across a pipeline boundary (hash build and probe, sinks) keep
  their own capacity; no operator assumes its input's capacity equals its output's. Storage decode and
  format windows stay independent (change 135.23 D2).
- **Visible:** the explain and profile output show each pipeline's capacity.
- **Tests:** mapping tests for each rule; mixed-capacity plans across hash joins, aggregates and
  top-k; the `capacityTest` suites; allocation budgets per batch at both capacities.
- **Measurement (AWS, change 135.23 kit):** LDBC SF0.1 and SF1 (one and four workers), typed medium
  core, temporal medium, fan-out, against fixed 2,048 in one session, checksums equal.

## Gate

Kept when LDBC SF1 and SF0.1 improve beyond the noise rule and no cell set regresses beyond it against
fixed 2,048; peak RSS within 5 %.

## Non-goals

- A different default.
- A user-facing setting; the capacity stays an execution parameter.
- Runtime resizing of a running pipeline.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/vector-memory`: execution vector capacity chosen per pipeline.
- `processor/pipeline-runtime`: capacity per pipeline at mapping time.

## Impact

`processor` (physical mapper, pipelines), `graph`, `storage` (scan and expansion batch sizes), the remote
kit.
