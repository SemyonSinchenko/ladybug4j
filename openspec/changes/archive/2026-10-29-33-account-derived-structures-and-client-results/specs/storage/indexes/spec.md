# Spec Delta

## ADDED Requirements

### Requirement: Rebuilt index data is off-heap
A rebuilt index SHALL keep its slots, keys, row offsets, string arena, and sort permutation in off-heap buffers leased from the database's `DERIVED` pool. The number of heap objects a rebuilt index holds MUST NOT grow with its entry count, and a lookup on a built index SHALL allocate no heap object.

#### Scenario: Heap objects do not scale with entries
- **WHEN** the same primary index is rebuilt over a table with 1,000 rows and over one with 100,000 rows
- **THEN** both indexes hold the same number of heap objects, and the larger index's extra bytes appear only in `DERIVED` current bytes

#### Scenario: Warm lookups allocate nothing
- **WHEN** a worker performs many primary and secondary lookups through one read context on a built rebuilt index
- **THEN** the measured per-thread heap allocation over those lookups is zero beyond a documented per-context constant

#### Scenario: Results unchanged by the move off-heap
- **WHEN** the existing rebuilt-index equality, range, duplicate, null, string, and date fixture tests run
- **THEN** they return the same visible offsets as before this change

### Requirement: Readers pin rebuilt indexes
A read context SHALL pin each rebuilt index it reads from its first lookup until it ends its read window or closes, and a pinned index MUST NOT be released. Lookups through a context that already pins the index SHALL take no further atomic or lock step. A reference to an evicted rebuilt index SHALL fail with `IllegalStateException`, never read released memory.

#### Scenario: Pin held across lookups
- **WHEN** a context performs several lookups on one rebuilt index and then ends its window
- **THEN** the index reports one pin during the lookups and zero pins after the window ends

#### Scenario: Close releases pins
- **WHEN** a context that pins two rebuilt indexes is closed, including after a failed lookup
- **THEN** both indexes report zero pins

#### Scenario: Stale borrowed reference
- **WHEN** a caller kept a borrowed rebuilt index from before its eviction and reads from it
- **THEN** the read fails with `IllegalStateException` and no offset is published

### Requirement: Evicted indexes rebuild on next use
Eviction SHALL release an unpinned rebuilt index's memory and return its slot to the before-first-use state. The next lookup through the store SHALL rebuild it from the committed node scan, return the same visible offsets as before eviction, and report the access as `REBUILT`. The index metrics SHALL count evictions and rebuilds per index.

#### Scenario: Rebuild after eviction
- **WHEN** a rebuilt index is evicted and the same lookups run again
- **THEN** the lookups return the offsets they returned before eviction, the access path reports `REBUILT`, the index's eviction count is 1, and its rebuild count is 2

#### Scenario: Native indexes are never evicted
- **WHEN** the budget asks for eviction while a `NATIVE` index is loaded
- **THEN** the native index stays loaded and its slot is unchanged

### Requirement: Rebuild under derived share pressure
When a rebuild reservation is denied at the `DERIVED` share or the free budget, the index store SHALL first release its own unpinned rebuilt indexes, least recently pinned first, and retry, without waiting. Only when the retry is still denied SHALL the rebuild end in the disclosed `SCAN` fallback.

#### Scenario: New index replaces an idle one
- **WHEN** the `DERIVED` share holds one unpinned rebuilt index and a second index's rebuild does not fit beside it
- **THEN** the idle index is evicted, the second rebuild succeeds, and `DERIVED` current bytes never exceed the share

#### Scenario: Pinned indexes force the fallback
- **WHEN** every rebuilt index in the share is pinned and another rebuild does not fit
- **THEN** no pinned index is released, the new rebuild ends in `SCAN` with the denial reason, and nothing of it stays reserved

### Requirement: Index read scratch is execution memory
A read context's scratch SHALL be reserved from the governor of the caller that opens it, so lookups made by a query count against that query's `EXECUTION` holder and its per-query limit, and MUST NOT be reserved in `DERIVED`.

#### Scenario: Query lookup scratch
- **WHEN** a query opens a read context and performs a primary-key lookup
- **THEN** the context's scratch bytes appear under the query's holder, and `DERIVED` current bytes include only rebuilt index memory

## MODIFIED Requirements

### Requirement: Deterministic rebuild fallback
The system SHALL rebuild supported hash and ordered indexes from committed native node scans at open or first use, skipping null and invisible rows and detecting duplicate primary keys. Rebuilds MUST be deterministic, held only in process memory until evicted or until the index store closes, and MUST NOT write, checkpoint, or otherwise mutate durable files.

#### Scenario: Rebuilt equality and range agree
- **WHEN** a supported index is rebuilt from a native node scan
- **THEN** its equality and range results agree with the native or reference result for the same fixture

#### Scenario: Duplicate rebuilt primary key is rejected
- **WHEN** a rebuild encounters two visible rows with the same primary key
- **THEN** the rebuild fails deterministically instead of publishing a non-unique primary index

#### Scenario: Cache is process-local
- **WHEN** the database is reopened in a new process
- **THEN** the rebuilt index is absent until that process rebuilds it, and no durable artifact was written

#### Scenario: Eviction writes nothing
- **WHEN** a rebuilt index is evicted and rebuilt again
- **THEN** the database file hash equals its manifest value and no file was created beside it

### Requirement: Rebuild memory and cost accounting
Rebuild and lookup SHALL reserve index memory through the memory governor before allocation, with rebuilt index memory in the database's `DERIVED` pool, attribute rebuild bytes, entries, elapsed time, and eviction and rebuild counts, and publish no partially built index when admission fails. A denied rebuild MUST fail deterministically or fall back to `SCAN` under the disclosed policy.

#### Scenario: Admitted rebuild is accounted
- **WHEN** a rebuild is admitted
- **THEN** its reserved bytes, entry count, elapsed time, and resulting mode are recorded

#### Scenario: Denied rebuild publishes nothing
- **WHEN** the governor denies a rebuild allocation
- **THEN** no index is published, owned buffers are released, and the failure or scan fallback is reported

#### Scenario: Repeated reads are stable
- **WHEN** the same lookup is repeated over one loaded index
- **THEN** the per-read counters have a deterministic, attributable snapshot

#### Scenario: Eviction returns the bytes
- **WHEN** a rebuilt index is evicted
- **THEN** its recorded bytes are released from `DERIVED`, its eviction count grows by one, and its reserved bytes read zero until it is rebuilt

### Requirement: Honest effective mode
`effectiveMode` SHALL become `NATIVE` or `REBUILT` only after the load or rebuild completes, and SHALL be `SCAN` with the planned-path reason before first use and after its rebuilt index is evicted. A denied rebuild, including one that exceeds the rebuilt index's entry limit, SHALL end in `SCAN` with the reason. A lookup on an index that ended in `SCAN` MUST fail with `UnsupportedFeatureException`, never report a miss; a lookup on an evicted index SHALL rebuild it.

#### Scenario: Before first use
- **WHEN** a descriptor is read before any lookup
- **THEN** `plannedMode` is `NATIVE` or `REBUILT` and `effectiveMode` is `SCAN`

#### Scenario: After eviction
- **WHEN** a descriptor is read after its rebuilt index was evicted and before the next lookup
- **THEN** `plannedMode` is `REBUILT`, `effectiveMode` is `SCAN`, and the reason states that the index was evicted and rebuilds on next use
