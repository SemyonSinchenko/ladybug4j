# Proposal

Depends on: 135-20-group-buffer-lifetimes-into-regions (per-batch and per-execution memory costs measured
after the region model); 135-22-spike-compile-cost-and-tiering. Added by the maintainer on 2026-11-20. A
spike: its outcome is a measured decision.

## Why

The execution vector capacity is 2 048, native's `DEFAULT_VECTOR_CAPACITY`. Two rules disagree about it:
vector-memory:16 "Configurable bounded capacity" requires capacity to be "runtime or versioned configuration
rather than an unkeyed constant", while `Limits.DEFAULT_VECTOR_CAPACITY` is a human-owned, hash-checked
contract constant used directly 47 times in 24 main files (`FrontierRuntime`, `RecursiveExtend`, `Task`,
`FactorizedTableScan`, ...). Per-batch fixed costs are a measured part of the gap (capacity-proportional
`fillRange` was 25 % of CPU in change 124.10; change 132.1), and a JVM engine pays per-batch costs that native
does not (dispatch, view binding, JIT-shaped loop entry). Whether a different capacity wins has never been
measured. Users should not tune it.

## What Changes

- **Capacity becomes an internal execution parameter.** The code reads it from the execution options, whose
  default is `Limits.DEFAULT_VECTOR_CAPACITY` (the contract constant is unchanged; no contract change).
  `NativeFormat` node-group capacities stay format facts; where storage decode assumes a vector equals a node
  group's window, the spike records it and handles it explicitly. An architecture test bans direct
  `Limits.DEFAULT_VECTOR_CAPACITY` use outside the options default.
- **The parameter is not user-facing:** no CLI flag, no `--help` text, no Python option; benchmarks set it.
- **Measurement:** 1 024, 2 048, 4 096, 8 192 and 16 384 on LDBC SF0.1 and SF1 (1 and 4 workers), typed
  `medium` core, temporal `medium`, fan-out; time, allocation per execution and memory high-water; AWS, native
  in the same session, at least two forks.
- **Recommendation for change 135.25:** keep 2 048, change the default, or choose per pipeline from exact plan
  facts (for example fixed-width-only scan, filter and aggregate pipelines wider), with the numbers. A
  per-pipeline choice is decided once per pipeline at mapping time, never per batch from estimates.

## Non-goals

Changing the contract constant (maintainer-owned; only if the decision asks for it); user-facing tuning.

## Capabilities

### Modified Capabilities
- `common/vector-memory`: "Configurable bounded capacity" (the parameter's source and default). The
  parameter stays, default 2 048, whatever the recommendation: it resolves the disagreement above. A different
  default or a per-pipeline choice is decided in change 135.25.

## Impact

`common`, `processor`, `storage`, `graph` (the 24 files that read the constant), `benchmark`.
