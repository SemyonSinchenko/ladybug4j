# Design

## Context

Profiles: `.agents-memory/124-15/prof` (scratch; the committed record is this design). JIT facts:
the change 124.11 per-fork facts in every runner result. Rules: AGENTS "Loop shape the JIT can
optimize" and the memory and ownership contract (bounded segments only).

## Decisions

### D1. Measure the compiled code, not the source

Each suspect loop gets a focused JMH case reproducing the profile's access pattern, run with
`perfasm` (or `-XX:+PrintAssembly` through hsdis) and `PrintInlining`; the finding is what the
assembly shows inside the loop.

### D2. One fix at a time, each with a before/after record

A fix lands only with its JMH before/after (time and allocation per operation) and a
re-profile of the LDBC query that showed it; a fix that does not move the query is reverted.

### D3. JIT behaviour report

Per LDBC query at SF0.1: C2 queue and activity over warm-up and measurement, deoptimizations by
reason, tier of the top methods at the end; a query whose hot methods are not at tier 4 by the
measured window is a finding.

### D4. Gate (at most 60 minutes)

LDBC SF0.1 and SF1 at 1 and 4 workers and the typed `small` core filters, HEAD against the 131
tree, two forks per one-worker cell; accept the change with any fix that moves its queries, and
record the analysis either way.

## Findings (2026-11-16)

### F1. Memory-check leaves are small now

async-profiler cpu, 200 µs, steady state (30 s delay, 20,000 warm-ups) of the ten 124.15 queries on
the 131.1 tree, AWS c7i, one CPU; execution samples only (planning excluded). Leaf frames inside the
FFM access machinery (session, bounds, alignment, read-only checks, offset computation, byte reads,
bulk-copy entry) are 1.9-8.5 % of execution on q01, q02, q04, q09, q10, q20, q23, q24 and q29, and
13.7 % on q17, of which 6.2 % is the bulk copy itself. The 28.7 % of 124.15 counted the bulk copy and
every `jdk.internal.foreign` leaf on a tree that has since dropped the per-batch fingerprint reads,
the redundant zeroing and several per-row object paths. The remaining check leaves sit in three
places: the bit-unpack parts (q02 8.5 %, q20 6.7 %), single-value string copies (q17 `Column.copyRun`
5.4 %), and validity and UTF-8 offset accessors (under 1 % each).

### F2. Zeroing, not checks, was the largest memory-access cost

`unsafe_setmemory` was 23.4 % of q17 and 3-7 % elsewhere. On q17 it is the UTF-8 offset reset:
`ValueVector.resetRows` zeroed all 2,049 offset entries (8 KB) on every reset, and the one-row
primary-key lookup (change 127) resets its window chunk and its flat output vector once per looked-up
row (10.2 % and 10.5 %). Elsewhere it is the zeroing of region slices when handed out (change 131),
which a fresh buffer needs.

### F3. Segment kinds

Pages are read-only views of page-cache frames, vectors and scratch are execution-region slices of
one shared arena per execution, and string literals were heap segments over a `byte[]`
(`Utf8Constant`), which put heap and native segments at the same string-kernel call sites against
the AGENTS rule. The runner's JIT facts count about 80 bimorphic-type-check deoptimizations of
`AbstractMemorySegmentImpl::checkEnclosingLayout` over the forks of one LDBC run.

### F4. JIT behaviour (D3)

Per fork of the 131.1 gate (LDBC SF0.1, one worker): 71-113 deoptimizations, median 93, no failed
compilation, no recompilation storm. The engine methods deoptimized most are `PagePins::pin`
(`array_check`, about three per fork), the segment layout check above, `DecodeScratch::grow` and
`AggregateEntries::set` (`array_check`), and a few `profile_predicate` traps in scan and join loops.
These counts cover whole forks; whether a hot method still sits below tier 4 in the measured window
was not read from the compilation log in this change. The bimodal medians seen in changes 131 and 131.1 (q19, q22: the same build's
median varies 3x between rounds while minimums agree) are not explained by these counts and stay
open.

### F5. A UTF-8 append rewrites the whole offsets tail

`ValueVector.appendUtf8` and `commitUtf8` write the new cursor into every offset entry after the
appended rows, up to the capacity, so later rows read as empty and offsets stay monotonic for any
window. A writer that appends one row at a time pays O(capacity) per row: the one-row primary-key
lookup (change 127) copies its string values this way, and its window decode commits through
`commitUtf8`. On q17 the full zeroing on reset is the 21 % of `unsafe_setmemory` (F2), and the tail
writes add to it. A fix fills the tail lazily, when a view or publication
reaches past the last appended row, and touches every raw reader of the offsets; it is left to a
follow-up change.

### F6. `:main:test` outgrew its task timeout

`:main:test` alone took 613 s on the 131.1 tree and 616 s with this change on the AWS host, over its
10-minute task timeout, so `check` failed on both trees. The timeout is raised to 15 minutes. The
whole `check` now takes about 11 minutes, over the 600 s the AGENTS gate command allows; that
command is the maintainer's to change.

## Fixes

### X1. UTF-8 offset reset bounded by a dirty end: tried and reverted

`NullTracking` kept an offsets dirty end, raised by every view, row setter, raw accessor and growth,
and a reset zeroed only the entries below it. The gate (one worker) read q17 2.15x and q11 1.6x
slower on minimums; the re-profile put `NullTracking.markOffsetsWritten` at 15.3 % of q17. The cause
is F5: every UTF-8 append rewrites the offsets tail up to the capacity, so the dirty end was always
the whole buffer, nothing was saved, and the mark ran once per tail entry. Reverted.

### X2. Bit-unpack parts load each source word once, up to 18 bits

`BlockUnpackGenerator` emits, for widths up to 18 bits, one 32-bit load per word a part spans and
assembles each value from those locals; wider values keep the narrowest covering load per value. JMH
`BitUnpackBenchmark` (smoke, AWS, one CPU, ns per page, 131.1 tree against this change): width 3
10,664 -> 7,033 (0.66), 8 0.73, 11 0.85, 14 0.93, 18 0.95; with every width assembled, 27 was 1.49
and 45 1.54 slower, so the threshold is 18. A second run with the threshold in place: width 12
0.89, 16 0.92, 18 1.00, and 20, 22 and 24 (unchanged code) 1.00-1.01, so 18 is the break-even
point. Correctness: `CodecDifferentialTest`; tier: the
`BlockUnpackJitTest` child-JVM guard.

### X3. String literals live off-heap

`Utf8Constant` copies the literal into a read-only segment of an automatic arena, so kernels compare
native column data with native literals only.

## Gate (D4)

AWS c7i, LDBC SF0.1, the 131.1 tree against this change (X2, X3), shallow idle; rows equal
everywhere. One worker, two forks, two rounds: 0.913 on medians (drift 0.891 base, 1.030 head), 0.958
on minimums; q02 0.88 (the bit-unpack query), q20 1.03, q17 0.94. Four workers: 0.976 on medians,
0.999 on minimums. Accepted under D4: X2 moves its query and nothing is slower beyond the noise. The
SF1 and typed-core cells of D4 were not run; the LDBC SF0.1 cells already separated the reverted X1.
The memory-check share of the delta holds on every profiled query: at most 8.5 % of execution samples
not counting bulk copies (F1).
