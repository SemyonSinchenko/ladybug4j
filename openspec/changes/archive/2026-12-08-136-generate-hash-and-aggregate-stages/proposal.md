# Proposal

Depends on: 135-13-cut-hash-aggregate-and-top-k-loop-instructions (the interpreted loops these stages
borrow and are measured against; split from this change by the maintainer on 2026-11-19);
135-11-validate-aggregate-and-gather-loops-per-batch (per-batch validation of the shared aggregate
methods); 135-10-rebaseline-native-gap (native ratios and profiles per operation);
151-1-switch-stages-to-classfile-backend (the bytecode emitter its stages use);
151-2-tier-regions-by-measured-time (the compile trigger of its stages);
151-3-add-vector-flavors-to-compiled-stages (per-batch flavours and the forced scalar mode);
135-18-read-kernel-operands-outside-definitions (definitions read no vector or segment);
134-analyze-generated-stage-gains (why generated stages lag: a shared kernel compiles slower inside
generated regions, and per-JVM slow modes confound one-fork comparisons); 105 and 106 (archived:
the emitter and the per-type kernel contract).

## Why

The blocking operators are the part of a query that code generation does not reach yet. With change
106 their per-type operations are kernel-contract methods, so a generated stage can inline them for a
fixed key and aggregate schema instead of dispatching per column, and fuse aggregate arguments into
the update loop.

Change 135.10 measured the operators against native on typed `medium` at one worker: top-k 2.87x,
simple aggregation 2.69x, grouping 1.32x, distinct 0.57x. Its scope rule kept only top-k and
aggregation in this change. The maintainer decided on 2026-11-19 to keep full code-generation
support instead: generated stages for every hash, aggregate and top-k operation. The reason is that
the thesis is judged on large data too (LDBC SF10 or larger, some day), where the constant overhead
and the JVM warm-up that dominate today's one-worker gaps matter little, and the per-row work is
what remains. The loop work that makes the interpreted operators fast is done first, in change
135.13, so a generated stage is measured against the best interpreted loop.

## What Changes

- **Generated stages for every operation of the hash, aggregate and top-k operators:**
  - key hashing (multi-column, typed) and the probe key words for grouping, distinct, the
    per-aggregate `DISTINCT` tables, and the hash-join build and probe;
  - aggregate state updates for every aggregate function the interpreted operators support, all
    aggregates of a batch in one pass per state area;
  - the top-k sink's leading-key pre-filter and order-key encoding per key schema.
  They borrow the same buffers and the same worker state as the interpreted operators. The parts of
  these operators that do no per-type work stay one shared implementation for both paths: the
  hash-table directory walk and word compare, chunk append and growth, the radix sort and compaction
  of top-k runs and their byte comparison (top-k keeps sorted runs cut at a boundary row; it has no
  heap), and the merge at the result source (design D2).
- **Aggregate state steps become kernel definitions:** the count, sum and average steps, which today
  are inline in the interpreted update loops, become per-value definitions that both paths call.
- **Multiplicity-aware aggregate updates:** over factorized input, `count` and `sum` fold the
  multiplicity in (`sum(x) * multiplicity`) without flattening the factorized side, exactly as the
  interpreted updates do.
- **Fused aggregate arguments:** `sum(t.amount * $fx)` and `sum(CASE …)` are fused with the update
  loop, so the argument is never materialized as a vector. The expression region that feeds the
  aggregate and the aggregate's update loops are one stage, compiled and switched together.
- **Fallback and tiering:** the interpreted operators remain the complete fallback and the row
  reference remains the oracle (change 105). Generated stages follow the adaptive tiering of change
  107 with the measured-time trigger of change 151.2: a stage is compiled once its region's measured
  interpreted time reaches the budget, never eagerly for short queries, because each stage class
  costs 50-140 ms of C2 (change 135.22 D2; decided in change 135.25 design D7).
- **Coverage, not per-operation selection:** every operation above is generated. Fused plain-Java
  stage coverage is justified as a backend by the roadmap gates, not per kernel. A Vector API kernel
  or a multi-flavor kernel inside these stages still needs its decision record
  (`docs/not-for-humans/kernel-decisions.md`).
- **Tests:** differential tests against the interpreted operators and the row reference for every
  generated variant: nulls, ties, multiplicities, empty input, all key and aggregate types. The
  spill paths are covered by changes 138-140, which follow this change and test its generated
  variants.
- **Measurement (AWS, the change 135.10 kit):** eager, adaptive and interpreted against native on:
  - typed `medium` and `large`;
  - LDBC SF0.1 and SF1;
  - the change 103 class A and change 47 aggregate queries.
  The ratios are reported per operation and scale, with the per-row slope of the change 135 fit
  (`t_ladybug4j = a + b * t_native`), so the large-data case is visible where the constant overhead
  hides it. An LDBC SF10 cell is added when that dataset exists; building it is not part of this
  change.

## Non-goals

- New operators.
- Loop optimization of the interpreted operators (change 135.13).
- A change of the default compilation mode, which stays interpreted.
- Expression fusion into the hash-join build and probe and the top-k sink: their keys and payloads are
  stored, so they are materialized anyway.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`, `codegen/kernel-emitter` (aggregate state steps as definitions),
  `processor/hash-aggregate`, `processor/hash-table`, `processor/id-hash-join`,
  `processor/order-by` (top-k).

## Impact

`codegen`, `processor`, `function` (kernel-contract methods the stages inline), the remote kit
(measurement cells).
