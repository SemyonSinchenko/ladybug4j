# Proposal: One compare kernel per operator

Status: draft stub, from change 411-14 (2027-01-01), which carried it as item 4 (from 411-2 item 3, then
411-15). Not implemented.

## Why

`VectorFlavors.compareInt64Word` and `compareInt32Word` take the comparison operator as an `int` and choose
the `VectorOperators` comparison at run time. One shared kernel is reached by six operators, and the run-time
operator choice is not intrinsified: JMH (`VectorFlavorColdBenchmark`, AWS c7i host C, CPUs 2-3,
2026-12-30) measured 6,510 ns and 44 KB per call for the shared kernel. Where the kernel is inlined into a
stage with a constant operator, C2 folds the choice; where it is not inlined, every call pays it.

411-14's end-to-end audit does not bound this: the compare flavour runs only in generated stages, which do
not run at a first execution in adaptive mode, and its reach (how often the kernel is not inlined) is not
measured.

## What Changes (candidate, audit first)

- Audit: count, in the compute workload (442) and the suites, the generated stages whose compare flavour is
  not inlined (`-XX:+PrintInlining` on a smoke run, or JFR allocation samples in `compareInt*Word`).
- If the reach is not zero: one method per operator and width, emitted by the stage emitter instead of the
  `int` operator.

## Gate

A dense `INT64` filter's first execution no slower than with `SCALAR_FLAVORS`; warm cells of the compute
workload within noise or better.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` (compare flavour)

## Impact

`codegen` (`VectorFlavors`, `StageBytecodeEmitter`).
