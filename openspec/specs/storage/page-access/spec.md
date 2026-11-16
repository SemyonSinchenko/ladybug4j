# page-access Specification

## Purpose

Defines bounded, accounted, read-only reuse of native database pages across storage read paths, so a scan window reads each page it needs once and decodes from pinned, borrowed page memory instead of fresh per-read copies.

## Requirements

### Requirement: Page reuse within a scan window
The system SHALL serve every storage read of a node-column scan, CSR expansion, or degree/count helper through a page-access layer that reads each distinct file page at most once per scan window. A scan window is one morsel or expansion batch together with the column chunks it touches; a CSR expansion's window spans the consecutive bound batches of one scan that read one CSR node group, at most 64 of them, and ends at a node-group change, after the 64th batch, on any failure, and on close. Repeated access to a pinned page within the window MUST NOT issue another file read.

#### Scenario: Bit-packed null page is read once per window
- **WHEN** a node-column scan decodes several morsels whose null markers lie on the same bit-packed null page within one scan window
- **THEN** the page-read counter records that page once for the window

#### Scenario: Dictionary sub-chunks reuse pinned pages
- **WHEN** a dictionary string column decodes a morsel whose index, offset, and data values lie on already pinned pages
- **THEN** no additional file read is issued for those pages

#### Scenario: Values match the unoptimized reader
- **WHEN** every stage-07, stage-09, and stage-10 golden fixture is read through the page-access layer
- **THEN** decoded values, nulls, selections, packed slices, and degrees equal the recorded expected outputs unchanged

#### Scenario: Consecutive bound nodes reuse pinned pages
- **WHEN** a CSR expansion runs one bound batch per node for consecutive nodes of one CSR node group
- **THEN** pages the earlier batches pinned are hits for the later ones, and the scan pins each shared page once per window

#### Scenario: Expansion window ends with its bounds
- **WHEN** a bound batch leaves the window's CSR node group, the 64th batch of the window ends, a batch fails, or the scan closes
- **THEN** every page pin of the window has returned to the page cache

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

### Requirement: Pins follow the owner and lease contract
Each page made available to a decoder SHALL be held by a pin that grants bounded read-only access to exactly that page's bytes. A pin MUST close exactly once, a page MUST NOT be reused or released while pinned, and closing the page-access layer MUST be idempotent, reject new pins, and report outstanding pins as leaks.

#### Scenario: Pinned page is never replaced
- **WHEN** a decoder holds a pin and another read needs a frame
- **THEN** the pinned frame keeps its page bytes until the pin closes

#### Scenario: Close with an outstanding pin is reported
- **WHEN** the page-access layer closes while a pin is still open
- **THEN** new pins are rejected, a leak report names the outstanding pin count, and physical release is deferred until the last pin closes

#### Scenario: Failing reads release pins
- **WHEN** a scan, expansion, or degree read fails at any point
- **THEN** scope leak checks report no outstanding page pins after the failure

### Requirement: Pinned pages are read-only borrowed storage
Pinned page memory SHALL be exposed only as a read-only bounded view of one page. Writable execution vectors MUST NOT alias pinned page memory, and no page view, frame, or pin MUST be stored beyond the scan window that pinned it.

#### Scenario: Page view rejects writes
- **WHEN** a caller attempts to write through a pinned page view
- **THEN** the write fails and the page bytes are unchanged

#### Scenario: Output vectors never alias pages
- **WHEN** a scan publishes a batch decoded from pinned pages
- **THEN** every output data, offset, and validity buffer is owned execution memory distinct from the page frames

### Requirement: Validation before page access
The page-access layer SHALL validate every requested page index against the file's page count and the requesting segment's validated page range before any read, and MUST check every derived file offset for overflow. An out-of-range request MUST fail deterministically before any read or frame allocation.

#### Scenario: Page outside the segment range is rejected
- **WHEN** a decoder requests a page index outside its segment's validated page range
- **THEN** the request fails with a deterministic diagnostic naming the page index and range before any read

#### Scenario: Short read is rejected
- **WHEN** the file yields fewer bytes than one page for a requested page
- **THEN** the read fails deterministically and the frame is not published as holding that page

#### Scenario: Value counts the page range cannot hold are rejected at open
- **WHEN** a segment or its null side-chunk declares more values than its page range can hold, or a segment chain's value positions overflow
- **THEN** column open fails with a deterministic diagnostic naming the segment before any page is read, so no derived page index can wrap into the range

### Requirement: Lock-free per-value page path
Thread coordination in the page-access layer SHALL occur only when a frame is pinned, unpinned, filled, or evicted. Decoding values from a pinned page MUST NOT take a lock, perform a volatile access, or call the file system.

#### Scenario: Decoding a pinned page takes no lock
- **WHEN** a decoder reads all values from one pinned page
- **THEN** the page-access lock and file-read counters change only at pin and unpin, not per value

### Requirement: Page-access accounting
The system SHALL count page-access activity per scan: pins, page hits, page misses (file reads issued), and bytes read. Evictions and resident and high-water frame counts SHALL be counted per page cache and reported by its status, because frames are shared by every scan. Repeated identical single scans over the same fixture, each with a newly opened page cache, MUST report identical per-scan counters.

#### Scenario: Counters are stable on a cold start
- **WHEN** the same scan runs twice, each time alone with a newly opened page cache
- **THEN** both runs report identical page-access counters

#### Scenario: Hits and misses are distinguished
- **WHEN** a scan window touches one page twice
- **THEN** the counters show one miss and one hit for that page

### Requirement: Page-access mechanism is chosen by measurement
The page-access mechanism SHALL be selected by a recorded measurement comparing a bounded off-heap frame pool with read-only mapped file views on the mid-scale fixture. The record MUST report file reads or mapping calls, wall time, and resident memory split into anonymous and file-backed bytes, and MUST state its scope.

#### Scenario: Measurement is recorded with scope
- **WHEN** the page-access mechanism is selected
- **THEN** the change design records both candidates' syscall counts, wall time, and anonymous versus file-backed resident memory on the mid-scale fixture, labeled with the exact measurement scope

### Requirement: Read-only page access
The page-access layer SHALL open database files read-only and MUST NOT write, truncate, extend, lock for writing, or synchronize them. Database file hashes MUST be unchanged after any read through it, including failing reads.

#### Scenario: File unchanged after reads
- **WHEN** any scan, expansion, or degree read through the page-access layer completes or fails over a fixture database
- **THEN** the database file hash equals its manifest value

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

### Requirement: Shared database file handles survive thread interrupts
An interrupt of any thread SHALL NOT close, invalidate, or reopen a database's shared file handle. That includes a worker, a query caller, or a client thread, interrupted while it reads a page or before. A page read never fails because some other thread was interrupted. The handle is closed only when the database closes.

#### Scenario: Worker interrupted during page reads
- **WHEN** a worker thread is interrupted repeatedly while it issues page-cache misses against an open database
- **THEN** later queries on the same database return the same results as on a freshly opened database, and the page cache reports no failed reads caused by a closed handle

#### Scenario: Caller interrupted during open-time and finalize reads
- **WHEN** the thread that runs a query is interrupted while it reads pages on the caller side
- **THEN** that query either completes or fails with the stable cancellation diagnostic, and the next query on the same database succeeds

#### Scenario: Interrupt flag is preserved
- **WHEN** a thread with a pending interrupt reads a page
- **THEN** the read completes and the thread's interrupt status is still set afterwards

### Requirement: One handle per database file for its lifetime
A database SHALL read its data file through exactly one open file handle, opened read-only at database open and closed once at database close. No read path MAY open a second handle to the same file while the database is open. Header reads for checkpoint detection SHALL go through that handle as well.

#### Scenario: No handle churn
- **WHEN** a database is opened, queried by several concurrent connections, interrupted, and closed
- **THEN** exactly one handle to the data file was opened and closed by the database, and it was never reopened

#### Scenario: Validation reuses the handle
- **WHEN** a database is opened and several queries each publish several result batches
- **THEN** every header read made to validate the checkpoint fingerprint went through the database's one handle, and no other handle to the data file was opened

### Requirement: Interrupts during page waits report cancellation
A thread interrupted while it waits for another reader to load a page, or for the page-cache frame lock, SHALL fail with a cancellation error that the execution layer reports as the stable cancellation diagnostic. It MUST NOT report a format error, and it SHALL restore the thread's interrupt status.

#### Scenario: Interrupted page wait
- **WHEN** a thread waiting for a page that another reader is loading is interrupted
- **THEN** its query fails with `LBJ-processor-execution-cancelled`, not with an invalid-format diagnostic, and the loading reader's page is still published to later readers

### Requirement: Checkpoint fingerprint of the main file
A database SHALL record, at open, a checkpoint fingerprint of its data file with four components: file identity (device and inode), size, last-modification time, and the bytes of the header page. The components that are file attributes SHALL be read from the path, and the header page through the database's file handle.

#### Scenario: Fingerprint components are recorded
- **WHEN** a clean fixture database is opened
- **THEN** its recorded fingerprint holds the fixture file's identity, size, modification time, and the exact bytes of page zero

#### Scenario: Unchanged file validates
- **WHEN** a database is opened and its fingerprint is validated many times while no process writes the file
- **THEN** every validation passes and the database is not stale

### Requirement: Open refuses a file that changes while opening
Open SHALL capture the fingerprint before it reads the header and again after the catalog, storage metadata, index-store, and open-time validation reads. When the two differ, open SHALL fail with `LBJ-storage-database-changed`, release everything it opened, and expose no database.

#### Scenario: Rewrite during open
- **WHEN** a page of the data file is rewritten after the first open-time fingerprint and before the second
- **THEN** open fails with `LBJ-storage-database-changed` naming the changed components, and memory, page-cache, and lease balances return to their pre-open values

### Requirement: Fingerprint baseline is not racy
The open-time baseline SHALL be taken only once the current time is at least the racy window past the file's modification time, so that any later write to the file changes its modification time. The racy window SHALL be bounded, and the wait it causes SHALL be bounded by it. A quiescent database written just before open MUST open successfully after at most that wait.

#### Scenario: Freshly written database opens
- **WHEN** a database file is written and closed by another process and opened immediately afterwards
- **THEN** open succeeds after waiting at most the racy window, and the recorded baseline modification time lies at least the racy window before the baseline was taken

#### Scenario: Old file opens without waiting
- **WHEN** a database file whose modification time lies further in the past than the racy window is opened
- **THEN** open does not wait for the racy window

#### Scenario: File changes during the racy wait
- **WHEN** the data file is written while open waits for the racy window
- **THEN** open fails with `LBJ-storage-database-changed` and exposes no database

### Requirement: Fingerprint validation names the changed components
Validating the fingerprint SHALL compare the current fingerprint with the open-time baseline. A mismatch SHALL fail with the stable diagnostic `LBJ-storage-database-changed`, which names the database file and every component that differs: identity, size, modification time, or header. The comparison MUST NOT create, write, lock, or delete any file.

#### Scenario: In-place page rewrite
- **WHEN** a non-header page of the data file is rewritten in place after open
- **THEN** the next validation fails with `LBJ-storage-database-changed` naming the modification time

#### Scenario: Replaced by rename
- **WHEN** another file is renamed over the data file's path after open
- **THEN** the next validation fails naming the identity

#### Scenario: Truncated or extended
- **WHEN** the data file is truncated or extended by whole pages after open
- **THEN** the next validation fails naming the size

#### Scenario: Header-only change with the modification time restored
- **WHEN** only the header page is rewritten after open and the file's modification time is then set back to its baseline value
- **THEN** the next validation fails naming the header only

### Requirement: A changed database stays stale
The first failed validation SHALL mark the database stale. Every later read-snapshot acquisition, query, and lazy load on a stale database SHALL fail with `LBJ-storage-database-changed` before it reads any page, and no read SHALL clear the stale state. Closing a stale database SHALL succeed and release everything as for any other database.

#### Scenario: Next query refuses
- **WHEN** a validation failed on a database and a new query is executed on any of its connections
- **THEN** the query fails with `LBJ-storage-database-changed` before any worker runs and no page is read

#### Scenario: Stale even after the file is restored
- **WHEN** a database became stale and the data file's original bytes and modification time are then restored
- **THEN** the next snapshot acquisition still fails with `LBJ-storage-database-changed`

#### Scenario: Stale database closes cleanly
- **WHEN** a stale database is closed
- **THEN** close releases the file handle once, and memory, page-cache, and lease balances return to zero

### Requirement: Checkpoint detection takes no lock
Unless the database was opened with the `exclusiveReads` option, Ladybug4j SHALL NOT lock the data file. It SHALL NOT read, create, or lock the native checkpoint sidecar files `<db>.checkpoint.intent.lock` and `<db>.checkpoint.apply.lock`. Without the option, a native read-write process MUST be able to open, commit to, and checkpoint a database while Ladybug4j has it open. With the option, Ladybug4j SHALL hold one shared whole-file record lock on the data file while any query of the database runs, and no lock otherwise.

#### Scenario: No lock on the data file
- **WHEN** a database is open in Ladybug4j and has served queries
- **THEN** the system's lock table lists no lock on the data file's inode held by the Ladybug4j process

#### Scenario: Leftover sidecar does not block reads
- **WHEN** a checkpoint sidecar lock file exists beside a clean database
- **THEN** open and queries succeed and the sidecar file is unchanged

#### Scenario: Exclusive reads lock only while queries run
- **WHEN** a database opened with `exclusiveReads` runs two overlapping queries, and then both end
- **THEN** the system's lock table lists one read lock on the data file's inode held by the Ladybug4j process while either query runs, and none after both ended

### Requirement: Checkpoint detection is claimed with its qualified scope
The support matrix SHALL carry a storage entry for checkpoint detection that states the guarantee: every query starts on the checkpointed state that open recorded, checked once when it starts; without `exclusiveReads` native writers are never blocked, so a checkpoint while a query runs can mix states in that query's results; with `exclusiveReads` a running query keeps a native writer that starts during it from opening the file. Its scope SHALL state the racy-window bound and that same-process native writers and network filesystems with attribute caching are unsupported.

#### Scenario: Matrix entry present
- **WHEN** the support matrix is regenerated
- **THEN** it contains the checkpoint-detection entry with diagnostic `LBJ-storage-database-changed` and the qualified scope, and the pending-artifact entry is unchanged

### Requirement: Native checkpoint compatibility record
A one-off run against released `lbug_cli` `v0.22.1`, outside `check`, SHALL be recorded in the change that introduces checkpoint detection and again in the change that retargets the pinned native tag, with the asset URL, its SHA-256, the filesystem it ran on, and its observations.

#### Scenario: Native writer is detected
- **WHEN** a native read-write process opens a database Ladybug4j has open, commits, and checkpoints
- **THEN** the record shows that the native open succeeded, that the next Ladybug4j validation failed with `LBJ-storage-database-changed`, and which components changed

#### Scenario: Record is repeated for the retargeted tag
- **WHEN** the pinned native tag moves to `v0.22.1`
- **THEN** that change's design records the same run against released `lbug_cli` `v0.22.1`, and its observations agree with the scenario above
