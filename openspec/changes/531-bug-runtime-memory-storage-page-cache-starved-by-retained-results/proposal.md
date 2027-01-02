# Proposal: Page cache starved by retained result bytes

Status: draft stub, from change 506 (2027-01-01); not implemented; unplaced. Needs the maintainer's
decision, because the fix changes `common/memory` "Evictable pools are capped and never wait".

## Why

Change 506 found why `DatabasePageCacheTest`'s concurrent test failed with "page cache of 0 frames
(0 bytes) is exhausted: 0 pinned frame(s) and no further block admitted by PAGE_CACHE". Each result
stream keeps the bytes of batches its consumer already closed reserved until they reach the stream's
retention cap (`ResultStreamRegion.Settings.defaults`: a quarter of the query limit, which defaults to
the whole budget, at most 64 MiB). Three concurrent streams may therefore keep three quarters of a
small budget. Evictions had emptied the page cache, and the spec denies an evictable pool's
reservation at once, so the cache could not get one block and the scan failed. Memory status at the
failure (scratch reproduction, 6.6 MB budget, three connections): `CLIENT_RESULTS` high water 3.2 MB
against a share of 0.66 MB, `EXECUTION` 3.1 MB, `PAGE_CACHE` denied once with 0 blocks.

Change 506 fixed the test's budget arithmetic; the engine behaves as specified. A real client with
several concurrent streams under a small budget sees the same failure, although the retained bytes
are not in use.

## What Changes (candidate, to be decided)

- A page-cache floor: the cache keeps, or may always obtain, a minimum number of blocks for pins;
  or
- Retention under pressure: a denied page-cache reservation makes result streams retire their
  current epoch early, so the closed bytes return once their last batch is released; or
- A bounded wait for an evictable reservation when the pool holds no frame at all, with the finite
  memory-wait timeout (a change to "never wait").

## Gate

The concurrent page-cache test passes with the budget sized without retained result bytes, and
with slow consumers (a sleep between batches); no change to warm benchmark timings beyond noise.

## Impact

`common` memory (`ResultStreamRegion`, `MemoryManager`), `storage` page cache (`BufferManager`).
