# Proposal: Run Vector API kernels only once warm

Status: draft stub. Codegen block, from change 411-6 (item 3 of its proposal, not built) and change
411-1 (item 3 of its proposal, cold Vector API kernels, not measured), 2026-12-29.

## Why

Vector API code before C2 allocates 72 B per vector operation and runs at about 14 times the scalar
time (change 010, `measurements.md`). The interpreter's vector flavours (`INT64` arithmetic word
kernels, the `DOUBLE` per-operator flavour) run from their first batch. The former 413-1 also
suspected that a shared method taking the operator as an `int` keeps allocating after several
operators reached it (decisions of 081 and 116).

## What Changes

1. Measure first: JMH `SingleShotTime` in a fresh fork per sample for the compare flavour (scalar
   loop, shared method with an `int` operator, one method per operator), after one operator and
   after all six; time and allocation per call cold and steady.
2. If cold cost shows end to end: run a kernel's scalar loop until the kernel is warm in the process
   (per kernel, read once per batch, checked again rarely since a deoptimization brings allocation
   back), warmed on real batches by the 411-6 warm-up.

## Capabilities

expression/scalar-engine or codegen/kernel-emitter, decided after the measurement.
