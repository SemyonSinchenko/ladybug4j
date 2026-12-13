# page-cache Specification

## Purpose

The per-database page cache and file handle that file-backed storage reads go through: shared clean frames, pins, scan windows, concurrent loads, accounting, and interrupt-safe file access.

## Requirements

### Requirement: One shared page cache per database
Each open database SHALL own exactly one page cache for its data file, shared by every scan, expansion, degree helper, and open-time validation read of every connection and worker. A page that one reader loaded SHALL be served to every other reader, including readers of later queries, from memory while it stays resident. Frames SHALL be reserved from the `PAGE_CACHE` pool, never from a query's governor (see `common/memory` "Memory accounting by pool").

#### Scenario: A second query hits pages of the first
- **WHEN** a query scans a table and a second query then scans the same table on the same database without memory pressure
- **THEN** the second scan issues no file read for pages the first scan left resident, and both return identical results

#### Scenario: Workers share frames
- **WHEN** several workers of one query scan morsels whose column pages overlap
- **THEN** each overlapping page is held in at most one frame, and the resident frame bytes do not grow with the worker count

#### Scenario: Open-time validation uses the shared cache
- **WHEN** a database opens and validates its CSR headers
- **THEN** the validation reads go through the database's page cache and no private memory budget is created

#### Scenario: Budget limits resident frames
- **WHEN** scans touch more distinct pages than the `PAGE_CACHE` share holds
- **THEN** unpinned frames are reused, the resident frame bytes never exceed the share, and no query's `EXECUTION` holder includes them

### Requirement: Page reuse within a scan window
Node-column scans, CSR expansions, and degree/count helpers SHALL read through the page cache, each distinct file page at most once per scan window: one morsel or expansion batch with the column chunks it touches; for a CSR expansion, the consecutive bound batches of one scan that read one CSR node group, up to a cap (current default 64), ending at a node-group change, at the cap, on failure, and on close. Repeated access to a pinned page in the window MUST NOT read the file again.

#### Scenario: Node-column pages are read once per window
- **WHEN** a node-column scan decodes several morsels whose null markers lie on one bit-packed null page within a window, and a dictionary column decodes a morsel whose index, offset, and data values lie on already pinned pages
- **THEN** the page-read counter records the null page once for the window, and no additional file read is issued for the pinned pages

#### Scenario: Consecutive bound nodes reuse pinned pages
- **WHEN** a CSR expansion runs one bound batch per node for consecutive nodes of one CSR node group
- **THEN** pages the earlier batches pinned are hits for the later ones, and the scan pins each shared page once per window

#### Scenario: Expansion window ends with its bounds
- **WHEN** a bound batch leaves the window's CSR node group, the window's batch cap is reached, a batch fails, or the scan closes
- **THEN** every page pin of the window has returned to the page cache

#### Scenario: Values match the reference outputs
- **WHEN** the node-scan, CSR, and index golden fixtures are read through the page cache
- **THEN** decoded values, nulls, selections, packed slices, and degrees equal the recorded expected outputs unchanged

### Requirement: Page pins
Each page a decoder reads SHALL be held by a pin granting bounded read-only access to exactly that page, closed exactly once; a pinned frame MUST NOT be evicted, reused, or released by a page miss or the budget. A scan state SHALL hold at most a fixed number of pins, set at open from its projection, released when its window ends, when it closes, and on failure or cancellation. Cache close SHALL be idempotent, reject new pins, report outstanding pins as leaks, and defer release to the last pin.

#### Scenario: Pinned frames survive eviction
- **WHEN** a decoder holds pins while another read needs a frame, a page miss needs a frame with most frames pinned, or an execution reservation asks the cache to evict
- **THEN** only unpinned frames are taken or released, every pinned frame keeps its page bytes until the pin closes, and decoded values are unchanged

#### Scenario: Pin capacity is bounded
- **WHEN** a scan window touches more distinct pages than its pin capacity, and the scan finishes producing a batch
- **THEN** pages it no longer uses are unpinned before new ones are pinned, outstanding pins never exceed the capacity, and the cache reports no pins held by the scan between windows

#### Scenario: Pins released on failure and cancellation
- **WHEN** a scan, expansion, or degree read fails with a format error after pinning pages, or a query is cancelled while its workers hold pins
- **THEN** the cache reports zero outstanding pins, scope leak checks report none, the failure is reported unchanged, and the cancelled pages remain evictable

#### Scenario: Close with an outstanding pin
- **WHEN** the page cache or the database closes while a pin is still outstanding
- **THEN** new pins are rejected, the outstanding pin count is reported as a leak, and frame memory is released when the last pin is released

### Requirement: Pinned pages are read-only borrowed storage
Pinned page memory SHALL be exposed only as a read-only bounded view of one page. Writable execution vectors MUST NOT alias pinned page memory, and no page view, frame, or pin SHALL be stored beyond the scan window that pinned it.

#### Scenario: Page view rejects writes
- **WHEN** a caller attempts to write through a pinned page view
- **THEN** the write fails and the page bytes are unchanged

#### Scenario: Output vectors never alias pages
- **WHEN** a scan publishes a batch decoded from pinned pages
- **THEN** every output data, offset, and validity buffer is owned execution memory distinct from the page frames

### Requirement: Validation before page access
The page cache SHALL validate every requested page index against the file's page count and the requesting segment's validated page range before any read, and check every derived file offset for overflow. An out-of-range request or short read MUST fail deterministically before any frame is published for it. A read needing a frame while all are pinned and the pool admits none MUST fail with a memory-limit diagnostic naming the cache, its frames, and its pinned frames.

#### Scenario: Page outside the segment range is rejected
- **WHEN** a decoder requests a page index outside its segment's validated page range
- **THEN** the request fails with a deterministic diagnostic naming the page index and range before any read

#### Scenario: Short read is rejected
- **WHEN** the file yields fewer bytes than one page for a requested page
- **THEN** the read fails deterministically and the frame is not published as holding that page

#### Scenario: Value counts the page range cannot hold are rejected at open
- **WHEN** a segment or its null side-chunk declares more values than its page range can hold, or a segment chain's value positions overflow
- **THEN** column open fails with a deterministic diagnostic naming the segment before any page is read, so no derived page index can wrap into the range

#### Scenario: All frames pinned fails deterministically
- **WHEN** a read needs a new frame while every frame is pinned and the `PAGE_CACHE` pool admits no further frame
- **THEN** the read fails with the memory-limit diagnostic and no partial batch is published

### Requirement: Clean eviction without writes
Every cached frame SHALL be clean: its bytes always equal the file page it holds. Evicting a frame SHALL only discard its bytes and MUST NOT write, flush, or synchronize any file; an evicted page is read from the file again on its next use. The eviction policy SHALL give recently pinned pages a second chance.

#### Scenario: Eviction leaves the file unchanged
- **WHEN** a scan over a fixture database evicts many frames under a small `PAGE_CACHE` share and later touches evicted pages again
- **THEN** the database file hash equals its manifest value, evicted pages are read from the file again, and the scan results equal the recorded expected outputs

#### Scenario: Recently used page gets a second chance
- **WHEN** a frame must be chosen while one unpinned resident page was pinned since the last eviction pass and another was not
- **THEN** the page that was not recently pinned is evicted first

### Requirement: Concurrent page loads
A page missing from the cache SHALL be read from the file at most once by concurrent readers that request it while it loads. A reader waiting for another reader's load SHALL wait a bounded time and MUST fail deterministically, naming the page, if the load neither completes nor fails within it. A failed load MUST leave the page not resident.

#### Scenario: Concurrent miss reads once
- **WHEN** several workers request the same non-resident page at the same time
- **THEN** the file-read counter records one read for that page and every worker decodes the same bytes

#### Scenario: Failed load is not published
- **WHEN** a page load fails with a short read while another reader waits for it
- **THEN** both readers fail deterministically, the page is not resident, and no frame holds partial bytes

#### Scenario: Concurrent scans return the sequential results
- **WHEN** several queries scan and expand the node-scan, CSR, and index fixtures concurrently under a small `PAGE_CACHE` share
- **THEN** every result equals the result of the same query run alone

### Requirement: Lock-free value path and accounting
Coordination in the page cache SHALL occur only when a frame is pinned, unpinned, filled, or evicted; decoding a pinned page MUST NOT lock, access volatiles, or call the file system, and a warm scan SHALL make no budget call. Pins, hits, misses (file reads), and bytes read SHALL be counted per scan; evictions, frames, resident, pinned and high-water frames, and outstanding pins per cache, in a status that never blocks pins. Identical scans, each on a new cache, MUST report identical counters.

#### Scenario: Decoding a pinned page takes no lock
- **WHEN** a decoder reads all values from one pinned page, and a warmed worker scans many batches whose pages are resident
- **THEN** lock and file-read counters change only at pin and unpin, the batches make zero budget reservations and releases, and per-batch heap allocation stays within `architecture/code-rules` "Steady-state allocation budget"

#### Scenario: Counters are stable on a cold start
- **WHEN** the same scan runs twice, each time alone with a newly opened page cache, and a scan window touches one page twice
- **THEN** both runs report identical counters, with one miss and one hit for that page

#### Scenario: Status reports pins
- **WHEN** two workers each hold pins during a scan
- **THEN** the page-cache status reports the sum of their pinned frames and outstanding pins

### Requirement: One handle per database file
A database SHALL read its data file through exactly one file handle, opened read-only at database open and closed once at database close; no read path SHALL open a second handle to the file while the database is open, header reads for checkpoint detection included. The handle MUST NOT be written, truncated, extended, locked for writing, or synchronized.

#### Scenario: No handle churn
- **WHEN** a database is opened, queried by several concurrent connections that each publish several result batches, interrupted, and closed
- **THEN** exactly one handle to the data file was opened and closed by the database, never reopened, and every checkpoint-fingerprint header read went through it

#### Scenario: File unchanged after reads
- **WHEN** any scan, expansion, or degree read through the page cache completes or fails over a fixture database
- **THEN** the database file hash equals its manifest value

### Requirement: Interrupt-safe file access
A thread interrupt SHALL NOT close, invalidate, or reopen a database's shared file handle or a WAL inspection handle, whether it hits a worker, a query caller, or a client thread, during a read or before; a read never fails because some thread was interrupted, and the interrupt status stays set. A thread interrupted while waiting for another reader's page load or for the frame lock SHALL fail with a cancellation error, never a format error.

#### Scenario: Worker or caller interrupted during page reads
- **WHEN** a worker is interrupted repeatedly while it issues page-cache misses, and a query's caller thread is interrupted while it reads pages
- **THEN** that query completes or fails with the stable cancellation diagnostic, later queries return the same results as on a freshly opened database, and no read fails from a closed handle

#### Scenario: Interrupt flag is preserved
- **WHEN** a thread with a pending interrupt reads a page
- **THEN** the read completes and the thread's interrupt status is still set afterwards

#### Scenario: Interrupted page wait
- **WHEN** a thread waiting for a page that another reader is loading is interrupted
- **THEN** its query fails with `LBJ-processor-execution-cancelled`, not with an invalid-format diagnostic, the thread's interrupt status is restored, and the loading reader's page is still published to later readers

#### Scenario: Interrupted WAL inspection
- **WHEN** the thread inspecting a valid WAL fixture has a pending interrupt or is interrupted during record reads
- **THEN** the inspection report equals the report of an uninterrupted inspection, the thread's interrupt status is still set, and a second inspection of the same artifact succeeds
