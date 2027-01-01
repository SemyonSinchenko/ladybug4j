# Proposal: Run Vector API kernels only once warm

Status: draft stub. Codegen block, from change 411-6 (item 3 of its proposal, not built) and change
411-1 (item 3 of its proposal, cold Vector API kernels, not measured), 2026-12-29.

## Why

Vector API code before C2 allocates 72 B per vector operation and runs at about 14 times the scalar
time (change 010, `measurements.md`). The interpreter's vector flavours (`INT64` arithmetic word
kernels, the `DOUBLE` per-operator flavour) run from their first batch. The former 413-1 also
suspected that a shared method taking the operator as an `int` keeps allocating after several
operators reached it (decisions of 081 and 116).

**JMH (`VectorFlavorColdBenchmark`, AWS c7i host C, CPUs 2-3, 2026-12-30):** cold single shot
(12 forks x 60): the first vector call about 14 ms; mean vector 490-567 us against scalar 166-175 us,
vector p90 2-2.5x scalar, 94-118 KB allocated per call against 29 KB while the Vector API is
interpreted. Steady: a vector kernel per operator 173-176 ns against scalar 506 ns (1 operator) and
1,270 ns (6 operators); one shared kernel with the operator as a run-time value 169 ns for 1 operator
but 6,510 ns and 44 KB per call for 6 (the run-time `VectorOperators` choice is not intrinsified). So
vector flavours only once warm, and one kernel per operator.

## What Changes

1. Measure first: JMH `SingleShotTime` in a fresh fork per sample for the compare flavour (scalar
   loop, shared method with an `int` operator, one method per operator), after one operator and
   after all six; time and allocation per call cold and steady.
2. If cold cost shows end to end: run a kernel's scalar loop until the kernel is warm in the process
   (per kernel, read once per batch, checked again rarely since a deoptimization brings allocation
   back), warmed on real batches by the 411-6 warm-up.

## Capabilities

expression/scalar-engine or codegen/kernel-emitter, decided after the measurement.

## Input from 411-2 (2027-01-01)

411-2's item 3 (one compare method per operator and width instead of `VectorFlavors.compareInt64Word` and
`compareInt32Word` taking the operator as an `int`) moved here: 411-1 did not measure it, and its gate (the
first execution of a dense `INT64` filter query no slower than with `SCALAR_FLAVORS`) is a cold-kernel
question.
