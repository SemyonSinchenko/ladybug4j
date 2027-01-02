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
- **Update (change 519, 2027-01-02)**: the kernel is one method per operator and width
  (`compareInt64Word{Eq,Ne,Lt,Le,Gt,Ge}`, `compareInt32Word...`, 69 bytes each) instead of one method
  taking the operator code. A call site C2 does not inline (6 of 18 `INT64` and 4 of 9 `INT32` sites
  over the types-small queries, "callee is too large") compiles the kernel on its own, where the shared
  method saw every operator of its callers and lost the intrinsic. `VectorFlavorColdBenchmark`
  (2,048 `INT64` rows, JMH 4 forks, 3 x 1 s warm-up, 5 x 1 s, GC profiler, AWS c7i, C1E/C6 off, CPUs
  2-3), per-operator against shared: inlined with one operator at the call site 185.5 against
  186.2 ns, with six 187.0 against 6,982.7 ns and 44,032 B per operation; not inlined (entries only)
  174.3 against 196.0 ns and 173.3 against 6,531.5 ns and 44,032 B; the plain loop 492.7-539.7 ns
  (one operator) and 1,254.6-1,364.9 ns (six).
  Keep (2027-01-02): every cell of the per-operator form wins over the plain loop (2.8-7.8x) without
  allocation. Single shots in fresh JVMs (12 forks x 60) cost 497-607 us for either vector form against
  177-183 us for the plain loop (interpreter and C1 code of the Vector API), as before this change;
  first executions of a dense `INT64` filter did not separate the forms within noise.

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
  `ALL` or dense bitmask selections (`LongVector.SPECIES_PREFERRED`, in `VectorIdHash` since change
  015), chosen per call from the key type, nulls and selection; default on only for the recorded
  machine facts (`VECTOR_ID_HASH_MEASURED`), `join.vectorIdHash` overrides it; off whenever the
  `jdk.incubator.vector` module is absent (`PlatformSupport.VECTOR_API`).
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

## Vector arithmetic flavor of the interpreter's dense loops on 512-bit species (change 081)

- **Kernel**: `function.kernel.VectorArithmetic.int64Word`, called by the build-time generated
  dense loops of `INT64` `+`, `-`, `*` (`ArithmeticDefinitions.add`, `subtract`, `multiply`)
  when both operands are unflat. (A `DOUBLE` word kernel was removed at the gate; see Decision.) Chosen per word from exact batch facts: a whole
  64-row word (`hi - lo == 64`) of a dense loop, so every selection form and null share that runs
  the dense loop takes it, and partial words and the per-row loops stay scalar. `INT64` `+` and `-`
  use the definitions' sign test on lanes; `*` marks candidate lanes (an operand outside
  `[-2^31, 2^31)`) with one unsigned compare and checks only candidates with the scalar
  `Math.multiplyHigh` test, so the returned overflow word equals the definitions'. A word with an
  overflow lane sets the error sink, and the dense loop's existing per-word re-run raises the
  per-row error on the first selected valid lane. `DOUBLE` blends `left + left` into NaN left lanes,
  the definitions' NaN rule. On only where `LongVector.SPECIES_PREFERRED` is at least 512 bits
  (`VectorArithmetic.ENABLED`, a class constant; the generated kernels test
  `ArithmeticFlavor.VECTOR`, which is also false without the `jdk.incubator.vector` module since
  change 015); the test-only property `ladybug4j.forceVectorArithmetic` turns it on elsewhere.
- **Baseline**: the interpreter's generated dense loop (`interpreter`) and the plain scalar word
  loop with per-word overflow flags (`wordFlags`) of the same benchmark.
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C, AVX-512, 512-bit preferred species), C1E and
  C6 disabled, Temurin JDK 25.0.4.1.
- **JMH configuration**: `ArithmeticFlavorBenchmark`, smoke preset (one fork, 3 iterations), GC
  profiler; the tree before the interpreter's dense loop covered nullable and `BITMASK` batches.
- **Grid**: 2,048-row batches of two unflat nullable columns; `INT64` and `DOUBLE`; `+`, `-`, `*`;
  `ALL` and `BITMASK` (every second row) selections; 0 % and 10 % nulls.
- **Result** (ns per batch):

  | Loop | Case | ns |
  |---|---|---|
  | interpreter | `INT64` `+` `ALL` 0 % / 10 % nulls | 2,704 / 13,152 |
  | interpreter | `INT64` `+` `BITMASK` 0 % / 10 % | 2,270 / 6,935 |
  | interpreter | `INT64` `*` `ALL` 0 % | 3,200 |
  | interpreter | `DOUBLE`, every operation and form | 2,120-2,390 |
  | `wordFlags` | `INT64` | 3,524-3,646 |
  | `wordFlags` | `DOUBLE` | 970-1,043 |
  | `vector` | `INT64` `+`, `-`, every form | 968-1,046 |
  | `vector` | `INT64` `*` (candidate test only) | 1,140-1,197 |
  | `vector` | `DOUBLE`, every form | 335-410 |

  Once the interpreter's dense loop covers nullable and `BITMASK` batches with one error check per
  word, its cost is the `ALL`/0 % one in every form (about 2,700 ns `INT64`, 2,200 ns `DOUBLE`), so
  the vector loop is about 0.37 of it for `INT64` `+`/`-`, 0.37 for `*` and 0.16-0.19 for `DOUBLE`.
  Laptop (256-bit species, loaded, provisional): the vector loop was no faster than the scalar loop
  (`+` 1.2-1.5 µs against 0.9-1.2 µs), hence the 512-bit condition. No allocation in either loop.
  The `vector` loop's `*` check is a candidate test only; the shipped kernel adds the exact check
  on candidate lanes, which the benchmark data (operands below 2^31) never reaches; `shipped`
  measures the kernel itself.
- **Gate** (AWS c7i.4xlarge host C, same JMH preset; scenario `medium`, interpreted, 1 worker,
  2 rounds, head / the tree before 081 and 098, noise twin 1.007): `shipped` `INT64` `+`/`-`
  398-434 ns and `*` 576-579 ns against `interpreter` 895-1,241 ns (0.44 and 0.52). `shipped`
  `DOUBLE` 1,284-1,331 ns against `interpreter` 1,204-1,357 ns, while the benchmark's inline
  `vector` loop ran 293-328 ns; the first form of the `DOUBLE` kernel passed its operator to one
  shared method, which C2 compiled without intrinsics where a query used two operators
  (`node-double` 1.80 of base), and one method per operator removed that loss but not the gap.
  End to end: `node-deep-int` 0.92, `fuse-repeated-call` 0.92 (with `-XX:MaxVectorSize=32`,
  flavor off: 1.00 and 0.99), `node-double` 0.95, `node-int128-sum` and `edge-aml-math` 1.00.
- **Decision**: keep for `INT64` on 512-bit species (2026-12-23); `DOUBLE` removed (not at most
  0.6 of `interpreter`; the prototype was not a fair implementation, change
  `116-vectorize-double-arithmetic-of-interpreter-dense-loops` shipped it on 2026-12-24). Re-open or remove when a `shipped`
  smoke on the gate machine is not at most 0.6 of `interpreter` for `INT64`, the `INT64` queries
  lose end to end beyond a noise twin, or a 256-bit host measures a win (then lower
  `MEASURED_BITS`). Not covered: fused stages (they keep their scalar loops) and a flat constant
  operand.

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

## `INT128` constant divisors through the normalized reciprocal (change 083)

- **Kernel**: the `ByMagic` pairs of the `INT128` division and remainder definitions
  (`Int128Definitions.divideInt128ByMagic{Low,High}`, `moduloInt128ByMagic{Low,High}`) with
  `DivisorMagic.int128Reciprocal`/`int128Shift` (Möller and Granlund's reciprocal of the normalized
  divisor): per word, one or two 2-by-1 steps of two multiplies and two corrections instead of
  Knuth's algorithm D with hardware divisions. Only divisors of magnitude `[2, 2^63)` have a
  reciprocal; reciprocal 0 runs the plain definitions. Bound as the 057 kernels are: per stage from
  a constant slot, per batch from a flat divisor over at least 64 selected rows. Plain Java; no
  Vector API.
- **Baseline**: the plain definitions (`Int128Math.divideLow`/`remainderLow` and their high words).
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C), C1E and C6 disabled, Temurin JDK 25.0.4.1.
- **JMH configuration**: `Int128ConstantDivisorBenchmark`, smoke preset (one fork, 3 iterations), GC
  profiler, 2,048 two-word dividends of at most 64 or 100 bits, divisors 1,000,003, 1,000,000,007
  and -97.
- **Grid**: divide and modulo, plain against `ByMagic`. End to end: scenario-medium
  `node-int128-filter` (`a.big % 1000003 < 1000`), `node-int128-div` (`a.big / 1000000007 > 0`),
  controls `node-decimal`, `node-int128-sum`, interpreted and eager at 1 worker, interpreted at 8.
- **Result** (ns per 2,048 values, the tree with the one-word remainder path; 64-bit / 100-bit
  dividends):

  | Loop | plain | `ByMagic` | ratio |
  |---|---|---|---|
  | divide | 14,490-14,510 / 40,320-40,590 | 10,160-10,430 / 18,750-25,930 | 0.72 / 0.46-0.64 |
  | modulo | 5,760-8,620 / 35,550-36,160 | 5,705-5,710 / 27,690-28,660 | 0.66-0.99 / 0.78-0.81 |

  The first AWS run, without the one-word path, measured the reciprocal modulo at 16,020-16,180 ns
  for 64-bit dividends against plain 6,280-9,430: a one-word dividend's plain remainder is one
  hardware division, cheaper than two 2-by-1 steps. `DivisorMagic.int128RemainderLow` now takes `%`
  when the dividend fits one signed word, which the reciprocal path then ties or beats. End to end
  (AWS c7i host A, 2 rounds, head / tree before, noise twin 1.00): `node-int128-div` 0.73
  interpreted and 0.81 eager at 1 worker, 0.86 at 8; `node-int128-filter` 0.94, 0.98 and 0.92;
  controls 0.97-1.05. No allocation in either loop.
- **Decision**: keep (2026-12-23). Re-open or remove when a smoke on the gate machine shows `ByMagic`
  slower than plain for any dividend width, or the end-to-end queries lose beyond a noise twin. Not
  covered: column divisors, batches below 64 selected rows (as in 057).
- **Update (change 521, 2027-01-02)**: the pairs became the carrying `divideInt128ByMagicWide` and
  `moduloInt128ByMagicWide` over `DivisorMagic.int128Quotient`/`int128Remainder` (the quotient once per
  row), and the plain definitions carrying `divideInt128Wide`/`moduloInt128Wide`. With the plain
  one-word division now a single hardware division, the reciprocal quotient lost to it on 64-bit
  dividends (AWS c7i host A, 4 forks, ns per 2,048 rows: 7,250 / 8,740 against 6,320), so
  `int128Quotient` divides a dividend that fits one signed word in hardware, as `int128RemainderLow`
  already did. Same session before and after (host B): 64-bit dividends 6,520-7,850 to 5,680-5,690
  (plain 5,680-5,700), 100-bit dividends 14,530-14,570 to 14,940-15,070 (plain 17,690-17,900). Keep:
  the reciprocal ties plain on one-word dividends and wins by 15 % on two-word ones.

## Vector `DOUBLE` arithmetic flavor of the interpreter's dense loops (change 116)

- **Kernel**: `function.kernel.VectorArithmetic.addDoubleWord`, `subtractDoubleWord` and
  `multiplyDoubleWord`, called directly (one method per operator, never an operator argument) by
  the build-time generated dense loops of `DOUBLE` `+`, `-`, `*` (`addDouble`, `subtractDouble`,
  `multiplyDouble`) over two unflat operands, on whole 64-row words, under the same
  `VectorArithmetic.ENABLED` condition as the `INT64` flavor (change 081). A vector whose left
  operand holds a NaN lane recomputes those lanes as `left + left`, the definitions' rule, so the
  stored bits equal the scalar definitions' on every platform.
- **Baseline**: the interpreter's generated dense loop with the flavor off (`interpreter` under
  `-XX:MaxVectorSize=32`) and the benchmark's inline `vector` loop.
- **Machine**: AWS `c7i.4xlarge` host C (AVX-512); JMH after the matrix with idle states restored; end to end
  host B with C1E and C6 disabled (2026-12-24).
- **JMH configuration**: `ArithmeticFlavorBenchmark`, smoke preset, `type=DOUBLE`, GC profiler.
- **Result**: `shipped` 407-435 ns per 2,048-row batch against `interpreter` with the flavor off
  1,999-2,266 ns (0.19-0.21) and the inline `vector` loop 310-382 ns; the interpreter's whole kernel
  with the flavor on 862-1,075 ns (0.42-0.49 of off). `-XX:MaxVectorSize=32` also limits C2's
  auto-vectorization of the scalar baseline to 256 bits. End to end (scenario `medium`, interpreted,
  1 worker, 2 rounds, head against the head with the path off, noise twin 1.001): `node-double`
  0.87, `edge-aml-math` 0.98, `INT64` controls 1.01-1.02.
- **Decision**: keep on 512-bit species (2026-12-24). Re-open or remove when a `shipped` smoke on
  the gate machine is not at most 0.6 of `interpreter` with the flavor off, `node-double` or
  `edge-aml-math` lose beyond a noise twin, or a 256-bit host measures a win (then its own record).

## Decimal factor divisions through the factor's reciprocal (change 512)

- **Kernel**: every `DecimalDefinitions` definition that divides by its power-of-ten factor
  (`floorDecimal*`, `ceilDecimal*`, `downscaleDecimal*`, `castDecimal*To` an integer type) takes
  the factor's reciprocal as two kernel constants and divides through `DivisorMagic`:
  `divideByFactor` (one word, the `DivisorMagic.magic`/`shift` pair, a multiply-high) or
  `divideByFactorLow`/`High` and `hasRemainderByFactor` (two words, `int128Reciprocal`, Möller and
  Granlund steps). One form for every tier: the interpreter holds the constants as loop invariants,
  a fused stage as literals. Reciprocal 0 (the factor 1, two-word factors of 2^63 or more) divides.
  Plain Java; no Vector API.
- **Baseline**: the same definitions dividing by the loop-invariant factor (interpreter), by the
  literal factor (fused stage, C2's own strength reduction), and through `Int128Math` (128-bit).
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C), idle states not changed, Temurin JDK
  25.0.4.1 (2027-01-01).
- **JMH configuration**: `DecimalFloorBenchmark`, JMH 1.37 run directly with 4 forks, 3 x 1 s
  warm-up, 5 x 1 s measurement, GC profiler.
- **Grid**: `FLOOR` of 2,048 values over `DECIMAL(18, s)`, s = 2, 4, 10; 64-bit and 128-bit
  definitions; 128-bit dividends with a sign-only and a used high word.
- **Result** (ns per 2,048 values, before / now): interpreter 5,706-5,707 / 2,021-2,384 (0.35-0.42);
  fused 1,754-1,829 / 1,683-1,808 (0.92-0.99); 128-bit pair 21,402-30,529 / 17,421-18,277
  (0.60-0.83); 128-bit pair with a used high word 106,568-108,172 / 28,575-34,200 (0.26-0.32). No
  allocation. A single inline `Int128Math` division per row beats the reciprocal pair on sign-only
  high words (14,259-19,956), because the pair computes the quotient per word (draft 514).
- **Decision**: keep (2027-01-01). Re-open or remove when a smoke on the gate machine shows the
  definitions slower than the division forms in either tier, or a decimal gate query loses beyond a
  noise twin. Not measured end to end.

## Two-word decimal quotients and remainders computed once per row (change 514)

- **Kernel**: `divideDecimal128To128Wide` and `moduloDecimal128To128Wide`, carrying definitions that
  run `DecimalDivision` once, return the high word and hand the low word to the `ErrorSink`
  (`carryLow`), which the interpreter, fused stages and folding read back with `carriedLow()`.
  Replace the `Low`/`High` pairs, each of which ran the long division (the quotient's High a third
  time for a negative quotient's carry). Plain Java; no Vector API.
- **Baseline**: the replaced pair's work (`pair`, same session), the shipped pair on the tree
  before the change, the unsigned magnitude alone (`oneMagnitude`, the floor), `BigDecimal`.
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C), idle states not changed, Temurin JDK
  25.0.4.1 (2027-01-01).
- **JMH configuration**: `DecimalDivideBenchmark`, JMH 1.37 run directly with 4 forks, 3 x 1 s
  warm-up, 5 x 1 s measurement, GC profiler.
- **Grid**: 1,024 quotients, half negative: `DECIMAL(18, 2)` operands to `DECIMAL(38, 20)`
  (one-word divisors), `DECIMAL(38, 10)` operands with divisors above 2^64 to `DECIMAL(38, 6)`, and
  a one-word result as a control.
- **Result** (ns per 1,024 rows): before 82,036 and 81,178, now 31,873 and 32,586 (0.39-0.40),
  equal to the floor (31,934 and 31,610); the same-session `pair` 79,117 and 79,918; one-word
  results unchanged (11,696 / 11,698); `BigDecimal` 114,459-115,840 with 390-409 KB/op. No
  allocation. Whole queries over `benchmark-small-db` (about 900 us each, interpreted and eager)
  did not resolve the difference (noise 90-200 us).
- **Decision**: keep (2027-01-01). Re-open when a smoke on the gate machine shows the carrying
  definitions above the floor by more than noise, or a decimal gate query loses beyond a noise
  twin.

## 128-bit quotients, remainders and downscales computed once per row (change 521)

- **Kernel**: the carrying definitions `divideInt128Wide`, `moduloInt128Wide` (over
  `Int128Math.divide`/`remainder` taking a `LowWordSink`), their reciprocal overloads
  `divideInt128ByMagicWide`/`moduloInt128ByMagicWide`, and `downscaleDecimal<w>ToDecimal128Wide` (over
  `DivisorMagic.divideByFactorWide`). They replace `Low`/`High` pairs whose two calls each ran the long
  division (three factor divisions per row for the downscales). Plain Java; no Vector API.
- **Baseline**: the replaced pair's calls (`pair`, same session), the shipped pair on the tree before
  the change, the low word alone (`lowOnly`, the one-division floor).
- **Machine**: AWS `c7i.4xlarge` (Xeon Platinum 8488C), C1E and C6 disabled, pinned to CPUs 2-3,
  Temurin JDK 25.0.4.1 (2027-01-02).
- **JMH configuration**: `Int128DividePairBenchmark`, `Int128ConstantDivisorBenchmark`,
  `DecimalDownscaleBenchmark`, JMH 1.37 run directly with 4 forks, 3 x 1 s warm-up, 5 x 1 s
  measurement, GC profiler.
- **Grid**: `/` and `%` with one-word and two-word divisors over mixed-sign two-word dividends (1,024
  rows); constant divisors 1000003, 1000000007, -97 over 64-bit and 100-bit dividends (2,048 rows);
  downscales by 10^4, 10^18, 10^20 over 125-bit values (1,024 rows).
- **Result** (µs per operation): `/` one-word divisor 10.46 carrying, 22.20 pair, 21.39 base, floor
  9.72; two-word divisor 13.79, 23.88, 26.28, floor 12.66; `%` 10.36 against 18.82 and 14.92 against
  32.07; constant divisors, 100-bit dividends: plain `/` 19.80 against 44.30 base, reciprocal `/` 16.16
  against 20.96-28.31, `%` 16.27 against 31.63; downscales 7.70 / 8.24 / 10.72 against 19.70 / 19.66 /
  28.13 for the pair. 0.0-0.3 B per operation.
- **Decision**: keep (2027-01-02): 1.7-2.6x over the pairs, within 5-23 % of the one-division floor.
  Re-open when a smoke on the gate machine shows a carrying definition above its floor by more than
  noise. Not covered: the infallible pairs (`FLOOR`, `CEIL`, the decimal-to-`INT128` cast; draft 529),
  `UINT128` `/` and `%` (one hardware division per word, no repeat).
