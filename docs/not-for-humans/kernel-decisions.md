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
  2026-11-13), and the AWS measurement moves to change 124.10. Realized in compiled stages by change
  151.3 (record below); the interpreter keeps its scalar loop.

## Compare-to-bitmask flavor of compiled filter stages (change 151.3)

- **Kernel**: `codegen.runtime.VectorFlavors.compareInt64Word` and `compareInt32Word`, the
  realization of D10 in compiled stages. `LongVector` and `IntVector` compare one whole 64-row word
  of a plain column with a broadcast constant (preferred species), and each `VectorMask.toLong()`
  is ORed into the result word, which the stage ANDs once with validity and selection. Dispatch:
  the stage's dense branch, chosen per batch from the exact `ALL` selection form, for words whose
  64 rows lie inside the batch; one signed comparison of an `INT64`/`INT32` column (also
  `TIMESTAMP`, `DATE`) with a constant, either operand order. Partial words, `BITMASK` and
  `INDEXED` batches use the stage's scalar loops.
- **Baseline**: the same compiled stage in the forced scalar mode (`Fault.SCALAR_FLAVORS`), the
  change 135.16 dense word loop, plus the interpreter.
- **Machine**: AWS c7i.4xlarge (Xeon 8488C), C1E/C6 disabled, pinned to one CPU (`taskset -c 2`),
  Temurin 25.0.4.1.
- **JMH configuration**: `codegen/src/jmh/.../GeneratedFilterBenchmark`, preset `grid` (2 forks, 3
  x 1 s warmup, 5 x 1 s measurement), 2,048 rows per operation.
- **Grid**: filter `int64-lt` (`x < 1000` over 0-1999, about 50 % pass) and `date` (`d > date`) x
  selection `ALL`, `BITMASK-50` x nulls 0 %, 10 % x backend interpreter, generated with flavor,
  generated forced scalar.
- **Result** (us/op, 2026-11-28):

  | Cell | Interpreter | Flavor | Forced scalar | Flavor / forced scalar |
  |---|---|---|---|---|
  | int64-lt, ALL, nulls 0 | 3.499 | 1.608 | 2.962 | **0.54** |
  | int64-lt, ALL, nulls 10 | 3.498 | 1.620 | 3.277 | **0.49** |
  | date, ALL, nulls 0 | 3.408 | 2.655 | 4.001 | **0.66** |
  | date, ALL, nulls 10 | 3.395 | 2.476 | 3.808 | **0.65** |
  | int64-lt, BITMASK-50, nulls 0 / 10 | 3.665 / 4.196 | 3.254 / 4.368 | 3.305 / 4.422 | 0.98 / 0.99 (flavor not used) |
  | date, BITMASK-50, nulls 0 / 10 | 3.484 / 3.571 | 3.185 / 4.136 | 3.209 / 4.136 | 0.99 / 1.00 (flavor not used) |

  Allocation per operation stays within the shell budget (`GeneratedStageAllocationTest
  .theCompareFlavorStaysWithinTheShellBudget`).
- **Decision**: keep (2026-11-28). The whole-word cells win 1.5-2.0x over the forced scalar stage,
  meeting D10's 1.5x threshold, and the end-to-end gate of change 151.3 (its `design.md`) shows no
  regression beyond the noise rule. The forced scalar `date` stage is slower than the interpreter
  (1.12-1.17); the flavor brings it to 0.73-0.78 of the interpreter.

## Key words in the aggregate directory (change 135.3)

- **Kernel**: `HashTable.WorkerPartitions.findOrAppend`, the insert-or-find of the hash aggregate
  and DISTINCT. Two flavors, chosen once per call from exact batch facts: when the keys are
  integer-like and fit two words (a plan fact) and no key vector of the call may hold a null, a
  probe compares the key words kept in the directory; otherwise it compares against the stored
  entry. Both flavors are plain Java; no Vector API.
- **Baseline**: the stored compare alone (the base tree, `HEAD` 6bd8b34b).
- **Machine**: AWS `c7i.4xlarge` (three hosts), shallow idle states only, JDK 25.0.4.1.
- **JMH configuration**: none; the evidence is the end-to-end gate of change 135.3 (design D5):
  the benchmark runner, one fork per tree, 30-45 s warm-up, 30 measured executions or 15 s,
  interleaved trees, two rounds.
- **Grid**: typed `medium` and `large`, ten group shapes (integer, 128-bit, floating, nullable
  argument and string keys as the stored-compare control), one and seven workers; batches of
  2,048 rows without null keys.
- **Result**: the word flavor alone (step 1) took the medians to 0.59-0.75 of base on the
  integer-key shapes and 0.78-0.85 on string keys, which keep the stored compare (geomean 0.685 /
  0.671 on `medium`, 0.641 on `large`).
- **Decision**: keep (2026-11-18); the stored flavor stays for null keys, floating, string and
  nested keys.

## ASCII string `EQUALS` and `CONTAINS` (stage 08; re-measured by change 135.12)

- **Kernel**: `AsciiVectorKernels.equals` and `contains` (Vector API `ByteVector` full-vector loads
  only, scalar word tails), behind `StringMorselKernels`. `StringKernelPolicy` chooses per morsel
  from exact batch facts: confirmed ASCII operands, the machine (`BASELINE`), the mean value length,
  the needle length, the selection form and the null share, against its measured matrix.
- **Baseline**: the scalar byte loops `StringKernels.equals` and `contains` over the same selection
  cursor.
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C, 512-bit preferred byte species), shallow
  idle states only, Temurin 25.0.4.1+1, one pinned CPU.
- **JMH configuration**: `StringKernelBenchmark`, preset `grid` (2 forks, 3 x 1 s warm-up,
  5 x 1 s measurement), GC profiler; the change 135.10 kit phase `string-kernels`.
- **Grid**: one 2,048-row ASCII morsel; `EQUALS` lengths 8-128 and `CONTAINS` haystack:needle 8:3 to
  128:40 at each policy bucket's edges; `ALL`, `BITMASK` and `INDEXED` (random half of the rows);
  0 % and 10 % nulls.
- **Result**: vector faster by a median of 11-77 % in every bucket except `CONTAINS` over values
  shorter than 16 bytes (5-12 % slower, up to 49 % at 8 bytes); allocation 32-34 B per operation on
  both paths. Per-bucket table in the change 135.12 design "Results".
- **Decision**: keep (2026-11-19). The policy enables the vector path in the 42 measured rows whose
  median gain is at least 10 % and whose worst length loses at most 10 %; `CONTAINS` under 16 bytes
  stays scalar. Valid for 512-bit machines only; other widths dispatch scalar until measured.
