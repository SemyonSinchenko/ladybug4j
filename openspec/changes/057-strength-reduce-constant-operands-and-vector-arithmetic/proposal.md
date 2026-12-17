# Proposal

Draft stub from change 037 (2026-12-17); the maintainer places it in the order table.

Depends on: 037-fuse-filter-then-lazy-decode (generated node-scan predicate kernels).

## Why

With 037's kernels the node-scan predicate stages run as generated stages, and arithmetic is what is left in them
(AWS host C, c7i, scenario `medium`, eager mode, 1 worker, async-profiler, one session):

- `node-deep-int`: about 40 % of samples in `ArithmeticDefinitions.modulo`. The divisor is a query constant, but it
  reaches the kernel through a typed constant slot, so C2 sees a variable divisor and emits `idiv` per row instead
  of the multiply-shift it uses for a literal divisor.
- `node-double`: the remaining time is the per-row arithmetic kernels. The vector arithmetic flavors named by
  009 (nullable INT64 and DOUBLE `+` first; legacy 135.22 JMH: vector nullable INT64 `+` at 0.44 of the
  interpreter) were not built.

## What Changes

- An upper bound first: hand-written plain loops with a literal divisor and with a precomputed multiply-shift
  reciprocal, against the current kernel, JMH smoke with the GC profiler.
- If it pays: a strength-reduced division and modulo flavor chosen per stage from the constant (never per row),
  with its kernel decision record, and the vector arithmetic flavors under the same rule.
- Constants stay in typed constant slots: no value is interpolated into generated source.

## Impact

`codegen` kernel emitter and arithmetic definitions; `docs/not-for-humans/kernel-decisions.md`.
