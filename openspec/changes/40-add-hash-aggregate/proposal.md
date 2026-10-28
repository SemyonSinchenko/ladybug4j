# Proposal

Depends on: 30-enforce-exhaustive-switches, 33-account-derived-structures-and-client-results.

## Why

Aggregation is the first gap between today's streaming subset and basic Cypher read
parity. Binder, planner and optimizer already produce native-shaped aggregate plans;
the physical operator is missing.

## What Changes

- A hash aggregate with worker-local and global sink state:
  - functions: COUNT, COUNT(*), COUNT(DISTINCT), SUM, MIN, MAX and AVG over the
    supported types, with native null and empty-input semantics;
  - grouping by fixed-width, internal-ID and byte-string keys, including grouped
    COUNT(DISTINCT);
  - the ungrouped global aggregate.
- **State layout:** off-heap SoA (fixed-width key and state columns, plus
  offsets+data for variable-width values), leased from `EXECUTION`.
  - Partition-aligned by hash bits, so change 46 can add spilling without a redesign.
  - The operator registers as a spillable consumer; until change 46 its spill hook
    reports "not yet spillable".
- Factorized inputs are consumed without flattening repeated parent payloads where
  the aggregate semantics allow.
- **Result-state pooling decision (change 25 report C3).** The aggregate is the first
  operator whose worker alternates result-state shapes. Decide, by measurement with the
  change-27 harness, whether to:
  - wire `processor.ResultSetPool` and `common.vector.DataChunkPool` for it, after
    removing their per-batch monitors (report REF-06; `DataChunkPool.java:189–396`,
    `ResultSetPool.java:167–289`). The `pipeline-runtime` requirement allows a pool
    only without per-batch synchronization; or
  - delete the pool classes (about 1.1K main and 1.9K test lines), with spec deltas to
    the `common/vector-memory` "Reusable bounded buffer pools" requirement and the
    affected `support-matrix.json` entries.

  Record the choice and its numbers in this change directory.
- **Tests, unit first:** duplicates, nulls, empty input, grouping, multiple workers,
  memory-limit errors, and allocation budgets. Add a small compatibility set for the
  LDBC regression shapes.

## Non-goals

DISTINCT projection (change 41); ORDER BY (change 42); spilling (change 46);
aggregate codegen (change 78).

## Capabilities

### New Capabilities
- `processor/hash-aggregate`: aggregate semantics, state layout, and local/global
  combine.

### Modified Capabilities
- `processor/pipeline-runtime`: `Aggregate` moves from placeholder to implemented.

## Impact

`processor` and `function` (aggregate kernels).
