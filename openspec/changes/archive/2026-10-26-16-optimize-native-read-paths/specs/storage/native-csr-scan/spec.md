# Spec Delta

## MODIFIED Requirements

### Requirement: Pinned CSR read scope
The system SHALL read relationship and CSR data only from validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.21.1 storage-version-47 database files with no pending WAL or shadow artifacts, treating the file as read-only bytes. Pending artifacts MUST be refused at database open and at read-snapshot acquisition, before any CSR read of that snapshot; CSR reads MUST NOT mutate, truncate, repair, or rewrite the file.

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

## ADDED Requirements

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
