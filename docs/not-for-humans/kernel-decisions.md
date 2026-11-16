# Kernel decisions

One record per Vector API kernel or per kernel with several generated flavors (roadmap invariant in
`openspec/README.md`; created by change 124.9, checked by the fourth performance checkpoint, change 135). A kernel ships only while
its record shows a measured win over the plain scalar loop under C2 for the stated densities and
selections; a kernel that loses its record is removed.

## Record format

Each record states:

- **Kernel**: the class and operations it covers, and the batch facts that dispatch to it.
- **Baseline**: the plain scalar loop it is compared with (for interpreter kernels, the change
  124.9 design D2 dense loop).
- **Machine**: instance type or host, CPU model, frequency policy, JDK build.
- **JMH configuration**: benchmark class, preset (forks, warmup, measurement), profilers.
- **Grid**: densities, selection forms, null shares, batch size.
- **Result**: time per operation of both loops per grid cell, the ratio, and the allocation per
  operation.
- **Decision**: keep or remove, with the threshold applied and the date. Laptop numbers are
  provisional and never decide.

## D10: `INT64 < constant` into a bitmask (change 124.9)

- **Kernel**: Vector API `LongVector.compare` against a flat constant, `VectorMask.toLong()` ORed
  into the 64-row result word, then ANDed with the selection and validity words. Prototype:
  `expression/src/jmh/.../CompareToBitmaskBenchmark.vectorCompare`. Not wired into the interpreter
  dispatch; it would serve the unflat-flat combination over `ALL` and `BITMASK` selections.
- **Baseline**: `CompareToBitmaskBenchmark.scalarWordLoop`, the D2 dense loop.
- **Threshold**: keep only with a win of at least 1.5x on the gate machine (design D10).
- **Provisional (laptop, 2026-11-13)**: JMH `smoke`, 2048 rows, `ALL` and 50 % `BITMASK`, 10 %
  and 50 % pass: 353-357 ns against 721-2 021 ns for the scalar loop (2.0-5.7x). Not decisive.
- **Decision**: pending; the change 124.9 gate stopped after its typed phase (maintainer decision
  2026-11-13), and the AWS measurement moves to change 124.10.
