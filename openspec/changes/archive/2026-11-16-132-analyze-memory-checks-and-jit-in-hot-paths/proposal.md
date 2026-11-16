# Proposal

Depends on: 131-cut-fixed-execution-setup-and-teardown; 124-15-run-third-performance-checkpoint
(the profiles); 124-11-stabilize-kernel-compilation (the per-fork JIT facts).

## Why

The change 124.15 async-profiler recordings of the ten worst LDBC queries (SF0.1, 1 worker, second
half of each fork, Java threads) put **28.7 % of samples in the memory-access machinery as the
leaf frame**, about 13 % of them in checks alone:

| Leaf frame | Share of Java samples |
|---|---:|
| `MemorySessionImpl::checkValidStateRaw` (liveness) | 4.0 % |
| `AbstractMemorySegmentImpl::checkBounds` | 2.9 % |
| `AbstractMemorySegmentImpl::isAlignedForElement` | 2.1 % |
| `AbstractMemorySegmentImpl::checkReadOnly` | 1.8 % |
| `NativeMemorySegmentImpl::unsafeGetOffset`, `sessionImpl` | 2.3 % |
| `ScopedMemoryAccess::getByteInternal` (byte-at-a-time reads) | 2.5 % |
| `SegmentBulkOperations::copy` | 5.7 % |

Checks that show up as leaf frames in compiled code were not hoisted out of their loops, against
the hot-path rule "validate once per batch, then loop raw". The JIT side is unsettled too: in the
same forks the C2 compiler threads take 41 % of all samples in the second half of the run, so C2
still compiles during measurement; LDBC forks see 120-210 deoptimizations each; one-worker fork
spreads have a median of 1.36 (124.15 H3); and C1 alone is 4.5x slower (JV2), so tier placement
matters. Change 124.11 already found one compile failure that pinned a hot method at tier 2.

## What Changes

A deep analysis, with the fixes it justifies:

- **Per hot loop, the compiled shape:** for the top loops of the profiles (string column copy and
  resolve, `BlockUnpack`, `Validity` reads, string kernels, hash probe, extend), the C2 output with
  JMH `perfasm`, `-XX:+PrintInlining` and `-XX:+PrintCompilation`: which checks remain inside the
  loop and why (shared versus confined sessions, a segment that escapes, a non-final segment
  field, an access through an unaligned or read-only view, a call that is not inlined, a loop
  that is not counted).
- **Segment kinds at each call site:** native, heap, read-only, and region slices; mixed kinds
  that make a site megamorphic; slices allocated per access.
- **JIT behaviour per fork:** compile queue length and C2 activity over the measured window, the
  deoptimization reasons by method, tier transitions of the hot methods, and whether code cache,
  inlining budget or method size limits cut the hot loops (`-XX:+PrintCodeCache`, JFR compiler
  events, the change 124.11 JIT facts).
- **Cold first execution (124.15 JV1):** the first execution in a fresh JVM got slower since
  124.10 on several queries beyond the host's drift (q01 83 -> 117 ms, q09 31 -> 51 ms, q03
  5.1 -> 7.5 ms; q17 improved 992 -> 476 ms): class loading, interpreter time and compile cost of
  the hot methods in the first execution, against the 124.10 tree.
- **VM handshakes:** `Handshake::execute` from the VM thread showed in the steady-state
  profiles (0.7 % of Java samples); which operation requests them during execution.
- **Per-JVM slow modes:** the bimodal forks that remain after change 124.11 (LDBC SF1 one-worker
  fork spread median 1.36, up to 6x; typed `es-extend` 1.75 s against 7.2 s): per slow fork, the
  compiled versions, inlining decisions and deoptimizations of its hot methods against a fast
  fork of the same query, until the cause is named.
- **Decision records** for each finding in design.md: the cause, a focused JMH case before and
  after, and the fix (for example a loop restructured so the check hoists, a confined view inside
  a worker, an aligned layout, a final local copy of the segment), or the reason it stays.
- **A guard test** per fixed loop where the child-JVM JIT guard of change 124.11 can observe it.

## Non-goals

- Replacing FFM with `Unsafe` or unbounded segments (forbidden by the memory rules); a JVM
  upgrade or flags users must set.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `common/vector-memory`: hot loops free of per-access memory checks, with evidence.

## Impact

- `storage` (column copy and resolve, block unpack), `common/vector` (`Validity`, views),
  `expression` (string kernels), `processor` (hash probe, extend), JMH cases under `spike` or the
  modules' `jmh` source sets, child-JVM guard tests.
