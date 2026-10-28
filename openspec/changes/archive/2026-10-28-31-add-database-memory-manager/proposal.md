# Proposal

Depends on: 29-add-contract-native-format-and-limits.

## Why

Memory is governed per execution only: `MemoryGovernor` holds one hard limit for one
query. There is no database-wide budget, so `--max-memory` cannot be honored.
Upstream Ladybug allocates pages and operator memory from one
`BufferManager`/`MemoryManager` budget, so a unified budget is also a parity
requirement. Every later memory change, and every blocking operator, builds on this
change.

## What Changes

- **`MemoryManager`**, owned by `Database`, with a total budget.
  - The existing `MemoryGovernor` becomes a per-query child that reserves from it,
    giving the hierarchy database → query → worker credit.
  - `WorkerMemoryCredit` keeps drawing in bounded chunks, so no manager call happens
    per batch.
- **Named pools:** `PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, `DERIVED`.
  - This change implements budget, reservation, release, and per-pool accounting.
  - Pool-specific behavior arrives in changes 32, 33 and 45.
- **Borrowing rule:** execution may evict `PAGE_CACHE` and `DERIVED`. Cache never
  evicts execution or client results. A minimum execution reservation per query
  prevents starvation.
- **Bounded waits:** a denied reservation evicts, then waits up to a timeout from
  `Limits`, then fails with a managed memory error naming the pool, the requested
  bytes and the holders.
- **Metrics:** per-pool current and high-water bytes, evictions, denials, and wait
  time, exposed as `memoryStatus()`.
- **Tests:** concurrent queries under one budget, denial and timeout diagnostics, the
  leak report on `Database.close()`, and allocation budgets.

## Non-goals

The shared page cache (change 32); derived and client pools (change 33); spilling
(changes 45–48).

## Capabilities

### New Capabilities
- `common/memory-manager`: the database budget, pools, borrowing, and bounded waits.

### Modified Capabilities
- `common/vector-memory`: the governor becomes a child of the database manager.

## Impact

`common/memory` and `Database`/`Connection` construction.
