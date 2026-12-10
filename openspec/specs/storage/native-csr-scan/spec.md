# native-csr-scan Specification

## Purpose

Defines read-only directional CSR relationship access for clean Ladybug v0.22.1 storage-version-49
databases: validated CSR headers, packed one-hop expansion from bound internal IDs, projected
neighbor/relationship columns, committed visibility, neighbor masks, exact degree helpers, and the
fixture corpus that proves native-equivalent packed results — without writes, recovery, recursive
traversal, or query execution.

## Requirements

### Requirement: Pinned CSR read scope
The system SHALL read relationship and CSR data only from validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.22.1 storage-version-49 database files with no pending WAL or shadow artifacts, treating the file as read-only bytes. Pending artifacts MUST be refused at database open and at read-snapshot acquisition, before any CSR read of that snapshot; CSR reads MUST NOT mutate, truncate, repair, or rewrite the file.

#### Scenario: Fixture relationship expansion
- **WHEN** an expansion opens a validated fixture database's relationship table
- **THEN** it produces packed neighbor rows with the F0/F1 validation prerequisites passed

#### Scenario: Pending artifacts block CSR reads
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database at open or at read-snapshot acquisition
- **THEN** the open or snapshot acquisition refuses without mutation, consistent with the W0 open-refusal contract, and no CSR read of that snapshot starts

#### Scenario: Degree, count, and scan perform no per-call artifact checks
- **WHEN** expansions, degree helpers, and count helpers run inside an acquired read snapshot
- **THEN** none of them performs a file-system existence check for pending artifacts

#### Scenario: CSR reads leave the file unchanged
- **WHEN** any expansion, degree query, or failing CSR read completes over a fixture database
- **THEN** the database file hash equals its manifest value

### Requirement: Relationship group and direction resolution
The system SHALL resolve each relationship group's inner relationship tables through the catalog and metadata, map `FWD` to bound source / neighbor destination and `BWD` to bound destination / neighbor source, and materialize only the directions the catalog declares stored. Self-relationships MUST keep both stored directions distinct, and every resolved node table ID MUST exist in the same catalog and metadata snapshot.

#### Scenario: Both directions expand correctly
- **WHEN** a relationship table stores both directions
- **THEN** `FWD` expansion returns destination neighbors and `BWD` expansion returns source neighbors for the same relationship rows

#### Scenario: One-direction storage is honored
- **WHEN** a relationship table declares only `FWD` or only `BWD`
- **THEN** only that persisted direction is materialized and its metadata decodes without reading a second direction record

#### Scenario: Self-relationship directions stay distinct
- **WHEN** a relationship table connects a node table to itself
- **THEN** `FWD` and `BWD` read their own CSR collections and neighbor IDs carry the correct endpoint table ID

#### Scenario: Unknown endpoint table is rejected
- **WHEN** an inner relationship table references a node table absent from the decoded catalog or metadata
- **THEN** opening the relationship group fails deterministically with the offending table and source location

### Requirement: Absent direction and unsupported relationship storage
When a caller requests a direction the catalog does not declare stored, the system MUST fail with the stable unsupported-feature diagnostic and MUST NOT scan an opposite direction as a fabricated reverse relation. Foreign/scan-function relationship tables and non-native storage formats MUST fail before any page read.

#### Scenario: Missing stored direction fails explicitly
- **WHEN** a `FWD`-only relationship table is asked to expand in `BWD`
- **THEN** the request fails with the stable unsupported-feature diagnostic and reads no relationship page

#### Scenario: Foreign relationship storage is a placeholder
- **WHEN** a relationship group declares a scan function, Arrow/icebug-disk storage, or another non-native format
- **THEN** opening it fails with the stable unsupported-feature diagnostic before allocating rows or reading pages

### Requirement: CSR header validation
The system SHALL validate each checkpointed CSR node group's header before decoding rows: the offset and length chunks are present in native order and contain at most 131,072 `UINT64` entries each, their counts agree, the offset values used to bracket a list are non-decreasing and each used list's start plus length is bounds-checked against its end offset and the group's data row count.

#### Scenario: Valid multi-group headers are accepted
- **WHEN** a fixture relationship table has multiple CSR node groups with empty, mixed, and high-degree lists
- **THEN** each addressed group's headers validate before any relationship row is published

#### Scenario: Corrupt used header range is rejected
- **WHEN** a derived fixture makes a used offset non-monotonic or larger than the group's data rows
- **THEN** the read fails with a deterministic diagnostic naming the group, node offset, and source location before decoding values

### Requirement: CSR data-column geometry validation
The system SHALL validate each checkpointed CSR node group's data columns before decoding rows: the chunked group starts at group-relative row zero, its final region end matches the data row count, the columns cover that row count, the column count matches the catalog's relationship columns, and every segment page range lies inside file geometry.

#### Scenario: Valid data columns are accepted
- **WHEN** a fixture relationship group carries the catalog's neighbor, `_ID`, and property columns
- **THEN** every column's segments cover the group's data rows before values are decoded

#### Scenario: Corrupt page range is rejected
- **WHEN** a derived fixture moves a CSR data segment page range outside the file
- **THEN** opening the relationship table fails deterministically before any page read

#### Scenario: Column-count mismatch is rejected
- **WHEN** a fixture relationship group's data columns do not match the catalog's relationship column count
- **THEN** opening the relationship table fails deterministically before any page read

### Requirement: CSR gaps, empty groups, and statistics
Packed-CSR gaps and missing checkpointed data MUST be accepted as empty adjacency space and MUST NOT surface as relationship rows. Empty groups and zero-row relationship tables MUST yield zero children and zero degree. Declared relationship statistics MUST NOT override checkpointed header/data geometry, because statistics can lag checkpointed deletions.

#### Scenario: Empty group and empty table are accepted
- **WHEN** a CSR node group has no checkpointed data or a relationship table has zero checkpointed rows
- **THEN** expansion and degree reads return zero children/degree without inventing rows

#### Scenario: Density gaps are invisible
- **WHEN** a CSR leaf region has packed-density gap rows after its last list
- **THEN** expansion returns only rows inside declared list lengths and never reads a gap as a relationship

#### Scenario: Declared statistics do not override header geometry
- **WHEN** a relationship direction's table statistics disagree with the checkpointed header lengths after deletions
- **THEN** the header and data geometry govern the read, and no row is invented or dropped to match the statistic

### Requirement: Packed one-hop expansion
The system SHALL expand one selected bound internal-ID batch by direct CSR node-group arithmetic and contiguous adjacency ranges, visiting served parents in ascending node-offset order within each node group and preserving duplicate parents. An expansion batch MUST contain at most the execution vector capacity (2,048 by default) of children; when a list exceeds the remaining batch capacity, the cursor MUST resume at the next unserved relationship row on the following call.

#### Scenario: High-degree list spans batches
- **WHEN** a bound parent has a list longer than one output batch
- **THEN** consecutive batches return every child exactly once in adjacency order and the parent resumes before the next parent is served

#### Scenario: Multiple parents pack into one batch
- **WHEN** several bound parents have short lists that fit in one output batch
- **THEN** their children are packed into that batch with one ordered slice per served parent

#### Scenario: Zero-length parents are omitted
- **WHEN** a bound parent has no incident relationship in the requested direction
- **THEN** it appears in no parent slice and contributes zero children

#### Scenario: Duplicate bound nodes are preserved
- **WHEN** the same bound node ID appears at more than one selected position
- **THEN** its adjacency list is served once for each occurrence

### Requirement: Parent positions and packed output
The system SHALL publish each expansion batch's ordered parent positions over the caller's bound node domain together with monotonic prefix offsets that start at zero and end at the batch's child count. It MUST accept `ALL`, ordered `INDEXED`, and flat single-value bound selections, MUST preserve the parent domain rather than flattening parent values into child rows, and MUST make stale or inconsistent packed slices unobservable in a later batch.

#### Scenario: Filtered bound selection
- **WHEN** the bound vector carries an ordered filtered selection
- **THEN** the published parent positions refer to that bound domain and the children remain correctly associated with their parents

#### Scenario: Flat single parent
- **WHEN** the bound vector is flat with one selected position
- **THEN** the batch publishes one parent slice and its children

#### Scenario: Flattened equivalence
- **WHEN** a packed batch is explicitly flattened using its parent selection and prefix offsets
- **THEN** the flattened rows equal a row-by-row reference expansion of the same bound parents

### Requirement: Neighbor semi-mask intersection
The system SHALL accept an enabled semi mask over the neighbor node's offsets, short-circuit an enabled mask with no masked offset before any column decode, and intersect the mask after decoding neighbor IDs but before decoding projected relationship properties. Only children whose neighbor offset is masked MUST be emitted.

#### Scenario: Mask restricts packed children
- **WHEN** a neighbor mask selects a subset of neighbor offsets
- **THEN** only children with masked neighbors are emitted and their parent prefix offsets still describe the emitted slices

#### Scenario: Empty mask avoids property decode
- **WHEN** an enabled neighbor mask has no masked offset
- **THEN** no neighbor or property page is decoded and the skip is counted

### Requirement: Relationship internal-ID columns
The system SHALL expose the implicit neighbor-ID column and the relationship `_ID` property by column ID and reconstruct each as an internal ID from its native eight-byte on-disk offset plus the neighbor table ID or relationship table ID respectively. Every expansion projection MUST include the neighbor-ID column. Decoded offsets and table IDs MUST be validated against the catalog and metadata bounds before publication.

#### Scenario: Neighbor and relationship IDs are reconstructed
- **WHEN** a scan projects the neighbor-ID column and the relationship `_ID` property
- **THEN** every emitted value carries the expected `(tableId, offset)` pair and offset bounds are validated

#### Scenario: Projection without neighbor ID is rejected
- **WHEN** an expansion projection omits the neighbor-ID column
- **THEN** the scan is rejected before any page read instead of publishing unidentifiable children

#### Scenario: Out-of-range neighbor ID is rejected
- **WHEN** a relationship row's neighbor offset leaves the decoded neighbor table's row range
- **THEN** the read fails deterministically before publishing that batch

### Requirement: Projected relationship properties
The system SHALL decode only projected relationship property columns for surviving children, MUST preserve property nulls, and MUST NOT open or decode unprojected columns. Rows between survivors that a dense row span covers MAY be decoded with them ("Dense row spans decode once") and are counted as decoded values. A projected logical/physical pairing without a decodable value body MUST fail before page reads.

#### Scenario: Property projection skips unprojected columns
- **WHEN** a scan projects one relationship property of a multi-property table
- **THEN** the counters show zero pages and zero values read for unprojected columns

#### Scenario: Null relationship property is preserved
- **WHEN** a projected fixed-width or string relationship property is null for a relationship
- **THEN** the output vector marks that child null without reading bytes for a null string

#### Scenario: Unsupported property body is rejected
- **WHEN** a projected relationship property uses a type whose value body this stage does not decode, such as `POINTER`
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages

### Requirement: Committed visibility for relationship rows
The system SHALL apply checkpointed committed visibility to relationship data rows before publishing children, so rows hidden by per-vector deletion records never surface. Checkpointed relationship deletions that were compacted into CSR header lengths and gaps MUST also be honored. Transaction-local relationship rows, update overlays, and visibility requiring WAL replay MUST remain deterministic placeholders.

#### Scenario: Deleted relationships never surface
- **WHEN** a fixture relationship table has checkpointed deletions
- **THEN** expansions and degrees omit exactly the deleted relationships and match native output

#### Scenario: Version records hide a row
- **WHEN** synthesized relationship version records mark a row deleted inside a valid CSR list
- **THEN** the scan skips it and the cursor does not stall

#### Scenario: Transaction-local relationship state is a placeholder
- **WHEN** a caller asks for uncommitted relationship rows or update overlays
- **THEN** the call fails with the stable unsupported-feature diagnostic before any read

### Requirement: Degree and count helpers
The system SHALL return the exact visible degree of a node in a stored direction and sum exact degrees over a contiguous bound-node range. A helper MAY read a CSR length directly only when the group's committed visibility tracks no hidden row and no neighbor mask restricts the result; otherwise it MUST derive the count from visibility and any applied mask. A helper MUST NOT claim a predicate-filtered count unless the predicate is proven to preserve every visible row. When header lengths suffice, degrees and range counts MUST be served from batch-decoded headers without reading relationship data pages.

#### Scenario: Degree is exact after deletes
- **WHEN** a deleted relationship was checkpointed out of a list
- **THEN** the node's degree equals the remaining native degree

#### Scenario: Degree with hidden rows
- **WHEN** synthesized version records hide a row inside a list
- **THEN** the degree counts only visible rows even though the stored header length is larger

#### Scenario: Masked degree is exact
- **WHEN** a degree helper runs with an enabled neighbor mask
- **THEN** it counts only masked visible neighbors

#### Scenario: Range count matches expanded rows
- **WHEN** a count helper is compared with the number of children produced by expanding the same node range
- **THEN** both values agree for that direction and mask state

#### Scenario: Unmasked count reads only header pages
- **WHEN** a range count runs over a group whose visibility tracks no hidden row and no mask is enabled
- **THEN** the counters show header pages read and no neighbor or property data page read

### Requirement: Decode accounting
The system SHALL account for every CSR read: pages read and skipped with a reason, bytes read/decompressed/copied with copy reasons, values decoded, rows dropped by committed visibility and neighbor masks, parents served, children emitted, and batches emitted. Repeated identical reads MUST report identical counters.

#### Scenario: Counters are stable
- **WHEN** the same expansion and degree read run twice over one fixture
- **THEN** both runs report identical counter snapshots

#### Scenario: Mask drops are attributed
- **WHEN** a neighbor mask removes children from a batch
- **THEN** the dropped-row count is recorded separately from visibility and predicate drops

### Requirement: Validation before publication and failure cleanup
The system SHALL validate every derived header range, offset, cursor, identifier, and output count before publishing a batch. A failure MUST produce a deterministic diagnostic with the relationship group/direction, node group, and source location; MUST publish no partial batch; and MUST leave no outstanding page lease. Cancellation or scope closure during a read MUST produce a deterministic failure rather than a hang or a partial result.

#### Scenario: Corrupt relationship row fails cleanly
- **WHEN** decoded identifiers or cursor arithmetic violate their validated bounds mid-scan
- **THEN** the read fails with a deterministic diagnostic and the caller receives no partial children

#### Scenario: Failing reads release leases
- **WHEN** any expansion or degree read fails
- **THEN** scope leak checks report no outstanding page leases and the scan state can be closed exactly once

#### Scenario: Cancellation is diagnosed
- **WHEN** the execution scope closes or an injected failure interrupts a CSR read
- **THEN** the read terminates deterministically without publishing a partial relation expansion

### Requirement: Inspection reporting and native comparison
The system SHALL extend deterministic inspection reports with a CSR section listing delivered scope, relationship groups and inner tables, stored directions, node-group and header geometry, per-column codec sets, and support status without reading data pages. It SHALL validate CSR expansions and degrees differentially against captured native oracle results for persisted directions, self edges, high-degree lists, and checkpointed deletes.

#### Scenario: Inspector reports CSR facts
- **WHEN** the inspector runs over a fixture database
- **THEN** the CSR section names each group, inner table, stored direction, group count, and delivered scope deterministically

#### Scenario: Expansions agree with the native oracle
- **WHEN** fixture expansions are compared with captured oracle queries for the same bound nodes and direction
- **THEN** neighbor IDs, relationship IDs, property values, and deleted-row exclusion match exactly

### Requirement: CSR fixture provenance
The fixture manifest SHALL record the released Ladybug v0.22.1 oracle asset (URL and SHA-256), platform, generator and checker commands, per-fixture expected outputs, and hashes. The manifest checker MUST verify every consumed fixture hash and provenance entry.

#### Scenario: Manifest is verified
- **WHEN** CSR compatibility tests run
- **THEN** every consumed fixture has a manifest entry with provenance, expected facts, and a matching hash

#### Scenario: Hash mismatch is rejected
- **WHEN** a fixture file differs from its manifest hash
- **THEN** fixture verification fails before any CSR scan test uses it

### Requirement: CSR fixture and test coverage
The fixture corpus together with the CSR tests SHALL cover empty, mixed, exact-capacity, tail, and batch-spanning lists; both stored directions; one-direction-only storage; self edges; parent selection forms; neighbor masks; checkpointed relationship deletes; multiple CSR node groups; relationship property projection; and corrupt header/data negatives. Verification MUST fail when any required case is missing.

#### Scenario: Required coverage is complete
- **WHEN** the fixture coverage checklist runs
- **THEN** every required CSR case is present and consumed by at least one test

#### Scenario: Missing coverage fails
- **WHEN** a required CSR case is absent
- **THEN** fixture verification fails before the CSR capability is advertised

### Requirement: CSR operation placeholders
Recursive and path relationship semantics, mutable CSR state, relationship writes, checkpoint merging, index-backed relationship access, multi-inner collection expansion within one scan, partitioned node endpoints, and transaction-local relationship state SHALL remain deterministic placeholders that fail with the stable unsupported-feature diagnostic before reading pages or allocating durable state.

#### Scenario: Placeholder operation fails deterministically
- **WHEN** a caller requests a recursive path, relationship write, checkpoint merge, index-backed read, local relationship row, multi-inner collection expansion, or partitioned endpoint
- **THEN** the call fails with the stable diagnostic before any page read or durable state allocation

### Requirement: Unsupported relationship property placeholders
Relationship-property predicate evaluation, predicate-filtered counts, nested relationship property types, and unsupported property codecs SHALL remain deterministic placeholders that fail with the stable unsupported-feature diagnostic before reading pages.

#### Scenario: Unsupported property behavior fails deterministically
- **WHEN** a caller requests a relationship-property predicate, predicate-filtered count, nested property, or unsupported codec
- **THEN** the call fails with the stable diagnostic before any property page is read

### Requirement: Batched CSR header decode
For each expansion batch, the system SHALL decode CSR offset and length headers for the bound nodes of each node group in one pass over the pages covering their header range. When bound positions within a group are sparse, it SHALL decode only the header entries of the bound nodes, reusing pinned pages. The number of header page accesses MUST be bounded by the distinct header pages touched, not by the number of bound nodes.

#### Scenario: Dense bound batch reads each header page once
- **WHEN** a 2,048-node bound batch covering a contiguous offset range is expanded on the mid-scale fixture
- **THEN** each offset and length header page covering the range is read at most once for the batch

#### Scenario: Sparse bound batch reads only touched pages
- **WHEN** a bound batch holds a few nodes spread across one node group
- **THEN** the header pages read are only those holding the bound nodes' header entries

#### Scenario: Batched headers preserve expansion results
- **WHEN** every stage-09 golden expansion is re-run with batched header decode
- **THEN** parent positions, prefix offsets, children, and continuation across batches equal the recorded expected outputs

#### Scenario: Corrupt header in a batch range is rejected
- **WHEN** a derived fixture makes one header entry inside a batch's decoded range non-monotonic or out of the group's data rows
- **THEN** the read fails with a deterministic diagnostic naming the group, node offset, and source location before any child of that batch is published

#### Scenario: A failed batch is not resumed
- **WHEN** an expansion batch fails and the caller requests the next batch from the same scan state
- **THEN** the request is refused until the bound batch is re-initialized, and a re-initialized expansion decodes and validates its headers again instead of serving cached windows

#### Scenario: Expansion and helpers share one header rule
- **WHEN** a header entry is corrupt
- **THEN** expansion, degree, and count helpers reject it with the same diagnostic, so no helper accepts a header the expansion refuses

### Requirement: Neighbor IDs are decoded once
The system SHALL decode each served relationship row's neighbor offset exactly once per expansion, validate it against the neighbor table's row range, and write it directly into the packed output's neighbor-ID offset buffer with the neighbor table ID in the table-ID buffer. Neighbor-mask intersection MUST use the same decoded offsets.

#### Scenario: Neighbor values decode once
- **WHEN** an expansion with an enabled neighbor mask runs over a fixture
- **THEN** the values-decoded counter for the neighbor-ID column equals the number of relationship rows examined, not twice that number

#### Scenario: Neighbor IDs equal the oracle
- **WHEN** fixture expansions are compared with captured oracle queries
- **THEN** neighbor IDs match exactly

### Requirement: CSR steady-state allocation budget
A steady-state CSR expansion and a repeated degree or count helper SHALL allocate no Java object per parent, child, or header entry and no heap array per batch or call. Per-batch heap allocation MUST stay within the stage-15 per-borrow shell budget plus a documented constant for scan state and MUST NOT grow with batch size.

#### Scenario: Expansion meets the budget
- **WHEN** an allocation-budget test expands steady-state bound batches over a high-degree and a low-degree node set
- **THEN** per-batch allocated bytes stay within the documented budget and are equal within tolerance for small and full batches

#### Scenario: Count helper allocates nothing per call
- **WHEN** a warm range count runs repeatedly over the same scan state
- **THEN** per-call allocated bytes stay within the documented constant

### Requirement: CSR group-switch allocation allowance
A batch or helper call that enters a CSR node group other than the scan state's cached one MAY additionally allocate a documented per-column open allowance for each column it opens in that group. Degree and count helpers MUST open only the header columns, plus the neighbor-ID column when a mask applies.

#### Scenario: Group switches stay within the open allowance
- **WHEN** steady-state batches alternate between bound parents in different CSR node groups, and degree and count helpers alternate between or span several groups
- **THEN** per-batch and per-call allocated bytes stay within the shell and scan-state budget plus the per-column open allowance for the columns each group switch opens

### Requirement: Mid-scale CSR fixture
The mid-scale fixture SHALL include relationship tables spanning multiple CSR node groups with at least one high-degree hub whose list exceeds one output batch, both stored directions, and relationship property columns. Its manifest MUST record expected degrees and expansion checksums from the native oracle, and CSR tests MUST verify them.

#### Scenario: Mid-scale expansions match expected facts
- **WHEN** the recorded bound node sets of the mid-scale fixture are expanded and counted
- **THEN** degrees, child counts, and neighbor-ID checksums equal the manifest's recorded native facts

### Requirement: Floating relationship properties
Projected `FLOAT` and `DOUBLE` relationship properties SHALL decode from uncompressed, constant and ALP segments with the same decoding as node property columns, bit for bit. CSR offset and length header columns SHALL still reject an ALP segment before any page is read.

#### Scenario: ALP relationship property
- **WHEN** a fixture relationship table whose `DOUBLE` and `FLOAT` properties native stored as ALP segments, with exceptions and nulls, is expanded and its properties projected
- **THEN** every projected value, bit pattern and null marker equals the native oracle's result

#### Scenario: ALP header stays rejected
- **WHEN** a derived negative fixture declares ALP for a CSR header column
- **THEN** opening the relationship scan fails with the existing unsupported-codec diagnostic before any page is read

### Requirement: Exact numeric relationship properties
Projected `DECIMAL`, `INT128` and `UINT128` relationship properties SHALL decode with the same decoding as node property columns. CSR offset and length header columns SHALL keep their existing codec admission.

#### Scenario: Wide relationship properties
- **WHEN** a fixture relationship table with `DECIMAL(18, 2)`, `DECIMAL(38, 4)`, `INT128` and `UINT128` properties, with nulls and a bit-packed `INT128` segment, is expanded and its properties projected
- **THEN** every projected value and null marker equals the native oracle's result

### Requirement: Timestamp relationship properties
Projected relationship properties of every timestamp type SHALL decode with the same decoding as node property columns. CSR offset and length header columns SHALL keep their existing codec admission.

#### Scenario: Timestamp relationship properties
- **WHEN** a fixture relationship table with a property of each timestamp type, with nulls and a bit-packed segment, is expanded and its properties projected
- **THEN** every projected value and null marker equals the native oracle's result

#### Scenario: Existing timestamp property
- **WHEN** the `csr-scan-db` relationship property `knows.ts` is projected
- **THEN** it decodes to the values of native's capture `knows-timestamp-list-1`, and the coverage case that recorded it as a placeholder is replaced by a decoding case

### Requirement: Bound capture skipping nulls and other tables
A relationship scan SHALL offer a capture mode in which null bound IDs and bound IDs of other node tables are skipped instead of rejected, so an extend can capture a whole bound batch once and serve only its own table's nodes; the strict mode keeps rejecting them.

#### Scenario: Mixed batch
- **WHEN** a bound batch holds nodes of the scan's bound table, nodes of another table and a null
- **THEN** the matching capture serves only the bound table's nodes and the strict capture fails before serving any

### Requirement: Per-edge fast path
When a relationship list run has no hidden rows and no neighbour mask applies, the scan SHALL validate, publish and record each decoded neighbour in one pass, emitting exactly what the general path emits, including the same failure for an out-of-range neighbour.

#### Scenario: Same batches as the general path
- **WHEN** a seeded graph is scanned without a mask and with an enabled mask that admits every neighbour
- **THEN** both scans emit identical neighbours, relationship IDs, served parents, prefix offsets and counters

### Requirement: Predicate values compacted, not decoded again
When a stage of an extend's predicates drops rows, the rel scan SHALL move the values and validity of every fixed-width slot it has already decoded to the surviving rows in place, together with the rows, neighbor IDs and prefix offsets it compacts, and SHALL NOT decode those slots again for the batch; UTF-8 and other variable-width slots decode again at the survivors. The moved bytes SHALL be counted as `COMPACT` copies, and the validity bits freed by the move SHALL be zero.

#### Scenario: Two stages over a nullable property
- **WHEN** two predicate stages over a nullable INT64 relationship property each drop rows of a batch that spans parents with long and short lists
- **THEN** the emitted rows, values and nulls equal an unfiltered scan followed by the same predicates, and the scan reports a positive `COMPACT` byte count

#### Scenario: Null rows kept after a drop
- **WHEN** a stage keeps the null rows and some valid rows, and the next stage keeps every row
- **THEN** every kept null stays null and every kept value keeps its own value

### Requirement: Dense row spans decode once
When the ascending data rows at which a projected fixed-width relationship property decodes for one batch lie at most 16 rows apart, the scan SHALL decode the span from the first to the last of those rows once into decode scratch, at most 4,096 rows per span, and gather the selected rows' values and validity into the output; runs of consecutive rows SHALL keep decoding straight into the output. The rows between the selected ones SHALL be counted as decoded values and scratch bytes, and the gathered bytes as `DECODE` copies. The output values and validity SHALL equal a decode of each selected row on its own.

#### Scenario: Fixture columns at every density
- **WHEN** every fixed-width column of the native node-scan fixtures (every integer width, ALP doubles and floats with exceptions, 128-bit integers and decimals, every timestamp unit, constant and uncompressed bodies, nulls, several segments) decodes ascending rows kept at densities from 1 % to 100 % and at strides 2, 16 and 17
- **THEN** the values and validity equal those of a decode of each row on its own

#### Scenario: Survivors of a predicate decode through spans
- **WHEN** a scan predicate keeps every other row of each steady-state batch
- **THEN** the projected property decodes at the survivors through spans, with `DECODE` copies counted, no native allocation and no heap array per batch

### Requirement: Adjacent lists expand as one neighbour run
When the lists of consecutive served parents of a batch are adjacent (each starts at the data row where the previous one ends), fit the batch together, and every row of the group is emitted (no row versions and no enabled neighbour mask), the scan SHALL decode their neighbour IDs as one codec run and derive each parent's prefix offset from its list length. Served parents, prefix offsets, children, neighbour IDs, relationship IDs and failures SHALL equal those of serving each list on its own.

#### Scenario: Short adjacent lists across batches
- **WHEN** about 2,000 bound parents with lists of zero to four rows, two of them duplicated, are served over several batches
- **THEN** the packed output equals the authored lists in bound order, every served parent has rows, and the scan takes fewer page pins than a quarter of the served lists

### Requirement: Interval relationship properties
A projected `INTERVAL` relationship property SHALL decode under the node-scan requirements "Interval columns are uncompressed" and "Interval statistics are never read", in both stored directions, preserving nulls and every stored spelling.

#### Scenario: Both directions
- **WHEN** the interval fixture's relationship property is scanned forward and backward
- **THEN** each relationship has the months, days and micros captured from native, and null properties stay null

### Requirement: Range-bounded expansion
An extend that reads through a temporal adjacency SHALL return, for every bound node, exactly the rows the plain extend returns with the same owned predicates: the same edges with native multiplicities, committed visibility, semi-mask and deleted-edge handling, the same relationship IDs and property values, in native adjacency order.

#### Scenario: Same rows in the same order
- **WHEN** a one-worker extend with an owned window runs once through the temporal adjacency and once over every edge, over edges with ties, nulls, deleted edges and parallel edges in both directions
- **THEN** both return identical rows in identical order

### Requirement: Range-bounded decode
For a bound node it narrows, an extend that reads through a temporal adjacency SHALL decode neighbour IDs and properties only for edges inside the range. A node whose list is short, or keeps a large share of its edges in range, MAY be read whole and filtered by the owned predicates.

#### Scenario: Only in-range edges decoded
- **WHEN** a window keeps 1 % of the edges of a bound node with thousands of edges
- **THEN** the extend decodes property values for those edges only, and its profile reports the edges skipped through the temporal adjacency
