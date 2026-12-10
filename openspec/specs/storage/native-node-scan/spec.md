# native-node-scan Specification

## Purpose

Defines projected, visibility-aware, morsel-driven reading of required version-49 node-table
columns from clean Ladybug v0.22.1 database files: native node-group/chunk/segment geometry, the
required compression codecs, dictionary string decoding into byte-oriented views, committed
visibility and pushed-selection intersection, decode accounting, and the fixture corpus that
proves behavior against the native oracle — without writes, local storage, relationship/CSR
reads, or index content.

## Requirements

### Requirement: Pinned node-column read scope
The system SHALL read node-table columns only from a validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.22.1 storage-version-49 database file with no pending WAL or shadow artifacts, treating the file as read-only bytes. Pending artifacts MUST be refused at database open and at read-snapshot acquisition, before any scan of that snapshot starts; scans MUST NOT mutate, truncate, or repair the file, and file hashes MUST be unchanged after any scan.

#### Scenario: Fixture node table scans
- **WHEN** a projected scan opens a validated fixture database's node table
- **THEN** it produces ordered morsels of decoded values with the F0/F1 validation prerequisites passed

#### Scenario: Pending artifacts block scans
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database at open or at read-snapshot acquisition
- **THEN** the open or snapshot acquisition refuses without mutation, consistent with the W0 open-refusal contract, and no scan of that snapshot starts

#### Scenario: Scans perform no per-call artifact checks
- **WHEN** a scan opens and emits morsels inside an acquired read snapshot
- **THEN** no file-system existence check for pending artifacts runs during scan open or per morsel

#### Scenario: Scans leave the file unchanged
- **WHEN** any scan, including a failing one, completes over a fixture database
- **THEN** the database file hash equals its manifest value

### Requirement: Node-group geometry contract
The system SHALL read node tables through the native geometry: node groups of 131,072 rows, checkpointed chunked groups of up to 2,048 rows, and per-column chunk segments. Group indexes, chunked-group start row indexes, chunk counts per column, segment value counts, and segment page ranges MUST be validated against the decoded storage metadata and file geometry before any page is decoded, and a mismatch MUST fail deterministically.

#### Scenario: Multi-group table scans in row order
- **WHEN** a fixture table spans multiple chunked groups and multiple node groups
- **THEN** consecutive morsels cover rows in ascending internal-ID order across all group boundaries

#### Scenario: Geometry mismatch is rejected
- **WHEN** a derived fixture corrupts a segment's declared value count or page range
- **THEN** validation fails with a deterministic diagnostic naming the table, column, group, and source location before decoding

#### Scenario: Scans honor declared group row counts
- **WHEN** a fixture table's declared group row count is smaller than its chunked-group capacity
- **THEN** the scan emits rows only inside the declared range and never invents tail values

### Requirement: Projected morsel scans
The system SHALL expose per-table scans that take a column projection and emit ordered batches of at most the execution vector capacity (2,048 by default) rows honoring chunked-group boundaries, producing the internal-ID column from the table ID and decoded offsets without reading any page for it. Unprojected columns MUST NOT be decoded, observable through decode counters. The internal-ID column MUST be written as table-ID and offset struct-of-arrays buffers without creating a Java object per row.

#### Scenario: Full projection matches native output
- **WHEN** all benchmark columns of a fixture node table are scanned
- **THEN** emitted values, including nulls, equal the native oracle's read of the same table

#### Scenario: Partial projection skips column decode
- **WHEN** a scan projects one column of a multi-column table
- **THEN** the decode counters show zero pages and zero values read for unprojected columns

#### Scenario: Internal-ID column is synthesized
- **WHEN** a scan includes the internal-ID column
- **THEN** IDs are dense `(table ID, offset)` pairs derived from group geometry without page reads

#### Scenario: Internal-ID column allocates no per-row objects
- **WHEN** steady-state batches including the internal-ID column are measured
- **THEN** per-batch heap allocation does not grow with the batch's row count

### Requirement: Fixed-width value decoding
The system SHALL decode the fixed-width integer column types `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `INT128` and `UINT128`, `DECIMAL(p, s)` of every valid precision and scale, `DATE`, and `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ`, and `INTERVAL` — plus any other fixed-width physical type whose value body the shared serialized-type vocabulary already supports — into the stage-05 execution layout with little-endian bytes and Arrow-polarity validity, and MUST refuse a column whose logical/physical pairing has no decodable value body. A `SERIAL` column SHALL decode as stored `INT64` values; its values are never derived from row offsets. A `DECIMAL` column SHALL decode as the scaled integers of its physical type. A timestamp column SHALL decode as the stored `INT64` values in its type's unit. An `INTERVAL` column SHALL decode as its stored 16-byte values, every spelling preserved.

#### Scenario: Values match native output
- **WHEN** fixture `INT64` and `DATE` columns are scanned with nulls present
- **THEN** every decoded value and null marker equals the native oracle's query result

#### Scenario: Integer widths match native output
- **WHEN** fixture columns of every integer width and of `SERIAL` are scanned with nulls, the type's minimum and maximum, and zero present
- **THEN** every decoded value and null marker equals the native oracle's query result, unsigned values are zero-extended and signed values sign-extended

#### Scenario: Exact numerics match native output
- **WHEN** fixture `INT128`, `UINT128` and `DECIMAL` columns of precisions 4, 9, 18 and 38 are scanned with nulls, the type's minimum and maximum, zero and negative values present
- **THEN** every decoded value and null marker equals the native oracle's result, a decimal's stored integer equals native's scaled value, and its decimal text equals native's

#### Scenario: Timestamps match native output
- **WHEN** fixture columns of each timestamp type are scanned with nulls, values before the epoch, and values near the `INT64` limits of the type's unit present
- **THEN** every decoded value equals native's raw value, every null marker equals native's, and the value text of every decoded value equals native's

#### Scenario: SERIAL is a stored column
- **WHEN** a fixture node table with a `SERIAL` primary key, created by native with rows inserted, deleted and checkpointed, is scanned
- **THEN** the decoded `SERIAL` values equal native's stored values, including gaps left by the deleted rows

#### Scenario: Undecodable pairing is refused
- **WHEN** a fixture column carries a logical type whose value body is unsupported
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages

#### Scenario: Intervals match native output
- **WHEN** the interval fixture column, with nulls, negative fields and each field's extremes, is scanned
- **THEN** each value equals the months, days and micros captured from native `v0.22.1`, and `1 month` and `30 days` stay distinct stored values

### Requirement: Required codec decoding
The system SHALL decode the version-49 compression codecs — uncompressed, constant, integer bit-packing, boolean bit-packing, and ALP — reproducing native values exactly, and decode null side-chunks into inverted-validity masks. Bit-packing layout (per-32-value chunks, in-stream bit widths, frame-of-reference offsets), values-per-page, and zero-page constant segments MUST follow the pinned source, and a codec code outside the required set MUST fail deterministically.

#### Scenario: Each required codec decodes correctly
- **WHEN** fixtures containing uncompressed, constant, integer bit-packed, boolean bit-packed, and ALP segments are scanned
- **THEN** decoded values equal the native oracle's results for every segment

#### Scenario: Unsupported codec is rejected
- **WHEN** a segment declares a compression code outside the required set
- **THEN** the scan fails with a deterministic diagnostic naming the codec and source location

#### Scenario: Corrupt packed payload is rejected
- **WHEN** a derived negative fixture corrupts packed bytes or a frame-of-reference header
- **THEN** decoding fails deterministically instead of producing values

### Requirement: Dictionary string decoding
The system SHALL decode string columns from their index, dictionary-offset, and dictionary-data sub-chunks into byte-oriented UTF-8 string views without materializing Java string objects during scans. Dictionary offsets MUST be validated as monotonic and within the data buffer before use, nulls MUST be preserved, and strings crossing page boundaries MUST decode intact.

#### Scenario: String values are byte-exact
- **WHEN** a fixture string column is scanned
- **THEN** each non-null value's UTF-8 bytes equal the native oracle's output byte-for-byte

#### Scenario: Strings cross page boundaries
- **WHEN** fixture strings cause dictionary data to span pages
- **THEN** all values decode intact

#### Scenario: Corrupt dictionary offsets are rejected
- **WHEN** a derived negative fixture corrupts a dictionary offset or index value
- **THEN** validation fails deterministically before any string view is published

### Requirement: Committed visibility intersection
The system SHALL apply checkpointed committed visibility — per-vector insertion and deletion version records — to each morsel before column decode, so deleted rows never surface and untracked vectors are fully visible. Transaction-local rows, update overlays, and visibility requiring WAL replay MUST remain deterministic placeholders for clean read-only files.

#### Scenario: Deleted rows never surface
- **WHEN** a fixture table has rows deleted and checkpointed
- **THEN** scans return exactly the surviving rows in a compacted ordered selection, matching native output

#### Scenario: Fully invisible morsel skips column decode
- **WHEN** a morsel's rows are all invisible under committed visibility
- **THEN** the scan emits no rows for it and the counters show no column pages read

#### Scenario: Transaction-local reads are placeholders
- **WHEN** a scan is asked for transaction-local rows or update overlays
- **THEN** it fails with the stable unsupported-feature diagnostic before any read

### Requirement: Selection and semi-mask intersection
The system SHALL accept pushed column predicates and an enabled semi mask on a scan, intersect them with committed visibility, and use chunked-group merged statistics (zone maps) to skip whole chunked groups before any page read. A range whose mask holds no masked offset MUST be skipped without column I/O, and predicate-driven scans MUST agree with native results.

#### Scenario: Zone-map skip avoids decoding
- **WHEN** a scan carries a pushed predicate proven false by a chunked group's merged statistics
- **THEN** the group's pages are not read and the skip is reported in the counters

#### Scenario: Semi-mask restricts output
- **WHEN** a scan runs with an enabled semi mask covering a subset of offsets
- **THEN** only masked rows are emitted and match native output for the same predicate set

#### Scenario: Empty mask range skips I/O
- **WHEN** a morsel range contains no masked offset
- **THEN** no column page is read for that range and the skip is counted

### Requirement: Decode accounting
The system SHALL account for every scan's I/O and copies — pages read and skipped with skip reason, chunked groups and segments skipped, bytes read, bytes decompressed, bytes copied with recorded copy reason, values decoded, morsels emitted, and rows dropped by visibility or selection — and expose the counters per scan and in inspection reports.

#### Scenario: Counters are stable and complete
- **WHEN** the same scan runs twice over the same fixture
- **THEN** both runs report identical counter values covering reads, skips, copies, and decoded values

#### Scenario: Copies are explained
- **WHEN** a scan copies bytes from native pages into execution buffers
- **THEN** each copy carries a recorded reason and is reflected in the copied-bytes counter

### Requirement: Validation before row publication
The system SHALL validate every morsel's derived facts — row counts, offset ranges, codec metadata, null lengths, dictionary offsets, and geometry — before publishing rows to a caller. Any failure MUST produce a deterministic diagnostic naming the table, column, group, and source page/offset, publish no partial rows, and leave no outstanding page leases.

#### Scenario: Corrupt metadata fails cleanly
- **WHEN** a derived negative fixture corrupts segment or dictionary metadata discovered mid-scan
- **THEN** the scan fails with a deterministic diagnostic and exposes no rows

#### Scenario: Failing scans release leases
- **WHEN** a scan fails at any point
- **THEN** scope leak checks report no outstanding page leases after the failure

### Requirement: Inspection reporting and native comparison
The system SHALL extend deterministic inspection reports with a node-scan section (delivered scope, per-table codecs, counters, support status) and SHALL validate node-column scans differentially against captured native oracle query results for the fixture databases, including nulls, deleted-row exclusion, projections, and string bytes.

#### Scenario: Inspector reports node-scan facts
- **WHEN** the inspector runs over a fixture database
- **THEN** the report states the node-scan scope, per-table codec usage, and support status deterministically

#### Scenario: Scans agree with the native oracle
- **WHEN** fixture scans are compared with captured oracle query output
- **THEN** projected values, nulls, deleted-row exclusion, and string bytes match exactly

### Requirement: Node-scan fixture provenance and coverage
The fixture manifest SHALL record the released Ladybug v0.22.1 oracle asset (URL and SHA-256), platform, generator command, per-fixture expected scan outputs, and hashes. Fixtures SHALL cover multiple chunked groups, multiple node groups, nulls under every required codec, strings crossing pages, multi-segment string chunks, checkpointed deleted rows, full and partial projections, zone-map skips, semi-mask scans, and corrupt-segment/dictionary negatives, and verification MUST fail when any required case is missing.

#### Scenario: Manifest is verified
- **WHEN** node-scan compatibility tests run
- **THEN** every consumed fixture has a manifest entry with provenance, expected facts, and a matching hash

#### Scenario: Missing coverage fails
- **WHEN** a required fixture case is absent
- **THEN** fixture verification fails before the node-scan capability is advertised

#### Scenario: Multi-segment string fixture records its native facts
- **WHEN** the multi-segment string fixture is verified
- **THEN** its manifest records the build recipe, the per-segment value counts and segment boundaries of the string column as written by native `v0.22.1`, and the expected aggregate facts, and the verification checks that the column has more than one segment

### Requirement: Node-scan placeholders
Write columns, local-storage and transaction-local reads, checkpoint merging, update overlays, relationship/CSR column reads, index-content reads, STRUCT/MAP/UNION columns and unsupported descendants of LIST/ARRAY, and codecs beyond the required set SHALL remain deterministic placeholders that fail with the stable unsupported-feature diagnostic before reading pages or allocating durable state.

#### Scenario: Placeholder paths fail deterministically
- **WHEN** a caller invokes a placeholder scan path such as a CSR relationship read or a write-column read
- **THEN** the call fails with the stable diagnostic before any page read or allocation

### Requirement: Direct decode into vector memory
The system SHALL decode each page range of a fixed-width or boolean column directly into the output vector's data buffer through a validated batch write view, without staging values in an intermediate per-value buffer. Plain values MUST use little-endian bulk loads and bit-packed values MUST be unpacked word at a time.

#### Scenario: Codec output equals the reference decoder
- **WHEN** fixtures covering uncompressed, constant, integer bit-packed (every bit width present in the fixtures, including signed and frame-of-reference cases), and boolean bit-packed segments are scanned
- **THEN** decoded values equal the native oracle's results for every segment

#### Scenario: Unaligned and tail ranges decode correctly
- **WHEN** a morsel starts or ends inside a 32-value bit-packing chunk or mid-page
- **THEN** decoded values equal the native oracle's results with no value read from outside the segment

#### Scenario: No intermediate value copy is counted
- **WHEN** a fixed-width column of a fixture is scanned
- **THEN** the copy counters record no staging copy between page bytes and the output data buffer

### Requirement: Null columns decode into validity bitmaps
The system SHALL decode a column's null side-chunk directly into the output vector's Arrow-polarity validity bitmap, inverting Ladybug null bits once per word and zeroing unused tail bits. It MUST NOT expand null markers to one value per row, and MUST set the output's may-have-nulls state from the decoded words.

#### Scenario: Validity equals native nulls
- **WHEN** fixture columns with nulls under every required codec are scanned
- **THEN** every output validity bit equals the negation of the native null marker

#### Scenario: Null-free morsel reports no nulls
- **WHEN** a morsel's null side-chunk is constant non-null or decodes to all-valid words
- **THEN** the output vector reports it may not have nulls and every validity bit in the morsel is set

#### Scenario: Validity tail bits are zero
- **WHEN** a morsel's row count is not a multiple of 64
- **THEN** the validity bits past the row count are zero

### Requirement: Dictionary strings copy bytes once
The system SHALL decode a dictionary string morsel by validating every referenced index, resolving each value's byte range from the dictionary offsets, sizing the UTF-8 buffer from those ranges with checked arithmetic, and copying each value's bytes from pinned pages exactly once. Dense referenced spans MUST validate their offset window as monotonic and in the data; sparse spans MUST validate each value's offset pair. Validation MUST precede any copy.

#### Scenario: String bytes are copied once
- **WHEN** a fixture string column is scanned
- **THEN** the copied-bytes counter for dictionary data equals the total byte length of the emitted non-null values

#### Scenario: Strings crossing pages stay intact
- **WHEN** referenced dictionary data spans page boundaries
- **THEN** every value's bytes equal the native oracle's output byte for byte

#### Scenario: Scattered references decode only their own offsets
- **WHEN** a morsel references a few values spread across a large dictionary
- **THEN** the emitted values are correct and the morsel decodes only those values' offset pairs, not the offset window spanning them

### Requirement: Dictionary string copies pin per page run
The system SHALL copy a dictionary string morsel's bytes one page run at a time. A page run is a maximal sequence of consecutive non-null values, in output order, whose bytes lie in the same dictionary data page. Each page run SHALL take one page pin, and its scan counters SHALL be recorded once. Page pins, page lookups, and scan-counter updates MUST NOT happen once per value.

#### Scenario: One pin per touched data page
- **WHEN** a morsel of many short strings is scanned, its values appear in dictionary order, and their bytes lie in a few dictionary data pages
- **THEN** the morsel's page pins on dictionary data equal the number of distinct data pages its values touch, and every value equals the expected string

#### Scenario: A value crossing a page boundary splits its run
- **WHEN** a morsel's values in dictionary order include one whose bytes cross a data page boundary
- **THEN** the morsel pins each touched data page once, and the crossing value's bytes equal the expected string byte for byte

#### Scenario: Batched counters keep their totals
- **WHEN** a fixture string column is scanned
- **THEN** the copied-bytes counter equals the total byte length of the emitted non-null values, and two identical runs report identical counters

### Requirement: Scattered dictionary offsets decode per page run
The system SHALL read the offset pairs of a sparse dictionary span by page run: consecutive offset positions, in output order, that lie in the same dictionary-offset page SHALL share one page pin and one decode call. The span SHALL still decode only its own values' offset pairs. Page pins and scan-counter updates MUST NOT happen once per value.

#### Scenario: Scattered offsets in one page take one pin
- **WHEN** a morsel references many scattered values whose offsets all lie in one dictionary-offset page
- **THEN** the morsel pins that offset page once, decodes exactly two offsets per non-null value (one for the last dictionary entry), and every value equals the expected string

#### Scenario: Offset pair crossing an offset page
- **WHEN** a sparse morsel references a value whose start offset is the last entry of one offset page and whose end offset is the first entry of the next
- **THEN** the scan succeeds, the value equals the expected string, and no page pin is left outstanding after the batch

#### Scenario: Corrupt scattered offset publishes nothing
- **WHEN** a derived negative fixture makes one scattered offset pair leave the data buffer or decrease
- **THEN** the scan fails with a deterministic diagnostic naming the dictionary before any byte of the morsel is copied, and leaves no outstanding page pins

### Requirement: Dictionary data bodies are uncompressed
The system SHALL accept a dictionary data body only when it is stored uncompressed, as native writes it for a non-empty body, or as a `CONSTANT` segment with zero values and zero pages, as native writes it for an empty dictionary, and MUST reject any other declared codec at column open.

#### Scenario: Compressed dictionary data is rejected
- **WHEN** a dictionary data body declares a codec other than uncompressed
- **THEN** column open fails with a deterministic diagnostic naming the sub-chunk before any page is read

#### Scenario: Empty dictionary data body
- **WHEN** a string column chunk has an empty dictionary whose data body is `CONSTANT` with zero values and zero pages
- **THEN** column open succeeds and the chunk's nulls and empty values scan correctly

#### Scenario: Constant dictionary data with values is rejected
- **WHEN** a dictionary data body declares `CONSTANT` with one or more values or pages
- **THEN** column open fails with a deterministic diagnostic naming the sub-chunk before any page is read

### Requirement: Multi-segment string chunks decode
The system SHALL decode a string column chunk that native `v0.22.1` stores as several segments. Each segment carries its own index, dictionary-offset, and dictionary-data sub-chunks, and its index values SHALL resolve only in that segment's own dictionary. A morsel or selection that spans a segment boundary SHALL decode every value as native does, with nulls preserved.

#### Scenario: Multi-segment string column is byte-exact
- **WHEN** the multi-segment string fixture's string column is fully scanned
- **THEN** row count, null count, and the byte checksum of all values equal the manifest's native facts, and every captured row equals the native output byte for byte

#### Scenario: Morsel crosses a segment boundary
- **WHEN** a morsel's rows start in one string segment and end in the next
- **THEN** every value equals the native output, and no value is resolved through the other segment's dictionary

#### Scenario: Selection spans segments
- **WHEN** a selection or semi mask keeps scattered rows on both sides of a string segment boundary
- **THEN** exactly the selected rows are emitted, each equal to the native output

#### Scenario: Bytes are still copied once
- **WHEN** a multi-segment string column is scanned
- **THEN** the copied-bytes counter for dictionary data equals the total byte length of the emitted non-null values

### Requirement: Multi-segment string chunks validate before decode
Every segment of a string column chunk SHALL pass the dictionary checks a single-segment chunk passes. A segment without a dictionary, or whose index sub-chunk declares a value count other than the segment's own, SHALL fail at column open. Index and offset checks for every segment a morsel touches SHALL complete before any byte of that morsel is copied.

#### Scenario: Segment without a dictionary is rejected
- **WHEN** a string column chunk has a segment that carries no dictionary sub-chunks
- **THEN** column open fails with a deterministic invalid-format diagnostic naming the table, column, and segment, before any page is read

#### Scenario: Index count disagrees with its segment
- **WHEN** a segment's index sub-chunk declares a value count different from the segment's value count
- **THEN** column open fails with a deterministic invalid-format diagnostic naming the table, column, and segment

#### Scenario: Corrupt later segment publishes nothing
- **WHEN** a derived negative fixture corrupts a dictionary offset or index value in a string segment other than the first, and a morsel spans into that segment
- **THEN** the scan fails with a deterministic diagnostic naming that segment's dictionary, exposes no rows of the morsel, and leaves no outstanding page leases

### Requirement: Copies are counted by reason
Every byte copy that remains between native page bytes and execution buffers SHALL be recorded in the scan's copy counters under a stable copy reason. A copy MUST NOT occur without being counted.

#### Scenario: Copy counters reconcile
- **WHEN** a fixture scan completes
- **THEN** the sum of copied bytes by reason equals the bytes written into output buffers from page memory, as recomputed by the test from the emitted batches

### Requirement: Node-scan steady-state allocation budget
A steady-state node-column scan over pooled output chunks SHALL allocate no Java object per row and no heap array per batch. Its per-batch heap allocation MUST stay within the stage-15 per-borrow shell budget plus a documented constant for scan state, and MUST NOT grow with the batch's row count. Page-access frames MUST NOT be allocated per batch once the frame budget is warm.

#### Scenario: Fixed-width and string scans meet the budget
- **WHEN** an allocation-budget test scans steady-state batches of fixed-width, null-bearing, and dictionary string columns
- **THEN** per-batch allocated bytes stay within the documented budget and are equal within tolerance for small and full batches

#### Scenario: No native allocation per batch
- **WHEN** a warm scan emits steady-state batches
- **THEN** memory metrics show no native allocation and no arena creation per batch

#### Scenario: Masked scans meet the budget
- **WHEN** an allocation-budget test scans steady-state batches through an enabled semi mask
- **THEN** per-batch allocated bytes stay within the same documented budget and do not grow with the masked row count

### Requirement: Mid-scale node-scan fixture
The fixture corpus SHALL include one LDBC-shaped mid-scale database generated by the pinned native release, spanning multiple node groups with dictionary-heavy string columns and null-bearing columns. Its manifest MUST record oracle provenance, generator command, expected aggregate facts, and hashes, and node-scan tests MUST verify those facts.

#### Scenario: Mid-scale scan matches expected facts
- **WHEN** every node table of the mid-scale fixture is fully scanned
- **THEN** row counts, null counts, and value checksums equal the manifest's recorded native facts

### Requirement: Nested column chunk geometry
The system SHALL validate the storage metadata of `LIST`, `ARRAY`, and `STRUCT` column chunks, `MAP` and `UNION` included, at open, as native `v0.22.1` writes them. A nested parent chunk SHALL occupy no value pages and keep its own null chunk. Every child chunk SHALL pass the same codec, page-range, and null checks as a top-level chunk, recursively, before any page is decoded.

#### Scenario: Native nested columns open
- **WHEN** the parameterized-type fixture written by native `v0.22.1` is opened
- **THEN** every nested column, including the doubly nested `STRUCT(a INT64[])[]`, passes validation and the node table opens

#### Scenario: Nested parent with value pages
- **WHEN** a nested parent chunk declares a page range, or a child chunk's page range leaves the file
- **THEN** open fails with a deterministic invalid-format diagnostic naming the table, group, column, and child path, and no page is decoded

### Requirement: Nested child chunks match the declared type
The list size and offset chunks and every struct field chunk SHALL declare exactly the parent chunk's value count. The list data chunk SHALL carry the declared element type, and its length MAY differ from the row count. The struct field chunks SHALL match the declared fields in count, order, and type. A violation MUST fail deterministically with a diagnostic naming the child path.

#### Scenario: List data length is independent of rows
- **WHEN** a list column's data chunk declares fewer or more elements than the column has rows
- **THEN** validation accepts it, because a null or empty list stores no elements

#### Scenario: Child chunk disagrees with its type
- **WHEN** a size, offset, or struct field chunk declares a value count different from its parent, or a child chunk stores a type other than the declared one
- **THEN** open fails with a deterministic invalid-format diagnostic naming the table, group, column, and child path

### Requirement: Native list and array columns decode
Scans SHALL decode LIST and ARRAY recursively over currently decodable scalar leaves and LIST, ARRAY, STRUCT, MAP and UNION children. Native size, end-offset, null and child columns SHALL determine values, independently per segment. Output SHALL use canonical Arrow list or fixed-size-list storage, preserve parent selection and validity, and apply existing visibility, codec and copy-accounting rules.

#### Scenario: Null empty and nested values
- **WHEN** native fixtures containing null parents, empty lists, null elements, nested lists and arrays are scanned
- **THEN** every selected row and descendant equals the captured native value and null is distinct from an empty list

#### Scenario: Selection and segment boundaries
- **WHEN** a scan crosses native segments or groups with visibility filtering and ALL, INDEXED or BITMASK selections
- **THEN** each selected parent resolves through its own segment's children in row order with no hidden parent compaction beyond the scan's existing visibility contract

#### Scenario: List of structs
- **WHEN** a native `STRUCT(a INT64[])[]` or `MAP(STRING, INT64)[]` column is scanned
- **THEN** every element struct, map entry and inner list equals the captured native value, through the same range validation as other list elements

### Requirement: Native list ranges validate before copying
For every referenced native entry, scans SHALL validate unsigned size and end offset, checked start=end-size and the complete child range before copying the morsel. Native ranges need not be consecutive or monotonic across parents. Emitted Arrow offsets SHALL be monotonic int32 values within the emitted child domain. Non-null ARRAY entries SHALL have exactly the declared size.

#### Scenario: Nonconsecutive native ranges
- **WHEN** a valid checkpointed fixture stores list ranges out of parent order or with gaps
- **THEN** the scan gathers those ranges correctly and emits canonical monotonic Arrow offsets instead of rejecting the native range order

#### Scenario: Malformed range in a later row
- **WHEN** a native size exceeds its end offset, a referenced child range exceeds its segment, a sum exceeds the output offset limit, or a non-null array has the wrong size
- **THEN** the whole morsel fails before copying or publishing any row, with a deterministic diagnostic naming table, column, child path and source location, and no pins remain

#### Scenario: Null array parent
- **WHEN** an array parent is null
- **THEN** output reserves its declared fixed-size child slots with safe masked values, the parent remains null, and no nonexistent native child values are read

### Requirement: List scan memory and cancellation bounds
List scans SHALL reserve all data-sized scratch and descendants through the existing database budget, reuse warmed capacity and allocate no object per parent or child and no heap array or native buffer per stable-capacity batch. Long child traversals SHALL check cancellation at bounded child-batch intervals and release all scratch and pins on failure.

#### Scenario: Allocation depends on schema not values
- **WHEN** the steady-state allocation measurement measures warmed scans of one schema with independently varied parent and child counts inside reserved capacity
- **THEN** allocation stays within a documented schema-sized shell allowance, no new native allocation occurs and all memory returns on close

#### Scenario: Denial or cancellation
- **WHEN** descendant growth is denied or a long child traversal is cancelled
- **THEN** a managed error occurs, no partial morsel escapes and memory and pin counts return to baseline after cleanup

### Requirement: List storage fixture provenance
Committed LIST/ARRAY fixtures SHALL record pinned release asset URL and SHA-256, platform, reproducible generator, database hashes and native expected values. Coverage SHALL include nested children, nulls, empty and long lists, variable-width leaves, segment boundaries, fixed-size arrays and nonconsecutive native ranges, with deterministic malformed-range derivatives. Tests SHALL consume committed evidence without running native binaries.

#### Scenario: Clean clone verification
- **WHEN** fixture verification runs from a clean clone without an oracle executable
- **THEN** every required case has verified manifest evidence and scan tests pass without invoking native code

### Requirement: Native struct columns decode
Scans SHALL decode a STRUCT column from its parent null chunk and one child column per declared field, in field order, recursively. A struct row the native null chunk marks null SHALL be null with every field null, whatever the field chunks hold, as native `v0.22.1` reads it. Field values of selected valid rows SHALL equal the native values.

#### Scenario: Null struct over stored field values
- **WHEN** a fixture row, native-written or deterministically derived when native writes none, has a null struct parent and its field chunks hold non-null bytes for that row
- **THEN** the scanned struct is null and each field reads as null

#### Scenario: Several variable-width fields
- **WHEN** `STRUCT(a STRING, b STRING[], c STRUCT(d STRING))` is scanned across segments with selections
- **THEN** every string leaf equals the native value and each string leaf keeps its own validated offset domain

### Requirement: Native map columns decode
Scans SHALL decode a MAP column as its native LIST of `STRUCT(KEY, VALUE)` entries, with the list range rules of LIST columns. Entry order, duplicate keys and null keys or values that native stored SHALL be preserved.

#### Scenario: Map values
- **WHEN** a native `MAP(STRING, INT64)` fixture with null maps, empty maps, null values and repeated keys is scanned
- **THEN** each map's entries equal the captured native entries in stored order, and a null map is distinct from an empty map

### Requirement: Native union columns decode
Scans SHALL read a UNION column's parent null chunk, its UINT16 `tag` child and its member children, and emit a dense union. A valid row SHALL reference its tag's member value at that row; a null row SHALL be null and reference a null member-zero value. Inactive member values SHALL be ignored.

#### Scenario: Union values and nulls
- **WHEN** a native `UNION(x INT64, y STRING)` fixture with null unions, valid unions holding a null member value, and rows of both members is scanned with ALL, INDEXED and BITMASK selections
- **THEN** each row's tag, nullness and active value equal the captured native result, and member children hold only referenced values in row order

#### Scenario: Members of the same type
- **WHEN** a native `UNION(a INT64, b INT64)` fixture whose rows store tag 1 is scanned
- **THEN** the rows keep tag 1 and member `b`

### Requirement: Union tags validate before copying
Before copying a morsel, scans SHALL validate every referenced non-null union tag against the declared member count. An out-of-range tag SHALL fail the whole morsel deterministically before any row is published.

#### Scenario: Corrupt tag in a later row
- **WHEN** a derived fixture stores tag 2 for `UNION(x INT64, y STRING)` in a late row of a morsel
- **THEN** the scan fails with an invalid-format diagnostic naming table, column, child path `tag` and row, no row of the morsel is published, and no pins remain

### Requirement: Struct, map and union scan memory bounds
Scans of STRUCT, MAP and UNION columns, and of lists containing them, SHALL reserve data-sized scratch and descendants through the database budget, reuse warmed capacity, and allocate no object per row, field, entry or member value and no heap array or native buffer per stable-capacity batch. Failures SHALL release all scratch and pins.

#### Scenario: Allocation depends on schema not values
- **WHEN** the steady-state allocation measurement measures warmed scans of struct, map and union columns with independently varied row and entry counts inside reserved capacity
- **THEN** allocation stays within a documented schema-sized shell allowance, no new native allocation occurs, and all memory returns on close

#### Scenario: Denial during descendant growth
- **WHEN** memory growth is denied while a map or struct-of-string column is decoded
- **THEN** a managed memory error occurs, no partial morsel escapes, and memory and pin counts return to baseline

### Requirement: Struct, map and union fixture provenance
Committed STRUCT, MAP and UNION scan fixtures SHALL record the pinned release asset URL and SHA-256, platform, reproducible generator, database hashes and native expected values. Coverage SHALL include null parents over stored field bytes, null fields, nested structs, lists of structs, maps with null and repeated keys, unions of every member with nulls, same-typed union members, and segment boundaries, with deterministic malformed derivatives. Tests SHALL not run native binaries.

#### Scenario: Clean clone verification
- **WHEN** fixture verification runs from a clean clone without an oracle executable
- **THEN** every required case has verified manifest evidence and struct, map and union scan tests pass without invoking native code

### Requirement: Integer-width codec coverage
Integer bit-packing SHALL decode every integer width with native frame-of-reference and sign rules, as native `getPackingInfo` computes them. A chunk whose bit width reaches the full value width SHALL be stored and decoded uncompressed, and a chunk whose minimum equals its maximum SHALL be constant.

#### Scenario: Offset and sign rules follow native
- **WHEN** a bit-packed integer chunk holds a positive range
- **THEN** its offset is the minimum
- **WHEN** a bit-packed signed chunk holds an all-negative or mixed-sign range
- **THEN** it has no offset and its values are sign-extended, because native's maximum-offset branch applies only when the minimum equals the maximum

#### Scenario: Every packing case per width
- **WHEN** fixture chunks of each integer width hold a positive range, an all-negative range (signed widths), a mixed-sign range (signed widths), a full-width range and a single repeated value, each with nulls
- **THEN** every decoded value equals the native oracle's result, and the manifest records each chunk's codec, bit width and offset as written by native

#### Scenario: Integer-width fixture coverage is verified
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if any integer width lacks a constant, a bit-packed and an uncompressed chunk with nulls, or if `SERIAL` lacks a constant and a bit-packed chunk

### Requirement: Floating values decode bit-exactly
`FLOAT` and `DOUBLE` columns SHALL decode to the exact IEEE 754 bit patterns native stores, from uncompressed, constant and ALP segments, including NaN payloads, both signed zeros, infinities and subnormals. A constant floating segment SHALL take its value from the segment's minimum, narrowed to `FLOAT` for a `FLOAT` column as native does.

#### Scenario: Special values survive decoding
- **WHEN** fixture `FLOAT` and `DOUBLE` columns holding NaN, -0.0, 0.0, +inf, -inf, the smallest subnormal and the largest finite value, with nulls, are scanned
- **THEN** every decoded bit pattern and null marker equals the native oracle's value

#### Scenario: Constant floating segments
- **WHEN** a fixture segment holding one repeated `FLOAT` value and one repeated `DOUBLE` value is scanned
- **THEN** native stored it as a constant segment, and every decoded value equals the stored value bit for bit

### Requirement: ALP segment decoding
An ALP segment SHALL decode as native `v0.22.1` does: the child segment's integers, unpacked by its constant or integer bit-packing metadata, are multiplied by native's factor table entry with 64-bit wrap-around, converted to the column's floating type and multiplied by native's inverse-exponent table entry in that type's arithmetic; then every exception record replaces the value at its position. The exponent, factor, exception count and capacity SHALL come from the segment metadata.

#### Scenario: Values and exceptions follow native
- **WHEN** fixture ALP segments of both floating types are scanned, with exceptions for NaN, infinities, -0.0 and values that do not round-trip
- **THEN** every decoded bit pattern and null marker equals the native oracle's result

#### Scenario: Exceptions on several pages
- **WHEN** an ALP segment's exception records fill more than one page
- **THEN** records are read whole from each page, never across a page boundary, and every patched value equals native's

#### Scenario: Constant child
- **WHEN** an ALP segment's child segment is constant, because every encodable value is equal and the others are exceptions
- **THEN** the data pages are located from native's page count for that child, and every decoded value equals native's

### Requirement: ALP metadata is validated before reading pages
An ALP segment SHALL be rejected with a deterministic diagnostic before any page read when its exponent or factor is outside native's tables for its floating type, its exception count exceeds its capacity, its exception pages do not fit its page count, its child is neither constant nor integer bit-packed, or its column is not `FLOAT` or `DOUBLE`. Exception positions SHALL be strictly increasing and below the value count, or decoding SHALL fail.

#### Scenario: Corrupt ALP metadata
- **WHEN** derived negative fixtures set an exponent above native's maximum, an exception count above the capacity, a child codec of `ALP`, and an ALP segment in an `INT64` column
- **THEN** each scan fails with the deterministic diagnostic naming the field, and no page is read

#### Scenario: Corrupt exception records
- **WHEN** a derived negative fixture gives two exception records the same position, or a position beyond the value count
- **THEN** decoding fails deterministically instead of producing values

### Requirement: Floating codec fixture coverage
The node-scan fixtures SHALL contain `FLOAT` and `DOUBLE` segments written by native `v0.22.1` in every form native chooses for them, and the manifest SHALL record for each segment its codec and, for ALP, its exponent, factor, exception count, exception capacity and child codec, as read from the native metadata.

#### Scenario: Floating fixture coverage is verified
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if either floating type lacks an uncompressed segment, a constant segment, an ALP segment with a bit-packed child, an ALP segment with a constant child, an ALP segment without exceptions, an ALP segment whose exceptions span more than one page, or nulls in an ALP segment

### Requirement: INT128 bit-packing decodes as native
An `INT128` bit-packed segment, including one of an `INT128`-backed `DECIMAL`, SHALL decode as native `v0.22.1`'s 128-bit packer does: 32-value chunks read as little-endian 32-bit words, sign extension from the packed width when values may be negative, and the frame-of-reference offset added with 128-bit wrap-around. Width, sign flag and offset SHALL be derived from the 16-byte minimum and maximum as native does.

#### Scenario: Packed widths and offsets
- **WHEN** fixture `INT128` segments that native packed with widths below 64, between 64 and 127, with a frame of reference over positive values, over all-negative values (which native packs like mixed signs, without an offset), and with mixed signs are scanned
- **THEN** every decoded value equals the native oracle's result, including values whose high word is non-zero

#### Scenario: Partial last chunk
- **WHEN** an `INT128` bit-packed segment whose value count is not a multiple of 32 is scanned from an offset inside its last chunk
- **THEN** only the in-range values are decoded, and they equal native's

#### Scenario: Full width falls back to uncompressed
- **WHEN** a fixture `INT128` chunk holds `-2^127`, or values whose range needs 128 bits
- **THEN** native stored it uncompressed, and every decoded value equals native's

### Requirement: 16-byte constant segments
A constant segment of an `INT128` column, or of an `INT128`-backed `DECIMAL` column, SHALL take its value from all 16 bytes of the segment's minimum. A constant segment of a narrower `DECIMAL` SHALL take its value as its physical integer type does.

#### Scenario: Constant wide value
- **WHEN** a fixture segment holding one repeated `INT128` value whose high word is non-zero, and one holding a repeated `DECIMAL(38, 10)` value, is scanned
- **THEN** native stored each as a constant segment, and every decoded value equals the stored value

### Requirement: UINT128 segments are uncompressed
A `UINT128` column SHALL decode from uncompressed segments only, as native `v0.22.1` writes them. A `UINT128` segment declaring any other codec SHALL be rejected before any page read, and its column statistics, which native fills with placeholders, SHALL never be used to prune or decode values.

#### Scenario: Uncompressed UINT128
- **WHEN** a fixture `UINT128` column holding 0, `2^64`, `2^128 − 1`, a repeated value and nulls is scanned
- **THEN** every segment is uncompressed, and every decoded value and null marker equals the native oracle's result

#### Scenario: Other codec rejected
- **WHEN** a derived negative fixture declares integer bit-packing or constant compression for a `UINT128` segment
- **THEN** opening the scan fails with the deterministic unsupported-codec diagnostic naming the codec and the column, and no page is read

### Requirement: Exact numeric fixture coverage
The node-scan fixtures SHALL contain `INT128`, `UINT128` and `DECIMAL` segments written by native `v0.22.1` in every form native chooses for them, and the manifest SHALL record for each segment its codec and, for bit-packing, its width, sign flag and offset, as derived from the native metadata.

#### Scenario: Exact numeric fixture coverage is verified
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if `INT128` lacks an uncompressed segment, a constant segment, a bit-packed segment with a width above 64, a bit-packed segment with a frame of reference, or nulls in a bit-packed segment; if `UINT128` lacks an uncompressed segment with nulls; or if any of the four decimal physical widths lacks a bit-packed segment with negative values and a constant segment

### Requirement: Timestamp columns use the INT64 codecs
A column of any timestamp type SHALL decode with exactly the codecs, validation and zone-map statistics of an `INT64` column, because native `v0.22.1` chooses the codec by physical type. A timestamp chunked group SHALL be skipped by a pushed predicate against its raw `INT64` minimum and maximum, compared with a constant of the same timestamp type.

#### Scenario: Same segments as INT64
- **WHEN** a fixture timestamp column is opened
- **THEN** each segment's codec, bit width and frame of reference equal those the manifest records from native's metadata, and the decoded values equal those of the same segment read as `INT64`

#### Scenario: Timestamp window skip
- **WHEN** a scan with the pushed predicate `ts >= timestamp('2030-01-01')` reads a fixture column whose chunked groups all end before 2030
- **THEN** no page of that column is read, and the scan produces no row

### Requirement: Timestamp fixture coverage
The node-scan fixtures SHALL contain columns of all five timestamp types written by native `v0.22.1`, and the manifest SHALL record for each segment its codec and, for bit-packing, its width and offset, and for each value its raw `INT64` value and native's value text.

#### Scenario: Timestamp fixture coverage is verified
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if any timestamp type lacks a bit-packed segment with a frame of reference, a constant segment, nulls in a bit-packed segment, or a value before the epoch; if `TIMESTAMP` lacks an uncompressed segment; or if no chunked group can be skipped by a timestamp window

### Requirement: Block bit-unpacking
Integer bit-packed segments SHALL decode full 32-value chunks with per-width unpack routines generated at build time from one definition, and SHALL use the per-value path only at page edges. Decoded values SHALL equal the per-value decoder and the native oracle for every bit width, frame-of-reference offset, sign, and edge position. Every generated routine SHALL compile at every JIT tier: a routine unpacks its chunk in parts of at most 8 values per generated method, or as one bulk copy where the raw values are the chunk's bytes, and a test SHALL fail when any routine's compilation fails at the C1 profiling tier.

#### Scenario: Every width agrees
- **WHEN** random chunks of every bit width from 1 to 64, with and without frame-of-reference offsets and negative values, are decoded through the block and the per-value paths
- **THEN** both produce identical values, including partial chunks at page starts and ends

#### Scenario: Fixtures still match
- **WHEN** the native node-scan and CSR fixtures are scanned
- **THEN** every decoded value equals the native oracle's

#### Scenario: Every routine compiles at the profiling tier
- **WHEN** a fresh JVM whose top JIT tier is C1's profiling tier calls every unpack routine often enough to compile it
- **THEN** no compilation of an unpack routine fails

### Requirement: Scan predicates with late materialization
A sequential node scan SHALL evaluate its scan predicates inside the scan: per batch it SHALL decode only the columns the predicates read, evaluate the predicates in increasing cost class (fixed-width comparisons and null tests before string predicates) and, within a class, in ascending estimated pass fraction (requirement "Scan predicate pass estimates"), ties in application order, except that a scan predicate that may raise SHALL be evaluated after every scan predicate that precedes it in application order (requirement "Scan predicates keep conjuncts that may raise behind their guards"), and decode the other projected columns only at the surviving rows. A batch with no surviving row SHALL read no page of the other columns. The emitted chunk SHALL hold exactly the rows a scan without scan predicates followed by the same filters would keep, densely in ascending offset order, and the rows dropped SHALL be counted.

#### Scenario: Selective string predicate
- **WHEN** a scan of `Comment` carries the scan predicates `c.length > 1000` and `c.content CONTAINS 'World War II'`
- **THEN** the length test runs first, `content` is decoded only for rows whose length passes, and the result equals the result without scan predicates

#### Scenario: No row survives
- **WHEN** no row of a batch passes the scan predicates
- **THEN** no other projected column of that batch is decoded and no batch is emitted for it

#### Scenario: Selective predicate runs first
- **WHEN** a node scan carries two fixed-width scan predicates and the statistics estimate that the later-applied one keeps fewer rows
- **THEN** the scan evaluates the later-applied one first, `EXPLAIN` lists the scan predicates in that order, and the result equals the result in application order

### Requirement: Scan predicates that keep most rows are sampled
A node scan SHALL handle its scan predicates in one of two ways. Either the filters above it stay in the plan and apply every conjunct again, and the scan follows a documented sampling policy; or the scan owns its error-free predicates the way an extend does (requirement "Extend owns its error-free predicates"): the filters that applied those conjuncts are not mapped, `EXPLAIN` lists them on the scan, and the scan applies them to every batch. The default sampling policy SHALL be: a worker's node scan stops applying its scan predicates once the rows its sampled batches kept exceed half of their input, decodes the whole projection for the other batches, and still samples every sixteenth batch. These thresholds are policy defaults, not fixed constants; a change MAY replace them when its design records the measurement behind the new values. Predicates that a scan or an extend owns SHALL be applied to every batch, because no filter applies them again.

#### Scenario: Unselective predicate
- **WHEN** a node scan predicate that the filters above apply again keeps nine of every ten rows, under the default sampling policy
- **THEN** after the first batch the scan applies it to one batch in sixteen, and the query's result is unchanged

#### Scenario: Unselective owned predicate
- **WHEN** an extend's owned predicate keeps nine of every ten relationships
- **THEN** the extend applies it to every batch, and the query's result equals the unfused plan's

#### Scenario: Owned node scan predicate
- **WHEN** a node scan owns an error-free predicate that keeps nine of every ten rows
- **THEN** no filter above the scan applies that conjunct, the scan applies it to every batch, `EXPLAIN` lists it on the scan, and the query's result equals the unfused plan's

### Requirement: Relationship scan predicates
An extend's rel scan SHALL evaluate scan predicates over its projected relationship properties the same way: the predicate columns decode first, failing rows are dropped with their neighbor IDs, a bound parent left without rows is not served, the other columns decode only at the survivors, and no empty batch is published while parents remain.

#### Scenario: Parent whose relationships all fail
- **WHEN** every relationship of one bound node fails the scan predicates and other bound nodes have passing relationships
- **THEN** the batch's packed slices do not list that node, and the emitted rows equal an unfiltered extend followed by the same filter

### Requirement: One-row node lookup
A node table scan SHALL read the single row at a node offset, as native `v0.22.1` `NodeTable::lookup` does: it decodes the row's projected columns at that one position, and no other row of the offset's window. It SHALL apply committed visibility, return no row for a row that is not visible, ignore the scan's semi mask and row filter, and leave the opened range unchanged. An offset outside the table and a closed scan SHALL be rejected before any page access. The primary-key lookup operator SHALL read each resolved key's properties through it, so its per-key cost does not grow with the window.

#### Scenario: Lookup equals the scanned row
- **WHEN** a scan looks up offsets in descending order across windows and node groups of a table with deleted rows
- **THEN** each visible offset yields exactly the sequential scan's row of that offset, each deleted offset yields no row, and an opened range still emits its rows afterwards

#### Scenario: Tag names of a person's interests
- **WHEN** a query extends from persons over `hasInterest` and returns `t.name`, which native plans as `QUERY_PRIMARY_KEY_LOOKUP` on `Tag` keyed by `t._ID`
- **THEN** the plan keeps that lookup, and every key decodes only its own row of `t.name`

#### Scenario: In-memory lookup conformance
- **WHEN** the native-backed and the in-memory source of one fixture table look up the same offsets
- **THEN** both return the same visibility and the same rows

### Requirement: Column segments shared across scans
A node scan SHALL take the decoded segments of each flat column chunk from a structure built once per chunk per open database and shared by every scan. The segments are their boundaries, codecs, and validation. A segment SHALL hold no scan state: the scan passes its page pins and metrics to each decode. Opening a chunked group over shared segments SHALL allocate only the column reader, not a segment, codec, or list per segment.

#### Scenario: Second open of a column
- **WHEN** a column chunk is opened a second time by a scan of the same database
- **THEN** it returns the same segment objects as the first open, and the open allocates no more than one column reader's heap

#### Scenario: Same rows
- **WHEN** a table of several node groups is scanned twice over shared segments
- **THEN** both scans decode the same rows

### Requirement: Measured string decode strategy
The string decode strategy of node and relationship scans SHALL be the offsets-and-data layout, chosen by the recorded measurement of change 133 against the dictionary, view and bulk-copy alternatives. Every result batch SHALL own its string bytes and stay independent of mapped pages.

#### Scenario: Batch outlives the pages
- **WHEN** a string column is scanned into a batch and the pages it was decoded from are evicted
- **THEN** every value of the batch still reads its original bytes after other pages have been loaded into the freed frames

#### Scenario: Exported batch outlives the pages
- **WHEN** a string column is exported to the client as Arrow arrays that the client has not imported yet, and the pages the arrays were decoded from are evicted and their frames refilled with other pages
- **THEN** importing the arrays reads every original value from the Arrow buffers

### Requirement: Scan predicate pass estimates
The pass fraction that orders a scan's predicates SHALL come from one documented estimate that is deterministic for a plan and its statistics. The default estimate SHALL be native's selectivity for the conjunct (`1/NDV` or `0.01` for equalities, the fraction of the column's `[min, max]` for an ordered comparison with a folded literal, `0.1` otherwise), evaluated with the node table's statistics for node properties and, for relationship properties, with the union of the relationship table's column chunk statistics over its stored directions (integer, `DATE` and timestamp columns). A change MAY replace the estimate when its design records why; the estimate MAY then differ from native's logical selectivity. Without statistics for a column, its conjuncts SHALL keep the estimate's fixed selectivity. The stage order SHALL never change a query's results, and SHALL change its errors only as requirement "Scan predicates keep conjuncts that may raise behind their guards" permits.

#### Scenario: Time window before amount threshold
- **WHEN** temporal `a01_window_sum_1pct` is mapped, whose extend owns `t.ts >= timestamp('2024-10-01 00:00:00')`, `t.ts < timestamp('2024-10-03 00:00:00')` and `t.amount * 1.08 > 10000`
- **THEN** the extend's `predicates=[...]` lists the two `t.ts` comparisons first and adjacent, `amount` is decoded only at relationships inside the window, and the result equals the result in application order

#### Scenario: Parameter bound
- **WHEN** an owned predicate compares a relationship property with a parameter
- **THEN** it is estimated at the fixed selectivity and keeps its application order among ties

### Requirement: One range per column
Ordered comparisons of one column with folded literals SHALL be estimated together, as the fraction of the column's `[min, max]` inside the intersection of their intervals, and SHALL run as adjacent stages in application order, so the column is decoded once.

#### Scenario: Two-sided window
- **WHEN** a scan carries `x >= 10` and `x < 20` over a column with range `[0, 100]`, and another fixed-width predicate estimated at `0.1`
- **THEN** the two comparisons are estimated together at `0.1`, run as adjacent stages, and `x` is decoded once per batch

### Requirement: Relationship property statistics stay physical
Relationship column statistics SHALL feed the order of scan predicate stages. They MAY also feed logical cardinality estimates, join order and filter order, which native `v0.22.1` computes without relationship property statistics; a change that uses them there SHALL record that use in its design. A plan that differs from native's because of relationship column statistics SHALL be shown by `EXPLAIN` with the estimates that chose it, and SHALL return the same results as the plan computed without them. Until such a change, logical estimates, join order and filter order SHALL be computed without relationship column statistics.

#### Scenario: Logical plan unchanged
- **WHEN** a query with filters over relationship properties is optimized with relationship column statistics present, and no change has recorded their use in logical planning
- **THEN** its logical estimates and its filter order equal those computed without them

#### Scenario: Plan changed by relationship statistics
- **WHEN** a recorded use of relationship column statistics gives a query a join order or filter order that differs from native's
- **THEN** `EXPLAIN` shows that order with the estimates that chose it, and the query returns the same rows as the plan computed without the statistics

### Requirement: Scan predicates keep conjuncts that may raise behind their guards
Only conjuncts that read the scan's own output SHALL become scan predicates, taken from the filters directly above the scan. A node scan or an extend MAY take conjuncts that may raise an error, under the optimizer requirement "Only error-free conjuncts move": a conjunct that may raise SHALL become a scan predicate only together with every conjunct of the chain that precedes it in application order, and SHALL be evaluated after them. Taking only error-free conjuncts conforms to this requirement.

Inside a scan, the scan predicates SHALL be evaluated as successive stages with short-circuit semantics: a later stage sees only the rows that the earlier stages kept. For one plan and one input, every backend (the row reference evaluator, the interpreted kernels and the fused stages) SHALL fail on the same queries with the same error; the row reference evaluator defines which node and row are reported. Scan predicates SHALL NOT make a conjunct that may raise fail at a row where the filters alone, applied in application order, would not evaluate it.

A filter whose conjuncts a node scan only samples SHALL remain in the plan and apply its conjunct; a filter whose conjuncts a node scan or an extend owns SHALL be removed; every other filter SHALL remain. `EXPLAIN` SHALL list the scan predicates on the scan in evaluation order.

#### Scenario: A guard and the conjunct it guards are both owned
- **WHEN** one `WHERE` over a scanned table holds `a.y > 0` and then `a.x / a.y > 1`, and the scan owns both
- **THEN** the division raises only at rows where `a.y > 0` holds, so a row with `a.y = 0` raises no error, and the rows returned equal those of the filters alone

#### Scenario: A conjunct that may raise is not taken without its guard
- **WHEN** a conjunct that may raise follows, in application order, a conjunct that the scan cannot take
- **THEN** the conjunct that may raise is not a scan predicate, its filter stays above the scan, and the query fails or succeeds exactly as with the filters alone

#### Scenario: A conjunct that may raise stays behind an earlier operator
- **WHEN** `MATCH (a:F) WHERE a.y > 0 WITH a WHERE a.x / a.y > 1 RETURN a.x` is planned, with `a.y > 0` applied in a filter below the `WITH` projection
- **THEN** no scan predicate evaluates `a.x / a.y > 1` at a row that fails `a.y > 0`, and the query returns its rows without an error

#### Scenario: Backends report the same error
- **WHEN** a scan owns a conjunct that may raise and that conjunct fails at several rows of a batch it is evaluated on
- **THEN** the row reference evaluator, the interpreted kernels and the fused stages report the same error, at the node and row that the row reference evaluator reports, with native's message text

### Requirement: Extend owns its predicates behind their guards
An extend SHALL own every conjunct of the filters directly above it that reads at least one of its relationship properties and otherwise only literals, parameters and bound-side values, `CASE` expressions over them included, except one over a slot or value of a nested or ID layout, which stays in its filter. A bound-side value is a property in scope of the extend in a group other than its own that is flat or single-state there: one value per served parent, such as a property of the bound node or of an earlier relationship or node flattened on the bound side. A conjunct that reads a property of an unflat group other than the extend's own, such as a sibling extend's relationships, stays in its filter. The extend evaluates its owned predicates on every batch, their filters are not mapped, and `EXPLAIN` lists them on the extend as `predicates=[...]`.

#### Scenario: Filter over an extend disappears
- **WHEN** `MATCH (a:F)-[e:E]->(b:G) WHERE e.weight < 100 RETURN count(*)` is mapped
- **THEN** the physical plan has no filter between the extend and the aggregate, the extend lists `predicates=[...]` with the comparison, and the count equals the count with the filter applied above the extend

#### Scenario: A CASE score is owned
- **WHEN** temporal `a08_window_case_score_filter` is mapped
- **THEN** the extend owns the two timestamp comparisons and the `CASE ... END >= 2` conjunct, and the result equals native's

#### Scenario: A relation predicate over the bound node is owned
- **WHEN** temporal `a05_velocity_7d` (`t.ts - a.createdAt < INTERVAL('7 days')`) is mapped
- **THEN** no filter stays above the extend, the extend lists the comparison in `predicates=[...]`, and the counts equal those of the filter applied above the extend

#### Scenario: A flat earlier relationship is a bound-side value
- **WHEN** a chain `(a)-[t1]->(b)-[t2]->(c)` is planned with `t1`'s group flattened before `t2` extends from `b`, under `t2.w > t1.w`
- **THEN** the extend of `t2` owns the conjunct, and the rows equal the unfused plan's

#### Scenario: A sibling extend's list is not a bound-side value
- **WHEN** temporal `b01_relay_pair` is mapped, whose plan extends `t1` and `t2` from the same bound node
- **THEN** the conjuncts that relate `t1` and `t2` stay in filters, and the result is unchanged

### Requirement: Extend predicates that may raise stay behind their guards
A conjunct that may raise SHALL be owned by an extend only when every conjunct of its filter chain that precedes it in application order is owned, and SHALL be evaluated after them, on the rows they kept (requirement "Scan predicates keep conjuncts that may raise behind their guards"). Results, row counts after the extend and errors SHALL equal the unfused plan's, except that the reported row is a position of the extend's decoded window.

#### Scenario: A guard and the division it guards are both owned
- **WHEN** `MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE s.classYear > 2000 AND s.classYear / 0 > 1 RETURN a.ID` is mapped
- **THEN** no filter stays, the extend lists `predicates=[GREATER_THAN(s.classYear,2000), GREATER_THAN(/(s.classYear,0),1)]` in that order, and the division is evaluated only at relationships whose `classYear` exceeds 2000

#### Scenario: A false or null guard keeps a failing conjunct from raising
- **WHEN** an extend owns `e.x > 0.0` and then `1000 / e.w > 1`, and every relationship with `e.w = 0` has `e.x` null or negative
- **THEN** the query returns the rows of the filters alone and raises no error

#### Scenario: A failure at a kept row raises the unfused error
- **WHEN** an extend owns `e.x IS NULL` and then `e.w * 1000000000000000 > 5`, and a relationship with a null `e.x` has `e.w = 10000000`
- **THEN** the query fails with the overflow message the unfused filters raise, and no batch of the extend is published

#### Scenario: A guard the extend cannot take keeps the conjunct that may raise in its filter
- **WHEN** the chain above an extend applies `CASE WHEN id(e) <> id(a) THEN e.w ELSE 0 END > 0`, which reads values of an ID layout that the extend cannot own, before `1000 / e.w > 1` and then the error-free `e.x > 10.0`
- **THEN** both that conjunct and the division stay in their filters, the extend owns `e.x > 10.0`, and the rows equal the filters' alone

#### Scenario: A bound-side guard is owned with the division it guards
- **WHEN** the chain above an extend applies `e.w > a.id`, which reads the bound node, before `1000 / e.w > 1`
- **THEN** the extend owns both in that order, the division is evaluated only at relationships whose `w` exceeds their bound node's `id`, so no relationship with `w = 0` raises, and the rows equal the filters' alone

### Requirement: Generated evaluation of owned extend predicates
In the eager, tiered and adaptive code generation modes, each owned predicate stage of an extend SHALL be lowered by the kernel emitter to one fused stage and bound once per worker; interpreted mode SHALL evaluate the build-time kernels. A stage that reads bound-side values SHALL take them as flat inputs and be evaluated over the rows of one served parent at a time, with that parent's values, in both modes, without copying a bound-side value per row. A stage the emitter cannot generate SHALL fall back to its interpreted evaluator with its reason in the code generation report. Both paths SHALL keep the same rows, validity, counters and errors, and the extend SHALL stay a visible operator.

#### Scenario: Generated and interpreted extend predicates agree
- **WHEN** an extend owns error-free and raising predicate stages over a graph with hubs at and around the batch capacity, null properties and failing rows behind false and null guards
- **THEN** the interpreted, eager and adaptive modes return the same rows and, where a kept row fails, the same error at the same node and row

#### Scenario: Bound-side stages agree across modes
- **WHEN** an extend owns stages that read bound-node properties, with null bound values, bound nodes without relationships, hubs above the batch capacity whose relationships span windows, and windows shared by many low-degree parents, in both directions
- **THEN** the interpreted, eager and adaptive modes return the rows of the unfused plan and, where a kept row fails, the same error at the same node and row

#### Scenario: Eager mode binds one kernel per owned stage
- **WHEN** a query whose extend owns two predicate stages is prepared in eager mode
- **THEN** the code generation report lists both stages under the extend as generated, and interpreted mode binds none

#### Scenario: No allocation per window
- **WHEN** a warm eager or interpreted execution evaluates owned predicates, bound-side stages included
- **THEN** its worker allocates at most the batch shell budget per operator per served bound node and no native buffer per batch

### Requirement: Interval columns are uncompressed
A value-bearing `INTERVAL` segment SHALL decode only with the `UNCOMPRESSED` codec and a 16-byte width. A `CONSTANT` segment with zero values and zero pages, which native `v0.22.1` writes for an empty nested child chunk, SHALL be accepted and expose no values. Any other codec or width, a `CONSTANT` segment with values, or a page range outside the column SHALL fail deterministically before values are exposed.

#### Scenario: Fixture confirms the codec
- **WHEN** the manifest of the interval fixture is read
- **THEN** every value-bearing `INTERVAL` segment records `UNCOMPRESSED` with a width of 16 bytes

#### Scenario: Empty nested child chunk
- **WHEN** a native fixture has a chunk whose `INTERVAL[]`, `INTERVAL[n]` and `MAP(STRING, INTERVAL)` values are all null or empty, so their INTERVAL child is `CONSTANT` with zero values and zero pages
- **THEN** the scan succeeds and returns those nulls and empty values

#### Scenario: A constant segment with values is refused
- **WHEN** a mutated copy of the fixture declares `CONSTANT` for an `INTERVAL` segment that holds values
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic, and no value is exposed

#### Scenario: Another codec is refused
- **WHEN** a mutated copy of the fixture declares a bit-packing codec for an `INTERVAL` segment
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic, and no value is exposed

### Requirement: Interval statistics are never read
A scan SHALL NOT use the stored minimum or maximum of an `INTERVAL` column chunk, because native `v0.22.1` stores placeholder statistics for it. No `INTERVAL` predicate SHALL skip a chunk or a row group.

#### Scenario: No zone-map skip
- **WHEN** a filter on an `INTERVAL` property is run over chunks whose stored statistics are the placeholders 0 and `UINT64_MAX`
- **THEN** no chunk is skipped by that filter, the rows equal those of an unfiltered scan with the filter applied above it, and the scan counters record no zone-map skip

### Requirement: BLOB, UUID and JSON columns decode
`BLOB` and `JSON` columns SHALL decode through the string chunk path and `UUID` columns through the 16-byte integer path, top level, nested in lists and structs, and as relationship properties, keeping each stored value's bytes.

#### Scenario: Native fixture values
- **WHEN** every query of `special-types-db`'s `api-captures.json` runs
- **THEN** each cell renders as the text native's `lbug_value_to_string` printed, including ordering by `UUID` and `BLOB`, casts to `STRING`, `octet_length`, and grouping by `JSON`
