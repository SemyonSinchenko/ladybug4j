# Design

## Context

See proposal.md for motivation. The behavior is in `specs/common/memory-manager` and
`specs/storage/indexes`. Current state:

- **Rebuilt indexes.** `RebuiltHashIndex` and `RebuiltOrderedIndex` keep their data in Java
  arrays (`long[]`, `int[]`, `byte[]`) wrapped by `RebuildMemory.Allocation`. Before each array is
  allocated, `RebuildMemory` reserves its bytes through the store's governor.
  - The store's governor is the `database derived` `DERIVED` child created in `Database.open`.
    `PlannerStatisticsCollector` shares it.
  - A built index lives until `IndexStore.close()`. No `DERIVED` evictor exists.
  - `IndexSlot` loads under `loadLock` and publishes a volatile `index`. A denial sets the
    descriptor to `SCAN`, and `attempted` keeps it there.
- **Index read scratch.** `IndexReadContext` reserves its ~4.6 KiB of scratch through the
  store's governor, so query lookups charge `DERIVED`. Its only production caller is
  `PrimaryKeyScanNodeTable`: one lookup per query, through `NodeTable.newIndexReadContext()`.
- **Results.** The root `ResultCollector` buffers rows in per-worker `RowBuffer`s that allocate
  from the query governor. `transferResult` moves the owners into a `RESULT` scope. After the
  query scope and the governor close, the result's bytes stay on the query's `EXECUTION` holder
  `query <executionId>`, and a leak at close names that holder.
- **Budget primitives (change 31).** These already exist:
  - `MemoryManager.Holder`: name, pool, atomic bytes, closed flag;
  - `MemoryEvictor`;
  - the eviction order `PAGE_CACHE`, then `DERIVED`;
  - `MemoryStatus` with pools and holders.

  Change 32 made `BufferManager` the `PAGE_CACHE` evictor. Its pin-word-plus-`tryLock` pattern is
  the model for this change.

## Goals / Non-Goals

**Goals:**
- Every rebuilt-index byte is off-heap, in `DERIVED`, and evictable while unpinned. Lookups on a
  built index stay allocation-free and take no atomic per key.
- A successful result's bytes are named per result in `CLIENT_RESULTS`, and the move into that
  pool cannot be denied.
- JVM heap, metaspace, and code cache appear in the status without touching the budget.

**Non-Goals:**
- Native indexes (`HashIndex`, `ArtIndex`). Their only memory is per-read scratch in the read
  context, so there is nothing for them to evict.
- Spilling results or indexes (changes 45–48). Arrow C Data export of results (change 35):
  this change fixes only the pool and the holder that export will release.
- Changing the pool shares or any `Limits` constant. The contract surface is unchanged.
- Retrying a first-use `SCAN` fallback later. A denial stays sticky, as today (see D6).

## Decisions

### D1. Off-heap `RebuildMemory` over `ScratchBuffers`

`RebuildMemory` keeps its role, the governor-admitted storage of one index. What it allocates
changes:

- `Allocation` wraps one `MemoryOwner` from `ScratchBuffers.allocate(bytes, governor, scope)`,
  one `BufferLease` held for the allocation's life, and its bounded `MemorySegment`.
- `LongStore`, `IntStore`, and `ByteStore` keep their growth rule: allocate the larger
  allocation, copy with `MemorySegment.copy`, then release the old one. They expose `segment()`
  in place of `data()`.
- The hash slot arrays, the ordered index's `order`, `temp`, and `sorted` permutations, and the
  string arena become segments.

Element access uses `ValueLayout.JAVA_LONG`/`JAVA_INT`/`JAVA_BYTE`. These are aligned layouts,
which is valid because Arrow buffers are 64-byte aligned and every element sits at a multiple of
its width. Hot loops copy the segment into a `final` local first.

`IndexSizes.grownCapacity` keeps its `int` capacity limit. Slot indices stay `int`, so the limit
is now "the entry limit" rather than "the Java array limit", and it still ends in `SCAN`.

Each rebuilt index gets its own root scope, `rebuilt index <name>`, created at rebuild and closed on
release or eviction. So one index's owners and leases are released together, and a leak names the
index. It is deliberately not a child of the store scope: closing the store scope is the
cancellation signal for loads and reads, and must not tear down a live index's leases (which would
report them as leaks) or release a pinned index before its last unpin (D2).

Alternative: keep heap arrays and only account them. Rejected, because the proposal and the
AGENTS.md object-graph rule both require data-sized state off-heap. Heap arrays also make the
memory invisible to native accounting and spill.

### D2. A residency word per rebuilt index

Each rebuilt index owns one `AtomicInteger residency`:
- a value of 0 or more is the pin count while the index is resident;
- `-1` means released.

| operation | transition |
|---|---|
| `tryPin` | CAS `n → n+1` for `n ≥ 0`; fails on `-1` |
| `unpin` | decrement |
| `tryRelease` (eviction, store close) | CAS `0 → -1`, then close the index's scope |

A failed `tryPin` on a stale reference throws `IllegalStateException`. That is the spec's "stale
borrowed reference" case. The index never reads a segment after `-1`, and even if it did, the
closed arena of `OWNER` mode turns the access into an exception, not a read of freed memory.

Store close uses the same `tryRelease`. If a reader still pins an index at close, the slot
records it. The index's bytes stay on the `rebuilt indexes` holder until the last unpin releases
them, so the manager's leak report names them, as the page cache does in change 32 (D8).

### D3. Pins live in the read context, one per index per window

`IndexReadContext` gains a small array of pinned indexes: 4 entries, doubled when full, so it
grows at most a few times per context and never per lookup. Every `RebuiltHashIndex` and
`RebuiltOrderedIndex` lookup starts with `context.pin(this)`:

- If the index is already in the array, the call is a few reference comparisons, with no atomic.
- Otherwise it calls `tryPin`, appends the index, and stores `lastPinnedNanos` (one plain
  volatile write per window, used by D4's LRU order).
- `endWindow()` unpins everything. `close()` calls it.

`PrimaryKeyScanNodeTable` calls `endWindow()` in a `finally` at the end of `next()`. Store
lookups (`IndexStore.lookupPrimary/lookupAll/scanRange`) read `slot.get()` and pin. If the pin
fails because an eviction won in between, they call `slot.get()` again, which rebuilds. They retry
at most twice, then fail deterministically. A third eviction during one lookup means the budget is
thrashing, and failing is the honest outcome.

`IndexReadContext` now takes the caller's governor:
- `IndexStore.newReadContext(MemoryGovernor)`;
- `NodeTable.newIndexReadContext(MemoryGovernor)`.

The operator passes `worker.governor()`, so read scratch is `EXECUTION` memory (spec "Index read
scratch is execution memory"). The no-argument overloads are removed.

Alternative: pin per lookup. Rejected, because it puts an atomic pair on every key, which
AGENTS.md forbids in inner loops. A per-window pin mirrors `PagePins`.

### D4. `IndexStore` is the `DERIVED` evictor

`Database.open` gives the store its own `DERIVED` child governor, `rebuilt indexes` (floor 0,
limit = the effective per-query limit). It registers the store with
`memory.registerEvictor(DERIVED, indexes)`. `PlannerStatisticsCollector` gets a second `DERIVED`
child, `planner statistics`, and the `database derived` holder is removed.

`IndexStore.evict(DERIVED, bytes)`:
1. Returns 0 if the store is closed.
2. Snapshots the slots that hold a rebuilt index into a small array and sorts it by
   `lastPinnedNanos`, oldest first. This allocation is bounded by the number of declared indexes
   and happens only on the pressure path.
3. For each slot:
   - `loadLock.tryLock()`, skipping the slot if the lock is busy;
   - `index.tryRelease()`, skipping the slot if the index is pinned;
   - reset the slot (D5) and add the index's `RebuildMemory.bytes()`.
4. Stops when the sum reaches `bytes`, and returns the sum.

With floor 0, every byte the governor releases goes back to the manager, so the returned sum
equals the drop in `DERIVED` current bytes.

The method never waits, never reserves memory, and never touches a pinned index, which is the
`MemoryEvictor` contract. Native slots are skipped, because they hold no rebuilt index.

### D5. Eviction resets the slot to its before-first-use state

Under `loadLock`, an evicted slot does the following:
- sets `index = null` and `attempted = false`;
- sets the descriptor to `withEvicted(...)`: `effectiveMode` `SCAN`, with the reason "evicted
  under memory pressure; rebuilds on next use", `plannedMode` unchanged;
- counts one eviction in `IndexMetrics`.

The next `get()` takes the normal first-use path and rebuilds. `IndexMetrics` gains
`evictions` and `rebuilds` counters, and `recordRebuild` increments `rebuilds`. The rebuild
reason on the next success is "rebuilt after eviction". `QueryProfile` keeps reporting `REBUILT`
from the read context's metrics.

### D6. Self-eviction before a first-use denial

When a rebuild throws `IndexRebuildDeniedException` caused by a budget denial (not by the entry
limit), `IndexSlot.load` takes these steps while it holds its own `loadLock`:
1. It calls `store.evictIdle(this, estimate)` with the descriptor's `estimatedRebuildBytes`.
   This is D4's walk, excluding this slot, and it takes the other slots' locks only through
   `tryLock`, so no lock-order deadlock is possible.
2. If anything was released, it retries the rebuild once.

A second denial ends in `SCAN`, sticky, as today. A rebuild after eviction is a first use (D5), so
the same rule applies to it.

Why keep the denial sticky: the spec requires a denied rebuild to end in `SCAN`, and making it
retryable would make a plan's access path flip between executions. The cost is that an index
evicted under heavy pressure can end in `SCAN` until the database is reopened. That is disclosed,
and the risk section records it.

### D7. Result bytes move by re-pooling the query holder

After a successful execution, these have all happened: the query scope closed, every
non-result owner was released, and `governor.close()` returned the floor. At that point the query
holder's bytes are exactly the result's retained bytes. `MemoryManager.moveToPool(holder,
CLIENT_RESULTS, "result <executionId>")` then does the following:

1. It requires a closed `EXECUTION` holder and a non-evictable target.
2. It reads `b = holder.bytes`.
3. It adds `b` to the target pool's `current` (with its high-water CAS-max), sets the holder's
   pool and name, reopens the holder, and subtracts `b` from `EXECUTION`.
4. It leaves `total` untouched. That makes the move impossible to deny and wait-free.

`Holder.pool` and `Holder.name` become volatile.

This is safe without a lock because no other thread can release those bytes during the move:
- the workers are joined;
- the result has not yet been returned to the client;
- the scope closed with no leak, because a leak fails the query and closes the rows first.

The `Connection` code documents this invariant, and the move asserts it: the holder's bytes must
equal `CollectedTable.retainedBytes()`, and a mismatch fails deterministically and closes the
rows.

`Connection.executeExclusive` order:
1. `executeAdmitted` returns the rows;
2. `governor.close()`;
3. `moveToPool`;
4. `database.governorClosed()`;
5. return a `QueryResult` that holds the holder.

Because `governorClosed()` comes after the move, `Database.close()` never closes the manager
between the governor close and the move.

`QueryResult.close()` closes the rows and then the holder. An open empty result is therefore
still listed with 0 bytes. Once closed, it disappears.

Alternative: re-point every result `MemoryOwner` to a new `CLIENT_RESULTS` governor inside
`MemoryScope.transferToResult`. Rejected. It makes `MemoryOwner.governor` mutable under the owner
lock, touches the scope lock order, and needs a second total-neutral transfer between two
governors, all for the same observable result.

### D8. JVM memory in `MemoryStatus`

`MemoryStatus` gains `JvmMemory jvm`, a record with these fields:
- `heapUsed`, `heapCommitted`, `heapMax`;
- `metaspaceUsed`, `metaspaceCommitted`;
- `codeCacheUsed`, `codeCacheCommitted`.

`-1` means unknown, which is the `MemoryUsage` convention. Sources:
- **Heap:** `MemoryMXBean.getHeapMemoryUsage()`.
- **Metaspace:** the `NON_HEAP` pool named `Metaspace`.
- **Code cache:** the sum of the `NON_HEAP` pools whose names start with `CodeHeap` or equal
  `Code Cache`.

A package-private `JvmMemory.read(MemoryMXBean, List<MemoryPoolMXBean>)` is the test seam for
the unknown case. `MemoryManager.status()` calls it after reading the pools. `totalBytes()` and
the pools never include it.

### D9. Metadata

The support entries for `MemoryManager`, `MemoryEvictor`, `MemoryStatus`, the index store
rebuild cache, and `QueryResult` change their `supportedScope` text:
- `DERIVED` now has a consumer (the index store);
- results are named per result in `CLIENT_RESULTS`;
- the JVM section is reported.

`support-matrix.json` and `build-manifest.json` are regenerated with the project generator. No
status changes.

## Risks / Trade-offs

- **[A sticky `SCAN` after a denied re-rebuild]** → D6 first evicts idle indexes, and eviction
  only happens when execution or results need the free budget. The descriptor and the profile
  disclose it. A non-sticky retry policy would be a separate spec change; it is flagged to the
  maintainer.
- **[Rebuild cost after eviction lands on the next query]** → The cost is disclosed through the
  rebuild count and the profile. A rebuild is one node scan of one column.
- **[Segment reads instead of array reads on the lookup path]** → The smoke JMH case (task 5.2)
  compares rebuilt `INT64` and `STRING` primary lookups before and after the change. A regression
  is reported in `measurements.md` for the maintainer to weigh against the object-graph rule.
- **[A long-open read context blocks eviction of its indexes]** → Pins end at every
  `PrimaryKeyScanNodeTable.next()`. Store-API callers own their windows, and the Javadoc says
  so.
- **[Re-pooling relies on "no concurrent releaser"]** → The invariant holds by construction (D7).
  The byte-equality assertion detects a violation deterministically instead of misattributing
  bytes.
- **[Holder rename changes the leak text]** → It is intended (spec). Tests that matched
  `query <id>` for leaked results are updated.
