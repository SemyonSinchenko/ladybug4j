# Spec Delta

## ADDED Requirements

### Requirement: Native format table
The contract SHALL contain one native format file that states the cross-cutting facts of Ladybug `v0.21.1` storage version 47: native tag, storage and header format versions, header magic, page size, node-group and chunked-node-group row counts, the invalid page index and invalid ID sentinels, the supported platform, byte order, null-mask and validity polarity, bitmap bit order, and value alignment.

#### Scenario: Format facts match the pinned native source
- **WHEN** the native format constants are compared with tag `v0.21.1` source and the existing fixture tests
- **THEN** the tag is `v0.21.1`, the storage version is 47, the header format version is 2, the magic is `LBUG`, the page size is 4096 bytes, a node group holds 131072 rows, a chunked node group holds 2048 rows, the invalid page index is `0xFFFFFFFF`, and the invalid table ID and offset are `UINT64_MAX`

#### Scenario: Platform and byte order are stated once
- **WHEN** the platform constants are read
- **THEN** they state x86-64 Linux, 8-byte pointers (LP64), and little-endian byte order
- **AND** the platform check and every little-endian value layout used to read native or execution bytes derive from these constants

#### Scenario: Polarity and inversion rule are stated
- **WHEN** the null-mask constants are read
- **THEN** they state that a set native null-mask bit means NULL, a set Arrow validity bit means valid, bits are ordered least-significant-bit first in little-endian 64-bit words, and native masks are inverted exactly once during decode

### Requirement: Codec table
The native format file SHALL contain one compression table with exactly one row per native `CompressionType` of `v0.21.1`, stating its native code, its name, and its Ladybug4j codec support with a fixed `SupportStatus`. Every codec name rendering, supported-set check, and highest-known-code check SHALL read this table.

#### Scenario: Codec rows match native
- **WHEN** the compression table is compared with `CompressionType` of tag `v0.21.1`
- **THEN** it lists `UNCOMPRESSED` 0, `INTEGER_BITPACKING` 1, `BOOLEAN_BITPACKING` 2, `CONSTANT` 3, and `ALP` 4, and no other code

#### Scenario: Codec support is unchanged
- **WHEN** the support column is read after this change
- **THEN** codes 0 to 3 are decoded with status `IMPLEMENTED`, and `ALP` is known for metadata only with status `PLACEHOLDER`
- **AND** a segment declaring `ALP` or an unknown code fails with the same diagnostic text as before this change

### Requirement: Index type table
The native format file SHALL contain the index vocabulary of `v0.21.1`: one row per builtin index type with its native type name, storage-info byte width, and the capability level that gates its native read; the native `IndexConstraintType` and `IndexDefinitionType` codes; and the logical types Ladybug4j accepts as index keys.

#### Scenario: Index rows match native
- **WHEN** the index tables are read
- **THEN** `HASH` has an 8-byte storage info gated by `F2-HASH`, `ART` has a 16-byte storage info gated by `F2-ART`, `PRIMARY` is 0, `SECONDARY_NON_UNIQUE` is 1, `BUILTIN` is 0, and `EXTENSION` is 1

#### Scenario: Index key support is unchanged
- **WHEN** the index key table is read after this change
- **THEN** exactly `INT64`, `DATE`, and `STRING` are accepted index key types

### Requirement: Capability level vocabulary
The native format file SHALL contain one table of the published compatibility levels `F0`, `W0`, `F1`, `I0`, `F2-HASH`, `F2-ART`, `Q1`, and `A0`, each with its published name. Every report, diagnostic, and support-matrix row that names a capability level SHALL read its name from this table.

#### Scenario: Level names are published unchanged
- **WHEN** the format inspector, WAL inspector, and index reports are produced for the existing fixtures
- **THEN** every capability level they name is spelled as before this change and comes from the table

### Requirement: Engine limits table
The contract SHALL contain one limits file with every engine-wide default limit as a named constant: the execution vector capacity and its maximum, the maximum fixed value width of a vector layout, the default per-query memory limit, the worker credit chunk, the default query, worker stop, code generation compile, statistics lock, index load, and memory wait timeouts, the task poll interval, the default database memory budget ratio, and the default memory pool shares.

#### Scenario: Limits are pinned
- **WHEN** a unit test reads the limits constants
- **THEN** the vector capacity is 2048, equal to native `DEFAULT_VECTOR_CAPACITY`, and every constant moved from an existing definition site equals the value that site held before this change

#### Scenario: Durations are finite
- **WHEN** every timeout and poll constant is read
- **THEN** each is a positive number of milliseconds

#### Scenario: Memory pool shares
- **WHEN** the default memory pool shares are read
- **THEN** there is one share for each of `PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, and `DERIVED`, each between 1 and 100 percent, summing to 100
- **AND** the default database budget ratio equals native `DEFAULT_PHY_MEM_SIZE_RATIO_FOR_BM` of 80 percent

### Requirement: Single definition of format and limit facts
Every fact in the native format and limits files SHALL have exactly one definition. No module SHALL keep its own constant, literal copy, or switch for such a fact. Structure-specific offsets, record codes, tags, and per-decoder input bounds SHALL stay next to their decoder and fixture tests.

#### Scenario: No second definition
- **WHEN** every definition site of the change 25 facts proposed for `NativeFormat` or `Limits` is inspected after this change
- **THEN** each site is deleted, reads the contract, or is recorded as decoder-local with its reason

#### Scenario: Decoder bounds stay local
- **WHEN** the catalog, WAL, and index decoders bound a declared string or payload length
- **THEN** each uses its own named bound next to its decoder, with its existing fixture tests and diagnostic text

### Requirement: Codec and index rows in the support matrix
The generated support matrix SHALL contain one codec row per compression table row and one index type row per index type table row, generated from the contract tables in table order, so codec and index support claims do not depend on hand-maintained prose.

#### Scenario: Codec and index rows come from the tables
- **WHEN** the support matrix is generated
- **THEN** each codec row states the name, native code, support, and status, and each index type row states the name, storage-info width, and capability level
- **AND** changing a table row changes the generated row, and the committed `support-matrix.json` check fails until the matrix is regenerated
