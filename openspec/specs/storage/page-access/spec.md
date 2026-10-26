# page-access Specification

## Purpose

Defines bounded, accounted, read-only reuse of native database pages across storage read paths, so a scan window reads each page it needs once and decodes from pinned, borrowed page memory instead of fresh per-read copies.

## Requirements

### Requirement: Page reuse within a scan window
The system SHALL serve every storage read of a node-column scan, CSR expansion, or degree/count helper through a page-access layer that reads each distinct file page at most once per scan window. A scan window is one morsel or expansion batch together with the column chunks it touches. Repeated access to a pinned page within the window MUST NOT issue another file read.

#### Scenario: Bit-packed null page is read once per window
- **WHEN** a node-column scan decodes several morsels whose null markers lie on the same bit-packed null page within one scan window
- **THEN** the page-read counter records that page once for the window

#### Scenario: Dictionary sub-chunks reuse pinned pages
- **WHEN** a dictionary string column decodes a morsel whose index, offset, and data values lie on already pinned pages
- **THEN** no additional file read is issued for those pages

#### Scenario: Values match the unoptimized reader
- **WHEN** every stage-07, stage-09, and stage-10 golden fixture is read through the page-access layer
- **THEN** decoded values, nulls, selections, packed slices, and degrees equal the recorded expected outputs unchanged

### Requirement: Bounded and accounted page memory
Page frames held by the page-access layer SHALL be bounded by a configured frame budget and accounted to the memory governor before use. Exhausting the frame budget MUST either evict an unpinned frame or fail deterministically with a memory-limit diagnostic; it MUST NOT grow unaccounted memory or read past the budget.

#### Scenario: Budget limits resident frames
- **WHEN** a scan touches more distinct pages than the frame budget holds
- **THEN** unpinned frames are reused and the resident frame count never exceeds the budget

#### Scenario: All frames pinned fails deterministically
- **WHEN** a read needs a new frame while every frame in the budget is pinned
- **THEN** the read fails with a deterministic memory-limit diagnostic naming the page-access budget, and no partial batch is published

#### Scenario: Governor sees page memory
- **WHEN** the page-access layer allocates or releases frames
- **THEN** the memory governor's outstanding bytes and high-water mark reflect the frame bytes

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
The system SHALL count page-access activity per scan: pins, page hits, page misses, file reads issued, bytes read, evictions, and resident and high-water frame counts. Repeated identical scans over the same fixture with a cold page-access layer MUST report identical counters.

#### Scenario: Counters are stable on a cold start
- **WHEN** the same scan runs twice, each time with a newly opened page-access layer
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
