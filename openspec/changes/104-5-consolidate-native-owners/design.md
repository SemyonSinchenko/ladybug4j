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

### D3. Vectors: one owner per vector, then per local-state chunk (step 2)

First, `ValueVector.allocate` takes all buffers of one vector (values, offsets, table-ID and
offset arrays, validity) from one group. A vector already allocates them together and closes them
together, and its auxiliary UTF-8 data buffer (an empty owner at allocation, without an arena) is
already separate and grows on its own. `adoptBuffers` keeps one owner per adopted buffer.

Then, where an operator local state creates the vectors of its chunk together
(`VectorLayouts.install` callers, `HashJoinProbe$ProbeState`, `AggregateWorker` hash vectors), a
chunk-level factory allocates all of them from one group. A vector that `install` rejects is
closed, but its slice stays allocated until the group closes.

Expected effect on q03: the 24 vector owners become about one group per local state (3 to 4).
The arena count is measured after per-vector grouping, before the chunk-level factory is built,
and the second part is dropped if it adds too little.

### D4. Small per-state buffers (step 3)

- Single-position selections (4 B) take their position from the chunk state's group, or from a
  small fixed region the chunk state already holds, instead of a 4-byte owner each.
- Literal vectors of one evaluator share a group.
- `PagePins` staging is used only inside one page load (`BufferManager.load`), so one staging page
  per worker can serve every scan state of that worker. This is built only after a test shows that
  no two loads of one worker overlap, including nested scans in one pipeline.

### D5. Owner budget per execution

The existing arena-creation counter of `MemoryMetrics` counts owners in `OWNER` mode. An
allocation-budget test in `main` runs a warm prepared query many times and asserts that the arena
creations per execution stay within a documented constant per operator, defined as a named
`static final` next to the code it bounds, like the 104.2 heap budget. This is the MODIFIED
scenario of "Per-execution allocation of a prepared statement".

### D6. Order of work and gates

Steps 1 to 3 run in order, each followed by its focused tests and a local arena count of q03 and
q08 with the handshake log. Targets (local, arena closes per execution): q08 from 219 to at most
90 after step 1, and q03 from 32 to at most 12 after steps 2 and 3. A step that misses its target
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
  and closes fewer shared arenas (targets above; q08 at most 90, q03 at most 12 per execution).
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
