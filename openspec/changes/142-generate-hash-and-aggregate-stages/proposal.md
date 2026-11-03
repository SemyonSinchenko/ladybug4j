# Proposal

Depends on: 141-spill-hash-join-build.

## Why

Key hashing, hash probes, and aggregate update loops are likely hot in aggregate-heavy queries. Generating them per query type signature is the remaining codegen candidate. With change 106, the per-type operations are kernel-contract methods, so a generated stage can inline them for a fixed key schema instead of dispatching per column.

## What Changes

- Generated key hashing (multi-column, typed), probe loops, and aggregate state
  updates, borrowing the same buffers as the scalar operators.
- Multiplicity-aware aggregate updates: over factorized input, `count` and `sum`
  fold the multiplicity in (`sum(x) * multiplicity`) without flattening the
  factorized side, as the existing operators do but without per-column dispatch.
- Aggregate expressions (`sum(t.amount * $fx)`, `sum(CASE …)`) are fused with the
  update loop, so the argument is never materialized as a vector.
- The interpreted operators remain the complete fallback, and the row reference
  remains the oracle (change 105).
- Kept per operation only with a decision record. Kernels that don't win are not
  merged.
- **Tests:** differential tests against scalar for every generated variant, including
  spill paths (changes 139–141), and measurement on the change 103 class A and
  change 47 aggregate queries through the change 102 runner.

## Non-goals

New operators.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`, `processor/hash-aggregate`, `processor/id-hash-join`.

## Impact

`codegen`, `processor`.
