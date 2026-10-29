# Proposal

Depends on: 32-share-page-cache-under-memory-manager.

## Why

Two classes of data-sized memory are outside any budget:
- rebuilt indexes, which use heap arrays in `RebuiltHashIndex`;
- results held by clients after a query ends.

Both must be inside the unified model before results cross into Python.

## What Changes

- **`DERIVED` pool:**
  - rebuilt indexes move their data-sized arrays off-heap, leased from this pool;
  - they are evictable by rebuild: eviction drops them, and the next use rebuilds
    them and reports the rebuild.
- **`CLIENT_RESULTS` pool:**
  - collected and returned results lease from this pool and stay pinned until the
    client closes them;
  - `memoryStatus()` reports them per result;
  - `Database.close()` reports unreleased results as leaks.
- The JVM heap, metaspace and code cache are reported separately and never mixed
  into the budget.
- **Tests:**
  - index eviction and rebuild under pressure;
  - client results surviving query-scope cleanup;
  - leak reports.

## Non-goals

Arrow C Data export (change 35); projected graphs (change 72).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/indexes`: rebuilt index memory and eviction.
- `common/memory-manager`: `DERIVED` and `CLIENT_RESULTS` pools.

## Impact

`storage` index rebuild, `processor` result collection, and `main` result lifetime.
