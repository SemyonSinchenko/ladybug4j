# Proposal

Depends on: 128-migrate-semantic-oracle-tests.

## Why

Each Vector API kernel and each explicit-SIMD block in generated stages must prove
that it beats plain Java. Fused plain-Java stages are already justified as a backend
by changes 104 and 127; this change decides explicit SIMD per kernel. The stage 21
smoke numbers suggest most of the gain came from removing allocation and dispatch
rather than from SIMD. Kernel selection (change 132) needs
measured crossover data.

## What Changes

- For every Vector API kernel (ASCII validation and case folding, byte search,
  fixed-width compares, selection mask and compress, ID hash, and others found by
  inventory), compare these flavors on the change 27 harness:
  - (a) a plain scalar loop under C2;
  - (b) the same loop with `-XX:-UseSuperWord`;
  - (c) SWAR where applicable;
  - (d) handwritten Vector API;
  - (e) the fused stage from the change 105 emitter, with and without its SIMD
    blocks.
- The JMH grid varies only facts the engine can observe at run time: selection
  density, null fraction, ASCII flag, string length distribution, and batch size.
- Inventory includes the kernels the type tranche added: decimal rescale and
  compare, timestamp and interval arithmetic, `date_trunc` on constant units.
- Every kept flavor is also checked end to end on the change 103 and change 47
  queries through the change 102 runner; a micro win that disappears end to end is
  recorded as such.
- The output is one decision record per kernel, in `docs/not-for-humans/kernel-decisions.md`
  (an approved exception; see its `INDEX.md`), which change 124.9 creates with the record of
  its Vector API compare kernel; this change continues it: either a single flavor (scalar, SWAR or
  vector), or multi-flavor with a measured crossover table.
- Kernels that never win are deleted in this change, together with their generated
  templates, and replaced by the winning flavor.
- Scalar-vs-flavor differential tests stay for every kept flavor.

## Non-goals

Runtime flavor selection (change 132); new kernels.

## Capabilities

### New Capabilities
- `codegen/kernel-decisions`: every kernel carries a decision record.

### Modified Capabilities
- `codegen/query-specific-simd`: only kernels with a decision record may exist.

## Impact

`codegen`, `function`, `common` kernels, and JMH sources.
