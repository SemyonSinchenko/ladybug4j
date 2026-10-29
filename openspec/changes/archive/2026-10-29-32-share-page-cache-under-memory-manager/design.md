# Design

## Context

See proposal.md for motivation. Current state of page access in `storage`:

- `PageFrames` is worker-local. Each `NodeTableScanState` and `RelTableScanState` allocates its
  own frames, `max(64, 4 × streams)` frames of 4 KiB, from the query governor at scan open. It
  takes one whole-file `PageFile.Lease`. Lookup is an open-addressing `int` table, and eviction
  is a clock over its own unpinned frames. Nothing is shared between workers or queries.
- Each frame has a precreated read `ByteBuffer` and a read-only one-page `MemorySegment` view.
  Decoders (`Column`) call `pin(pageIdx, range)`, `page(frame)`, and `unpin(frame)` once per
  decoded run, in `try`/`finally`. The codecs take a one-page segment and a value index.
- `PageFrames.transientFrames` opens one frame under a private governor for open-time CSR
  terminal-offset validation (`CsrGroup.validateTerminalOffset`). It is the last allowlisted
  standalone governor in `StandaloneGovernorArchitectureTest`.
- Change 31 gave `MemoryManager` a `PAGE_CACHE` pool (evictable, capped at its share, denied
  immediately) and a `MemoryEvictor` hook that the manager calls on the requesting thread. So far
  only test evictors implement it. A `MemoryGovernor.child(manager, pool, name, limit, floor, …)`
  reserves from any pool.
- Native `v0.21.1` has one `BufferManager` per database. It keeps a per-page `PageState` word
  (state and version, changed by CAS) and an eviction queue that gives recently used pages a
  second chance. Frames are mmap regions, so they need no per-frame objects.

## Goals / Non-Goals

**Goals:**
- One database-level page cache whose hit path takes no lock, makes no budget call, and allocates
  nothing (the specs under `specs/storage/page-access` and `specs/common/memory-manager`).
- Unchanged decoder contract: one-page read-only views and the same codec signatures.
- No standalone governor left in `src/main`.

**Non-Goals:**
- Index loaders (`HashIndexLoader`, `ArtPageStream`, `IndexPageReader`), `CatalogReader`, and
  `PageRangeReader` keep their direct lease reads. Their memory is open-time or derived (change
  33), and none of them is a scan path.
- Prefetching, asynchronous I/O, and compressed-page caching (proposal).
- A configuration option for the cache size. The `PAGE_CACHE` share is the cap.

## Decisions

### D1. `BufferManager` in `storage`, one per `Database`

`BufferManager` is a final class, named after the native role. `Database.open` creates it
right after `PageFile.open`, and tables are opened with it. Node and rel tables, CSR groups, and
scan states receive the `BufferManager` where they now receive the `PageFile` for page reads.
`bufferManager.file()` stays available for snapshot checks.

It owns:
- a `PAGE_CACHE` child governor named `page cache`;
- one whole-file `PageFile.Lease` that is used only on misses;
- the per-page state array (D2);
- the frame blocks (D3);
- event counters.

`Database` registers it as the `PAGE_CACHE` evictor (D6). `Database.close()` closes it after
the workers are joined and the indexes are closed, and before the derived governor and the
manager are closed (D8).

Alternative: one cache per `PageFile` inside `PageFile`. Rejected, because `PageFile` is also
used by `FormatInspector` without a budget. Keeping the budget out of `PageFile` keeps F0
inspection budget-free.

### D2. Per-page state word, changed by CAS

`long[] pageStates` has one entry per file page and is accessed through an array-element
`VarHandle`. Its bytes (8 × page count) are reserved through the cache's holder at open. A
denial fails the open with the managed memory error. This mirrors native `PageState`. The word
holds:

| bits | field |
|---|---|
| 62–63 | state: `EVICTED` 0, `LOADING` 1, `RESIDENT` 2 |
| 61 | referenced (second chance) |
| 32–47 | pin count (16 bits; overflow fails deterministically) |
| 0–31 | frame index (valid in `LOADING` and `RESIDENT`) |

The bit layout is a structure-specific detail, so it lives in a small package-private
`PageState` class of static helpers, not in the contract surface.

- **Hit:** read the word. If it is `RESIDENT`, CAS it to pin + 1 with the referenced bit set.
  The frame index cannot change while the pin is held. A failed CAS rereads and retries. A hit
  costs one CAS, takes no lock, and makes no budget call.
- **Unpin:** CAS pin − 1. It never wakes anyone.
- **Miss:** CAS `EVICTED` → `LOADING` with pin 1. The winner acquires a frame (D4) and reads
  the page (D5). Then a volatile store publishes `RESIDENT`, which carries the happens-before
  edge for the frame bytes. A failed load stores `EVICTED` and returns the frame.
- **Waiting on `LOADING`:** a reader that sees `LOADING` spins with `Thread.onSpinWait()`, then
  parks in 50 µs steps. It rereads the word each time. It stops when the word becomes `RESIDENT`
  (pin) or `EVICTED` (retry the claim). It also stops at the database's `memoryWaitTimeout` or on
  thread interrupt. Then it fails with a deterministic `FormatException`-family diagnostic that
  names the page. Waiters are woken by polling, never by a signal, so the loader never touches
  a waiter.

Alternatives:
- A global lock around lookup. Rejected, because every worker would serialize on every pin.
- A concurrent hash map from page to frame. Rejected: it boxes keys and allocates per entry, and
  a dense array is possible because the file is read-only and its page count is fixed.

### D3. Frame blocks of 64 frames, one precreated view per frame (accepted)

Frames are allocated in blocks of `BLOCK_FRAMES = 64` (256 KiB). Each block is one
`ScratchBuffers.allocate` owner through the page-cache governor. A block holds:
- one writable segment of the block, used only to fill frames;
- `MemorySegment[64]` read-only one-page views;
- `int[64] pageOfFrame`;
- one `long freeMask`.

The global frame index is `block × 64 + slot`. A `Block[] blocks` array is sized once at open
for `PAGE_CACHE share / block bytes`, and a released block leaves a `null` entry.

**Maintainer decision (accepted, option 1).** Each frame has one precreated read-only view, so
pins keep their exact one-page bounds and the codecs are unchanged. This is a deliberate,
bounded exception to the AGENTS.md rule that the live heap object count never scales with
pages:

- the views are created only when a block is allocated, and freed with it;
- they are never allocated on a pin, a batch, or a miss;
- their count is limited by the `PAGE_CACHE` share, not by the data.

Estimated cost (not measured): about 40 B of heap per 4 KiB frame (~1 % of filled cache). That
is about 10 MB at 1 GiB of cache and about 105 MB at 10 GiB. Concurrent marking costs about
25–80 ms of background CPU per cycle at 2.6 M views. Young GC is unaffected, because the views
are immutable and old-generation. The rejected alternative was a block-wide view plus a page
offset. It needs no per-frame objects, but it weakens the one-page bound and changes every
codec signature.

Frames are not given a per-frame `ByteBuffer`, which would double the object count. Fills go
through the reader's staging buffer (D5).

### D4. Frame acquisition: free frame, then growth, then clock

A miss, after winning the claim, acquires a frame under `frameLock`. `frameLock` is a
`ReentrantLock` taken with `tryLock(memoryWaitTimeout)`; a timeout fails deterministically. Hits
never take it. The steps, in order:

1. **A free frame:** the lowest set bit of a block's `freeMask`, starting from a rotating block
   hint.
2. **Growth:** allocate a new block through the governor. A `PAGE_CACHE` denial (at the share
   or the free budget) is caught and sets `growthBlocked`, so the cache does not build a denial
   message on every miss. `growthBlocked` is cleared when a block is released, and after every
   `BLOCK_FRAMES` frames reused by the clock, so the cache can grow again after execution
   releases memory.
3. **Clock with second chance** over the resident frames:
   - for each frame under the hand, CAS its page's word: `RESIDENT`, pin 0, referenced → clear
     referenced;
   - `RESIDENT`, pin 0, not referenced → `EVICTED`; take the frame and count an eviction;
   - pinned or `LOADING` frames are skipped;
   - two full turns without a victim fail with the deterministic memory-limit diagnostic, which
     names the page cache, its frame count, and its pinned frames.

The CAS on the victim's word is what makes eviction safe against a concurrent hit. If a hit pins
first, the eviction CAS fails and the clock moves on.

### D5. Reads go through a worker-local staging page

The file read runs outside `frameLock`. The reader's `PagePins` owns one 4 KiB direct staging
buffer, allocated with its scratch from the query governor. The reader `pread`s into it with the
existing `PageFile.Lease.readPage(int, ByteBuffer)` short-read checks. Then
`MemorySegment.copy` moves the page into the frame through the block's writable segment.

A short read leaves nothing published: the frame returns to the free mask and the word becomes
`EVICTED`. The copy costs about 0.1 µs, against about 1–2 µs for a `pread` that hits the OS page
cache, and it needs no per-frame or per-miss object.

### D6. `MemoryEvictor` for the budget

`BufferManager.evict(PAGE_CACHE, bytes)`:
- calls `frameLock.tryLock()` with no wait, and returns 0 if the lock is busy;
- walks the blocks from the highest index down;
- in each block, CASes every unpinned, non-`LOADING` resident page to `EVICTED` and sets its
  free bit;
- releases a block (closes its owner, so the governor gives the bytes back to the manager) only
  when all 64 of its frames are free;
- stops when the released bytes reach the request.

It returns exactly the bytes that the governor released. Pages it evicted in blocks that still
hold a pinned frame stay free for reuse; they are counted as evictions but not as released
bytes. It never waits, never reserves memory, and never touches a pinned frame.

### D7. Worker-local `PagePins` replaces `PageFrames`

`PageFrames` becomes `PagePins`. It no longer owns frames. It holds:
- a small open-addressing table from page index to `(shared frame, local pin count)`;
- the capacity, computed by the existing formula `max(64, 4 × streams)`, or the explicit frame
  count of `NodeTable.scan`.

The decoder API keeps its shape: `pin(pageIdx, range)` returns a local slot, `page(slot)` returns
the shared frame's one-page view, and `unpin(slot)`. So `Column` changes only its type name.

- The first local pin of a page in a window takes one shared pin (D2). Later local pins and
  unpins are plain `int` operations.
- `endWindow()` releases every shared pin the window holds. `NodeTableScanState.next`,
  `RelTableScanState.next`, the degree and count helpers, and CSR re-initialization call it in a
  `finally` at the end of each batch or helper call. `close()` calls it too.
- When the table is full, a locally unpinned entry gives up its shared pin first. When every
  entry is locally pinned, the pin fails deterministically, as today.

This keeps the steady state on primitive, worker-local paths. A page costs one shared CAS pair
per window, not one per decoded run, and no pin outlives its scan window.

`CsrGroup.validateTerminalOffset` opens a one-entry `PagePins` over the database's
`BufferManager`. `transientFrames` and its private governor are deleted, and the architecture
allowlist entry for `PageFrames.java` is removed.

### D8. Status, metrics, and close

- `BufferManager.status()` returns a `PageCacheStatus` record: block and frame counts, resident
  frames, pinned frames, outstanding pins (summed from the state words), high-water frames,
  loads, miss evictions, and budget evictions. It reads atomics and words, takes no lock, and is
  diagnostic, O(file pages), because it scans every state word.
- `ScanMetrics` keeps its per-scan pins, hits, misses (file reads), and bytes read. A miss counts
  the scan's own load; waiting for another reader's load counts as a hit. Per-scan resident and
  high-water frame counts move to `PageCacheStatus`, because frames are no longer per scan.
- `BufferManager.close()` is idempotent and rejects new pins. With zero pins, it releases every
  block, the state-array reservation, and the file lease, and closes its governor. Otherwise it
  records a leak report on the `PageFile` with the outstanding pin count, and defers the release
  of the pinned frames' blocks until their last unpin. Those bytes stay on the `page cache`
  holder, so the manager's leak report names them.

## Risks / Trade-offs

- **[A pinned frame anywhere in a block blocks that block's release]** → Budget eviction can
  release less than the unpinned frame count suggests. Windows are short, and the clock reuses
  the evicted free frames, so the bytes stay useful. Tests cover partial release.
- **[One CAS pair per page per window on a contended word]** → Workers usually scan disjoint
  morsels. The smoke JMH case (task 5.2) reports the warm-scan cost against the pre-change
  baseline.
- **[`frameLock` serializes misses]** → It is held only for frame selection, never across I/O.
  A miss already costs a syscall.
- **[Heap views scale with cache size (D3)]** → Accepted by the maintainer, limited by the
  `PAGE_CACHE` share, and described in D3.
- **[Per-scan counters under concurrency]** → Which worker records the miss and which the hit
  depends on timing. Cold-start stability is specified for a single scan, and concurrent tests
  assert totals and results instead.
- **[Load waits reuse `memoryWaitTimeout`]** → This adds no contract constant. A load wait is a
  resource wait of the same class, and it fails deterministically.
