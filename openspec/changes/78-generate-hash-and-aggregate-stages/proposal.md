# Proposal

Depends on: 77-fuse-filters-into-scans.

## Why

Key hashing, hash probes, and aggregate update loops are likely hot in aggregate-heavy queries. Generating them per query type signature is the remaining codegen candidate.

## What Changes

- Generated key hashing (multi-column, typed), probe loops, and aggregate state
  updates, borrowing the same buffers as the scalar operators.
- Scalar operators remain the oracle and the complete fallback.
- Kept per operation only with a decision record. Kernels that don't win are not
  merged.
- **Tests:** differential tests against scalar for every generated variant, including
  spill paths.

## Non-goals

New operators.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`, `processor/hash-aggregate`, `processor/id-hash-join`.

## Impact

`codegen`, `processor`.
