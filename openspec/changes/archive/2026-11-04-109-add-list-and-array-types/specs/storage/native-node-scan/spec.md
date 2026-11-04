# Spec Delta

## MODIFIED Requirements

### Requirement: Node-scan placeholders
Write columns, local-storage and transaction-local reads, checkpoint merging, update overlays, relationship/CSR column reads, index-content reads, STRUCT/MAP/UNION columns and unsupported descendants of LIST/ARRAY, and codecs beyond the required set SHALL remain deterministic placeholders that fail with the stable unsupported-feature diagnostic before reading pages or allocating durable state.

#### Scenario: Placeholder paths fail deterministically
- **WHEN** a caller invokes a placeholder scan path such as a CSR relationship read or a write-column read
- **THEN** the call fails with the stable diagnostic before any page read or allocation

## ADDED Requirements

### Requirement: Native list and array columns decode
Scans SHALL decode LIST and ARRAY recursively over currently decodable scalar leaves and LIST/ARRAY children. Native size, end-offset, null and child columns SHALL determine values, independently per segment. Output SHALL use canonical Arrow list or fixed-size-list storage, preserve parent selection and validity, and apply existing visibility, codec and copy-accounting rules.

#### Scenario: Null empty and nested values
- **WHEN** native fixtures containing null parents, empty lists, null elements, nested lists and arrays are scanned
- **THEN** every selected row and descendant equals the captured native value and null is distinct from an empty list

#### Scenario: Selection and segment boundaries
- **WHEN** a scan crosses native segments or groups with visibility filtering and ALL, INDEXED or BITMASK selections
- **THEN** each selected parent resolves through its own segment's children in row order with no hidden parent compaction beyond the scan's existing visibility contract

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
- **WHEN** ThreadMXBean measures warmed scans of one schema with independently varied parent and child counts inside reserved capacity
- **THEN** allocation stays within a documented schema-sized shell allowance, no new native allocation occurs and all memory returns on close

#### Scenario: Denial or cancellation
- **WHEN** descendant growth is denied or a long child traversal is cancelled
- **THEN** a managed error occurs, no partial morsel escapes and memory and pin counts return to baseline after cleanup

### Requirement: List storage fixture provenance
Committed LIST/ARRAY fixtures SHALL record pinned release asset URL and SHA-256, platform, reproducible generator, database hashes and native expected values. Coverage SHALL include nested children, nulls, empty and long lists, variable-width leaves, segment boundaries, fixed-size arrays and nonconsecutive native ranges, with deterministic malformed-range derivatives. Tests SHALL consume committed evidence without running native binaries.

#### Scenario: Clean clone verification
- **WHEN** fixture verification runs from a clean clone without an oracle executable
- **THEN** every required case has verified manifest evidence and scan tests pass without invoking native code
