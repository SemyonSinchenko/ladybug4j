# Design

## Context

See proposal.md for motivation. Current state of `common/memory`:

- `MemoryGovernor` holds one hard limit. Admission is a CAS loop on one `AtomicLong outstanding`
  (reserved + current + unused worker credit). A denial raises `MemoryLimitExceededException`
  immediately; nothing waits.
- `WorkerMemoryCredit` draws from its governor in chunks of
  `min(Limits.WORKER_CREDIT_CHUNK_BYTES, limit/16)` and returns its credit before a final retry.
- Production creates governors in four places, each with its own unrelated limit:
  - `Connection.executeExclusive`: one per query, `queryMemoryLimitBytes`;
  - `Database.open`: one for the `IndexStore` and `PlannerStatisticsCollector`, also
    `queryMemoryLimitBytes`;
  - `PageFrames.transientFrames`: a private one-page governor for open-time CSR validation;
  - `RelTable.countWithTemporaryState`: a private 64 MiB governor behind the public
    `RelTable.count` helpers, which only tests call.
- About 90 test and JMH files construct `new MemoryGovernor(limit, metrics)` directly.
- `Limits` (human-owned) already holds `DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL` (80), the four
  pool share percentages (40/40/10/10), `MEMORY_WAIT_TIMEOUT_MILLIS` (30 s), `TASK_POLL_MILLIS`,
  and `WORKER_CREDIT_CHUNK_BYTES`. This change consumes them and adds no contract constant.

The release path must stay non-blocking: from change 35 the Arrow release callback closes result
leases on foreign threads, and that callback must never block or call into Python.

## Goals / Non-Goals

**Goals:**
- One budget object per `Database`, with the hierarchy database budget → query governor → worker
  credit, and no budget call per steady-state batch.
- Pool accounting, the borrowing rule, the eviction hook, bounded waits and the managed error, as
  specified in `specs/common/memory-manager/spec.md`.
- Every production governor is a child of the budget, except `PageFrames.transientFrames`, which
  change 32 replaces with the shared page cache (see D9).

**Non-Goals:**
- Any real evictable consumer. `PAGE_CACHE` gets one in change 32 and `DERIVED` in change 33; this
  change only tests the hook with a test consumer.
- Moving results into `CLIENT_RESULTS` (change 33). Results stay in the query's `EXECUTION`
  holder here.
- Spill requests on denial (change 45).
- A Python or CLI `--max-memory` flag (change 37). This change adds the Java option only.

## Decisions

### D1. `MemoryManager` class and `MemoryPool` enum in `common.memory`

`MemoryManager` is one concrete final class. `MemoryPool` is an enum `PAGE_CACHE`, `EXECUTION`,
`CLIENT_RESULTS`, `DERIVED` with explicit stable codes, like `MemoryPurpose`. It has a method
`evictable()` written as a switch expression with no `default`. The pool enum is not in the
contract package: the contract holds only the share percentages, and the vocabulary of pools is an
implementation type that later changes may extend through their own deltas.

Alternative: put `MemoryPool` in `contract`. Rejected, because it would need a maintainer hash
update for no checkable gain. `Limits` already pins the shares by pool name.

### D2. Admission: one `AtomicLong` total plus per-pool atomics, no lock

- `total` is an `AtomicLong`. Admission is a CAS loop `total + bytes <= budget`, the same shape as
  the governor's admission today.
- Each pool has an `AtomicLong current` and an `AtomicLong highWater` (raised by CAS-max).
- An evictable pool first CASes its own `current + bytes <= share`, then CASes `total`. When the
  second step fails, it rolls the first back. So the share cap and the budget each hold at every
  instant.
- Release decrements the pool, then `total`. It takes no lock and never wakes anyone (see D5).

Alternative: one monitor around the budget. Rejected, because release must be non-blocking and the
lock-light admission requirement rules out a process-wide monitor.

### D3. Holders

`MemoryManager.Holder` is a small final class: a name, a pool, and an `AtomicLong bytes`. Every
reservation goes through a holder, so a denial or leak report can name who holds what.

- Holders register in a `ConcurrentHashMap`-backed set when they are created (per query or per
  database structure, never per batch). They deregister when they are closed and their bytes
  reach zero.
- Holder names in this change:
  - `query <executionId>` for query governors;
  - `database derived` for the index store and planner statistics.

### D4. Governor as child: the exact delta goes to the manager

`MemoryGovernor` gains a `Holder` (pool `EXECUTION` or `DERIVED`). Its admission becomes:

1. CAS its own `outstanding` against its limit. A failure is today's immediate
   `MemoryLimitExceededException`, and the budget is untouched.
2. Reserve the same bytes from the manager through its holder. On a manager denial, roll step 1
   back and raise the managed error.

Governor admissions already happen only at worker-credit refills (one chunk, at most 1 MiB) or on
direct non-hot `reserve` calls, so the manager is reached at chunk granularity, never per batch.
No second credit level is needed.

`releaseAllocation` and `returnCredit` release the same bytes to the manager. A governor has a
`close()` that returns its unused minimum (D6) and marks the holder closed. Bytes of live results
stay on the holder until those results release them, which satisfies "Result bytes stay
accounted".

`WorkerMemoryCredit` keeps its algorithm. When a refill is denied by the manager rather than by
the query limit, the worker first returns its unused credit (as today), then calls the waiting
reservation for the exact request.

### D5. Waiting by polling, never by signalling

A non-evictable reservation that does not fit runs these steps:

1. Evict: call the registered `MemoryEvictor`s of `PAGE_CACHE`, then of `DERIVED`, asking for the
   shortfall. See D7.
2. Retry admission.
3. Loop:
   - `LockSupport.parkNanos(TASK_POLL_MILLIS)`;
   - check the holder's cancellation flag;
   - retry, with eviction before each retry;
   - stop when the deadline (`memoryWaitTimeout`) passes.
4. On timeout, raise `MemoryBudgetExceededException`.

Polling keeps the release path free of locks and unparks, as change 35's release callbacks
require. The cost is wake-up latency of up to one poll interval (20 ms), which is acceptable for a
path that only runs under memory pressure.

Alternative: a `Condition` signalled on release. Rejected, because the release would have to take
the lock.

### D6. Minimum execution reservation

When the query governor is created, it reserves its *floor* from `EXECUTION` with the waiting path
of D5. The floor is `min(effectiveQueryLimit, workerCount × WORKER_CREDIT_CHUNK_BYTES)`.

The floor is pre-reserved budget that admissions consume before they reach the manager:
`fromManager = max(floor, outstanding)`. When `outstanding` falls, the manager is released only
down to the floor. Governor `close()` releases the unused floor.

Admission happens in `Connection.executeExclusive` before `QueryProcessor.execute`, so a failed
admission leaves no operator started. The floor comes from existing constants plus the configured
worker count, so it needs no new contract constant.

Alternative: a new `Limits.MIN_QUERY_EXECUTION_BYTES`. Rejected for now: it is a contract change,
and one credit chunk per worker is exactly what guarantees that every worker's first refill
succeeds.

### D7. `MemoryEvictor`: the one new interface

`MemoryEvictor` has one method, `long evict(MemoryPool pool, long bytes)`. It returns the bytes it
released through its holder. Rules for implementations:

- They must be non-blocking.
- They must not reserve memory.
- They must never release pinned bytes.

Evictors register per pool on the manager. It is a real boundary: the page cache (32) and the
rebuilt indexes (33) will implement it. This change implements it only in tests.

The manager calls evictors on the requesting thread, outside any lock. It counts evictions and
evicted bytes per pool from the returned amounts.

### D8. Errors, status and leaks

- `MemoryBudgetExceededException extends MemoryLimitExceededException`. Existing catches, such as
  the `IndexRebuilder` scan fallback and `QueryExecutionException` classification, keep working.
  The message lists the pool, requested bytes, budget, free bytes, waited milliseconds, and a
  holder snapshot. It is built only when the exception is thrown.
- Cancellation: `MemoryGovernor.cancelWaits()` sets a volatile flag on its holder.
  `ExecutionContext.cancel()` and the first-failure path call it. A wait that sees the flag throws
  the query's cancellation exception type, not the memory error.
- `MemoryStatus` is a record with `budgetBytes`, `queryLimitBytes`, `List<PoolStatus>` (in enum
  order), and `List<HolderStatus>`. `Database.memoryStatus()` returns it. Per-pool denial, wait
  and eviction counters are `AtomicLong`s, updated per event, never per batch.
- Leaks: `Database.close()` runs its current sequence, then closes the database-derived governor,
  then calls `manager.close()`. That call marks the manager closed (new reservations then throw
  `IllegalStateException`) and returns the holders that still hold bytes. A non-empty list raises
  `MemoryBudgetLeakException`, which names each holder, its pool and its bytes. It is added as
  suppressed when close already has a failure. Releases after close still decrement the counters.

### D9. Remaining private governors

- `RelTable.count(...)` helpers take the caller's `MemoryGovernor`, and the private 64 MiB
  constant is deleted. Only tests call these helpers.
- `PageFrames.transientFrames` keeps its private one-page governor until change 32, whose proposal
  owns `PageFile` frame management. An architecture test lists it as the single allowed standalone
  governor in `src/main` and fails on any other.
- Tests and JMH keep `new MemoryGovernor(limit, metrics)`. That constructor builds a private
  manager whose budget equals the limit, with one `EXECUTION` holder: a standalone root governor
  for unit tests. The architecture test confines it to test, testFixtures, jmh, and the one
  allowlisted site above.

### D10. Options

`DatabaseOptions` gains:

- `memoryBudgetBytes` (`long`, `0` means "default");
- `memoryWaitTimeout` (`Duration`, default `Limits.MEMORY_WAIT_TIMEOUT_MILLIS`, must be positive).

At open, the default budget resolves to `DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL` percent of
`OperatingSystemMXBean.getTotalMemorySize()` (`com.sun.management`, container-aware). The
effective per-query limit is `min(queryMemoryLimitBytes, budget)`. Pool shares are computed once
as `budget × percent / 100`, with overflow checked.

There is no option to override shares: no measurement asks for one yet.

## Risks / Trade-offs

- **[Two CAS steps per governor admission]** → Admission happens per credit chunk (1 MiB), not per
  batch. The existing `GovernorAdmissionBenchmark` gets a `managedCredit` case. It is run with the
  `smoke` preset only and reported with its scope.
- **[Polling wakes up late, by up to 20 ms]** → This only happens under pressure. It keeps release
  lock-free, which change 35 needs.
- **[Leak exception on close breaks tests that leave results open]** → The tests are fixed to
  close their results. The leak report is the behavior being added, so it must not be weakened.
- **[`DERIVED` cap of 10 % may deny index rebuilds that fit today's 4 GiB limit on small
  machines]** → The denial takes the existing disclosed `SCAN` fallback and is reported. Change 33
  revisits `DERIVED` sizing with eviction.
- **[Default budget depends on the host]** → Tests that assert sizes always pass an explicit
  budget. Only one test checks the default formula, against the same MXBean value.
- **[Standalone constructor could leak into production]** → An architecture test with a one-entry
  allowlist. Change 32 empties the allowlist.
