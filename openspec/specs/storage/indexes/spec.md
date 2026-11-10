# indexes Specification

## Purpose

Defines native-shaped read-only index behavior for Ladybug v0.22.1 storage-version-49 databases: functional primary/equality/range lookup, explicitly disclosed native-versus-rebuilt access, and strictly validated native hash and ART loaders whose binary-compatibility claims remain independent capability gates.

## Requirements

### Requirement: Pinned read-only index scope
The system SHALL read index metadata, pages, and tree bytes only from validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.22.1 storage-version-49 database files with no pending WAL or shadow artifacts, treating every byte as read-only. It MUST refuse pending artifacts and MUST NOT mutate, repair, or rewrite index pages.

#### Scenario: Fixture index lookup
- **WHEN** an index lookup opens a validated clean fixture database
- **THEN** it produces results with the F0/F1 validation prerequisites passed

#### Scenario: Pending artifacts block index reads
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database
- **THEN** the index load refuses without mutation, consistent with the W0 open-refusal contract

#### Scenario: Index reads leave the file unchanged
- **WHEN** any lookup, rebuild, inspection, or failing index read completes over a fixture database
- **THEN** the database file hash equals its manifest value

### Requirement: Index declaration and storage-info decoding
The system SHALL decode every per-table index declaration and catalog index declaration, including name, type, target table, indexed column/property IDs, physical key types, primary/builtin flags, and the bounded storage-info buffer, and cross-validate the two declaration sources. Unknown index types and unrecognized storage-info layouts MUST remain inspectable opaque entries that the planner cannot select.

#### Scenario: Benchmark declarations are decoded
- **WHEN** the benchmark database is opened
- **THEN** every required primary and secondary index declaration exposes its table, column, key type, constraint, definition type, and storage-info form

#### Scenario: Unknown index type is opaque
- **WHEN** a fixture declares an index type whose layout is not established
- **THEN** the declaration and bounded bytes remain inspectable, the index is marked unavailable, and no page or buffer content is guessed

#### Scenario: Declaration sources disagree
- **WHEN** the catalog declaration and the per-table declaration disagree on table, indexed column, or type
- **THEN** opening the index fails deterministically with both source locations before reading index pages

### Requirement: Native-shaped read-only index contracts
The system SHALL expose native-shaped index contracts for constraints, definition types, index info, storage info and entries, index state, equality/range lookup, visibility, finalize, and checkpoint hooks. Read-only lookups MUST be functional; insert, delete, update, and checkpoint operations MUST fail with the stable unsupported-feature diagnostic before durable state is allocated.

#### Scenario: Contract inventory is complete
- **WHEN** the storage support inventory is inspected
- **THEN** it names the read-only index contract, its constraint and definition vocabulary, storage info/entries, lookup operations, and lifecycle hooks

#### Scenario: Mutation is a deterministic placeholder
- **WHEN** a caller invokes index insert, delete, update, finalize-for-write, or checkpoint
- **THEN** the call fails with the stable unsupported-feature diagnostic before allocating a durable identifier or touching a file

### Requirement: Byte-oriented key domain
The system SHALL evaluate keys as native physical values and order-preserving byte sequences, without constructing a Java `String` or boxed value per key. It MUST support the fixture-established integer, date, and string key types, reject null keys as non-matching, and reject key types or encodings outside the accepted matrix before reading index content.

#### Scenario: Integer and date keys
- **WHEN** a lookup uses an `INT64` identifier or an `INT32` date key
- **THEN** the key is read and compared in its native width without a Java object conversion

#### Scenario: String keys are byte views
- **WHEN** a lookup or range bound uses a `STRING` key
- **THEN** equality and ordering use the UTF-8 byte view and the pinned native key encoding

#### Scenario: Null key never matches
- **WHEN** a key vector position is null
- **THEN** the lookup reports no match and does not probe index pages

#### Scenario: Unsupported key type is rejected
- **WHEN** an index declares a key type outside the accepted fixture matrix
- **THEN** the index is marked unavailable before any index content is read

### Requirement: Primary equality lookup
The system SHALL return the visible row offset for a primary key, report a deterministic miss without error when the key is absent, and reject duplicate visible primary keys or out-of-range row offsets. A null primary key MUST NOT match.

#### Scenario: Existing primary key
- **WHEN** a visible row has the requested primary key
- **THEN** the lookup returns that row offset

#### Scenario: Missing primary key
- **WHEN** no visible row has the requested primary key
- **THEN** the lookup reports a miss without an error or a fabricated offset

#### Scenario: Duplicate primary key is corruption
- **WHEN** a native or rebuilt primary index contains two visible rows for one key
- **THEN** the lookup fails deterministically instead of choosing one

### Requirement: Secondary equality and duplicate values
The system SHALL return every visible row offset for a non-unique secondary key, preserving duplicates, and MUST report a miss when no visible row matches. Equal-key results MUST be returned in ascending node-offset order and MUST NOT be deduplicated across distinct rows.

#### Scenario: Duplicate secondary key
- **WHEN** several visible rows share the requested secondary key
- **THEN** every row offset is returned in ascending node-offset order

#### Scenario: One duplicate is deleted
- **WHEN** one row with a shared key is invisible and another is visible
- **THEN** only the visible row offset is returned

#### Scenario: Missing secondary key
- **WHEN** no visible row has the requested secondary key
- **THEN** the lookup reports a miss without an error

### Requirement: Ordered range lookup
The system SHALL scan an ordered index over inclusive or exclusive lower/upper bounds, where an absent bound is unbounded, a present bound holding a null value yields no rows (matching native `ArtPrimaryKeyIndex::rangeScan`), a lower bound above the upper bound yields no rows, and a finite result cap returns a deterministic prefix. Range support MUST be reported per index; a hash-only primary index MUST NOT emulate ranges.

#### Scenario: Inclusive and exclusive bounds
- **WHEN** a range scan uses inclusive or exclusive lower and upper bounds
- **THEN** exactly the visible rows inside the requested interval are returned

#### Scenario: Unbounded bound
- **WHEN** one range bound is absent
- **THEN** that side is unbounded and the other bound still applies

#### Scenario: Null-valued bound
- **WHEN** a range bound is present but its value is null
- **THEN** the scan returns no rows without reading index content

#### Scenario: Inverted bounds
- **WHEN** the lower bound is above the upper bound
- **THEN** the scan returns no rows without error

#### Scenario: Finite result cap
- **WHEN** the range contains more rows than the requested cap
- **THEN** a deterministic prefix under the index's key-then-offset order is returned and the truncation is reported

#### Scenario: Hash primary index has no range
- **WHEN** a range is requested from a hash-only primary index
- **THEN** the index reports range unsupported and no hash slots are decoded

### Requirement: Visibility and row bounds
Every index result SHALL be checked against the target table's decoded row range and committed visibility before publication. Invisible rows MUST never surface, and a visible duplicate behind an invisible entry MUST still be returned.

#### Scenario: Deleted row is hidden
- **WHEN** the index points at a row hidden by checkpointed committed visibility
- **THEN** the offset is not returned and the hidden-entry count is recorded

#### Scenario: Visible duplicate survives
- **WHEN** an invisible entry and a visible entry share the requested key
- **THEN** the visible entry is returned

#### Scenario: Out-of-range offset is rejected
- **WHEN** an index entry points outside the target table's decoded row range
- **THEN** the lookup fails deterministically before publishing that result

### Requirement: Native hash layout validation
The system SHALL decode a primary hash index's eight-byte storage info, two sub-index header pages, disk-array collection pages, page-index pages, and aligned slot records using verified v0.22.1 geometry. It MUST validate sub-index levels, slot counts, entry counts, page ranges, and key widths before publishing the index, and MUST validate each probed slot's validity mask, fingerprints, chain links, and key width before publishing a result.

#### Scenario: Valid hash fixture
- **WHEN** a fixture primary hash index is opened
- **THEN** its sub-index headers, disk arrays, slot geometry, entry counts, and probed slot contents validate before any lookup result is published

#### Scenario: Corrupt sub-index header
- **WHEN** a derived fixture sets an impossible level, split slot, or entry count
- **THEN** opening the index fails deterministically with the sub-index and source page

#### Scenario: Out-of-file slot page
- **WHEN** a page-index page names a slot page outside the file geometry
- **THEN** opening the index fails before any slot is decoded

#### Scenario: Corrupt probed slot
- **WHEN** a reachable slot carries an invalid validity mask, an out-of-range overflow link, or a key width inconsistent with the declaration
- **THEN** the probe fails deterministically before publishing a result and no fallback is substituted while the capability gate is open

### Requirement: Native hash probe semantics
A native hash lookup SHALL compute the pinned native hash, select the sub-index, slot, and fingerprint exactly as `v0.22.1` does, follow overflow chains with cycle and length bounds, compare keys with native equality, and apply visibility before returning an offset. A failed probe MUST publish no value. Native `STRING` hash slots are never probed: a `STRING` primary key is served by a rebuilt index, so `v0.22.1`'s pre-0.21 string-hash probes do not apply. The one resulting divergence is accepted: a key that a pre-0.21 writer left in its stale legacy slot is found by the rebuilt index, where native fails with its stale-index diagnostic.

#### Scenario: Hash hit and miss
- **WHEN** a lookup probes a native hash index for an existing and then a missing key
- **THEN** the existing key returns its visible offset and the missing key returns a miss

#### Scenario: Overflow chain is followed
- **WHEN** the primary slot has no matching entry and an overflow chain exists
- **THEN** the chain is followed in native order until a matching visible entry or the chain end

#### Scenario: Corrupt chain is rejected
- **WHEN** an overflow link is out of range or forms a cycle
- **THEN** the lookup fails deterministically and no partial result is published

#### Scenario: Fingerprint collision does not match
- **WHEN** a slot entry has the requested fingerprint but a different key
- **THEN** the entry is skipped and the probe continues

### Requirement: Native ART layout validation
The system SHALL decode a v0.22.1 ART storage info of one page range plus exact tree size and walk the varint-prefixed tree grammar with checked prefix, offset, child-count, child-size, and total-size bounds. Legacy entry-list storage info and any unestablished node layout MUST be rejected as unsupported rather than guessed.

#### Scenario: Valid ART tree
- **WHEN** a fixture secondary ART index is opened
- **THEN** its page range, exact tree size, node grammar, and every consumed child size validate before publication

#### Scenario: Duplicate offsets are preserved
- **WHEN** one ART leaf carries more than one visible row offset
- **THEN** all of them are returned for equality and range lookup

#### Scenario: Truncated or overrun tree
- **WHEN** a child size, prefix length, offset count, or terminal stream position contradicts the declared tree size
- **THEN** opening or traversing the index fails deterministically without a guessed node

#### Scenario: Entry-list storage info is rejected
- **WHEN** an ART index's storage info is not exactly 16 bytes, as when native `v0.22.1` writes back the entry list of an index created by Ladybug 0.17
- **THEN** opening the index fails with the stable unsupported diagnostic for legacy ART storage, and no entry is decoded or published

### Requirement: Native ART equality and range traversal
The system SHALL traverse ART nodes in ascending edge order, compare order-preserving encoded keys, return all visible offsets for equality, and evaluate range bounds with the same encoding. Each traversal MUST be iterative or otherwise memory-bounded and MUST reject cycles, impossible child sizes, and out-of-range offsets.

#### Scenario: ART equality
- **WHEN** an ART equality lookup reaches a leaf for the encoded key
- **THEN** every visible offset at that leaf is returned in ascending node-offset order

#### Scenario: ART range
- **WHEN** an ART range scan visits nodes within the encoded bounds
- **THEN** it returns exactly the visible offsets whose keys satisfy both bounds

#### Scenario: Corrupt ART traversal
- **WHEN** a node claims a child size that leaves the tree stream or an offset that leaves the table
- **THEN** the traversal fails deterministically before publishing results

### Requirement: Native index capability gates
The system SHALL advertise F2-HASH or F2-ART only after that loader's complete fixture matrix passes. While a gate is closed, the loader MUST reject native index bytes before reading their content and the disclosed rebuild/scan path MUST be used; while a gate is open, corruption in a supported layout MUST fail deterministically and MUST NOT silently fall back.

#### Scenario: Closed gate uses fallback
- **WHEN** the F2-HASH or F2-ART gate is closed
- **THEN** native index bytes are not read, the index is reported as rebuilt or scan-backed, and the reason names the closed capability

#### Scenario: Open gate reads native pages
- **WHEN** the fixture matrix has passed and the gate is open
- **THEN** the index is loaded from validated native pages and reported as `NATIVE`

#### Scenario: Open-gate corruption is fatal
- **WHEN** a gate is open and a supported index layout is corrupt
- **THEN** the load or lookup fails deterministically instead of silently rebuilding

#### Scenario: Missing matrix blocks the claim
- **WHEN** the required fixture matrix is incomplete
- **THEN** the compatibility report and build manifest do not claim F2-HASH or F2-ART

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

### Requirement: Planning access-path metadata
The system SHALL expose per-index planning metadata: target table and column, uniqueness, key type, equality/range support, declaration status, planned and effective access mode, and rebuild cost estimate. Opaque, unsupported, or unestablished indexes MUST be marked unavailable for selection.

#### Scenario: Primary equality metadata
- **WHEN** a planner inspects a primary hash index
- **THEN** it sees unique equality support and no range support

#### Scenario: Secondary range metadata
- **WHEN** a planner inspects a benchmark ordered secondary index
- **THEN** it sees non-unique equality and range support with the declared key type

#### Scenario: Opaque index is unavailable
- **WHEN** an index type or layout is not established
- **THEN** its metadata marks it unavailable and the planner cannot select it

#### Scenario: Rebuild estimate is exposed
- **WHEN** an index is rebuildable but not yet built
- **THEN** the metadata exposes the planned `REBUILT` mode and a rebuild memory estimate

### Requirement: Access-path disclosure
Every reported index use SHALL identify `NATIVE`, `REBUILT`, or `SCAN`, name the selected index when one is used, and state the reason for a fallback. Native, rebuilt, and scan results for the same query MUST agree; a report MUST NOT claim a native path that was not loaded from validated native pages.

#### Scenario: Native access is reported
- **WHEN** a lookup uses a validated native index
- **THEN** the report identifies `NATIVE` and the index name

#### Scenario: Rebuilt access is reported
- **WHEN** a lookup uses an in-process rebuilt index
- **THEN** the report identifies `REBUILT` and the rebuild reason

#### Scenario: Scan fallback is reported
- **WHEN** no index is usable or a rebuild is denied
- **THEN** the report identifies `SCAN` and the precise fallback reason

#### Scenario: No silent path switch
- **WHEN** a native index fails or is unavailable
- **THEN** the report discloses the resulting path rather than continuing to claim `NATIVE`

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

### Requirement: Cancellation, failure cleanup, and lifetime
Index loads, rebuilds, and traversals SHALL check for interruption or scope closure at bounded intervals, publish no partial result, close every page lease and owned buffer on failure, and permit idempotent close of the index store. A cancelled or failed read MUST NOT leave a usable partial index.

#### Scenario: Cancellation is diagnosed
- **WHEN** the thread is interrupted or the owning scope closes during a load, rebuild, or traversal
- **THEN** the operation terminates deterministically without publishing a partial result

#### Scenario: Failing reads release leases
- **WHEN** any index load or lookup fails
- **THEN** scope leak checks report no outstanding page leases and owned rebuild buffers are closed

#### Scenario: Store close is idempotent
- **WHEN** the index store is closed more than once
- **THEN** every later close is a no-op and no index remains readable

### Requirement: Index inspection reporting
The system SHALL extend deterministic inspection output with each index's declaration, key type, storage-info form, storage entries and page ranges, tree size where present, capability status, access mode, and unsupported reason, without reading index content for metadata-only inspection.

#### Scenario: Index report is stable
- **WHEN** the inspector runs twice over one fixture database
- **THEN** the index section is byte-identical and names each declaration, storage form, page range, capability, and access mode

#### Scenario: Opaque bytes are described, not decoded
- **WHEN** an index has an unknown type or layout
- **THEN** the report names its bounded byte size and unsupported reason without interpreting content

#### Scenario: Metadata inspection reads no index pages
- **WHEN** only the inspection report is requested
- **THEN** no hash slot or ART tree page is decoded

### Requirement: Native-versus-rebuilt differential coverage
The index tests SHALL compare native and rebuilt equality/range results with native oracle results for existing, missing, duplicate, null, minimum, maximum, string, and date keys, including corrupt index files, and MUST verify that query results agree regardless of access path.

#### Scenario: Equality differential
- **WHEN** native and rebuilt indexes are queried for existing, missing, duplicate, null, minimum, and maximum keys
- **THEN** the returned visible offsets agree exactly

#### Scenario: Range differential
- **WHEN** ordered indexes are queried with inclusive, exclusive, open, inverted, and capped bounds
- **THEN** the returned visible offsets agree exactly

#### Scenario: Corrupt index negatives
- **WHEN** a derived fixture corrupts a header, slot, chain, page range, or tree node
- **THEN** the index read fails deterministically and no fallback is silently substituted while the capability gate is open

#### Scenario: Access paths agree
- **WHEN** the same logical predicate is served through `NATIVE`, `REBUILT`, and `SCAN`
- **THEN** the final visible row sets and query results agree

### Requirement: Index fixture provenance and coverage
The fixture manifest SHALL record the released v0.22.1 oracle asset URL and SHA-256, platform, generator and checker commands, expected lookup results, hashes, and a required-case checklist covering hash headers/slots/chains, ART single/multi-node trees, duplicate keys, key types, and negative mutations. Missing coverage or a hash mismatch MUST fail before index tests run.

#### Scenario: Manifest is verified
- **WHEN** index compatibility tests run
- **THEN** every consumed fixture has provenance, expected facts, and a matching hash

#### Scenario: Missing coverage fails
- **WHEN** a required index case is absent from the corpus or unused by a test
- **THEN** fixture verification fails before the index capability is advertised

#### Scenario: Hash mismatch is rejected
- **WHEN** a fixture file differs from its manifest hash
- **THEN** verification fails before any index test uses it

#### Scenario: Key edge cases covered
- **WHEN** fixture coverage is checked
- **THEN** the corpus includes negative and minimum `INT64` ART keys, `0x01`-escaped string keys, a one-key tree, and a multi-page ART

### Requirement: Index placeholder boundary
Index DDL, index insert/delete/update, checkpoint serialization, extension indexes, composite keys outside the accepted matrix, WAL index replay, and unsupported native layouts SHALL remain deterministic placeholders that fail with the stable unsupported-feature diagnostic before reading pages or allocating durable state.

#### Scenario: Index DDL is a placeholder
- **WHEN** a caller requests index creation or drop
- **THEN** the call fails with the stable unsupported-feature diagnostic before allocating a durable identifier or mutating the catalog

#### Scenario: Index mutation is a placeholder
- **WHEN** a caller requests index insert, delete, update, or checkpoint serialization
- **THEN** the call fails with the stable diagnostic before touching index pages

#### Scenario: Composite or extension index is a placeholder
- **WHEN** an index declares multiple keys, an extension definition, or WAL replay state
- **THEN** it remains inspectable but unavailable, and any lookup request fails before reading index content

#### Scenario: Single DDL entry point
- **WHEN** index creation or drop is requested
- **THEN** it fails through `CatalogDdl` (`LBJ-catalog-ddl`) and storage exposes no second DDL entry point

### Requirement: Accepted index key matrix
The builtin `_PK` `HASH` index over `INT64` or `SERIAL` (both physical `INT64`) SHALL be read natively (`F2-HASH`) and be rebuildable; `_PK` `HASH` over `STRING` or `DATE` (physical `INT32`) SHALL be rebuild-only; secondary `ART` over `STRING`, `DATE`, or `INT64` SHALL support equality and range lookups natively (`F2-ART`) and by rebuild. Other key codes, including the `INT32`, `INT16`, `INT8` and unsigned integer key widths, composite keys, extension indexes, and unestablished layouts SHALL be unavailable (`SCAN`).

#### Scenario: String primary key
- **WHEN** a `STRING` primary hash index is first used
- **THEN** it is `REBUILT` and native hash pages are not read

#### Scenario: SERIAL primary key
- **WHEN** `MATCH (n:T) WHERE n.id = 3 RETURN n.id` runs over a fixture node table with a `SERIAL` primary key `id`
- **THEN** the lookup reads the native `INT64` hash index, reports `NATIVE`, and returns the row native returns

#### Scenario: Narrow integer primary key
- **WHEN** a fixture node table has an `INT16` or `UINT32` primary key and a query filters on it
- **THEN** the index is reported unavailable (`SCAN`) before any index page is read, and the query returns native's rows through the filter

### Requirement: Honest effective mode
`effectiveMode` SHALL become `NATIVE` or `REBUILT` only after the load or rebuild completes, and SHALL be `SCAN` with the planned-path reason before first use and after its rebuilt index is evicted. A denied rebuild, including one that exceeds the rebuilt index's entry limit, SHALL end in `SCAN` with the reason. A lookup on an index that ended in `SCAN` MUST fail with `UnsupportedFeatureException`, never report a miss; a lookup on an evicted index SHALL rebuild it.

#### Scenario: Before first use
- **WHEN** a descriptor is read before any lookup
- **THEN** `plannedMode` is `NATIVE` or `REBUILT` and `effectiveMode` is `SCAN`

#### Scenario: After eviction
- **WHEN** a descriptor is read after its rebuilt index was evicted and before the next lookup
- **THEN** `plannedMode` is `REBUILT`, `effectiveMode` is `SCAN`, and the reason states that the index was evicted and rebuilds on next use

### Requirement: Index store lifetime and concurrency
First use SHALL load or rebuild under the slot's load lock; waiters SHALL time out after a bounded wait (`DEFAULT_LOAD_WAIT`) with a deterministic failure, and reads of a loaded index MUST NOT wait. Interruption, cancellation, pending-artifact refusal, lock timeout, or resource failure SHALL leave the slot retryable; only a `FormatException` SHALL mark it failed. A WAL or shadow file appearing after open SHALL make the load refuse. Returned indexes are borrowed and have no `close()`; reads after store close fail with `IllegalStateException`. `IndexStore.close()` SHALL close every slot even if one fails.

#### Scenario: Interrupted load retries
- **WHEN** a load is interrupted and then retried
- **THEN** the retry loads normally

### Requirement: Lookup caller errors
An unknown index name or an over-long probe key SHALL throw `IllegalArgumentException` without affecting the index; a range lookup on an index without range support, a placeholder, or a `SCAN` fallback MUST fail with `UnsupportedFeatureException` before reading index content.

#### Scenario: Unknown name
- **WHEN** a secondary lookup names a missing index
- **THEN** it throws `IllegalArgumentException`

### Requirement: Index vocabulary read from the contract
Index type names, storage-info widths, constraint and definition codes, accepted key types, and capability level names SHALL be read from the contract index tables. No storage, catalog, or planner class SHALL keep its own copy of these names or codes. Decoded declarations, availability decisions, and diagnostics SHALL be unchanged.

#### Scenario: Known index types come from the table
- **WHEN** index metadata declares the type `HASH` with an 8-byte storage info or `ART` with a 16-byte storage info
- **THEN** the reader decodes the native storage info as before this change, matching the type name and width against the contract rows

#### Scenario: Unknown native codes fail as format errors
- **WHEN** a declaration carries an index constraint or definition code that the contract tables do not list
- **THEN** decoding fails with a format error naming the code, as before this change

#### Scenario: Unknown type and width stay opaque
- **WHEN** a declaration names a type the contract does not list, or a listed type with a different storage-info width
- **THEN** the declaration remains an inspectable opaque entry that the planner cannot select, as before this change

#### Scenario: Key support follows the table
- **WHEN** an index is declared over a key type that the contract index key table does not list
- **THEN** the index is marked unavailable before index content is read, with the same diagnostic as before this change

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

### Requirement: Lazily built indexes are validated before publication
A lazy native index load or index rebuild SHALL validate the checkpoint fingerprint after its last file read and before it publishes the index to its slot. On a mismatch it SHALL publish nothing, release every lease, pin, and buffer it holds, leave the database stale, and fail with `LBJ-storage-database-changed`. A load on a stale database SHALL fail with that diagnostic before any read.

#### Scenario: Rebuild overlapping a rewrite
- **WHEN** a page of the data file is rewritten while a rebuilt index is being built for a lookup
- **THEN** the rebuild fails with `LBJ-storage-database-changed`, the slot holds no index, `DERIVED` bytes and page pins return to their baselines, and the database is stale

#### Scenario: Load on a stale database
- **WHEN** a lookup triggers a first-use index load on a database that is already stale
- **THEN** it fails with `LBJ-storage-database-changed` and no index page is read

### Requirement: Rebuilding lookups keep their index
A lookup that loads or rebuilds an index SHALL pin it before any eviction can release it, so a concurrent eviction cannot take a freshly rebuilt index from the lookup that built it. Only a lookup that read an already-published index without the load lock MAY lose its pin; it SHALL then load the index under the lock. A lookup MUST NOT fail because of concurrent eviction alone.

#### Scenario: Lookups during continuous eviction
- **WHEN** several threads run primary lookups on a rebuilt index while another thread evicts every unpinned rebuilt index without pause
- **THEN** every lookup returns the offsets it returns without eviction, and none fails

#### Scenario: Eviction right after a rebuild
- **WHEN** an eviction is attempted between the moment a lookup finishes rebuilding an index and the moment the lookup reads from it
- **THEN** the eviction leaves that index in place, and the lookup returns its offsets from it
