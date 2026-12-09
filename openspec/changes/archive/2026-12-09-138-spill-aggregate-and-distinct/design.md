# Design

## Context

See proposal.md for motivation and the 2026-12-08 review of the draft. Change 137 supplies the
protocol this change implements for the grouped aggregate and the distinct: consumers with fair
grants (`SpillableConsumer`), sealed runs that any thread may spill (`SpillableRun`), Arrow IPC spill
files with validated read-back (`SpillWriter`, `SpillReader`), the per-query plan with stealing at a
denied reservation (`QueryMemoryPlan`), and the pipeline-start minimum for spillable sinks
(`PhysicalOperator.spillable()`).

Facts of the tree after change 137 that shape the approach:

- **Worker state.** A worker's `HashTable.WorkerPartitions` holds, per partition, a list of chunks.
  A chunk is one allocation holding the entry region (`hash int64[]`, then the state area: one
  little-endian array per state column, `capacity` rows each) and the fixed-size buffers of its key
  and payload `RowBuffer`s; string bytes, nested list children, union members and nested string data
  have owners of their own. `MIN`/`MAX` string state is a 16-byte Utf8View whose out-of-line bytes
  live in the worker partition's `PartitionStrings`.
- **Runs exist already.** A worker finds each tuple's entry only among the entries inserted since its
  directory's last reset; older entries are never updated again. After a reset, appends continue in
  the partitions' last chunks, and one string store serves the whole worker partition.
- **The merge reads one partition of every worker** through the finalized table's merged
  `Partition` (arrays of chunk hashes, keys, payloads) and `AggregateMerge`, combining equal entries
  into the first one in place, then applies each `DISTINCT` table's partition to the groups.
- **`DISTINCT` aggregates** live in their own tables, one per aggregate, keyed by the group keys and
  the argument. A distinct entry's hash takes its partition bits from the group hash, and its payload
  column 0 is the group hash.
- **Execution regions.** Under the default execution region, closing a region member only marks its
  slice closed; vector-memory "Execution region exclusions and cap" requires spillable state to use
  owner arenas.

## Goals / Non-Goals

**Goals:**
- Grouped aggregates, `DISTINCT` aggregates and the distinct operator complete under a configured
  spill directory when their state exceeds the memory they are granted, with results equal to the
  non-spilling results.
- With spilling off, behaviour and steady-state cost stay as today: one null check per batch.
- Spill write, read-back, merge and every failure path leave no file and no leak.

**Non-Goals:**
- The simple (ungrouped) aggregate, whose state is constant.
- Sort and join spilling (changes 139 and 140).
- Spilling the worker directory or merge directories (working memory, bounded by their maximum).

## Decisions

### D1. One consumer per worker and aggregate operator

Each sink worker of a grouped aggregate or distinct registers one `AggregateConsumer` with the
query's memory plan when the plan spills, covering its main-table partitions and its `DISTINCT`
tables' partitions:

- `openBytes()`: the bytes of the chunks appended since the last seal (and their string stores),
  computed over the open chunks of each partition; no manager call.
- `bytes()`: open bytes plus the bytes of its sealed runs still in memory, an atomic counter the runs
  update when they spill or drop.
- `batchGrowthBytes()`: for each table and partition whose last chunk has fewer free rows than one
  batch, the bytes of the next chunk; string and nested growth beyond that falls to the denial path
  (stealing), which the planner design already treats as the backstop.
- `checkGrant()` runs once per batch, before the batch grows the state.

The consumer stays registered after `combine`: its runs then form the published state the scan
reads (the 137 design's published consumer), its owner thread is cleared (`ownedBy(null)`), and it
has no open run. It is finished when its runs are dropped: by the scan as it releases partitions,
or when the operator's shared state closes. Keeping the worker consumers instead of moving runs into
one published consumer keeps each run's byte counter fixed to one consumer, with no hand-over race.

A shared `AggregateSpill` object per operator (created with the shared state) holds the consumers,
the spill label, and the per-operator counters.

*Alternative:* one consumer per operator. Rejected: the grant check and the seal need one owner
thread, and the fair split is per worker.

### D2. Seal: a directory reset that closes chunks and string stores

`seal()` on the owner thread, for the main table and every `DISTINCT` table of the worker:

1. resets the directory (as a full directory does), so no handle refers to an older entry;
2. per partition, the chunks appended since the previous seal become one `AggregateRun`;
3. the partition's last chunk is closed for appends, so the next entry opens a new chunk;
4. with string state, the partition gets a new `PartitionStrings`; the old store belongs to the run.

A seal closes the partitions with the most open bytes first, until half the margin below the seal
threshold stays open (D9); the partitions left open keep appending to their chunks. A sealed
partition's next chunk starts the capacity ladder again at 256 rows, so the chunks opened right
after a seal are small.

A sealed run is immutable: its entries' states are final for this worker, and its string store is
referenced only by its chunks. Results are unchanged because a seal is a directory reset, and results
are independent of resets (hash-aggregate "Results independent of workers, partitions, and resets").
The distinct cap counts entries since the last reset, so a seal restarts it: a capped distinct still
returns a valid limit, and stops later only when it seals, which needs state beyond the grant.

### D3. Spill file of a run

One Arrow IPC stream per run, one record batch per chunk (rows = the chunk's rows):

| Field | Arrow type | Buffers |
|---|---|---|
| `hash` | `int64` | the chunk's hash array, first `rows` values |
| `s<j>`, one per state column | `int8/16/32/64` by width, `fixed_size_binary(16)` | the state column's first `rows` values (columns of `capacity` rows each in the chunk) |
| `k<i>`, `p<i>` scalar | `bool` (bit-packed), `int` or `fixed_size_binary(16)` by width, `large_utf8` (the row buffer's `int64` offsets), struct `{table, offset}` of `int64` for `INTERNAL_ID` | validity, values or offsets and bytes |
| `k<i>`, `p<i>` nested | struct (the row buffer's parent validity) with one child: the store's tree | each node's buffers in Arrow order; a nullable dense union is wrapped in a struct that carries its validity |

Each field records the execution layout in its metadata (`ladybug4j.layout`), and key fields their
logical type (`ladybug4j.logicalType`), so read-back checks the schema it expects and restores the
exact execution form. Buffers are slices of the chunk's own segments; the writer copies nothing.
Unused validity bits of a node past its length are cleared in place before writing: they belong to no
row, and the read-back validation requires them to be zero.

With string state, the run's `PartitionStrings` buffers go to a second stream of the run with one
`uint8` column, one batch per buffer, its length the buffer's used bytes, so the Utf8View buffer
indexes and offsets in the state stay valid. `SpillableRun` gains a hook that deletes this second
file when the run is dropped.

*Alternative:* one fixed-size binary field for the whole state area. Rejected: the area is
column-major with a `capacity` stride, so its first `rows` rows are not one contiguous range.

### D4. Read-back and the merge

`HashTable.finalizeRuns` keeps the merged partitions' chunk lists but, with spilling on, no longer
reads chunk buffers when it publishes them: the arrays of a merged partition are filled when the scan
pins the partition. Before the scan merges partition `p` of every table, it pins every run of `p`:

- a run in memory stays where it is, pinned, so no thread spills it during the merge;
- a spilled run is read back batch by batch, each restored as a chunk of its original capacity: the
  entry region and every key and payload buffer in new spillable owners, the nested stores adopted
  through `ValueVector.adoptChild` from copied owners (which validates them again), and the string
  stores rebuilt; the read-back bytes are reported to the plan as pinned and the copies count under
  `CopyReason.SPILL`.

After the partition's groups are emitted, its runs are dropped (memory or file) and removed from
their consumers.

### D5. Partitions larger than the room: sub-partition passes

Before pinning, the scan compares the partition's measured run bytes (in memory or spilled, as
recorded when sealed) with its room: the sum of the operator's consumers' grants divided by the scan's
workers. With spilling off every grant is unlimited, so this never applies.

A partition that does not fit is merged in passes over sub-partitions of the group hash. A pass at
depth `d` fixes 4 more hash bits, taken downward from bit 51 (`bits [52 - 4d, 56 - 4d)`), so a
sub-partition at depth `d` is a prefix of `4d` bits. A pass:

1. creates a one-partition pass table with the main table's schema and, per `DISTINCT` aggregate,
   one with its table's schema, all in a spillable scope of the scan worker;
2. reads the partition's runs one at a time (pinned in memory or read back), and copies every entry
   of the sub-partition into the pass tables: keys and payloads row by row
   (`RowBuffer.appendRows`), the hash, and the state by combining it into the zeroed new entry, which
   copies it, string state included; a distinct entry is selected by the group hash in its payload;
3. finalizes the pass tables and merges and emits them with the unchanged merge path.

The first level takes `F = nextPowerOfTwo(ceil(2 × partitionBytes / room))` sub-partitions, at most
16 per level. A pass whose tables pass the room while copying is abandoned and replaced by its 16
sub-partitions one level deeper. Hash bits 22–51 are free (directory slots use at most bits 0–21,
partitions 52–59, tags 60–63), so at most 7 levels exist; past them the query fails with the managed
memory error naming the partition and depth. Equal keys always fall into the same sub-partition, so
a pass never splits a group; one key's entries merge into one group, whose size does not grow with
its duplicates.

*Alternative:* copy every entry into one spilled run per sub-partition in one pass, then merge each
recursively. Rejected for now: it needs a writer of new runs and a second consumer type; the passes
reuse the existing runs and merge, reading a spilled run once per pass. A later change can measure
both.

### D6. Spillable scopes instead of region members

With spilling on, the worker partitions' scope and the scan's pass and read-back scopes are marked
spillable (`MemoryScope.markSpillable()`), and every allocation in a spillable scope uses an owner
arena counted as `RegionFallback.SPILLABLE`, so spilled and released bytes return to the budget at
once (vector-memory "Execution region exclusions and cap"). This covers the allocations the row
buffers and nested stores make internally without passing a flag through them.

### D7. Ownership and cleanup

- A run's chunks are touched by its spiller only after the claim, and by the reader only after the
  pin. Every release path drops runs (`SpillableRun.drop`, which waits for a spill in progress)
  before the tables close the chunks: the sink's `close`, the shared state's `close`, and the scan's
  partition release.
- A failed spill leaves the run in memory, and the failure propagates on the thread that asked: the
  owner fails its query, a stealing thread fails its reservation.
- Every read-back owner belongs to the chunk it restored and closes with it.

### D8. Profile and JFR

Per aggregate operator: spilled bytes, spilled runs, stolen runs (summed over its consumers when the
shared state closes), read-back bytes, and sub-partition passes. JFR `ladybug4j.SpillRun` per spilled
run: operator, bytes, rows, whether the owner or another thread wrote it, and its duration.

### D9. What the first real consumer changed in the grant protocol

The forced-spill tests found three gaps in change 137's protocol, which only test consumers had
exercised; the memory-manager delta of this change records the rules.

1. **Open runs within half the fair share.** A worker whose whole grant sat in its open run was
   denied at the query limit in the middle of a batch, by a string or directory growth the batch
   bound did not cover, and found nothing sealed to steal: the owner cannot seal in the middle of a
   batch, and a query-limit denial does not wait. A consumer now seals when its open run plus one
   batch's growth passes half its fair share, so at its grant at least half its bytes are sealed and
   stealable.
2. **Seal for the open run only.** `checkGrant` sealed whenever the consumer passed its grant. A
   worker hovering at its grant, while two workers lent and revoked grants, then sealed every batch
   and wrote one tiny run per partition per batch (about 40 000 runs in one test). It now seals only
   when the open run passes half the fair share or a seal was requested; past its grant it borrows,
   or spills sealed runs. A seal keeps half the margin below the threshold open, sealing the largest
   partitions first (D2), so runs stay large.
3. **Wait for spills in flight.** Under load, a worker denied at the query limit found its query's
   other runs being spilled by another thread (claimed, so not claimable) and failed, although that
   spill was about to return the bytes. A query-limit denial now waits for its query's spills in
   flight, under the memory wait timeout, then retries.

The batch growth bound also gained the directory's doubling and the largest next string-store
buffer, and spillable string stores double only up to 1 MiB, so one buffer never takes a large share
of a small grant.

### D10. Merge directories in a spillable scope

Under the default execution region, a closed region member stays reserved until the execution ends,
up to the region's cap of at least 64 MiB. The result source's merge directories, one per partition,
therefore accumulated as working memory until a 24 MiB query failed in its result scan with every
run already spilled. With spilling on, merge directories and read-back state are leased in the
result source's spillable scope, so they return their bytes when released.

## Risks / Trade-offs

- [A pass reads a spilled run once per sub-partition] → Only partitions larger than the room take
  passes, and `F` is derived from measured bytes; a later change can replace passes with one
  repartitioning write.
- [The batch growth bound ignores string and nested buffer doubling] → A reservation denied by it
  steals sealed runs (137 design D4), so the bound affects how early consumers seal, not progress.
- [Spillable scopes give each spillable buffer its own arena] → Only with spilling configured; the
  default path keeps the region.
- [Read-back restores by copy, so a chunk is briefly held twice] → One chunk at a time.

## Smoke with spilling off and gates (task 5.3, 5.2)

AWS c7i.4xlarge (host B), C1E/C6 disabled, `benchmark/harness/remote/gate137.sh` role B: typed
medium, the 80 group, agg, distinct and topk queries, interpreted and eager, one worker, two forks,
HEAD (change 137) and this change built and run in one session. Geometric mean of change/HEAD warm
medians: 0.995 interpreted and 0.995 eager; the worst cells are u8-distinct 1.15, i8-agg 1.12
(interpreted) and u32-distinct 1.09 (eager), within the fork spread of earlier gates.

Gates on host C:
- `checkFormat` passes.
- `check` fails only in `checkDatasetManifest`, which also fails on a clean HEAD, and in tests already
  recorded as flaky under full load (`PipelineExecutionTest` generated filters below a limit,
  `DatabasePageCacheTest`, `ResultDrainTest`), each of which passes alone.
- `pythonTest` passes alone (839 tests). Run right after `check`, it twice timed out in the Ctrl-C and
  cancel timing tests of `test_interrupt`, which spill nothing.
- An earlier full run found the three-worker aggregate test denied in the result scan; design D5's
  fallback to passes after a denial fixed it.

## Migration Plan

None.

## Open Questions

None.
