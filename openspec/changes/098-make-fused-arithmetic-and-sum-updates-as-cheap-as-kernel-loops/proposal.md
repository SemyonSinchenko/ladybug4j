# Proposal

Draft stub from change 078 (2026-12-22); the maintainer places it in the order table.

Depends on: 078-bound-string-structural-and-partial-fusion-on-a-workload (design D2).

## Why

On scenario-medium `fuse-repeated-call` (`WHERE (a.p1 * 3 + a.p2 % 7) % 2 = 1 RETURN sum(a.p1 * 3 + a.p2 % 7)`,
2M accounts) the eager form takes 42.6 ms and the interpreted form 30.6 ms (native 41.4 ms). Scope: AWS c7i host B,
C1E/C6 off, warm, 1 worker, 2 rounds, one session. In the eager CPU profile the fused scan predicate spends 56 % of
the samples in its per-row arithmetic (`ArithmeticDefinitions.multiply` with its `multiplyHigh` overflow check, and
remainders by constant slots), and the fused aggregate update spends 13.5 % in a per-row `INT128` overflow check
(`AggregateDefinitions.sumInt128Overflows`). The interpreted column kernels (`MultiplyKernels`, `ModuloKernels`,
`AddKernels` through `KernelLoops.denseFrom`) and `AggregateFunction.addBatch` do the same work for less.

## What Changes

- First, a JMH bound of the fused predicate loop against the kernel loops on the same batch: overflow checks
  per row against per batch (an OR of flags), remainders by a constant slot against a literal, and an `INT64` sum
  that checks `INT128` overflow once per batch from the batch's bounds.
- Then the emitter change that closes the gap, with the generated-vs-scalar differential coverage.
- Gate: the scenario fuse queries and the LDBC and LSQB sets, eager against interpreted and native, 1 and 8
  workers, noise cell, four forks.

## Impact

codegen (fused expression and aggregate update emission), function (kernel definitions' error handling).
