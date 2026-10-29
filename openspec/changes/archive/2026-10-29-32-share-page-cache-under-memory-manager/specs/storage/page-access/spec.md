# Spec Delta

## MODIFIED Requirements

### Requirement: Bounded and accounted page memory
Page frames held by the page-access layer SHALL be bounded by the database budget's `PAGE_CACHE` pool and reserved from that pool under one named page-cache holder before use. Page frames MUST NOT be reserved from a query's governor. Exhausting the pool MUST either reuse an unpinned frame or fail deterministically with a memory-limit diagnostic; it MUST NOT grow unaccounted memory or read past the pool.

#### Scenario: Budget limits resident frames
- **WHEN** scans touch more distinct pages than the `PAGE_CACHE` share holds
- **THEN** unpinned frames are reused and the resident frame bytes never exceed the `PAGE_CACHE` share

#### Scenario: All frames pinned fails deterministically
- **WHEN** a read needs a new frame while every frame is pinned and the `PAGE_CACHE` pool admits no further frame
- **THEN** the read fails with a deterministic memory-limit diagnostic naming the page cache, its frame count, and its pinned frame count, and no partial batch is published

#### Scenario: Governor sees page memory
- **WHEN** the page-access layer acquires or releases frames
- **THEN** the `PAGE_CACHE` pool's current bytes and high-water mark reflect the frame bytes under the page-cache holder, and no query's `EXECUTION` holder includes them

### Requirement: Page-access accounting
The system SHALL count page-access activity per scan: pins, page hits, page misses (file reads issued), and bytes read. Evictions and resident and high-water frame counts SHALL be counted per page cache and reported by its status, because frames are shared by every scan. Repeated identical single scans over the same fixture, each with a newly opened page cache, MUST report identical per-scan counters.

#### Scenario: Counters are stable on a cold start
- **WHEN** the same scan runs twice, each time alone with a newly opened page cache
- **THEN** both runs report identical page-access counters

#### Scenario: Hits and misses are distinguished
- **WHEN** a scan window touches one page twice
- **THEN** the counters show one miss and one hit for that page

## ADDED Requirements

### Requirement: One shared page cache per database
Each open database SHALL own exactly one page cache for its database file, shared by every scan, expansion, degree helper, and open-time validation read of every connection and worker. A page that one reader loaded SHALL be served to every other reader from memory while it stays resident, including readers of later queries.

#### Scenario: A second query hits pages of the first
- **WHEN** a query scans a table and a second query then scans the same table on the same database without memory pressure
- **THEN** the second scan issues no file read for pages the first scan left resident, and both return identical results

#### Scenario: Workers share frames
- **WHEN** several workers of one query scan morsels whose column pages overlap
- **THEN** each overlapping page is held in at most one frame, and the resident frame bytes do not grow with the worker count

#### Scenario: Open-time validation uses the shared cache
- **WHEN** a database opens and validates its CSR headers
- **THEN** the validation reads go through the database's page cache and no private memory budget is created

### Requirement: Clean eviction without writes
Every cached frame SHALL be clean: its bytes always equal the file page it holds. Evicting a frame SHALL only discard its bytes and MUST NOT write, flush, or synchronize any file. The eviction policy SHALL give recently pinned pages a second chance before evicting them.

#### Scenario: Eviction leaves the file unchanged
- **WHEN** a scan over a fixture database evicts many frames under a small `PAGE_CACHE` share
- **THEN** the database file hash equals its manifest value and the scan results equal the recorded expected outputs

#### Scenario: Recently used page gets a second chance
- **WHEN** a frame must be chosen while one unpinned resident page was pinned since the last eviction pass and another was not
- **THEN** the page that was not recently pinned is evicted first

### Requirement: Pinned pages are never evicted
A frame SHALL NOT be evicted, reused, or released while any reader holds a pin on it, whether eviction is triggered by a page miss or by the memory budget. A pinned page's bytes MUST stay unchanged until its last pin is released.

#### Scenario: Budget eviction skips pinned frames
- **WHEN** an execution reservation asks the page cache to evict while a worker holds pins on some frames
- **THEN** only unpinned frames are released, the pinned frames keep their page bytes, and the worker's decoded values are unchanged

#### Scenario: Miss eviction skips pinned frames
- **WHEN** a page miss needs a frame while another worker holds pins on most frames
- **THEN** the miss takes an unpinned frame and every pinned frame keeps its page

### Requirement: Execution pressure evicts the page cache
The page cache SHALL be the registered evictable consumer of `PAGE_CACHE`. When an `EXECUTION` or `CLIENT_RESULTS` reservation does not fit, the page cache SHALL release unpinned frame memory to the budget before the reservation waits or is denied.

#### Scenario: Execution reclaims cache memory
- **WHEN** the page cache holds most of the budget in unpinned frames and a query reserves execution memory that does not fit the free budget
- **THEN** the page cache releases at least the shortfall, the reservation succeeds without waiting, and `PAGE_CACHE` reports the eviction count and evicted bytes

#### Scenario: Evicted pages reload on demand
- **WHEN** a scan touches a page after budget eviction released its frame
- **THEN** the page is read from the file again and decoded values equal those before eviction

### Requirement: Bounded and visible pins
Each scan state SHALL hold at most a fixed number of pinned pages, determined at scan open from its projection, and SHALL release all of them when its scan window ends and when it closes. The page cache SHALL report its frame count, resident frames, pinned frames, outstanding pins, high-water frames, and evictions as a snapshot that never blocks pins.

#### Scenario: Pins return to zero between windows
- **WHEN** a scan finishes producing a batch
- **THEN** the page cache reports no pins held by that scan

#### Scenario: Pin capacity is bounded
- **WHEN** a scan window touches more distinct pages than its pin capacity
- **THEN** pages it no longer uses are unpinned before new ones are pinned, and its outstanding pins never exceed the capacity

#### Scenario: Status reports pins
- **WHEN** two workers each hold pins during a scan
- **THEN** the page-cache status reports the sum of their pinned frames and outstanding pins

### Requirement: Pin balance on every outcome
Every pin taken by a scan, expansion, degree helper, or validation read SHALL be released exactly once whether the read succeeds, fails, or is cancelled. After a query ends by any outcome, the page cache MUST report zero pins held for it.

#### Scenario: Pins released on failure
- **WHEN** a scan fails with a format error after pinning pages
- **THEN** the page cache reports zero outstanding pins and the failure is reported unchanged

#### Scenario: Pins released on cancellation
- **WHEN** a query is cancelled while its workers hold pins
- **THEN** after the query ends the page cache reports zero outstanding pins and the cancelled pages remain evictable

#### Scenario: Database close with outstanding pins
- **WHEN** the database closes while a pin is still outstanding
- **THEN** close reports the outstanding pin count as a leak and frame memory is released when the last pin is released

### Requirement: Concurrent page loads
A page missing from the cache SHALL be read from the file at most once by concurrent readers that request it while it loads. A reader that waits for another reader's load SHALL wait for a bounded time and MUST fail deterministically, naming the page, if the load neither completes nor fails within it. A failed load MUST leave the page not resident.

#### Scenario: Concurrent miss reads once
- **WHEN** several workers request the same non-resident page at the same time
- **THEN** the file-read counter records one read for that page and every worker decodes the same bytes

#### Scenario: Failed load is not published
- **WHEN** a page load fails with a short read while another reader waits for it
- **THEN** both readers fail deterministically, the page is not resident, and no frame holds partial bytes

#### Scenario: Concurrent scans return the sequential results
- **WHEN** several queries scan and expand the stage-07, stage-09, and stage-10 fixtures concurrently under a small `PAGE_CACHE` share
- **THEN** every result equals the result of the same query run alone

### Requirement: No budget call per page
A warm scan SHALL pin and unpin pages without calling the database budget. The page cache SHALL reach the budget only when it grows or releases frame memory, and a steady-state scan batch over resident pages MUST allocate no Java object and no native memory.

#### Scenario: Warm scan makes no budget call
- **WHEN** a warmed worker scans many batches whose pages are resident
- **THEN** the number of budget reservations and releases during those batches is zero, and measured per-batch heap allocation stays within the existing scan allocation budget
