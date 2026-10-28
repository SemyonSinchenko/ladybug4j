# Proposal

Depends on: 56-select-kernel-flavors-per-batch.

## Why

`OR`, `NOT`, arithmetic, and `CASE` have no scalar kernels yet, so they are neither supported nor generated.

## What Changes

- Scalar kernels with native semantics:
  - three-valued `OR`/`NOT`;
  - `+ - * / %` with native overflow and division-by-zero behavior and error order,
    over the supported numeric types;
  - simple and searched `CASE`.
- Generated coverage only where a change 49-style decision record shows a win.
  Otherwise these remain scalar islands.
- Binder support levels in the contract table are updated.

## Non-goals

New numeric types (changes 60–62).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `expression/scalar-engine`, `binder/query-binding`, `codegen/query-specific-simd`.

## Impact

`function`, `expression`, `binder`, `codegen`.
