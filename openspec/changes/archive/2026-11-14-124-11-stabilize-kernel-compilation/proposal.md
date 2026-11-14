# Proposal

Depends on: 124-10-run-second-performance-checkpoint (its data, the runner facts, the `checkpoint2.py`
kit); 124-9-reshape-kernel-loops (the dense kernel loops this change repairs).

## Why

The second checkpoint (change 124.10) found that the generated interpreter kernels compile into one
of several speeds per JVM, by chance. The same typed filter takes about 8 ms in one fresh JVM and
150-470 ms in the next; LDBC SF0.1 and SF1 at one worker are about 20 % slower on HEAD than before
change 124.9, which no earlier gate measured. Two mechanisms were seen on the laptop:

- **A recompilation storm.** `Validity.loadWord`, inlined into the dense loops, has a byte-wise tail
  loop for a bitmap's last word. It runs once per batch, fails C2's profile-based loop predicate
  (`profile_predicate`, `-Xlog:deoptimization`), and the kernel is recompiled up to about 180 times
  until C2 gives up and leaves it in slow code (the 100-190 ms mode). `-XX:-UseProfiledLoopPredicate`
  removes this mode (12 of 15 forks fast against 6 of 15), which confirms the mechanism, but a library
  cannot set its host's JVM flags.
- **A second, milder mode** (about 5x, ~35 ms) with no difference in traps; heavy compiler logging
  hides it, so its cause (probably an inlining decision) is open.

Until both are understood and fixed, every one-worker number of the project is a lottery, and no
later change can be measured reliably. The runner also cannot see JIT behaviour today, and its
context-switch counter reads the main thread only (a 124.10 measurement bug).

## What Changes

- **Kernel loop shape:** no rarely taken path inside a hot kernel loop. Word loads of validity and
  selection bitmaps never reach a byte-wise tail inside the loop: bitmaps are allocated with at least
  8 readable bytes past their last word, and any remaining tail is handled once, after the loop, in a
  separate method. The other helpers that trapped in the 124.10 recordings (`Validity.fillRange`
  `unstable_if`, `PagePins.pin` `array_check`) are audited the same way.
- **The second mode:** investigated with JFR compiler events (`jdk.CompilerInlining`,
  `jdk.Deoptimization`, `jdk.Compilation`) on slow and fast forks; fixed when attributable, otherwise
  documented with its evidence and a follow-up.
- **JIT facts in the runner:** per fork, deoptimizations by method and reason, recompilations per
  method, and compilation failures, from the fork's JFR recording; a recompilation storm is flagged in
  the result document and the checkpoint report.
- **Context switches of every thread:** the runner sums `/proc/self/task/*/status` instead of reading
  the main thread only.
- **A JIT stability guard test** in `check`: steady-state kernel loops in a fresh JVM show no repeated
  deoptimization of a kernel or a bitmap helper.
- **A short AWS gate (at most 1 hour)** on the placement that exposed the problem.

## Non-goals

- New kernels, Vector API kernels (the change 124.9 D10 candidate is decided by change 129), or
  generated-stage changes beyond the shared bitmap helpers.
- JVM flags as a fix. Flags may be used only to diagnose.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `codegen/kernel-emitter`: hot kernel loops keep rarely taken paths out of the loop, guarded by a JIT
  stability test.
- `common/vector-memory`: validity and selection bitmaps have readable padding past their last word.
- `benchmark/perf-harness`: JIT facts per fork; context switches over every thread.
- `storage/native-node-scan`: the generated bit-unpack routines compile at every JIT tier (the
  second slow mode, found by task 1.1 in the storage decoder, not in the kernels).

## Impact

- `common` (`Validity`, bitmap allocation in vectors and selections; the `ForkedJvm` test fixture),
  `expression` (kernel templates and the generated kernels), `storage` (`BlockUnpackGenerator`, the
  generated unpack routines), `main` (the native-process gate sanctions the new test fixture).
- `benchmark` (worker JFR events, process facts, result document, help text), the native runner
  (null JIT facts), `benchmark/harness/remote/checkpoint2.py` (profile `gate-124-11`, report flag).
- Tests: the kernel and the unpack guard tests, bitmap padding tests, runner document tests.
- `openspec/README.md`: row 124.11 in the order table.
- No `support-matrix.json` status change.
