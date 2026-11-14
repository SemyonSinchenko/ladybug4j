# Design

## Context

- Change 124.10 (instance B, typed `small`, `medium` and `large` at 1 worker on one CPU, short typed
  warm-up) measured kernel filters at 8 ms or 150-470 ms for the same query by fork. Its tree ladder
  (instance A, two rounds, order reversed) put HEAD at 1.21-1.22x of the tree before change 124.9 at
  1 worker and 1.01x at 4 workers.
- Laptop attribution (2026-11-14, not timing evidence): the committed 124.9 jar and HEAD both show the
  per-fork split, so the 124.10 runner changes do not cause it. `-Xlog:deoptimization` shows
  `Validity.loadWord` trapping at bci 162 (`profile_predicate`, `maybe_recompile`); `PrintCompilation`
  shows `LessThanInt64Kernel::denseUF` made not entrant about 180 times in a slow fork.
  `-XX:-UseProfiledLoopPredicate` turns 6/15 fast cells into 12/15; a ~35 ms mode remains with the
  same traps in fast and slow forks; `-XX:+PrintInlining` makes all forks fast (it perturbs timing).

## Decisions

### D1. Bitmaps carry 8 readable bytes past their last word

Validity and selection bitmaps are allocated with at least 8 bytes beyond the byte that holds their
last bit (rounded to the allocator's alignment). Those bytes are zero and never published as rows:
the Arrow tail-bit rule (unused validity bits are zero) still holds, and exported buffers keep their
length. `Validity.loadWord` then always takes its word path for in-range bits; the byte-wise path
remains only for foreign bitmaps (sliced views of buffers this engine did not allocate), and it moves
to a separate method that the dense loops never call inside the loop: a loop processes the full words
it can prove readable and hands the remainder to that method once.

Alternatives: a cold-method split alone (keeps the branch in the loop, still profiled); loading the
last word with masked reads (more code in the loop). Padding removes the branch for owned buffers.

### D2. Audit of loop helpers

Every helper inlined into a generated dense loop is listed with its branches. A branch that depends
on the batch end, the buffer end, or a rare data fact moves out of the loop or becomes branch-free.
The 124.10 traps `Validity.fillRange` (`unstable_if`) and `PagePins.pin` (`array_check`) are checked;
a trap outside the kernel loops is noted, not necessarily fixed.

### D3. The second mode

Collect, on the laptop and in the AWS gate, 10 forks of the four affected typed filters with JFR
`jdk.Compilation`, `jdk.Deoptimization`, `jdk.CompilationFailure` and `jdk.CompilerInlining` at
threshold zero (lighter than `PrintInlining`). Compare inlining trees of the last C2 compilation of the
kernel in slow and fast forks. If an inlining budget explains it (`callee is too large`,
`already compiled into a big method`), shrink the dense loop's bytecode below the budget (split per
selection form, move setup out of the loop method). If no cause is found, the design records the
evidence and the change files a follow-up; the change still completes on D1-D2.

### D4. JIT facts in the runner

The worker's internal recording adds `jdk.Deoptimization` and `jdk.CompilationFailure`. Per fork the
document lists `jit`: deoptimizations by (method, reason) with counts, compilations per method for
the 20 most compiled ones, failures, and `recompilationStorm`: the methods compiled at C2 more than
10 times. The native runner writes null. `checkpoint2.py report` lists storms per cell.

### D5. Context switches

`ProcessFacts` sums `voluntary_ctxt_switches` and `nonvoluntary_ctxt_switches` over
`/proc/self/task/*/status`; a thread that ends between listing and reading is skipped, and the fact
says how many threads were read. The 124.10 values were main-thread only and are labelled so.

### D6. Guard test

A test launches a child JVM with the test classpath (bounded by a 120 s timeout) that warms the
dense loops of a few representative kernels (INT64 and DOUBLE compares with and without nulls, a
Boolean AND, over `ALL` and `BITMASK` selections, batches whose length is not a multiple of 64) and
records `jdk.Deoptimization`. It fails when any kernel method or bitmap helper is deoptimized more
than twice after warm-up. The threshold is deliberately loose: the test catches storms, not single
traps.

### D7. AWS gate `gate-124-11` (at most 60 minutes)

One instance, profile bound 60 minutes including the build. Base: the tree of the archived 124.10;
change: HEAD. Interleaved per cell, first tree alternating.

| Cell | Content | Minutes |
|---|---|---|
| build | HEAD and base jars | 10 |
| typed | types-small core, 1 worker on one CPU, interpreted, 5 forks per tree | 22 |
| ldbc | SF0.1, 1 worker on one CPU, 2 forks per tree; 4 workers, 1 fork per tree | 24 |
| closing | calibration | 3 |

Accept: per query, the ratio of the slowest to the fastest fork is at most 1.3 on HEAD; no
`recompilationStorm`; LDBC SF0.1 geomean at 1 worker not above the base, at 4 workers within 3 %.

## Diagnosis (task 1.1, laptop, 2026-11-14; attribution only, not timing evidence)

Ten fresh JVMs of the base tree (archived 124.10) ran `i64-filter-10`, `d-filter-10`,
`i64n-filter-10` and `dn-filter-10` (types `small`, 1 worker on 3 CPUs, 2-5 s warm-up, 10 runs),
each worker with a flight recording of `jdk.Compilation`, `jdk.Deoptimization`,
`jdk.CompilationFailure` and `jdk.CompilerInlining` at threshold zero.

| Query | Fast forks (ms) | Slow forks (ms) |
|---|---|---|
| `i64-filter-10` | 6.5-8.8 (5 of 9) | 35.6-36.8 (4 of 9) |
| `i64n-filter-10` | 7.1-8.2 (3 of 9) | 13-159 (6 of 9) |
| `dn-filter-10` | 4.5-6.6 (3 of 9) | 72-99 (6 of 9) |
| `d-filter-10` | 4.6-6.8 (all) | - |

**Mode 1, the recompilation storm (nullable columns).** Every fork of `i64n` and `dn`, fast or slow,
records 81-101 deoptimizations of `Validity::loadWord` at bci 162 (`profile_predicate`,
`maybe_recompile`) and 52-92 C2 compilations of the kernel's `denseUF`; whether the last of them is
fast is luck. The non-null filters load no validity word and show no storm.

**Mode 2, the ~36 ms mode (D3), is not in the kernel.** Slow and fast forks of `i64-filter-10` have
identical inlining trees for `denseUF` (one C2 compilation, 1,082 inlined bytes) and no kernel
traps; `-XX:+UseCMoveUnconditionally` (2 of 8 slow) and `-XX:-UseSuperWord` (3 of 8 slow) do not
remove it. Execution samples (`jdk.ExecutionSample`, 1 ms, last 40 % of each fork, 8 forks) put the
slow forks' time in `AbstractMemorySegmentImpl::isAlignedForElement` and the segment VarHandle
chain under `BlockUnpack::unpack51x8`, the generated bit-unpack routine of the column's width, and
the fast forks' time in `denseUF` and the C2-compiled `unpack51x8`. The compilation events explain
it in all 8 forks: `unpack51x8` is first compiled at tier 2 (C1, 198.5 kB); in the 4 slow forks
the tier-3 compilation then fails with "out of virtual registers in LIR generator", and the routine
never reaches C2; in the 4 fast forks the tiered policy goes from tier 2 straight to C2 (28.9 kB).
Each of the routine's 82 segment accesses inlines the whole check chain, which C1's profiling tier
cannot allocate registers for. With C1's profiling tier as the top tier (`-XX:TieredStopAtLevel=3`)
25 of the 96 routines fail on the base tree, narrow widths such as 7-9 included.

## Implementation notes

- **D1 as built.** `Validity.PADDING_BYTES` (8) and `Validity.paddedBytes(bits)` size every validity
  bitmap and every Boolean value bitmap the engine allocates (`VectorLayout`'s allocation sizes, used
  by vector allocation, growth and borrowed chunk members), and selection bitmasks get one zero word
  past their words. Boolean value bitmaps are padded too because the dense loops load them through
  the same word path. Adopted (foreign) buffers keep their sizes. Exports are unchanged: the Arrow
  validity window stays `(count + 7) / 8` bytes. `loadWord` and `storeWord` keep their checked
  paths for any bitmap and move the byte-wise tails into separate private methods;
  `loadPaddedWord` (branch-free for every shift) and `storePaddedWord` have no end-of-buffer test.
- **No remainder after the loop.** Instead of a remainder method, the generated dispatch checks once
  per batch, before choosing a dense loop, that every bitmap the loop reads or writes a word at a
  time is padded through the batch's last row (`KernelLoops.wordsReadable`); the dense loop then uses
  the padded load and store only. A batch over a foreign bitmap without padding runs the existing
  per-row loops, so the dense loop never contains an end-of-buffer path. Every engine-allocated
  bitmap passes the check.
- **Mode 2 fix (task 2.4).** `BlockUnpackGenerator` splits each routine into four parts of
  `PART_VALUES` = 8 values (at most 24 segment accesses per method), and emits one bulk copy where
  the raw values are the chunk's bytes (width 64 into 8-byte slots, width 32 into 4-byte slots).
  JMH `BitUnpackBenchmark` smoke (1 fork, 3 x 1 s, laptop, no frame of reference), ns per 4 KiB
  page, against the same tree generated with 32-value parts:

  | Width | 3 | 8 | 13 | 17 | 32 | 45 | 64 |
  |---|---|---|---|---|---|---|---|
  | 32-value routine | 19,540 | 7,362 | 4,063 | 2,600 | 1,965 | 1,153 | 197 |
  | 8-value parts | 8,617 | 3,239 | 2,050 | 1,389 | 784 | 664 | 280 |
  | with the bulk copy | | | | | 781 | | 115 |

  Allocation stays at 0 B per operation. This widens the change into `storage` beyond `PagePins`;
  the binding rule is the MODIFIED requirement "Block bit-unpacking" of `storage/native-node-scan`,
  guarded by `BlockUnpackJitTest`.
- **Result on the laptop.** The same 10-fork recording on the change: every cell fast
  (`i64-filter-10` 5.3-8.5 ms, `i64n-filter-10` 5.6-6.8, `dn-filter-10` 4.2-5.3, `d-filter-10`
  4.5-6.4), no kernel or `Validity` deoptimization, and the only compilation failures are the
  retried "concurrent class loading" and "retry without subsuming loads".
- **D4 as built.** `jit` per fork: `deoptimizationCount`, `deoptimizations` (the 20 most frequent
  `(method, reason)` pairs), `compilations` (the 20 most compiled methods, with `topTierCount`),
  `failureCount`, `failures` (the first 20, with the method of their compile ID), and
  `recompilationStorm` (every method compiled at tier 4 more than 10 times). The lists are capped
  so a fork's entry stays small.
- **D5 as built.** The per-thread readings are kept per thread ID, so a measured difference counts
  each thread from its own start reading, a thread started later whole, and a thread that ended in
  between not at all. The whole-fork reading is taken before the engine closes, while its worker
  threads still exist. `threadsRead` is a new process fact; the native runner sums the same way.
- **D6 as built.** `KernelJitStabilityTest` runs `KernelJitGuard` through a new test fixture,
  `common.testing.ForkedJvm` (output to a temporary file, bounded wait), which the native-process gate
  now sanctions. The guard warms five kernels over `ALL` and `BITMASK` selections in result mode and
  over `ALL` in filter mode, on 2,000-row batches, for 300 rounds, then runs 20,000 rounds. On the
  base tree it reports 71 `profile_predicate` deoptimizations of `Validity::loadWord` after warm-up
  and 27-29 C2 compilations of each compare kernel's `denseUF`; on the change, none and 3.
  `BlockUnpackJitTest` runs `BlockUnpackJitGuard` under `-XX:TieredStopAtLevel=3` (a diagnostic flag
  in a test JVM only) and fails on any failed compilation of a `BlockUnpack` method: 25 on the base
  tree, none on the change.

- **D7 as built.** Profile `gate-124-11` in `checkpoint2.py` (bound 3,600 s; `remote.sh` runs it
  into `~/session-gate-124-11`): `gate-build` (HEAD's bench and spike jars, liblbug, the grid plan,
  and the base tree `277451e`, the committed tree of the archived 124.10, from its `git archive`
  tarball; without the kit's test and JMH-class steps), `gate-datasets` (LDBC SF0.1, temporal
  `small` for the calibration, types `small`), `gate-typed`, `gate-ldbc`, `calibration-closing`.
  Two cells are narrower than the table above so that they fit: `gate-typed` runs the 22
  `*-filter-10` queries of the types `small` core file (the whole core file, 92 queries, needs about
  90 minutes for 5 forks per tree), as 5 single-fork cells per tree with the 124.1 typed settings;
  `gate-ldbc` uses 5-10 s warm-up and 10 runs per fork (`GATE_LDBC`; the 124.10 setting took about
  6.7 minutes per SF0.1 cell). The report adds the storm table for every profile and, when gate
  cells exist, the accept checks of D7 (`gate_124_11`); context switches of a runner without
  `threadsRead` are labelled `mainThreadOnly`.

## Helper audit (task 2.3, D2)

The helpers of a generated dense loop and their branches, after the change:

| Helper | Branch | Kind | Outcome |
|---|---|---|---|
| `KernelLoops.denseFrom`, `denseTo`, `selectedWords`, `wordsReadable` | selection form, padding | per batch | before the loop |
| `KernelLoops.lanes` | none | - | - |
| `KernelLoops.selected` | `words == null` | loop-invariant | unswitched by C2 |
| loop body `selected$ == 0L` | an empty bitmask word | per word, data | kept: never taken for `ALL`; at most one trap, no storm in the guard |
| `KernelLoops.validityWord` | `mayHaveNulls` | loop-invariant | unswitched |
| `KernelLoops.word` -> `Validity.loadWord` | end of buffer, byte-wise tail loop | per batch end | **the storm**; now `loadPaddedWord`, branch-free |
| `Math.max`, `Math.min` | lane bounds | branch-free | - |
| kernel definition (for example `ArithmeticDefinitions.divide`) | the error path | rare data | kept: only taken when the query reports an error |
| `KernelLoops.finishWord` | `mode` | loop-invariant | unswitched |
| `finishWord`, result mode | a word with a null | per word, data | removed: the validity word is always stored |
| `finishWord` -> `Validity.storeWord` | end of buffer, byte-wise tail | per batch end | now `storePaddedWord`, branch-free |
| `KernelLoops.appendPositions` | none (branch-free append) | - | - |

Outside the dense loops: `RowOutput` (the per-row loops' word output) and `Selections.select`, the
generated stages' `VectorOps`, and `CountInputs` call the checked `loadWord`/`storeWord`, whose
byte-wise tails are now separate methods that no padded bitmap reaches. The 124.10 traps
`Validity.fillRange` (`unstable_if`; called by `resetForReuse` once per batch, before the kernels)
and `PagePins.pin` (`array_check`; storage) are not inside a kernel loop and are noted, not fixed;
change 124.12 makes the reset proportional to the written rows.

## Gate report (task 4.2, 2026-11-14)

Instance: c7i.4xlarge `ec2-13-221-58-187` (the reused 124.10 instance A, datasets present), profile
`gate-124-11`, 52 minutes 46 seconds from start to the end of the closing calibration (build
2 minutes 15 seconds, typed 23 minutes, LDBC 25 minutes 54 seconds), idle states recorded and
restored, closing calibration stable (spread within 5 %). Base: tree `277451e` (archived 124.10);
change: HEAD (this change). Typed cells: 22 `*-filter-10` queries of types `small`, 1 worker on one
CPU, interpreted, 5 single-fork cells per tree, interleaved. LDBC: SF0.1, 2 cells per tree at 1
worker, 1 cell per tree at 4 workers, `GATE_LDBC` settings.

| Check (design D7) | Base | HEAD | Result |
|---|---|---|---|
| Typed: largest slowest/fastest fork ratio | 19.92 (`i64n-filter-10`) | 1.68 (`u16-filter-10`) | rule (<= 1.3) not met |
| Typed queries above 1.3 | 13 of 22 | 10 of 22 | |
| Recompilation storms on HEAD | - | none | met |
| LDBC SF0.1 geomean HEAD/base, 1 worker (30 queries) | | 0.813 | met (<= 1.0) |
| LDBC SF0.1 geomean HEAD/base, 4 workers (30 queries) | | 0.982 | met (within 3 %) |

Fork medians (ms) of the queries that showed the modes:

| Query | Base forks | HEAD forks |
|---|---|---|
| `i64n-filter-10` | 185.6, 9.3, 110.2, 183.3, 150.5 | 7.0, 8.4, 7.3, 7.4, 7.2 |
| `dn-filter-10` | 111.7, 177.8, 182.1, 179.5, 173.8 | 6.4, 6.2, 5.5, 6.1, 6.0 |
| `dt-filter-10` | 37.5, 37.3, 37.0, 36.7, 36.9 | 6.0, 6.7, 6.6, 6.9, 8.9 |
| `ss-filter-10` | 43.5, 72.1, 70.6, 71.7, 43.1 | 38.8, 39.0, 39.5, 39.6, 39.5 |
| `i64-filter-10` | 9.6, 9.0, 8.3, 7.9, 8.6 | 6.9, 7.8, 9.4, 7.6, 7.2 |
| `u16-filter-10` | 7.8, 5.2, 5.2, 4.8, 5.7 | 6.7, 5.1, 8.5, 5.2, 5.6 |

Reading: both modes are gone. No HEAD query is bimodal; every HEAD spread above 1.3 is one outlier
fork of a query of about 5-9 ms, and the base shows the same spread on queries that never had a
mode (`u16-filter-10` 1.64, `d-filter-10` 1.42, `f-filter-10` 1.31). The 1.3 rule is below the
noise floor of the gate's typed setting (2-5 s warm-up, 10 runs per fork) at these medians, so the
rule, not the change, fails. `dt-filter-10` was in the decoder's slow mode in every base fork
(about 37 ms) and is 6-9 ms now; LDBC SF0.1 at 1 worker is 19 % faster, which undoes the
regression of change 124.9 measured by 124.10.

## Decision (maintainer delegation, 2026-11-14)

The maintainer delegated the decision ("when you are done with 124.11, archive it"). Accepted:
storms and both LDBC rules are met; the fork-spread rule is recorded as not met for the reason
above. Change 124.15's checkpoint judges fork spread with its longer typed settings; a future gate
that needs a spread rule on sub-10 ms queries uses at least 30 runs per fork. The full `check`
still exceeds the container's 600 s bound; every module's tests pass when run separately
(`main` and `processor` together in 8 minutes); the maintainer runs `check` on the host.

## Risks

- **Padding changes buffer sizes** -> bytes counted by the memory governor; Arrow export lengths
  unchanged; tests on sliced and foreign bitmaps.
- **The guard test is flaky under load** -> it counts repeated deoptimizations after warm-up, not
  timings; one retry is not allowed to hide a storm.
- **The second mode stays unexplained** -> D3 records the evidence; the gate's fork spread shows
  whether it still matters.
