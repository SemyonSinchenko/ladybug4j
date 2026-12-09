# Design

## Context

Changes 137-139 built the grant protocol (`SpillableConsumer`, `SpillableRun`, `QueryMemoryPlan`),
the spillable hash-table run of the aggregate (`HashTableRun`: one worker's sealed chunks of one
partition with their string store, written as Arrow IPC), spillable scopes, and the sorted runs of
`ORDER BY`. The hash join is the last blocking operator class whose build fails on memory pressure.
The maintainer chose option B of the proposal's review (re-run the probe pipeline once per group of
spilled partitions) and split it: this change runs passes in `Task` only; passes in
`StreamingTask` (the root pipeline) are a follow-up change.

## Decisions

### D1. Build runs reuse `HashTableRun`, with chain links and list groups

A join table is a chained `HashTable` with list groups. `HashTable.enableSpill` now accepts both:

- The chain links are not spilled: `buildChained` rewrites every link when a partition is loaded.
  A restored chunk gets an entry region of the chained layout, links zeroed.
- The per-group list heads (`start int64`, `count int32` per row) are written as fixed columns, in
  the entry region's order after the hash: the region from `listStartBase` on is one column array
  per list start, per list count, then per state column, each of `capacity` rows. The aggregate's
  state columns are the special case without groups.
- A worker partition's list stores belong to the chunks appended since its last seal, like its
  string store (change 138, design D2): a seal hands the stores to the run and opens new ones.
  Spilling a run writes one more Arrow IPC stream per list group (the store's rows in the
  row-buffer spill form of change 138); restoring reads them back before the chunks, into the
  array the run's chunks share.

The consumer is the aggregate's consumer, renamed `HashTableConsumer` with a name prefix: one per
build worker over its one table, `checkGrant` once per batch, `finishSink` at combine. The open run
counts its list stores; the growth bound adds the largest list store's doubling, like the largest
string store's next buffer. A build batch appends `count x multiplicity` entries; the bound counts
one copy, and a denial beyond it spills sealed runs (change 138, design D1).

### D2. Finalize is deferred to the probe pipeline's start

With spilling on, the build pipeline's finalize merges each partition's chunks without reading
them (as `finalizeRuns` does), checks the reference space and the row limit, and builds no probe
structure. The table is probed only after a probe plan loads it (D3). With spilling off, finalize
is unchanged. A table whose runs all stay in memory is loaded as one pass with the variant chosen
from exact build facts as before, so a direct table is still possible.

### D3. Hybrid finalize from measured bytes

At the start of the probe pipeline, on the coordinating thread, before any of its shared states is
created, each probe whose table awaits a plan plans its passes:

- `need(p)` is the sealed bytes of partition `p`'s runs plus its chained directory, `2^ceil(log2(2
  rows))` words.
- The room is half of the bytes the query could admit if every run of the table were in memory and
  the probe pipeline's spillable sink had its minimum per worker: `(limit - outstanding + resident
  runs - workers x minRunBytes) / 2`. The other half is left to the probe pipeline itself.
- When all partitions fit, there is one pass with every partition and no filter.
- Otherwise pass 0 takes the partitions with the most resident bytes first while they fit, and the
  later passes take the rest, largest first, first fit.
- A partition larger than the room gets sub-partition passes (D6).

Pass 0's resident runs are pinned and its spilled runs read back. With more than one pass, the
resident runs of the other partitions are spilled at plan time: they are read in their own pass, and
the probe pipeline gets their memory now. The build's consumers are then finished with the planner
(`OperatorSpill.retire`): the table's reader holds their runs. Otherwise the consumers would keep
equal shares and starve the probe pipeline's sink. The decision never reads the planner's build
estimate.

### D4. Pass re-execution in `Task`

A probe drives passes only when its pipeline:

- runs in `Task` (not the root pipeline);
- has no iterative sink;
- starts at a storage source, which is repeatable (`PhysicalOperator.repeatableSource`: node table
  scans, primary-key and secondary-index scans, the dummy scan, the empty result);
- has no `LIMIT` or `SKIP` between the source and the probe, whose choice of tuples could differ
  between passes.

At most one probe per pipeline drives passes. Every other probe with a table awaiting a plan,
including a probe in the root pipeline, loads its whole table as one pass: its spilled runs are read
back, and a table that does not fit fails with the managed memory error (`LBJ-processor-memory-limit`).

Pass `k` runs the pipeline's workers again. Each pass has:

- a fresh source shared state; the old one is closed;
- fresh local states for every operator, the sink included, and fresh result sets and worker
  scopes.

What stays across passes:

- the shared states of all other operators of the pipeline, so `LIMIT` and `SKIP` above the probe
  count over all passes, and semi maskers union all passes' masks;
- the sink's shared state, which receives one publication per worker and pass. Worker `w` of pass
  `k` has index `k x maxThreads + w`, and every sink's shared state sizes its worker slots to
  `ExecutionContext.workerSlots()`, which is `maxThreads x passes` while the pipeline's shared
  states are created.

Between passes the coordinator waits for every worker (the bounded join of the task), releases the
pass's partitions and loads the next pass's. A failure or cancellation ends the passes. An early
completion of the pipeline skips the later passes. Finalize runs once, after the last pass.

Between passes the coordinator also calls the sink's `OperatorSharedState.passEnded`. A spilling
sink (aggregate, sort, join build) moves its finished consumers' runs to one `ArchiveConsumer` per
operator and finishes those consumers with the planner. Its readers find the runs through the
operator's consumers as before.

- **Why:** the planner splits a query's share evenly between its registered consumers. Without
  this, pass `k`'s workers would share it with every earlier pass's finished consumers, and their
  grants would shrink each pass. Measured: an ORDER BY sink over 8 passes exhausted the heap in its
  merge.
- **Bytes:** the archive's bytes are the sum of its finished consumers' bytes, which keep counting
  their runs' residency. Summing the runs instead made each grant recompute walk every run,
  quadratic over a reader's pins.
- **Sink minimum:** it is reserved at pass 0 only. Later passes' reservations spill earlier passes'
  runs when denied.

### D5. The probe's pass filter

A pass has a filter. When there is one pass, there is no filter and the probe is unchanged. With a
filter:

- a probe tuple is probed in the pass whose partitions hold its key hash;
- a probe tuple with a null key is decided in pass 0 only.

In every other pass the tuple is not emitted at all: no match, no null extension, no mark, no
count. Each join mode therefore decides a probe tuple exactly once:

- inner: its matches;
- left: its matches or its null extension;
- mark: its mark;
- count: its count, or 0.

The flat-key probe skips such a tuple before reading the table. The unflat-key probe hashes the
selected positions first and probes only the kept ones. An inner probe's selection refinement
already drops the rest. An unflat mark probe refines its selection to the kept positions and marks
them; a batch with none is skipped.

### D6. Sub-partition passes

A partition `p` larger than the room gets `f` passes, `f` the smallest power of two with
`need(p) / f <= room / 2`, at most `2^MAX_PASS_BITS` (change 138's bound). Sub-pass `v` filters on
partition `p` and hash bits `[52 - log2 f, 52)` equal to `v`. Equal keys have equal hashes, so a
key's build entries and its probe tuples meet in one sub-pass; the unique-key check stays sound.

Its table is a one-partition pass table. For each run of `p` in turn, the run is pinned or read
back, the entries with matching bits are copied (keys, payloads, hash, and each entry's list rows,
copied once per distinct list start), and the run is unpinned or released. The pass table is then
finalized as a chained table. The runs of `p` are dropped after its last sub-pass. A sub-partition
that still does not fit, such as one key with more entries than the room, fails with the managed
memory error.

### D7. Memory placement

Directories, read-back chunks and pass tables of a spilling join are allocated in spillable scopes,
so the bytes of a released pass return to the governor at once. Closed execution-region members
would stay reserved (change 138's trap). Read-back bytes count as pinned in the memory plan until
released.

### D8. Cleanup

The join's `OperatorSpill` lives on its table. `HashTable.close` drops every run first, waiting for
a spill in progress, then closes the pass table, the directories and the chunks. A build worker
that did not combine drops its consumer's runs in its close. A failure in a pass leaves the loaded
pass to the table's close.

### D9. Support

The `HASH_JOIN` entry names partition spilling, passes in non-root pipelines, and the root
pipeline's read-back. `MemoryPlanner` and `SpillableConsumer` become `IMPLEMENTED`: every blocking
operator class registers consumers.

The storage `Spilling` placeholder and the "out-of-core spilling" item of ladybug-contracts
"Placeholder scope" stay until the follow-up change. A join probed in the root pipeline still fails
when its table does not fit. This differs from the proposal's Support bullet, which predates the
split.

## Risks

- Tight limits reproduce change 138's seal churn in the probe pipeline's sink. When a sink consumer's
  fair share is below about twice its batch growth (16 first chunks plus a directory doubling, about
  1 MiB for a grouped aggregate), it seals every batch, and passes multiply the runs. Measured at a
  12 MiB limit with 3 workers, 8 join passes and an aggregate on top: 72 482 runs, 19 GB read back,
  and 121 s for one query. At 16 MiB with 2 workers the same test takes under 9 s. The minimum run
  size (2 MiB) does not cover twice the growth; this belongs to the planner's calibration, not to
  this change.
- A probe over an aggregate's result (`HashAggregateScan`, which releases partitions as it reads)
  loads its table whole. `OPTIONAL MATCH`, `EXISTS` and `COUNT` plans probe their inner join that
  way, so their inner build must fit once read back; their outer join probes the accumulated table,
  which is repeatable, and runs in passes.

- A pass reads the probe side again: the cost of a partitioned join is one more read of the probe
  side per pass, measured by the `SPILL_PROBE_PASSES` profile counter.
- Sinks that publish per worker index gain slots, not semantics. Their shared states already merge
  any number of worker publications.
