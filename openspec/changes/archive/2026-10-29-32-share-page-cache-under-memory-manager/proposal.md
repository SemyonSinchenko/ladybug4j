# Proposal

Depends on: 31-add-database-memory-manager.

## Why

Page frames are budgeted per worker with no shared pool, so memory grows with the
worker count and is invisible to the database budget. Storage is read-only, so
eviction is cheap: a clean frame is simply dropped.

## What Changes

- A shared, bounded page cache in the `PAGE_CACHE` pool, with per-worker pins and an
  eviction policy (clock or LRU-approximate, chosen in design).
- Eviction never writes, because frames are clean by construction.
- Pins are visible and bounded.
- A pinned page is never evicted.
- A worker's steady-state scan performs no manager call per page. Pins and lookups
  stay on primitive, worker-local paths, which an allocation-budget test checks.
- Execution pressure evicts unpinned frames before an execution reservation is denied.
- **Tests:**
  - eviction under pressure;
  - pin and unpin balance on success, error and cancellation;
  - concurrent scans;
  - unchanged scan results on the existing fixtures.

## Non-goals

Prefetching; asynchronous I/O; compressed-page caching.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/page-access`: shared page cache under the database budget.
- `common/memory-manager`: `PAGE_CACHE` pool behavior.

## Impact

`storage` (`PageFile` frame management) and the scan paths.

Support-matrix delta: no entry changes status. The `supportedScope` texts of `MemoryManager`
and `MemoryEvictor` change from "no real evictable consumer" / "only test consumers exist yet"
to naming the page cache as the `PAGE_CACHE` consumer. Two new `IMPLEMENTED` entries are added:
`BufferManager` (the shared page cache) and `PageCacheStatus` (its snapshot).
