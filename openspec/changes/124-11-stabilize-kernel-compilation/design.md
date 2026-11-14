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

## Risks

- **Padding changes buffer sizes** -> bytes counted by the memory governor; Arrow export lengths
  unchanged; tests on sliced and foreign bitmaps.
- **The guard test is flaky under load** -> it counts repeated deoptimizations after warm-up, not
  timings; one retry is not allowed to hide a storm.
- **The second mode stays unexplained** -> D3 records the evidence; the gate's fork spread shows
  whether it still matters.
