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

## Vector internal-ID key hash on 512-bit species (change 005)

- **Kernel**: `VectorHashFunctions.computeHash` vector path for null-free internal-ID keys over
  `ALL` or dense bitmask selections (`LongVector.SPECIES_PREFERRED`), chosen per call from the key
  type, nulls and selection; default on only for the recorded machine facts
  (`VECTOR_ID_HASH_MEASURED`), `join.vectorIdHash` overrides it.
- **Baseline**: the scalar hash loop of the same class (`vector=false`).
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C, AVX-512, 512-bit preferred species), C1E and
  C6 disabled, Temurin JDK 25.0.4.1.
- **JMH configuration**: `VectorIdHashBenchmark`, preset `full` (3 forks, 5 x 2 s warm-up, 10 x 2 s
  measurement), GC profiler; 2026-12-13.
- **Grid**: 2,048-row batches, `ALL` selection, no nulls, one or three table IDs.
- **Result**: one table 4,707 ns scalar vs 1,195 ns vector (0.25), three tables 4,698 vs 1,764 ns
  (0.38); per-fork means within 2 %; no allocation in either path.
- **Decision**: keep, and on by default on 512-bit species as on 256-bit ones (2026-12-14); the
  10 % margin of change 21 is passed by far. The end-to-end LSQB cell of the change 005 session
  (`lsqb-switches`, cell `vector-hash`) is recorded in that change's design.

## Bit-unpack staged through heap words (change 009)

- **Kernel**: `BlockUnpack.unpackWords` (generated by `BlockUnpackGenerator`, four parts per routine, for the
  widths `BlockUnpack.hasWords` names: 1 to 21 and 32) behind `Codecs.IntegerBitpacking.decode` and the ALP child
  decode: the whole 32-value chunks of a run, up to eight per step, are copied into the worker-local
  `UnpackScratch` with one bulk copy, unpacked from the `int[]` words, given frame of reference and sign
  extension in a primitive loop, and written out with one bulk copy. Chosen per run: the scan owns a
  `DecodeScratch`, the width has a word routine, and the run holds at least two whole chunks.
- **Baseline**: the generated `MemorySegment` block routines (`BlockUnpack.unpack`) of the same codec.
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C), C1E and C6 enabled (one busy thread), Temurin
  JDK 25.0.4.1.
- **JMH configuration**: `BitUnpackBenchmark`, preset `full` (3 forks, 5 x 2 s warm-up, 10 x 2 s
  measurement), GC profiler; whole pages also one `smoke` fork; 2026-12-15/16.
- **Grid**: bit widths 3 to 64; runs of 32, 64, 128 and 256 values from a page start and whole pages; with and
  without frame of reference (whole pages).
- **Result** (staged / block time): one chunk 1.14-1.32 at widths 10, 21, 45; two chunks 0.82 (width 10), 0.90
  (21), 1.28 (27), 0.64 (32), 1.21 (45); four chunks 0.67, 0.80, 1.11, 0.47, 1.08; eight chunks 0.62 (10), 0.73
  (21), 1.02 (45); whole pages 0.62-0.77 at widths 3 to 21, 1.02 at 27, 0.41-0.46 at 32, 1.00 at 45, 2.8 at 64.
  Error bars below 3 %. No allocation per operation in either path.
- **Decision**: keep for runs of at least two chunks at widths 1 to 21 and 32 (2026-12-16); everything else takes
  the block routines, and the generator emits no routine for the other widths. A first rule (every width below
  64, any run with a whole chunk), judged on whole pages only, made the 1 % dense hub filter 1.11-1.32x slower
  end to end (change 009 design D10).

## Group handles of small key domains (change 049)

- **Kernel**: `KeyDomainHandles.lookUp`, used by the `HashAggregate` sink for one `BOOL`, `INT8` or
  `UINT8` key without payloads or `DISTINCT` aggregates: one primitive loop per batch writes each
  tuple's group handle from a 257-entry per-worker table (256 values and null), replacing key hashing
  and `WorkerPartitions.findOrAppend`; a batch with a value not seen since the last directory reset
  takes the hash path and records its handles. Four flavors, chosen once per batch from exact facts:
  flat key, nullable key, `BOOL`, byte keys. Plain Java; no Vector API.
- **Baseline**: the hash path alone (the tree before the change: `base.jar`).
- **Machine**: AWS `c7i.4xlarge` host C (Xeon Platinum 8488C), C1E and C6 disabled, Temurin JDK
  25.0.4.1, 2026-12-19.
- **JMH configuration**: none; end to end, a plain JVM over each bench jar on scenario-medium
  (2M accounts), 10 s warm-up and 10 s of measured executions, median, the two trees
  alternating per query, two rounds.
- **Grid**: `t.channel` (`INT8`, 4 groups), an `INT8` key of 2, 16, 64 and 256 groups
  (`CAST(t.u % n AS INT8)`), 4 groups and a null group of a tenth of the rows, 4 groups under a
  filter keeping a third of the rows (an indexed selection); 1 and 8 workers.
- **Result**: medians head / base, mean of two rounds: 4 groups 0.774 / 0.748 (1 / 8 workers); 2
  groups 0.819 / 0.819; 16 0.840 / 0.818; 64 0.851 / 0.813; 256 0.842 / 0.848; null group 0.805 /
  0.774; selection 0.803 / 0.848. Rounds agreed within 2 %.
- **Decision**: keep, on for every admitted key (2026-12-19). The table is filled by the hash path,
  so a directory reset per batch (16-slot directories in tests) costs only the failed lookup; the
  end-to-end gate is change 049 design TIMING-049.
- **Change 073 (2026-12-22)**: the kernel also admits one `INT16`, `INT32`, `INT64`, `UINT16`,
  `UINT32` or `UINT64` key. Each worker keeps a window of 1,024 handles placed at the first recorded
  batch's smallest key, moves it (into a spare table) when the recorded keys still span less than a
  window, and abandons it for the rest of the run otherwise. Flavors are added by key width (2, 4 and
  8 bytes, with an unsigned mask for the 16- and 32-bit unsigned types); a batch with any key outside
  the window takes the hash path, chosen once per batch. Gate `gate-073-integer-key-windows` (AWS
  `c7i.4xlarge` Xeon 8488C, C1E and C6 disabled, 4 interleaved rounds, head against the tree before
  it, noise twin at 1 worker): LDBC-shaped SF1 bi01 (an `INT32` bucket key) 0.73 at 1 worker (55.8 to
  40.7 ms) and 0.82 at 8 (6.93 to 5.70 ms). The temporal-medium `a.id` groupings, whose keys are
  wider than a window (the abandon path), are 0.99-1.01 at 1 worker, and so are scenario-medium's
  `INT8` and `STRING` controls and the types-medium groupings (an `INT8` key, already on the byte
  path). Decision: keep, on for every admitted key.

## Opt-in rules: losing mechanisms kept off by default

A generated kernel or stage that loses its record is removed, unless the maintainer keeps it behind
a built-in opt-in optimizer rule (the change 161 rule interface, `OptimizerRules.builtInOptIn()`).
Such a rule marks a logical operator and changes nothing else; the physical mapper carries the mark,
the operator's `EXPLAIN` line names it, and the backend builds the mechanism only for marked
operators. With the rule off, which is the default, the operator runs exactly the path its record
was measured against. The rule must preserve results (rule-plugins "Built-in rules keep the result
guarantee"), and its support entry says "off by default" with the reason.

Each kept mechanism has a record in the format above, whose **Decision** is "opt-in" and names the
rule. Turning a rule on by default needs a new record that shows the win; removing the rule and its
mechanism needs no record. The rules today:

| Rule | Marks | Mechanism | Lost | Record |
|---|---|---|---|---|
| `TimeRespectingOrderedSteps` | time-respecting recursive extends with an order or a gap | steps read through the ordered temporal adjacency (change 150.1 D) | change 150.1 gate: short adjacency lists, dense and hub-heavy graphs | change 150.1 `design.md` (not a kernel; listed for completeness) |
| `GeneratedTopK` | top-k order-bys (`generatedStage`) | generated top-k pre-filter and order-key encode (change 136) | change 136 gate rerun: typed single-key top-k | below |

## Generated top-k stage (change 136), opt-in through `GeneratedTopK`

- **Kernel**: the class `TopKEmitter` emits per top-k order-key schema, run through
  `codegen.GeneratedTopKStage`: `keepFirstKeysAtMost`, the leading-key boundary pre-filter over the
  word key forms (`FIXED_1`-`FIXED_8`), and `encodeKeys`, every order key of the kept rows in one
  pass per row through the order-key definitions. One flavor; plain Java, no Vector API. Dispatch:
  every batch of a top-k sink whose order-by the rule marked, once its window holds a boundary.
- **Baseline**: the interpreted sink's per-width pre-filter loops
  (`FixedWidthValues.keepOrderKeysAtMost`) and per-key encode loops (`OrderKeys.encode`, change
  132.2), which already run one monomorphic loop per key form.
- **Machine**: AWS `c7i.4xlarge` (Xeon 8488C), C1E/C6 disabled, one worker pinned to one CPU,
  Temurin 25.0.4.1.
- **JMH configuration**: none decisive. The evidence is the change 136 gate (design D10 and its
  rerun): the benchmark runner, two forks per cell, warm medians. The `OperatorStageBenchmark`
  `topk` case (two keys, `benchmark-small-db`, smoke preset) measured 389 against 390 us/op.
- **Grid**: typed `medium`, the 22 `*-topk` queries (`ORDER BY <column> LIMIT 10`, one key of
  every column type, nulls in the nullable columns); 10 million rows each, 4,883 batches of 2,048
  rows, about 0.2 % of rows past the pre-filter.
- **Result**: first gate 1.179 eager/interpreted, 1.225 adaptive. Profiles found a per-batch scan
  of every key's row positions in the adapter (10.7 % of eager time); after removing it, 1.055
  eager and 1.081 adaptive (worst cell 1.15 / 1.26). The generated pre-filter rejects the same rows
  as the interpreted one (an instrumented build passed the same 18,363 rows to the record filter in
  both modes), and per query the worker's CPU time equals the interpreted path's (20.8 against 20.3
  ms on `u16-topk`); the residual moves with JIT placement of the shared record filter, not with
  stage code. Removing the stage changed nothing measurable on LDBC SF0.1 (eager 1.075, adaptive
  1.099 against the parent commit, the full tree 1.084 / 1.056 in the same round). Allocation per
  extra batch stays within the shell budget (`OperatorStageAllocationTest`).
- **Decision**: opt-in through `GeneratedTopK` (maintainer, 2026-12-08). No win in any measured
  workload, so the stage does not run by default; the code stays for wider key schemas and string
  keys, where one pass per row over several keys may pay. A record showing such a win is needed to
  turn the rule on by default.

## Constant divisors through their reciprocal (change 057)

- **Kernel**: the `ByMagic` overloads of the signed integer division and remainder definitions
  (`ArithmeticDefinitions.divide*ByMagic`, `modulo*ByMagic` for `INT64`, `INT32`, `INT16`, `INT8`)
  with `DivisorMagic` (Hacker's Delight signed magic number, 64-bit): a high multiply, a shift and a
  sign fix-up per value instead of a hardware division. One 64-bit reciprocal serves every width.
  Fused stages read the reciprocal of a constant divisor from `StageConstants` once per stage
  method; build-time interpreter kernels compute it once per batch for a flat divisor when the
  batch selects at least 64 rows, in the per-row and the dense loops. Reciprocal 0 (divisors 0, 1,
  -1, the 64-bit minimum, a column divisor in the interpreter, a batch under 64 rows) runs the plain
  definition. Plain Java; no Vector API.
- **Baseline**: the plain definitions, whose divisor reaches C2 as a variable (a typed constant
  slot or a flat operand), so every value takes a hardware division.
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C), Temurin 25.0.4.1; JMH on host B pinned to
  CPUs 2-3 (C1E/C6 not disabled), the gate on hosts B and A with C1E/C6 disabled.
- **JMH configuration**: `ConstantDivisorBenchmark`, smoke preset (3 iterations, one fork, GC
  profiler), 2,048 `INT64` or `INT32` values in a `MemorySegment`.
- **Grid**: divisors 7, 100, 1,000,003 and -97; divide `INT64`, modulo `INT64`, modulo `INT32`.
  End to end: scenario-medium, the queries with constant divisions (`node-deep-int`,
  `edge-deep-int`, `node-project`, `node-case`, `edge-case-sum`) and four controls, interpreted and
  eager, 1 and 8 workers, against the 054 tree and native, 4 rounds, noise twin at 1 worker.
- **Result**: JMH: divide `INT64` 6,013-6,071 to 1,445-1,770 ns (0.24-0.29), modulo `INT64` 0.36-0.37,
  modulo `INT32` 0.60-0.61, independent of the divisor's size and sign, 0 B/op both.
  End to end (head / base, eager after the per-method read of the reciprocal, interpreted from the
  first run): `node-deep-int` 0.79 / 0.81 eager and 0.81 / 0.77 interpreted at 1 / 8 workers,
  `edge-deep-int` 0.87 / 0.84 and 0.85 / 0.88, `node-project` 0.74 / 0.82 and 0.75 / 0.81,
  `node-case` 0.91 / 0.92 and 1.01 / 0.99, `edge-case-sum` 0.98 / 0.98 and 1.00 / 1.00; controls
  0.99-1.03; noise twins 1.00. A first form that read the reciprocal from the constants' arrays at
  each call lost on eager `node-case` (1.11 / 1.09): in an aggregating stage C2 reloads the `long[]`
  element per row.
- **Decision**: keep, on for every signed constant divisor (2026-12-20); one flavor chosen per
  stage (constant slot) or per batch (flat divisor, at least 64 rows), never per row. Change 057
  design D1-D5 and MATRIX-057.
