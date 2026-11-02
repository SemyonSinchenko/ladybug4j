# Design

## Evidence (change 104, 2026-11-02)

Local JFR attribution, laptop, 1 thread (`.agents-memory/104/profiles/`; proportions only):

| Query | Native buffer allocate and free | Notes |
|---|---|---|
| q08 | 19 % | `ArrowBuf.close` 13 % self, from `ScratchBuffers.allocate:27` ← `HashTable$WorkerPartitions.openDirectory:1334` ← `HashAggregate$LocalState.<init>:304` |
| q09 | 8 % | |
| q07 | 6 % | |
| q23 | 5 % | |

AWS baseline of `LdbcExecutionBenchmark` (2026-11-02 11:19 UTC, c7i.4xlarge, `full` preset: 3 forks ×
10 × 2 s, `-prof gc`, 1 thread, pinned to CPU 1 of the change 104 placement; raw JSON in
`.agents-memory/104/aws/2026-11-01/ldbc-execution-jmh/`). It ran right after calibration 4 of the
change 104 session; the labels apply the 5 % rule of change 104 design D3 to each score's own error.
The fork means agree within 3–6 %; the larger errors come from iteration-to-iteration swings,
consistent with young collections driven by the allocation per execution. Native warm medians at
1 thread on the same instance (phase 3): q01 0.06 ms, q03 0.01 ms, q08 0.18 ms, q09 0.05 ms,
q17 0.86 ms, q20 0.26 ms, q26 0.13 ms.

| Query | µs per execution | Score error (99.9 %) | Label | Heap per execution | Fork means (µs) |
|---|---|---|---|---|---|
| q01 | 2,378 | 7.1% | noisy | 514 KB | 2,377, 2,453, 2,305 |
| q03 | 331 | 0.3% | fact | 336 KB | 332, 330, 332 |
| q08 | 2,638 | 5.1% | noisy | 730 KB | 2,604, 2,676, 2,634 |
| q09 | 1,878 | 12.5% | noisy | 676 KB | 1,865, 1,829, 1,941 |
| q17 | 29,650 | 6.2% | noisy | 901 KB | 30,032, 29,326, 29,590 |
| q20 | 20,582 | 3.0% | fact | 241 KB | 20,799, 20,848, 20,100 |
| q26 | 2,241 | 6.1% | noisy | 615 KB | 2,223, 2,232, 2,268 |

## Evidence after change 104.2 (planning, 2026-11-02)

The change 104 open point ("measure after 104-2") is answered by the 104.2 bench-jar profiles
(`.agents-memory/104-2/profiles-bench/`; laptop, 1 thread, 20 000 runs, JFR `profile`; proportions
only). A sample counts as native buffer work when its stack holds Arrow memory, `MemoryOwner`,
`BufferLease`, `ScratchBuffers`, `ValueVector.allocate`, a segment fill, or `Unsafe` allocate/free.

| Query | Samples | Native buffer work | Largest sites (share of all samples) |
|---|---|---|---|
| q08 | 653 | 33.5 % | `RowBuffer.grow:831` 9.3 %, `HashTable$WorkerPartitions.openDirectory:1348` 8.9 %, `HashTable$WorkerPartitions.writableChunk:1919` 2.3 %, `HashTable$Partition.allocateDirectory:1071` 1.8 % |
| q03 | 167 | 37.1 % | `ValueVector.zeroFreshBuffers:1388` 7.2 %, `Validity.fillRange:59` 6.6 %, `ValueVector.newOwner:1531` 6.0 %, `ValueVector.leaseAndCache` 4.8 %, `PagePins.<init>:80` 2.4 % |

Top self frames inside that work: in q08, `ArrowBuf.close` 12.9 %, `AllocationManager.<init>` and
`LowCostIdentityHashMap.getModuloHash` 3.1 % each, `MemoryScope.register` 2.3 %; in q03,
`zeroFreshBuffers` 7.2 %, `Validity.fillRange` 6.6 %, `LowCostIdentityHashMap.getModuloHash` 6.0 %.

Reading of the code behind these sites:
- `openDirectory` allocates `(slots + slots / 2) * 8` bytes at the configured
  `aggregateDirectorySlots` (default 65 536), which is 768 KiB rounded to a 1 MiB Arrow buffer. It
  zero-fills the buffer per worker per `HashAggregate$LocalState`, and again per `COUNT(DISTINCT)`
  aggregate in `AggregateWorker`, whatever the number of groups.
- `ScratchBuffers.allocate` does not close the buffer it allocates. It takes a lease, zeroes the
  bytes, closes that lease, and returns the owner; every caller then takes a second lease. The
  12.9 % `ArrowBuf.close` self time sits under these lease closes of large fresh buffers. A lease
  close that is not the final authority only decrements a reference count, so the time is most
  likely first-touch page faults of the fill and `free` of large buffers, attributed to the
  nearest Java frame. Task 1.1 confirms this before step 1 is built.
- `ValueVector.allocate` pays for the Arrow bookkeeping, `malloc`, and scope registration, plus the
  zero and validity fill, for every vector of every chunk a worker creates per execution.

## Context

See proposal.md, "Why". The owner and lease model (`common/vector-memory`) and the database budget
(`common/memory-manager`) are fixed constraints. Every native buffer has one `MemoryOwner`. Each
owner creates its own segment scope (an `Arena` in `OWNER` mode). Physical release closes that
scope before the last Arrow reference drops, and that ordering is what keeps a saved segment from
reading released memory. A query's `MemoryGovernor` reserves from the database budget through its
holder in `EXECUTION`. The "Cleanup on every path" baselines of `processor/pipeline-runtime` require
governor and scope balances to return to zero after each execution. That rules out keeping native
leases across executions in statement or connection shells, which is why change 104.2 dropped its
shell pool.

## Goals / Non-Goals

**Goals:**
- Step 1: no per-execution native scratch sized by configuration rather than by need, and no
  second lease per scratch allocation.
- Every ownership, lifetime-mode, accounting, and leak rule holds unchanged for code that respects
  the lease protocol.

**Non-Goals:**
- Fewer zero or validity fills (proposal, "Non-goals").
- Native buffer reuse across executions; the gate dropped it ("Decision: no buffer pool").

## Decisions

### D1. The aggregate directory grows at its reset point (step 1)

`WorkerPartitions.openDirectory` opens `min(INITIAL_DIRECTORY_SLOTS, configured slots)` slots, with
`INITIAL_DIRECTORY_SLOTS` = 1 024 (16 KiB after rounding). `findOrAppend` already stops when the
directory is half full: it appends the pending tuples, resolves their handles, and then resets.
At that point no tuple is pending and every handle is a stored worker handle. Below the configured
maximum, the directory grows there instead of resetting. A directory of twice the slots is
allocated, every handle inserted since the last reset is rehashed into it using the hash stored
with its entry, and the old directory is closed. At the configured maximum the reset behaves
exactly as today. Growth is amortized O(entries), happens at most log2(maximum / initial) times
per directory, and is not counted as a reset.

Alternatives considered:
- Clear the small directory and reopen it larger. Rejected: each growth would close the
  partitions' runs, store duplicate entries, and add merge work and profile resets.
- Size the directory from the batch's tuple count. Rejected: a full batch of a few groups would
  still open 4 096 slots.

### D2. `ScratchBuffers` hands out the zeroing lease (step 1)

`ScratchBuffers.allocate` returns the owner together with the lease it zeroed through, as a small
record, so callers stop taking a second lease. Callers close lease, then owner, as today. A caller
that needs only the owner closes the lease at once. That trades the hidden second lease for an
explicit close and affects only the few callers that do not keep a lease. Zeroing through an
owner-level segment instead was rejected: the lease is the only authority for a segment.

### D3. Order of work and gates

Step 1 was built and measured first, with the change 104.2 local profile method, and the
maintainer decided at the gate (task 3.2) that step 2, a database buffer pool, is not built. The
AWS gate runs in change 104.5 ("Decision: AWS gate in change 104.5").

## Risks / Trade-offs

- [Directory growth rehashes entries] → It is amortized and bounded by log2(maximum / initial)
  growths, and the cost at the maximum is unchanged.
- [Growth allocates while a query runs, so a memory denial can now come at a growth instead of at
  directory open] → The total never exceeds what the fixed directory reserved at open, and a denied
  growth leaves the current directory intact for cleanup.

## Decision: no buffer pool (maintainer, 2026-11-02)

The 3.2 gate dropped step 2, the database buffer pool (formerly D3–D6 of this design). The
evidence is in "Session report":
- A pooled owner still opens and closes its own shared arena (former D3), and the pool leaves the
  zero fill unchanged (proposal, "Non-goals"). It would save only the Arrow bookkeeping, `malloc`,
  and `free`: about 0.18 µs per buffer in task 1.1, a few percent of the q03 and q08 samples.
- The shared-arena close, which JFR does not sample, is about a fifth of q03 and q08 wall time in
  task 3.1. Its cost is per owner, and q08 creates 219 owners per execution.
- Global-scope segments without per-owner arenas were considered and rejected: a stale segment
  would read freed or reused memory, or crash the JVM, instead of failing deterministically.
- A pool would add a holder of reclaimable `EXECUTION` bytes ahead of the spill protocol of change
  131 and help nothing that change needs.

Consequences:
- The `common/memory-manager` and `common/vector-memory` deltas are removed; only the
  `processor/hash-aggregate` delta remains.
- Group 4 of tasks.md is skipped.
- Change 104.5 (`104-5-consolidate-native-owners`) reduces the owner count: fewer owners, each
  keeping its own arena, so every stale segment access still fails deterministically.

## Decision: AWS gate in change 104.5 (maintainer, 2026-11-02)

This change is archived after its local gates, without an AWS session of its own. Change 104.5
task 6.3 runs one same-session AWS comparison over three trees: the commit before this change, the
commit of this change, and the tree of change 104.5. The hypothesis of this change is judged there,
on the step from the first tree to the second, under the change 104 5 % rule:
- H104.3: q08 improves beyond its own error, because a worker no longer allocates and zero-fills
  a 1 MiB aggregate directory per execution (local evidence: native buffer work 33.5 % → 20.5 % of
  q08 samples, "Task 3.1").
- No query regresses beyond its own error.

If the step fails either criterion, the maintainer decides on a follow-up change; this change is
not reverted.

## Session report

### Task 1.1: what the scratch allocate and close costs (2026-11-02)

Scope: `ScratchAllocationBenchmark` (common JMH), `smoke` preset (1 fork, 2 × 1 s warmup, 3 × 1 s
measurement, `-prof gc`), laptop (i5-1335U, clocks not pinned), 1 thread, standalone governor in
the default `OWNER` lifetime mode. Smoke scores with wide errors; read the rows as proportions.

| Case | 16 KiB (ns/op) | 1 MiB (ns/op) |
|---|---|---|
| Arrow `buffer` plus `close`, no owner | 178 ± 40 | 175 ± 43 |
| `Arena.ofShared()` open plus close | 7,289 ± 4,859 | 7,444 ± 2,454 |
| Owner allocate plus close | 7,660 ± 10,159 | 8,222 ± 11,121 |
| Owner allocate, one store per 4 KiB page, close | 8,240 ± 8,621 | 9,829 ± 16,000 |
| `ScratchBuffers.allocate` (zero fill) plus close | 8,880 ± 14,382 | 31,867 ± 10,999 |
| Zero fill of an already touched buffer | 231 ± 10 | 19,150 ± 2,295 |

Reading:
- At 1 MiB the **zero fill dominates**: about 19 µs of the 32 µs path, and it costs the same on a
  buffer whose pages are already resident. `Unsafe.setMemory` runs as a stub without a Java frame,
  so JFR charges its samples to the next inlined frame, the zeroing lease's `ArrowBuf.close` in
  the try-with-resources block. That explains the 12.9 % `ArrowBuf.close` self time in q08.
- **Arrow bookkeeping, `malloc`, and `free`** together are about 0.18 µs at either size. In this
  loop glibc reuses the freed 1 MiB chunk, so `free` returns no pages to the kernel.
- **First-touch page faults** add 0.6 to 1.6 µs at 1 MiB in this loop, within the errors. The
  chunk is reused, so its pages stay resident.
- Not one of the four candidates: **the owner's shared arena**. One `Arena.ofShared()` open plus
  close costs about 7.3 µs, which is nearly all of the owner's 7.7 to 8.2 µs overhead and does not
  depend on size. Closing a shared arena runs a thread handshake in VM code, which JFR's Java
  sampler does not see. Proposal "Non-goals" and the former pool decision D3 assumed per-owner
  arenas cost below 1 % because the profiles showed them below 1 %. This measurement contradicts
  that assumption; it was raised at the gate (task 3.2).

Raw output: `.agents-memory/104-3/scratch-jmh.log` and `arena-jmh.log`.

### Task 3.1: local attribution after step 1 (2026-11-02)

Scope: laptop (i5-1335U, `performance` governor, clocks not pinned), 1 thread, LDBC SF0.1. Bench-jar
JFR profiles of 20 000 runs for q03; q08 reached the 30 s measurement cap after 10 674 runs. JFR
`profile` settings, stack depth 128. Samples were bucketed with the rule of "Evidence after change
104.2". Proportions only.

| Query | Samples | Native buffer work (104.2 → 104.3 step 1) | Largest sites (share of all samples) |
|---|---|---|---|
| q08 | 614 | 33.5 % → 20.5 % | `RowBuffer.grow:831` 9.1 %, `HashTable$WorkerPartitions.writableChunk` 1.3 %, `ValueVector.newOwner:1531` 1.1 %, `HashTable$Partition.allocateDirectory` 1.1 % |
| q03 | 161 | 37.1 % → 34.2 % | `ValueVector.zeroFreshBuffers:1388` 8.7 %, `ValueVector.newOwner:1531` 7.5 %, `Validity.fillRange:59` 4.3 %, `PagePins.<init>:81` 2.5 % |

`openDirectory` no longer appears among the q08 sites (it was 8.9 %), and the `ArrowBuf.close`
self time fell from 12.9 % to 0.5 %. Top self frames inside the remaining native work: in q08,
`LowCostIdentityHashMap.getModuloHash` 5.0 %, `MemoryScope.register` 2.6 %, `MemoryOwner.allocate`
2.1 %, `AllocationManager.<init>` 1.6 %; in q03, `zeroFreshBuffers` 8.7 %, `Validity.fillRange`
4.3 %, `AllocationManager.<init>` and `getModuloHash` 3.1 % each. q03 was not a step 1 target; its
change is within sampling noise.

`make jmh-smoke INCLUDE='LdbcExecutionBenchmark'` (`smoke` preset, 1 thread): smoke errors of 60 to
400 % make the scores unusable. Heap per execution: q01 163 KB, q03 80 KB, q08 370 KB, q09 184 KB,
q17 496 KB, q20 122 KB, q26 142 KB.

Shared-arena closes, which JFR does not sample: the bench jar ran with
`-Xlog:handshake=debug`, 1 thread, 1 000 measured runs, logging on. Every `CloseScopedMemory`
handshake is one shared-arena close. The log times each handshake from the requesting thread, with
13 to 15 JVM threads targeted.

| Query | Executions (cold, warmup, warm) | Arena closes per execution | Mean handshake | Handshake time per execution | Warm median (logging on) |
|---|---|---|---|---|---|
| q03 | 8,835 | 32.0 | 3.1 µs | 99 µs | 461 µs |
| q08 | 1,944 | 219.0 | 3.6 µs | 796 µs | 3,772 µs |

The handshakes alone are about a fifth of each execution, in both queries. Neither the JFR native
buffer share nor the dropped step 2 pool covers this cost: the pool gave every pooled owner a new arena.

Raw output: `.agents-memory/104-3/profiles-bench/`, `ldbc-jmh-smoke.log`, and `handshake/`.
