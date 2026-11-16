# Proposal

Depends on: 135-run-fourth-performance-checkpoint (moved after it by the maintainer on 2026-11-16,
so these stages are aimed by its measurements); 134-analyze-generated-stage-gains (why generated
stages lag: a shared kernel compiles slower inside generated regions, and per-JVM slow modes
confound one-fork comparisons); 105 and 106 (archived: the emitter and the per-type kernel
contract).

## Why

Key hashing, hash probes, and aggregate update loops are likely hot in aggregate-heavy queries.
Change 124.15 measured the blocking operators against native on typed data at one worker:
grouping 2.2-2.6x, aggregation 3.9x and top-k 3.3-3.7x, flat with scale, so a per-row gap rather
than a fixed cost. Generating them per query type signature is the remaining codegen candidate. With change 106, the per-type operations are kernel-contract methods, so a generated stage can inline them for a fixed key schema instead of dispatching per column.

## What Changes

- Generated key hashing (multi-column, typed), probe loops, and aggregate state
  updates, borrowing the same buffers as the scalar operators.
- Multiplicity-aware aggregate updates: over factorized input, `count` and `sum`
  fold the multiplicity in (`sum(x) * multiplicity`) without flattening the
  factorized side, as the existing operators do but without per-column dispatch.
- Aggregate expressions (`sum(t.amount * $fx)`, `sum(CASE …)`) are fused with the
  update loop, so the argument is never materialized as a vector.
- **Top-k (added 2026-11-15):** the top-k sink's key comparison and heap maintenance generated per
  key schema, under the same rules (interpreted fallback, decision record per operation); attributed
  first against native's top-k on typed `small`, so a cause outside the comparison loop is fixed
  where it lies.
- The interpreted operators remain the complete fallback, and the row reference
  remains the oracle (change 105).
- Kept per operation only with a decision record. Kernels that don't win are not
  merged.
- **Tests:** differential tests against scalar for every generated variant (the spill paths are
  covered by changes 138-140, which now follow this change and test its generated variants), and
  measurement on the change 103 class A and
  change 47 aggregate queries through the change 102 runner.

## Non-goals

New operators.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`, `processor/hash-aggregate`, `processor/id-hash-join`,
  `processor/order-by` (top-k).

## Impact

`codegen`, `processor`.
