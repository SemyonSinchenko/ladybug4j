# Spec Delta

## MODIFIED Requirements

### Requirement: Logical type table
The contract SHALL contain one logical type table with exactly one row per native `LogicalTypeID` of Ladybug `v0.22.1`. Each row SHALL state the native name, native `uint8` code, physical type, Arrow format, Ladybug4j type support, and the change that introduced that support. `DECIMAL` SHALL have no physical type, because native derives it from the precision.

#### Scenario: Table matches the pinned native enumeration
- **WHEN** the logical type table is compared with the existing `LogicalTypeID` fixture test data and the `v0.22.1` serialized type fixtures
- **THEN** names, codes, and logical-to-physical pairings are identical and no native code is missing or extra

#### Scenario: Unknown native code is not in the table
- **WHEN** a serialized type carries a logical code that no row declares
- **THEN** the decoder fails with a format error, as before this change

### Requirement: Physical type table
The contract SHALL contain one physical type table with exactly one row per native `PhysicalTypeID` of `v0.22.1`, stating its native code, its fixed width in bytes, and its required value alignment. The width SHALL equal native `PhysicalTypeUtils::getFixedTypeSize`. Types native gives no fixed size SHALL be marked variable.

#### Scenario: Widths agree with native
- **WHEN** the width column is compared with `PhysicalTypeUtils::getFixedTypeSize` of `v0.22.1`
- **THEN** `BOOL`, `INT8`, and `UINT8` are 1; `INT16` and `UINT16` are 2; `INT32`, `UINT32`, and `FLOAT` are 4; `INT64`, `UINT64`, and `DOUBLE` are 8; `INT128`, `UINT128`, `INTERVAL`, and `INTERNAL_ID` are 16; and `ANY`, `STRING`, `LIST`, `ARRAY`, `STRUCT`, and `POINTER` are variable

#### Scenario: Unaligned access is the stated rule
- **WHEN** the alignment column is read
- **THEN** every row states alignment 1, because Ladybug4j reads native and execution values without assuming address alignment

### Requirement: Arrow format column
Each logical type row SHALL state the Arrow C Data Interface format that native `ArrowConverter::setArrowFormat` of `v0.22.1` produces for it, without extension-type fallback. Types native cannot export, and types whose format depends on extra type information, SHALL state that explicitly instead of a format string.

#### Scenario: Scalar formats match native
- **WHEN** the Arrow column is read for the scalar types
- **THEN** `BOOL` is `b`, `INT64` and `SERIAL` are `l`, `INT32` is `i`, `DATE` is `tdD`, `TIMESTAMP` is `tsu:`, `TIMESTAMP_TZ` is `tsu:UTC`, `INTERVAL` is `tDu`, `INT128` is `d:38,0`, `UUID` is `w:16`, `STRING` is `u`, and `BLOB` is `z`

#### Scenario: Non-exportable and parameterized types
- **WHEN** the Arrow column is read for `ANY`, `POINTER`, `UINT128`, and `JSON`
- **THEN** each states that native cannot export it
- **AND** `DECIMAL`, `LIST`, `ARRAY`, `MAP`, `STRUCT`, `UNION`, `NODE`, `REL`, `RECURSIVE_REL`, and `INTERNAL_ID` state a nested or parameterized format rather than a fixed string

### Requirement: Native format table
The contract SHALL contain one native format file that states the cross-cutting facts of Ladybug `v0.22.1` storage version 49: native tag, storage and header format versions, header magic, page size, node-group and chunked-node-group row counts, the invalid page index and invalid ID sentinels, the supported platform, byte order, null-mask and validity polarity, bitmap bit order, and value alignment.

#### Scenario: Format facts match the pinned native source
- **WHEN** the native format constants are compared with tag `v0.22.1` source and the existing fixture tests
- **THEN** the tag is `v0.22.1`, the storage version is 49, the header format version is 2, the magic is `LBUG`, the page size is 4096 bytes, a node group holds 131072 rows, a chunked node group holds 2048 rows, the invalid page index is `0xFFFFFFFF`, and the invalid table ID and offset are `UINT64_MAX`

#### Scenario: Platform and byte order are stated once
- **WHEN** the platform constants are read
- **THEN** they state x86-64 Linux, 8-byte pointers (LP64), and little-endian byte order
- **AND** the platform check and every little-endian value layout used to read native or execution bytes derive from these constants

#### Scenario: Polarity and inversion rule are stated
- **WHEN** the null-mask constants are read
- **THEN** they state that a set native null-mask bit means NULL, a set Arrow validity bit means valid, bits are ordered least-significant-bit first in little-endian 64-bit words, and native masks are inverted exactly once during decode

### Requirement: Codec table
The native format file SHALL contain one compression table with exactly one row per native `CompressionType` of `v0.22.1`, stating its native code, its name, and its Ladybug4j codec support with a fixed `SupportStatus`. Every codec name rendering, supported-set check, and highest-known-code check SHALL read this table.

#### Scenario: Codec rows match native
- **WHEN** the compression table is compared with `CompressionType` of tag `v0.22.1`
- **THEN** it lists `UNCOMPRESSED` 0, `INTEGER_BITPACKING` 1, `BOOLEAN_BITPACKING` 2, `CONSTANT` 3, and `ALP` 4, and no other code

#### Scenario: Codec support is unchanged
- **WHEN** the support column is read after this change
- **THEN** codes 0 to 3 are decoded with status `IMPLEMENTED`, and `ALP` is known for metadata only with status `PLACEHOLDER`
- **AND** a segment declaring `ALP` or an unknown code fails with the same diagnostic text as before this change

### Requirement: Index type table
The native format file SHALL contain the index vocabulary of `v0.22.1`: one row per builtin index type with its native type name, storage-info byte width, and the capability level that gates its native read; the native `IndexConstraintType` and `IndexDefinitionType` codes; and the logical types Ladybug4j accepts as index keys.

#### Scenario: Index rows match native
- **WHEN** the index tables are read
- **THEN** `HASH` has an 8-byte storage info gated by `F2-HASH`, `ART` has a 16-byte storage info gated by `F2-ART`, `PRIMARY` is 0, `SECONDARY_NON_UNIQUE` is 1, `BUILTIN` is 0, and `EXTENSION` is 1

#### Scenario: Index key support is unchanged
- **WHEN** the index key table is read after this change
- **THEN** exactly `INT64`, `DATE`, and `STRING` are accepted index key types
