# Proposal

Draft stub from change 081 (2026-12-23); the maintainer places it in the order table.

Depends on: 081-add-vector-arithmetic-flavors.

## Why

081 shipped the Vector API word kernel for `INT64` `+`, `-`, `*` (0.44-0.52 of the interpreter's dense loop on
512-bit species) and removed the `DOUBLE` one. `ArithmeticFlavorBenchmark` on AWS c7i (AVX-512, smoke preset, one
fork) measured the benchmark's inline `DOUBLE` vector loop at 293-328 ns per 2,048-row batch against the
interpreter's 1,204-1,357 ns, but the shipped `DOUBLE` kernel at 1,284-1,331 ns. A first form passed the operator to
a shared method and fell back to the Vector API's Java implementation where a query used two operators
(`node-double` 1.80 of the tree before); one method per operator removed that loss but not the gap to the inline
loop. The prototype was not a fair implementation.

## What Changes

- Find where the shipped `DOUBLE` kernel loses the inline loop's speed (a call boundary that boxes vectors, the NaN
  blend, the loads from `MemorySegment` at the dense loop's offsets) with `-XX:+PrintIntrinsics`, a JFR profile and
  the JMH `perfasm` profiler on a 512-bit host.
- Ship the fixed form if `shipped` is at most 0.6 of `interpreter`.

## Gate

JMH smoke on the gate machine and scenario `medium` `node-double`, `edge-aml-math` interpreted at 1 worker against
the tree before, noise twin.
