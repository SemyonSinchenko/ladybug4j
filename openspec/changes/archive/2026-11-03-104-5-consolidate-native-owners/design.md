# Design

## Evidence (change 104.3, 2026-11-02)

Laptop (i5-1335U, `performance` governor, clocks not pinned), 1 thread, LDBC SF0.1, bench jar,
interpreted mode. Proportions and counts only; timings are not facts.

**Cost of one owner.** `ScratchAllocationBenchmark` (change 104.3 task 1.1, `smoke` preset): one
`Arena.ofShared()` open plus close costs about 7.3 µs in the benchmark JVM, nearly all of an owner's
7.7–8.2 µs allocate-plus-close overhead. Arrow bookkeeping, `malloc`, and `free` together cost about
0.18 µs. The cost does not depend on the buffer size.

**Arena closes per execution.** The JVM handshake log (`-Xlog:handshake=debug`, one
`CloseScopedMemory` handshake per shared-arena close, 13–15 JVM threads targeted):

| Query | Arena closes per execution | Mean handshake | Handshake time per execution | Warm median (logging on) |
|---|---|---|---|---|
| q03 | 32.0 | 3.1 µs | 99 µs | 461 µs |
| q08 | 219.0 | 3.6 µs | 796 µs | 3,772 µs |

**Owners per execution by site.** A temporary local instrumentation of `MemoryOwner.open`
counted every owner that opened an arena, by allocation site (500 measured runs plus warmup; the
totals equal the handshake counts exactly). Sizes are rounded allocation bytes.

q08, 219.1 owners per execution:

| Owners | Avg bytes | Site |
|---|---|---|
| 50.0 | 36 | `RowBuffer.ensureRows` validity bitmaps of hash-table chunk columns |
| 32.0 | 2,048 | `RowBuffer.ensureRows` internal-ID table-ID arrays of chunk columns |
| 32.0 | 2,048 | `RowBuffer.ensureRows` internal-ID offset arrays of chunk columns |
| 18.0 | 2,844 | `RowBuffer.ensureRows` fixed-width values of chunk columns |
| 17.0 | 4,096 | `HashTable$WorkerPartitions.writableChunk` chunk entry regions |
| 16.0 | 196 | `HashTable$Partition.allocateDirectory` merged partition directories |
| 14.0 | 11,190 | `VectorLayouts.install` operator local-state vectors |
| 5.0 | 12,298 | `DecodeScratch.grow` |
| 4.0 | 12,352 | `HashJoinProbe$ProbeState.install` vectors |
| 4.0 | 256 | `FunctionExpressionEvaluator.create` result vectors |
| 4.0 | 4 | `LiteralExpressionEvaluator.create` literal vectors |
| 3.1 | 4,096 | `PagePins.<init>` staging page |
| 3.0 | 16,384 | `AggregateWorker.hashVector` |
| 3.0 | 8,192 | `Selections.select` selection scratch |
| 10.0 | 4 | single-position selections (`Flatten`, literals, worker chunk) |
| ~4 | — | others, each at most 2 per execution |

q03, 32.0 owners per execution:

| Owners | Avg bytes | Site |
|---|---|---|
| 16.0 | 13,360 | `VectorLayouts.install` vectors of `QueryPrimaryKeyLookup`, `ScanRelTable`, and `PrimaryKeyScanNodeTable` local states |
| 6.0 | 8,320 | `QueryPrimaryKeyLookup$LocalState.<init>` vectors |
| 4.0 | 4,096 | `PagePins.<init>` staging page, one per scan state |
| 2.0 | 5 | `LiteralExpressionEvaluator.create` literal vectors |
| 4.0 | 4 | single-position selections (`Flatten`, `StreamingTask$Worker.create`, literals) |

Reading:
- In q08, 132 owners (60 %) are the fixed-size column buffers of hash-table chunks. `RowBuffer`
  gives each column its own validity buffer and one or two value buffers, and a hash-table
  chunk's columns start at the chunk's fixed row capacity and never grow (`RowBuffer` class
  description). They live and die with their chunk, whose entry region is already one owner.
- In q03, 24 owners (75 %) are vector buffers. `ValueVector.allocate` creates one owner per
  buffer: values, validity, and for internal IDs a table-ID and an offset array. A nullable
  fixed-width vector therefore has two owners, a nullable internal-ID vector three.
- Ten q08 owners and four q03 owners hold 4 bytes: the single-position selection of a flat chunk.

Raw data: `.agents-memory/104-3/handshake/` and `.agents-memory/104-3/owners/` (not
authoritative).

## Context

The owner and lease model (`common/vector-memory`, "One owner and retainable lease model",
"Owner-level segment lifetime") is a fixed constraint. Every native buffer has one owner. In the
default mode the owner's arena closes at physical release, before the final Arrow reference drops,
so a saved segment used after release fails. That requirement already rules out segments whose
scope outlives their bytes. The 104.3 gate rejected global-scope segments for this reason. The
`CHECKED_LEASE` mode gives each lease its own arena; this change does not touch it.

Result handoff (`MemoryScope.transferToResult`) moves every owner of a scope at once, and
publication (`PublicationRetain.exportView`) can already export an offset range of an owner's
buffer as its own Arrow buffer.

## Goals / Non-Goals

**Goals:**
- Fewer owners, and therefore fewer arena opens and closes, per execution: at least half fewer
  in q03 and q08 (see D6 for the targets).
- Every ownership, lifetime-mode, publication, accounting, and leak rule holds unchanged. A
  stale segment of any member of a group fails deterministically after the group's release.
- Spilling (change 131) keeps working at the granularity it needs: a released group returns its
  bytes to the budget at once.

**Non-Goals:**
- See proposal.md, "Non-goals". In particular no change to segment scoping or lifetime modes,
  and no grouping of growable buffers.

## Decisions

### D1. A group is an ordinary owner with sliced members

A group is one `MemoryOwner` over one allocation sized for all its members. Each member is a range
`[offset, offset + bytes)` of that allocation, and its user holds a lease on the group owner and
the bounded slice of the lease's segment. No new ownership type, reference count, or allocator is
added: the owner's lease count and Arrow's reference count stay the only authorities.

Rules:
- **Same lifetime.** Members are allocated together, belong to one scope, and are released
  together. The group's physical release happens when the owner and every member lease have
  closed. A member never outlives the group, and result transfer moves the group as a whole (it is
  one owner of one scope).
- **Bounded members.** A member's segment is an `asSlice` of the lease segment, so an access past
  the member's range fails like any out-of-bounds access.
- **Alignment.** Members start at 64-byte offsets, the Arrow alignment recommendation, and the
  group's total is rounded once by `MemorySizes.roundedAllocationBytes`.
- **Zeroing.** One fill over the group replaces the per-member fills. The contents rule of fresh
  buffers is unchanged.
- **Publication.** Exporting a member retains the group owner once per exported member and
  exports the member's range with `PublicationRetain.exportView`. The group stays alive until
  the last export is released. Raw addresses stay inside `ArrowSegments`.
- **Growth leaves the group.** A member that needs more bytes than its slice moves to an owner of
  its own, exactly as a growing buffer is replaced today; its old slice stays allocated, unused,
  until the group is released.

A small record names a member (`owner`, `offset`, `bytes`) and a static helper lays out a group from
a list of member sizes with overflow-checked offsets. Neither is a public contract type unless a
caller outside `common` needs it.

Alternatives considered:
- **Global-scope segments without per-owner arenas.** Rejected at the 104.3 gate: a stale segment
  would read freed or reused memory, or crash the JVM, instead of failing.
- **One arena per scope** (query, worker, or sink) shared by many owners. Rejected: no buffer of
  the scope could be freed before the arena closes, so a replaced growing buffer and a spilled
  buffer (change 131) would keep their bytes until the query ends.
- **Confined arenas.** Rejected: only the creating thread may close one, and owners are closed by
  other threads on cancellation and scope cleanup.
- **A custom allocator or a buffer pool.** Rejected at the 104.3 gate: Arrow, `malloc`, and `free`
  cost 0.18 µs per buffer, and pooled owners would still open their own arenas.

### D2. Hash-table chunks: one owner per chunk (step 1)

`HashTable$WorkerPartitions.writableChunk` already allocates one entry region per chunk (hashes,
chain links, list starts and counts, state slots). The chunk's key, payload, and list-reference
columns are sized by the chunk's fixed row capacity, so their fixed-size buffers are added to that
region: validity bitmaps, fixed-width and Boolean values, internal-ID table-ID and offset arrays,
and string offsets. `RowBuffer.forHashTable` gets a borrowed-region form: its fixed buffers are
slices of the chunk region with no owner of their own, and only growable buffers (string bytes)
stay owned. List stores and `PartitionStrings` belong to the partition and are unchanged.

`RowBuffer`'s other uses (result collector, flat accumulate) keep growable owned buffers.
"Partitions are released independently" holds, because a chunk belongs to exactly one partition
and is released with it. "Partition columns read as Arrow" holds through `exportView` ranges of
the chunk region.

Expected effect on q08: 132 owners fewer per execution. This step comes first because it is the
largest site and does not touch `ValueVector`.

### D3. Vectors: group only where rounding costs nothing (step 2)

The shared vector allocator rounds every allocation below 16 MiB up to a power of two
(`MemorySizes.roundedAllocationBytes`), so a group's total is rounded once. Vector value buffers
are powers of two at the default capacity: a nullable `INT64` vector holds 16 384 value bytes and
256 validity bytes, and one group of both would round to 32 KiB. Grouping is therefore limited by
one rule, `MemorySizes.groupFits`: a set of buffers is grouped only when the rounded group size
exceeds the sum of the members' individually rounded sizes by at most
`MemorySizes.GROUP_ROUNDING_ALLOWANCE` (1 KiB). The allowance lets tiny buffers, such as a
literal's 8 value bytes and its validity byte, share an owner at a cost of at most 1 KiB per group,
far below the cost of an arena (design "Evidence").

First, `ValueVector.allocate` groups the buffers of one vector under that rule: all of them when
they fit (small vectors), else the non-validity buffers when they fit (the table-ID and offset
arrays of an internal-ID vector, 2 × 16 KiB = 32 KiB exactly), with the validity bitmap on its own
owner. A vector already allocates its buffers together and closes them together. Its auxiliary
UTF-8 data buffer (an empty owner at allocation, without an arena) stays separate and grows on its
own, and `adoptBuffers` keeps one owner per adopted buffer.

Then, where an operator local state creates the vectors of its chunk together
(`VectorLayouts.install` callers, `HashJoinProbe$ProbeState`, `AggregateWorker` hash vectors), a
chunk-level factory groups the validity bitmaps of those vectors, which the per-vector rule leaves
on their own owners. A vector that `install` rejects is closed, but its slice stays allocated until
the group closes. Value buffers are never grouped across vectors.

Expected effect on q03 (rough, from the site table): about 5 owners fewer from internal-ID
vectors and about 4 from local-state validity groups. The arena count is measured after
per-vector grouping, before the chunk-level factory is built, and the second part is dropped if
it adds too little.

### D4. Small per-state buffers (step 3)

- Single-position selections (4 B) take their position from the chunk state's group, or from a
  small fixed region the chunk state already holds, instead of a 4-byte owner each.
- Literal vectors of one evaluator share a group.
- `PagePins` staging is a bounce buffer used only inside one page load (`BufferManager.load`):
  the file page is read into it and then copied into the claimed cache frame. While a page is
  `LOADING`, its frame belongs to the loading reader alone (the clock skips loading frames, and
  other readers poll until `RESIDENT`). A miss therefore reads the file page directly into the
  frame through a writable `ByteBuffer` that each block precomputes per frame at creation, and
  `PagePins` holds no staging page. A failed or short read returns the frame to the free list as
  today; its partial bytes are never visible, because the page is not published and the next load
  overwrites the whole frame. This also removes one 4 KiB copy per miss. Sharing one staging page
  per worker was considered and rejected: storage creates scan states from a governor and a scope
  only, so it would need a new parameter on every scan entry point or hidden per-scope state.

### D5. Owner budget per execution

The existing arena-creation counter of `MemoryMetrics` counts owners in `OWNER` mode. An
allocation-budget test in `main` runs a warm prepared query many times and asserts that the arena
creations per execution stay within a documented constant per operator, defined as a named
`static final` next to the code it bounds, like the 104.2 heap budget. This is the MODIFIED
scenario of "Per-execution allocation of a prepared statement".

### D6. Order of work and gates

Steps 1 to 3 run in order, each followed by its focused tests and a local arena count of q03 and
q08 with the handshake log. Targets (local, arena closes per execution): q08 from 219 to at most
90 after step 1, and q03 from 32 to at most 21 after steps 2 and 3 (see "Decision: step 3 keeps only the shared staging page"). A step that misses its target
is reported to the maintainer before the next step.

The AWS gate also carries change 104.3, which was archived without an AWS session of its own
(104.3 design, "Decision: AWS gate in change 104.5"). One session on one instance runs a
calibration and then `LdbcExecutionBenchmark` (`full` preset, 1 thread) over three trees, in this
order: **A**, the commit before change 104.3; **B**, the commit of change 104.3; **C**, the tree
of this change. Each tree also gets one handshake-log run of q03 and q08 for arena closes per
execution. Labels follow the change 104 5 % rule on each score's own error. Hypotheses:
- **H104.3 (A → B):** q08 improves beyond its own error, because a worker no longer allocates and
  zero-fills a 1 MiB aggregate directory per execution.
- **H104.5 (B → C):** q03 and q08 improve beyond their own errors, because each execution opens
  and closes fewer shared arenas (targets above; q08 at most 90, q03 at most 21 per execution).
- **No regression:** on neither step does any query regress beyond its own error.

A failed criterion is reported to the maintainer before this change is archived. A failure of
H104.3 leads to a follow-up change, not to reverting the archived 104.3.

## Risks / Trade-offs

- [Rounding waste: one group rounds to the next power of two, so a group can hold up to twice the
  bytes of its members] → Separately rounded members waste bytes too. The local measurement after
  each step records native high-water bytes per execution, and the AWS gate records heap and
  native bytes.
- [A wide group keeps released members' bytes until the whole group closes] → Groups only hold
  members with the same lifetime by construction (D1); growable buffers never join a group.
- [A bug that uses one member's segment after its user closed its lease, while the group is still
  alive, reads valid bytes of the group] → This is the same contract violation that "Saved
  segment while other authority remains" already describes for one owner, and the
  `CHECKED_LEASE` mode detects it. After the group's release, every stale member segment fails.
- [Exporting one member keeps the whole group alive and accounted] → The consumer sees only the
  member's range, and the group's bytes stay accounted until the export is released, as for any
  publication retain. Result vectors (`CLIENT_RESULTS`) are grouped only per vector, never per
  chunk, so a client export never pins another vector's bytes.
- [Larger zero fills per group] → The bytes filled are the same; only the number of fill calls
  drops.

## Open questions

- Merged partition directories (16 owners per q08 execution, 64–256 B). Grouping them across
  partitions conflicts with "Partitions are released independently". A later change can size
  them into the partition's first chunk region or skip the directory for tiny partitions.
- Whether `DecodeScratch` (5 owners per q08 execution, growable) should start at a size that
  avoids its early growth steps. It is growable, so it is outside this change unless its growth
  turns out to be one step per execution.
- Whether the arena handshake cost grows with the number of JVM threads on the AWS instance
  (16 vCPUs, more GC and compiler threads than the laptop). The AWS session records the handshake
  log once at 1 thread, to set the expected gain.

## Decision: vectors group only where rounding costs nothing (maintainer, 2026-11-02)

Before group 3, the allocator's power-of-two rounding showed that per-vector grouping as first
planned would nearly double vector memory: 16 384 + 256 bytes round to 32 KiB, and the 32 KiB of
an internal-ID vector's arrays plus its validity round to 64 KiB. The maintainer chose to group
only where rounding costs at most a small allowance (D3). Alternatives not taken: a 64-byte
rounding policy for the vector allocator, which changes the rounding contract every governor
reservation relies on and belongs to its own change; and dropping vector grouping. Consequences:
- The q03 target becomes at most 16 owners per execution after steps 2 and 3 (D6), instead of 12.
- Task 3.1 groups per vector under the rule, and task 3.3's chunk-level factory groups validity
  bitmaps only.

## Decision: step 3 keeps only the shared staging page (maintainer, 2026-11-02)

After group 3, D4's first two parts turned out to gain nothing. A single-position selection
needs one 4-byte buffer per chunk state, so a group of the chunk state is still one owner; the 4
such owners of q03 belong to 4 different chunks, and merging them would need a new per-worker
small-slot mechanism and a rework of how a selection reuses and swaps its buffer. Literal vectors
already became one owner each in task 3.1. Consequences:
- Tasks 4.1 and 4.2 are not built.
- Step 3 builds only the per-worker `PagePins` staging page (task 4.3), behind its overlap test.
- The q03 target becomes at most 21 owners per execution after step 3 (24 after task 3.3, minus up
  to 3 staging pages); the q08 target stays at most 90.

## Decision: page misses read directly into the frame (maintainer, 2026-11-02)

Task 4.3 first planned one staging page per worker behind an overlap test. Storage does not know
the worker, so that would change every scan entry point. The maintainer accepted reading misses
directly into the claimed frame instead (D4), which removes every staging owner. The q03 target
stays at most 21 owners per execution.

## Decision: gate outcomes accepted (maintainer, 2026-11-03)

The maintainer accepted the task 6.3 session report: H104.5 holds; H104.3 is not met, with no
regression on either step, and is recorded as such without a follow-up change (its directory
growth still lowers q08's heap per execution from 382 KB to 367 KB).

## Session report

Trees for the AWS gate (task 6.3): **A** = `d692c4b` (before change 104.3), **B** = `db79dcb`
(change 104.3; the commit also holds this change's planning documents, but no code of it).

### Task 2.4: local measurement after step 1 (2026-11-02)

Scope: laptop (i5-1335U, `performance` governor, clocks not pinned), 1 thread, LDBC SF0.1, bench
jar, interpreted mode. Arena closes: `-Xlog:handshake=debug`, 1 000 measured runs plus warmup
(`.agents-memory/104-5/handshake.sh`). Native high-water: the `ladybug4j.Query` JFR event
(`memoryHighWaterBytes`, the query governor's high-water) under `benchmark/perf/ladybug4j.jfc`,
median of the last 200 executions (`highwater.sh`). Tree B was built from `git archive db79dcb`.
Timings with logging on are not facts.

| Query | Arena closes per execution (B → step 1) | Governor high-water per execution (B → step 1) | Result checksum |
|---|---|---|---|
| q03 | 32.0 → 32.0 | 278.7 KiB → 278.7 KiB | unchanged |
| q08 | 219.0 → 89.0 | 430.3 KiB → 462.8 KiB (+7.6 %) | unchanged |

q08 meets its step 1 target of at most 90 owners per execution. q03 has no hash table in its
plan, as expected. The q08 high-water grows by the power-of-two rounding of one chunk allocation
instead of several smaller ones (design, "Risks / Trade-offs").

Two `HashJoinTest` budget assertions counted native allocations per chunk under the old layout
(the entry region plus one allocation per column buffer: 4 per chunk for an internal-ID key, 9
with an `INT64` and a string payload). They now count one allocation per chunk plus one per string
column's bytes, as "One allocation per chunk" requires. The assertions are stricter, not weaker.

### Task 3.2: local measurement after per-vector grouping (2026-11-02)

Same scope and scripts as task 2.4; owner sites from the temporary instrumentation of change 104.3
(300 measured runs plus warmup, reverted afterwards).

| Query | Arena closes per execution (B → step 1 → 3.1) | Governor high-water (B → 3.1) | Result checksum |
|---|---|---|---|
| q03 | 32.0 → 32.0 → 26.0 | 278.7 KiB → 278.8 KiB | unchanged |
| q08 | 219.0 → 89.0 → 81.0 | 430.3 KiB → 462.9 KiB | unchanged |

Remaining q03 owners per execution: 17 vector owners of the `QueryPrimaryKeyLookup`,
`ScanRelTable`, and `PrimaryKeyScanNodeTable` local states (value buffers of 16 KiB, internal-ID
array pairs of 32 KiB, and about 6 validity bitmaps of 256 B), 4 `PagePins` staging pages, 4
single-position selections, and 1 literal vector group.

Step 3 (group 4) is expected to remove the 4 single-position selections and up to 3 staging
pages, which leaves about 19 owners per execution. **q03 misses its target of at most 16 without
the chunk-level validity group**, so task 3.3 builds it; grouping the about 6 validity bitmaps
per local state is expected to remove 3 to 4 more.

### Task 3.3: chunk-level validity group (2026-11-02)

`ValueVector.allocateAll` allocates the vectors of one call with their remaining validity bitmaps
in one group under the D3 rule, and releases every vector and owner it created on failure. It is
used by `VectorLayouts.install`, which all nine operator local states that install output vectors
call, and by the output vectors of `QueryPrimaryKeyLookup$LocalState`. Two sites that task 3.3
names were left unchanged, because grouping gains nothing there:
- `AggregateWorker` hash vectors are non-nullable `INT64` vectors with no validity bitmap; each
  is one owner already.
- `HashJoinProbe$ProbeState.install` places payload vectors one slot at a time into the chunks of
  their output positions, which differ per payload, so they are not allocated together for one
  chunk. In q08 it creates 3 owners per execution.

Local measurement after 3.3 (same scope as task 2.4):

| Query | Arena closes per execution (B → 2.4 → 3.1 → 3.3) | Governor high-water (B → 3.3) | Result checksum |
|---|---|---|---|
| q03 | 32.0 → 32.0 → 26.0 → 24.0 | 278.7 KiB → 278.8 KiB | unchanged |
| q08 | 219.0 → 89.0 → 81.0 → 80.0 | 430.3 KiB → 462.9 KiB | unchanged |

The validity group removed 2 q03 owners, not the 3 to 4 expected: some of the local states'
nullable vectors already fit whole into one group, or are their state's only nullable vector.

### Task 4.4: local measurement after step 3 (2026-11-02)

Same scope and scripts as task 2.4.

| Query | Arena closes per execution (B → step 1 → 3.1 → 3.3 → step 3) | Governor high-water (B → step 3) | Result checksum |
|---|---|---|---|
| q03 | 32.0 → 32.0 → 26.0 → 24.0 → 20.0 | 278.7 KiB → 262.8 KiB | unchanged |
| q08 | 219.0 → 89.0 → 81.0 → 80.0 → 77.0 | 430.3 KiB → 458.9 KiB (+6.6 %) | unchanged |

Both targets hold: q03 at most 21 and q08 at most 90 owners per execution. Reading misses
straight into the frame removes the 4 KiB staging page of every scan state, so q03's high-water
falls by 16 KiB (four scan states) and q08's by 4 KiB net.

`CsrFailureDisciplineTest.closedScanScopeTerminatesWithoutAPartialBatch` asserted that closing
an open scan state's scope reports a leak, which was the staging page. The scan state now holds
nothing in its scope, so the test asserts a clean close instead, and still asserts that `next`
then fails deterministically without a partial batch.

### Tasks 5.1 and 6.1 (2026-11-02)

`ExecutionOwnerBudgetTest` reads the arena creations of each execution's query governor from the
`ladybug4j.Query` JFR event, which gains an `arenasCreated` field; the field is filled only when
a recording enables the event. On the committed small benchmark fixture, 1 worker, warm:
the two-hop query creates 34 arenas over 11 operators, the grouped aggregate 31 over 9.
`Connection.EXECUTION_OWNERS_PER_OPERATOR` is 4, an allowance of 44 and 36. With step 1 reverted,
the two-hop query creates 88 and the test fails.

Execution governors under the database budget always use the default `OWNER` mode, so whole-query
suites run in that mode only. The lifetime, cancellation (`QueryCancellationHarnessTest`), pool,
publication, and race suites are parameterized over both modes and pass; the grouped-buffer
tests of this change (`GroupedBuffersTest`, `GroupedVectorBuffersTest`,
`HashTableChunkAllocationTest`) now run in both modes too.

### Task 6.3: AWS gate for changes 104.3 and 104.5 (2026-11-03)

Scope: the change 104 instance (c7i, 16 vCPUs, Ubuntu 26.04, Temurin 25.0.4.1), placement single
CPU 1 and four CPUs 1-4. Trees: **A** `d692c4b`, **B** `db79dcb`, **C** the working tree of this
change synced at 23:48 UTC (38 uncommitted paths over B). Per tree, kit phases 0, 2, and 11:
build, calibration 1, `LdbcExecutionBenchmark` with the `full` preset (3 forks × 10 × 2 s,
`-prof gc`, 1 thread). Pass 1 ran A → B → C, pass 2 C → B → A at the end of the night. The six
calibrations agree within 0.2 % (JMH median 4 408–4 417 ns, native 288.95–290.74 ms); per-tree
drift between the passes is at most 2.8 %. Raw output: `.agents-memory/104-5/aws/night/`.

µs per execution, score ± its 99.9 % error; `*` marks a difference larger than both errors.

| Query | A pass 1 / pass 2 | B pass 1 / pass 2 | C pass 1 / pass 2 | A → B (1 / 2) | B → C (1 / 2) |
|---|---|---|---|---|---|
| q01 | 1,600 ±8.6 % / 1,609 ±9.8 % | 1,590 ±8.6 % / 1,602 ±8.8 % | 1,387 ±9.3 % / 1,426 ±10.8 % | −0.7 % / −0.5 % | −12.7 %* / −11.0 %* |
| q03 | 293 ±0.7 % / 299 ±0.9 % | 300 ±0.5 % / 300 ±0.7 % | 196 ±0.7 % / 199 ±0.4 % | +2.2 %* / +0.2 % | −34.5 %* / −33.5 %* |
| q08 | 2,485 ±5.5 % / 2,515 ±4.0 % | 2,418 ±5.0 % / 2,420 ±5.9 % | 1,059 ±9.8 % / 1,056 ±8.8 % | −2.7 % / −3.8 % | −56.2 %* / −56.4 %* |
| q09 | 1,635 ±12.7 % / 1,626 ±12.3 % | 1,634 ±10.9 % / 1,589 ±10.3 % | 1,021 ±10.9 % / 1,006 ±10.8 % | −0.1 % / −2.2 % | −37.5 %* / −36.7 %* |
| q17 | 14,117 ±5.7 % / 14,225 ±5.8 % | 14,063 ±6.3 % / 13,979 ±5.9 % | 13,737 ±7.0 % / 13,639 ±7.4 % | −0.4 % / −1.7 % | −2.3 % / −2.4 % |
| q20 | 17,018 ±5.2 % / 16,868 ±4.3 % | 17,000 ±5.0 % / 16,695 ±3.7 % | 17,054 ±4.4 % / 16,738 ±3.7 % | −0.1 % / −1.0 % | +0.3 % / +0.3 % |
| q26 | 1,466 ±8.4 % / 1,435 ±7.2 % | 1,361 ±7.6 % / 1,351 ±7.2 % | 1,210 ±7.1 % / 1,228 ±8.3 % | −7.2 % / −5.9 % | −11.1 %* / −9.1 %* |

Heap per execution (pass 1, KB, A / B / C): q01 161 / 159 / 155, q03 81 / 80 / 78, q08 382 / 367 /
310, q09 202 / 196 / 175, q17 499 / 488 / 479, q20 124 / 123 / 123, q26 140 / 140 / 136.

Verdicts:
- **H104.5 (B → C) holds in both passes:** q03 −34 %, q08 −56 %, beyond their errors, and q01,
  q09, and q26 improve beyond theirs as well.
- **H104.3 (A → B) is not met:** q08 improves by 2.7 % and 3.8 %, inside its own error in both
  passes. The pass 1 q03 step (+2.2 % against 0.7 %) is not a regression: it is +0.2 % in pass 2,
  and tree A's own q03 moved +1.9 % between the passes.
- **No regression:** no query regresses beyond its own error on either step in pass 2, nor on
  B → C in either pass.

Arena closes per execution (handshake log, 1 000 runs, 1 thread; identical in A and B, which
change 104.3 did not touch): q01 70 → 50, q03 32 → 20, q08 220 → 78, q09 138 → 76, q17 165 → 121,
q20 35 → 28, q26 57 → 44 (B → C). The mean handshake is 2.9–6.7 µs. The q08 gain (1 359 µs for 142
fewer owners, about 9.6 µs each) exceeds the handshakes alone (about 3.1 µs each), in line with the
owner overhead the arena micro-benchmark measures on this CPU: `sharedArenaOpenClose` 7.2 µs ±0.02,
`ownerAllocateFree` 7.7 µs, Arrow allocate and free 0.22 µs, zero fill of 1 MiB 24 µs.

Additional measurements of the same night, recorded for later changes (not gate criteria):
- **Four workers** (`LdbcExecutionBenchmark` `full`, `threads` = 4, CPUs 1-4), A → C: q01 3,777 →
  2,834 (−25 %), q03 714 → 464 (−35 %), q08 6,863 → 3,171 (−54 %), q09 4,988 → 3,151 (−37 %), q17
  18,107 → 16,860 (−7 %), q20 7,508 → 7,083 (−6 %), q26 3,001 → 2,300 (−23 %), errors 0.5–2.5 %.
  Every short query is 2–3× slower at 4 workers than at 1 (q08 opens 351 arenas at 4 workers in
  A); only q20 gains from the workers.
- **All 30 LDBC regression queries** (bench runner, interpreted, 1 thread, 2 forks × 10 runs, the
  native runner in the same session): result checksums are identical in A and C. By the fastest
  run, C/A is 0.673 (geometric mean) and no query is more than 5 % slower; the geometric gap to
  native falls from 13.8× to 9.3×. Medians of so few runs are noisy (q02 and q23 show 2–4× slower
  medians with lower minima), so the run supports no per-query claim.
- **Owner census of tree C** over the 30 queries (one execution of each, per-site counts from an
  instrumented copy; the counts equal the handshake counts): vector buffers 29 %, hash-table chunk
  regions 16 %, `DecodeScratch` 11 %, growable `RowBuffer`s 9 %, single-position selections 7 %,
  merged partition directories 6 %, UTF-8 data growth 6 %, aggregate merge directories 5 %. The
  largest per query: q11 178, q19 156, q30 134 (81 chunk regions), q17 121, q12 115.
- **JFR on C** (1 thread, up to 20 000 runs): the top frames are storage decode
  (`IntegerBitpacking`, `Column.copyRanges`), string comparison (`ScalarFunctions.compareBytes`),
  and `PagePins.lookup` (q17); memory-owner frames are 3 % of q08's samples.
