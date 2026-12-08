# Design

## Context

See proposal.md for motivation and the 2026-12-08 review of the draft. The facts below shape the
approach (tree after change 136):

- **Pipelines of one query run one after another.** `QueryProcessor.start` runs every non-root
  pipeline as a `Task` on the calling thread, joins its workers, finalizes its shared states, and
  only then starts the next; the root pipeline (`StreamingTask`) runs last. Inside a pipeline,
  every worker runs the same sink operator. So the live spillable state of a query at any instant
  is the current pipeline's per-worker sink states plus the finalized states of earlier pipelines.
- **Every operator shared state lives until the query ends.** `StreamingTask.endProduction`
  closes the shared states of the whole plan. A finalized join table stays resident after its
  probe pipeline finished; only the aggregate scan (`releasePartition`) and the order-by scan
  (`Runs.release`) free state earlier.
- **One scheduler per database** (`Database.java:261`): a fixed `ThreadPoolExecutor` with an
  unbounded FIFO queue, shared by every connection, with no compensation for blocked threads. A
  memory wait parks its pool thread for up to the wait timeout (30 s by default).
- **Two denial points.** The query governor denies immediately at the query limit
  (`MemoryGovernor.tryAdmitLimit`, `MemoryLimitExceededException`). The database budget evicts
  `PAGE_CACHE` and `DERIVED`, then waits (`MemoryManager.waitAndAdmit`), polling every 20 ms. Above
  each query's floor (one 1 MiB credit chunk per worker), reservations are first come, first
  served: whoever asks first can take the whole `EXECUTION` budget.
- **Worker state has no lock.** Aggregate and join worker partitions and sort runs are touched only
  by their owning worker until `combine` publishes them. A worker reads the volatile cancellation
  flag once per `getNextTuple` and once per morsel (`WorkerContext.checkCancelled`).
- **Measured sizes already exist**: `HashTable.bytes()` and `partitionBytes(p)`, the worker
  partitions' `allocatedBytes`, `SortRun.allocatedBytes()`, the governor's exact
  `outstandingBytes()`, and the per-pipeline high-water window.
- **No production code sizes memory from planner estimates.** Execution allocates from actual row
  counts and exact table cardinalities; estimates only order predicates and choose plan shapes.
- `WorkerMemoryCredit` exists but nothing in production creates one.

Lessons the maintainer brought from DataFusion (2026-12-08) set the bar:
- a first-come pool lets one operator take everything and then wait for another, which is a
  deadlock;
- a fair split (`FairSpillPool`) keeps everyone running and spilling, if slowly;
- a reservation sized from a planner estimate can kill a query that fits on paper (an aggregate
  of 100 groups estimated at 1M rows, feeding a left join).

## Goals / Non-Goals

**Goals:**
- A database-wide memory planner that gives each live spillable consumer a fair grant, computed
  from measured bytes and the plan's pipeline structure, never from cardinality estimates.
- A progress guarantee: no thread ever waits for memory that only another blocked thread could
  free. A query fails for memory only when its unspillable working set does not fit, and then with
  the bounded managed error, never a hang.
- Arrow IPC spill files with a safe spill root, quota, validation and cleanup.
- The protocol, files and planner tested with test consumers, so changes 138–140 only implement
  each operator's consumer.

**Non-Goals:**
- Operator spilling (changes 138–140). Change 137 ships no production consumer, so with no
  operator registered, execution behaves as today apart from D7's earlier release of finished
  shared states.
- Compression (maintainer, 2026-12-08: not now).
- Spilling across queries, spilling unspillable working memory, and adaptive re-planning such as
  swapping join sides at run time.
- Changing the scheduler's thread model.

## Decisions

### D1. Memory classes

Every byte a query reserves falls into one of three classes:

| Class | Examples | Can it be released under pressure? | How it is sized |
|---|---|---|---|
| Spillable | a worker's aggregate partitions, sort runs, join build partitions before finalize; published aggregate partitions not yet read | yes, by writing it to a spill file | measured: the consumer's own bytes |
| Pinned | a finalized join table while a later pipeline probes it; the partition or run a scan is reading | no, until its reader is done | measured when its producer finalizes |
| Working | batches, selections, directories, scan buffers, expression scratch, path row buffers, outboxes | no | bounded per worker by plan facts (batch capacity, directory maximum); the floor is one credit chunk per worker |

Spillable bytes belong to a registered consumer (D3). Pinned bytes are a consumer, or a finalized
state, whose reader has pinned it. Everything else is working memory. The class is a property of
the owner that allocated the bytes, decided by the operator that owns it, not by a planner
estimate.

### D2. The memory planner

One `MemoryPlanner` per database sits next to the `MemoryManager` and decides grants. It never
reserves memory itself; the manager stays the only budget (memory-manager "One database memory
budget").

- **Inputs, all measured:**
  - the budget and the current `CLIENT_RESULTS` bytes;
  - each query's pinned bytes and working bytes (governor outstanding minus its consumers' bytes);
  - each live consumer's bytes.

  Evictable pools count as free, because the manager evicts them on demand. Planner estimates are
  never an input.
- **Events:** a query starts or ends; a pipeline starts or ends; a consumer registers, finishes or
  is released; a state is pinned or unpinned; a consumer reaches its grant. All are rare
  (per pipeline or per run), never per batch.
- **Grant computation (max-min fair, water-filling)**, at each event:
  1. Spillable room: `room = budget − CLIENT_RESULTS − Σ pinned − Σ working − Σ batch growth`,
     where every consumer declares an upper bound of what one batch adds to its state (D3); that
     slack keeps consumers at their grants from exhausting the budget between two checks.
  2. Split the room evenly over the queries with live consumers, each capped by its query limit
     minus its own pinned and working bytes.
  3. A query that uses less than its share leaves the rest to the others.
  4. Inside a query, split its share evenly over its live consumers, with the same give-back.
  5. A consumer's grant is a ceiling, not a reservation: a small consumer takes nothing from
     anyone.
- **Borrowing:** a consumer at its grant asks the planner for more. It gets the room that no
  consumer holds now, counting a consumer that borrowed at its borrowed grant. A consumer's unused
  entitlement can therefore be lent; when that consumer then needs it, the borrower's sealed runs
  are the first that its denied reservation spills, and the borrower's grant falls back to its
  entitlement (D4).
- **Minimum grant:** at pipeline start, each of the pipeline's consumers must be able to get at
  least the minimum run size (two credit chunks, 2 MiB, so a spill run is never tiny). When the
  room cannot give that, the pipeline start waits under the memory wait timeout and then fails with
  the managed memory error. This is the only admission wait the planner adds, and it happens before
  the pipeline's workers hold anything.

*Alternative:* a static `FairSpillPool` split (budget ÷ consumers). Rejected: idle or finished
consumers keep their share, and a single big consumer next to many small ones spills while memory
is free. Water-filling keeps the fairness and loses the waste.

*Alternative:* plan-time grants from cardinality estimates. Rejected by the maintainer's lesson:
an estimate of 1M rows for 100 groups would size a grant or a reservation a thousand times too
large and kill a query that fits.

### D3. Consumers, runs and claims

```java
public abstract class SpillableConsumer {  // common.spill; a worker sink state or a published state
  public abstract long bytes();            // measured: open run plus sealed runs in memory
  public abstract long openBytes();        // the open run
  public abstract long batchGrowthBytes(); // upper bound of one batch's growth, e.g. one chunk
  protected abstract void seal();          // owner seals its open run and registers it
  public final void checkGrant();          // owner, at each batch boundary, before growing
}
```

An abstract class rather than an interface: the planner owns each consumer's grant, entitlement
and seal request, and the counters of spilled and stolen runs, which no operator should
reimplement.

A consumer's state is a list of runs. A run is either **open**, appended to by the owning worker
only, or **sealed**, which makes it immutable. Each sealed run is registered with the planner as a
`SpillableRun` with an atomic state and a pin count:

- states: `IN_MEMORY → SPILLING → SPILLED`, changed only by compare-and-set;
- a reader pins a run before reading it; a pinned run cannot be claimed, and a claimed run cannot
  be pinned until it is spilled, then it is read back.

Consequences:
- Any thread can spill a sealed, unpinned run. The owner never races the spiller, because the
  owner only appends to its open run.
- A run published by a worker whose task has ended can still be spilled. Spilling never needs a
  scheduler thread or another worker's cooperation, except to seal an open run.
- Open runs are bounded: a consumer checks its grant at each batch boundary and seals when it
  passes it. Change 43's sealed aggregate runs and change 45's sorted runs already have this shape.

### D4. What happens when memory is short

On a consumer's thread, at a batch boundary, before the batch grows its state:
1. If its open run plus one batch's growth would pass its entitlement, or a seal was requested,
   seal the open run. Everything a consumer holds beyond its fair share is therefore sealed and
   any thread can spill it.
2. If its bytes plus one batch's growth would pass its grant, ask the planner for more
   (borrowing).
3. If refused, spill its own sealed runs, largest first, until its bytes plus one batch's growth
   fit its grant, on its own thread.
4. Continue.

A consumer never waits for memory and never asks another operator to spill. This is the
`FairSpillPool` property: everything keeps running and spilling.

On any thread, when a reservation is denied, whether at the query limit or by the budget, and the
query has consumers:
1. **Steal:** claim and spill sealed, unpinned runs, on the requesting thread. Revocable borrowed
   bytes go first, then the query's consumers above their fair grant, then any consumer of the
   requesting query, largest first, until the shortfall is covered. Then retry. Other queries'
   runs are revoked only from their borrowed bytes; a query is never pushed below its fair share by
   another.
2. **Request seals:** consumers whose bytes sit in open runs above their grant get `requestSeal`.
   Their owners are running workers that reach a batch boundary within one batch, or they are
   waiting themselves, which step 3 covers.
3. **Wait, still stealing:** the bounded wait of the manager, at its 20 ms poll. Each poll first
   claims any newly sealed run before checking the budget. A waiting thread therefore never sits on
   claimable memory.
4. **Fail:** at the wait timeout, with the managed memory error, as today.

Progress argument:
- A wait can last past one poll only while every byte of the queries involved is pinned, working,
  or in open runs.
- Open runs are bounded by entitlements, and bytes by grants, both before a batch's growth.
- Entitlements are computed from the room left after pinned bytes, working bytes and every
  consumer's batch growth, so consumers alone never exhaust the budget.
- So a wait that times out means the unspillable working sets really do not fit together. It does
  not mean a cycle of operators waiting on each other.
- The scheduler cannot starve a release: steps 1 and 3 run on the waiting thread itself, and step
  2 needs only running workers.

### D5. Measured, never estimated

The planner's inputs are bytes that exist (D2). The maintainer's case, an aggregate estimated at
1M groups that produces 100 feeding a left join, plays out like this:
- the aggregate pipeline finishes with 100 groups;
- the join is built from them;
- its table is pinned at its measured size;
- grants and the probe pipeline's start see a few KB.

A scenario pins it: a planner estimate far above the actual output, a budget too small for the
estimate and large enough for the actual size, and the query completes with no reservation above
the measured bytes and no spill.

### D6. Pipeline events from the runtime

`Task` and `StreamingTask` report to the query's `QueryMemoryPlan`, the planner's per-query view:
- a pipeline starts (with its consumers' minimums, D2) and ends;
- consumers register (sink `LocalState` creation) and finish (`combine`, where a worker consumer
  becomes a published consumer or is released);
- states are pinned and unpinned (by the reading operators of changes 138–140, and by D7);
- the query ends.

These calls happen per pipeline and per worker task, never per batch.

The grant check at a batch boundary reads a few fields (the grant, the entitlement and the seal
request, which the planner writes as volatiles, and the consumer's own gauges) and allocates
nothing. No batch makes a manager or planner call while the consumer is within its grant
(memory-manager "No manager call on steady-state batches"); an allocation-budget test pins it.

The first implementation found the case this check exists for: two consumers that each filled
their whole grant with an open run, while the grants summed to the whole room, had neither room
for their next batch nor anything another thread could spill, and both waited until the memory
wait timeout. Setting one batch's growth aside per consumer and keeping open runs within the
entitlement removed it.

### D7. Finished shared states end with their last reader

A finalized shared state is pinned only while a later pipeline reads it. Every operator that
reads another operator's shared state declares it (`PhysicalOperator.sharedStateReads()`: a
probe's build, a scan's producing sink); a semi masker's readers are its targets, which the plan
already knows. The plan records, per operator, the last pipeline that reads its state, and `Task`
closes the states whose last reader is the pipeline that just finished, instead of at query end.
States the root pipeline reads close when production ends. A read of a closed state fails
deterministically, so a missing declaration fails tests instead of reading freed memory; the first
full test run found one, in a test operator.

Under an execution region, closing a region member only marks its slice closed, and its bytes
stay reserved until the execution ends (vector-memory "Execution region lifetime mode"); owners
with arenas of their own, such as large join-table chunks and, from change 138, spillable state,
return their bytes at once.

This is the plan-aware half of "pinned": after a join's probe pipeline ends, its table's bytes
return to the budget and to the other consumers' room. It applies with or without a spill
directory, and a test checks that each state is closed exactly once on every path.

### D8. Spill root, directories and cleanup

- **Off unless configured** (maintainer, 2026-12-08). `DatabaseOptions.spill(SpillOptions)` takes a
  directory and a quota. Without a directory:
  - consumers do not register;
  - grants are not enforced;
  - a denial fails as today.

  D7 and the planner's bookkeeping still run.
- **Layout:**
  - each open database creates `<root>/ladybug4j-spill-<pid>-<random>/`, holding a lock file
    `owner.lock`, locked with `FileChannel.tryLock` for the database's lifetime;
  - each execution gets `exec-<executionId>/`;
  - files are named `<operatorId>-<worker>-<sequence>.arrows`.
- **Path safety:** every path is resolved under the root, normalized, and checked to start with the
  root's real path; no name comes from user input.
- **Cleanup:** an execution directory is deleted when the execution ends on any path (success,
  failure, cancellation, close). The database directory is deleted at close.
- **Stale entries:** at open, any `ladybug4j-spill-*` directory of another process whose
  `owner.lock` can be locked is stale and is removed. A live owner's lock cannot be taken, so two
  processes or two databases may share a root. Directories of this process are never probed:
  closing a probe channel would drop this process's own POSIX lock on that file. The name pattern
  cannot match a database file or directory.
- **Quota:** the quota defaults to unlimited. The manager reserves each file's bytes from the quota
  before it writes them, and checks the file store's usable space per run, not per batch. Exceeding
  either fails the query with the managed spill error `LBJ-processor-spill-failed`, naming the quota
  or the disk.

### D9. Spill file format

- An Arrow IPC stream: one schema message, then record-batch messages (one per run chunk), then the
  end-of-stream marker. It is uncompressed and readable by any Arrow reader.
- **Physical schema:** the execution layout's own Arrow forms (vector-memory "Arrow-compatible
  off-heap layouts", "Nested Arrow IPC readiness"), not the export schema:
  - `BOOL` keeps its stored form (one byte per value in batches as `uint8`, bit-packed in table
    rows as Arrow `bool`);
  - `DECIMAL` keeps its 2-, 4-, 8- or 16-byte width (fixed-size binary);
  - `INTERVAL`, `INT128` and `UINT128` are 16-byte fixed-size binary;
  - `INTERNAL_ID` is a struct of its table-ID and offset arrays;
  - strings are `large_utf8`;
  - nested values use their list, fixed-size list, struct, map and dense-union layouts;
  - hash, state and weight columns are fixed-width little-endian.

  The logical type lives in field metadata, so read-back restores the exact execution form.
- **Writer:** builds each `ArrowRecordBatch` from zero-copy `ArrowBuf` views of the run's
  segments, as `ResultStreamReader` does, and writes it with `MessageSerializer` through a
  `WriteChannel` over a `FileChannel`. The bytes written are counted under `CopyReason.SPILL` and in
  the operator profile.
- **Reader:** reads a message's metadata through `MessageSerializer.readMessage`, then reads the
  body straight into owners leased from the query governor as spillable state. Arrow's allocator
  never holds the bytes.
- **Integrity:** CRC32C (`java.util.zip.CRC32C`) of each message body, kept with its offset and
  length in the run's in-memory descriptor. The descriptor is plan-sized, one per spilled run. The
  file stays a plain IPC stream.
- **Validation before use:** message and body lengths against the descriptor and the file size,
  buffer count and lengths per field against the schema and the row count, offset monotonicity and
  bounds, validity tail bits, the CRC. Any failure is a managed spill error. No declared length is
  trusted before it is checked against the file.

*Alternative:* a custom binary format. Rejected: the roadmap invariant says spills are Arrow IPC,
and IPC needs no new dependency (`arrow-vector` and `arrow-format` are already on the classpath).

### D10. Spillable owners stay out of the execution region

Spilled bytes must return to the budget when the run is written, not at execution end. Owners
allocated for spillable or pinned consumer state therefore use an owner arena, counted under a
new `RegionFallback.SPILLABLE` and `ArenaReason.REGION_SPILLABLE`, as vector-memory "Execution
region exclusions and cap" already requires. Allocation sites opt in with an explicit flag on the
allocation call. That is a per-run choice, not a per-batch one.

### D11. Options and the Python package

- `DatabaseOptions.withSpill(SpillOptions)`, where `SpillOptions` holds a directory (`Path`, null =
  off) and a quota in bytes (0 = unlimited); a quota needs a directory. Validation happens at
  open, before any file is opened: the directory must exist and be writable, or be creatable, in
  which case it is created at open; a failure is an `InvalidSpillOptionsException`, which the
  client maps to the invalid-argument error.
- `ClientSession.open` gains the spill directory (empty string = off) and the quota in bytes.
- The Python `Database` gains `spill_dir` and `max_spill`, and the CLI passes `--spill-dir` and
  `--max-spill` through.
- The CLI's people-facing help drops "not used yet" and says, for example: "Directory for temporary
  files when a query needs more memory than allowed; spilling is off without it".

### D12. Diagnostics and profile

- **Counters:** each consumer counts its spilled bytes, spilled runs and stolen runs (spilled by
  another thread); each query plan its borrow refusals and its time waiting at pipeline starts; the
  planner its grant recomputations. The per-operator query-profile metrics and the JFR spill event
  arrive with change 138, the first change whose operators own consumers: before it every such
  metric would be zero.
- **Memory status:** gains the spill directory, the quota and the spill bytes on disk (`SPILL`
  rows of the client table, named `off` without a directory), and each running query's
  spillable, pinned, working and spilled bytes (`QUERY` rows).
- **JFR:** `QueryEvent.copiedSpillBytes` is already there and counts the spill copies of this
  change; the per-run spill event is change 138's.
- **Support:**
  - `StorageContracts.SPILLING` stays a placeholder until change 140: no operator spills yet,
    and architecture/ladybug-contracts "Placeholder scope" still lists out-of-core spilling;
  - `CommonContracts` gains one entry per public type of `common.spill` and for `SpillHook`, as
    the contract-coverage rule requires; `MemoryPlanner` and `SpillableConsumer` are `PARTIAL`
    (no operator registers a consumer before change 138);
  - `MEMORY_MANAGER` and `QUERY_EXECUTION_EXCEPTION` texts name spilling and
    `LBJ-processor-spill-failed`.

## Risks / Trade-offs

- [Water-filling grants recomputed at events lag behind the real use] → Lag is bounded by one batch
  per consumer. Borrowing covers growth between events, and revocation covers fairness.
- [Stealing writes another worker's run on the requesting thread, which slows that thread] → It
  happens only under pressure and is reported as stolen runs. The alternative, waiting for the
  owner, is the deadlock this design exists to avoid.
- [D7 changes the lifetime of every shared state] → The mapper decides the reader set from explicit
  dependencies. Non-dependent readers are marked and stay open until query end. Close-once and
  leak tests cover every path. A state read after its close fails deterministically through the
  closed-owner checks.
- [Change 137 ships no production consumer, so the planner is exercised only by test consumers
  until change 138] → The test consumers implement the same sealed-run shape as changes 43 and 45.
  The stress scenarios (all workers denied at once, a saturated scheduler, several queries at a
  tiny budget, claim racing pin) run against them under hard timeouts.
- [Working memory without a fixed bound (variable-length path rows, very large string batches) can
  still exhaust the budget] → The managed memory error, bounded by the wait timeout. These states
  are non-goals of the spill series.
- [The minimum run size of 2 MiB per consumer may refuse a pipeline start at very small budgets
  with many workers] → The minimum is checked against the room at pipeline start, and a query at
  the 64 MiB minimum budget with 16 workers needs 32 MiB. The error names the minimum.
- [Uncompressed spill files use more disk] → The quota and the usable-space check bound it, and a
  later change measures LZ4.

## Smoke with spilling off (task 6.2)

AWS c7i.4xlarge, C1E/C6 disabled, `benchmark/harness/remote/gate137.sh`. Each cell is the
geometric mean of change/HEAD warm medians, base and change jars interleaved in one session.

| Workload | Run | Interpreted | Eager |
|---|---|---|---|
| LDBC SF0.1, 30 queries, 1 worker, 2 forks | round 1 | 1.028 | 1.015 |
| | round 2 | 1.071 | 1.041 |
| | third run (three trees) | 1.017 | 1.054 |
| LDBC SF0.1, 4 workers, 1 fork | round 1 | 0.961 | 1.054 |
| typed medium, 80 group/agg/distinct/topk queries, 1 worker, 2 forks | one round | 1.008 | 0.991 |

Attribution:
- The worst cells (q17, q19, q11, q12) are multimodal in HEAD too. Six forks of q19 land near
  1.6, 3.1-3.5 or 4.7-5.0 ms in all three trees, so two forks per cell decide which mode a
  median shows.
- The q19 memory facts are identical in both trees: arena counts, region fallbacks and
  high-water.
- Early close (D7) in isolation: the change against the same tree with early close disabled gives
  1.002 interpreted and 1.013 eager on all 30 queries.
- The remaining change/HEAD offset of +2-4 % on LDBC at one worker is not attributed. It is
  within the fork-state spread documented in changes 135.6 and 136, and no base-against-base run
  measured that spread in this session.
- Decision (maintainer, 2026-12-08): the LDBC result is accepted as is, without a
  base-against-base run.

## Migration Plan

None: no on-disk Ladybug4j format persists beyond an execution, and spilling is off by default.

## Open Questions

- The minimum run size (2 MiB) and the read-back window size are first values. Changes 138–140
  tune them with measurements without changing the protocol.
