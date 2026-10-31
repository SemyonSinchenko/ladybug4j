# Proposal

Depends on: 56-migrate-semantic-oracle-tests.

## Why

Each Vector API kernel and each generated-stage block must prove that it beats plain
Java. The stage 21 smoke numbers suggest most of the gain came from removing
allocation and dispatch rather than from SIMD. Kernel selection (change 59) needs
measured crossover data.

## What Changes

- For every Vector API kernel (ASCII validation and case folding, byte search,
  fixed-width compares, selection mask and compress, ID hash, and others found by
  inventory), compare these flavors on the change 27 harness:
  - (a) a plain scalar loop under C2;
  - (b) the same loop with `-XX:-UseSuperWord`;
  - (c) SWAR where applicable;
  - (d) handwritten Vector API;
  - (e) the generated stage.
- The JMH grid varies only facts the engine can observe at run time: selection
  density, null fraction, ASCII flag, string length distribution, and batch size.
- The output is one decision record per kernel, in `docs/not-for-humans/kernel-decisions.md`
  (an approved exception; see its `INDEX.md`): either a single flavor (scalar, SWAR or
  vector), or multi-flavor with a measured crossover table.
- Kernels that never win are deleted in this change, together with their generated
  templates, and replaced by the winning flavor.
- Scalar-vs-flavor differential tests stay for every kept flavor.

## Non-goals

Runtime flavor selection (change 59); new kernels.

## Capabilities

### New Capabilities
- `codegen/kernel-decisions`: every kernel carries a decision record.

### Modified Capabilities
- `codegen/query-specific-simd`: only kernels with a decision record may exist.

## Impact

`codegen`, `function`, `common` kernels, and JMH sources.
