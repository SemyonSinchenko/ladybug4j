# contract-surface Specification

## Purpose

Defines the human-owned contract surface: a small set of table-shaped Java files that state cross-cutting facts (native type vocabulary, layout, Arrow mapping, and Ladybug4j support level) in one reviewable place, and the guard tests that keep agents from changing them silently.

## Requirements

### Requirement: Contract package placement
The contract surface SHALL be the package `io.github.semyonsinchenko.ladybug4j.common.contract` in the `common` module. A contract file SHALL reference only `java.lang` types and other contract-package types, so the module dependency table is unchanged and every runtime module can read it.

#### Scenario: Contract file references a non-contract type
- **WHEN** a contract file imports or references a type outside `java.lang` and the contract package, such as `java.util.List`, an Arrow class, or `common.compat.StableCode`
- **THEN** the contract-surface architecture test fails naming the file and the referenced type

#### Scenario: Dependency table is unchanged
- **WHEN** the dependency-edge table is compared with the one before this change
- **THEN** it is identical, and `common` still depends on no module

### Requirement: Contract file shape
Every contract file SHALL declare only enums, records, and final holder classes with a private constructor. Fields SHALL be enum constants, private final enum fields, record components, or `static final` constants of a primitive, `String`, or contract type. Methods SHALL only return one field of their own type. No contract file SHALL contain control flow.

#### Scenario: Behavior in a contract file
- **WHEN** a contract enum gains a method that computes a value, a `switch`, `if`, loop, `throw`, a static initializer with logic, or a mutable or non-final field
- **THEN** the contract-surface architecture test fails naming the file and member

#### Scenario: Accessors return their field
- **WHEN** every public instance method of every contract enum constant is invoked
- **THEN** each one returns exactly the value of the private field with the same name

### Requirement: Human-owned file list
The contract package directory SHALL contain a committed `HUMAN_OWNED` file that lists, one file name per line, every Java source file of the contract package. The list SHALL name no file that does not exist.

#### Scenario: Unlisted contract file
- **WHEN** a Java file is added to the contract package without a `HUMAN_OWNED` line
- **THEN** the contract-surface guard test fails naming the file

#### Scenario: Stale list entry
- **WHEN** `HUMAN_OWNED` names a file that does not exist in the contract package
- **THEN** the contract-surface guard test fails naming the entry

### Requirement: Committed contract hash
The contract package directory SHALL contain a committed `contract.sha256` in `sha256sum` format with exactly one line for `HUMAN_OWNED` and one for each listed file, sorted by file name. A test SHALL recompute the SHA-256 of each file's raw bytes and fail on any mismatch, missing line, or extra line.

#### Scenario: Contract file edited without a hash update
- **WHEN** any byte of a listed contract file or of `HUMAN_OWNED` changes and `contract.sha256` is not updated
- **THEN** `./gradlew check` fails naming the file whose hash differs

#### Scenario: Hash file verifies with standard tools
- **WHEN** `sha256sum -c contract.sha256` runs in the contract package directory
- **THEN** every line reports `OK`

### Requirement: Logical type table
The contract SHALL contain one logical type table with exactly one row per native `LogicalTypeID` of Ladybug `v0.21.1`. Each row SHALL state the native name, native `uint8` code, physical type, Arrow format, Ladybug4j type support, and the change that introduced that support. `DECIMAL` SHALL have no physical type, because native derives it from the precision.

#### Scenario: Table matches the pinned native enumeration
- **WHEN** the logical type table is compared with the existing `LogicalTypeID` fixture test data and the `v0.21.1` serialized type fixtures
- **THEN** names, codes, and logical-to-physical pairings are identical and no native code is missing or extra

#### Scenario: Unknown native code is not in the table
- **WHEN** a serialized type carries a logical code that no row declares
- **THEN** the decoder fails with a format error, as before this change

### Requirement: Physical type table
The contract SHALL contain one physical type table with exactly one row per native `PhysicalTypeID` of `v0.21.1`, stating its native code, its fixed width in bytes, and its required value alignment. The width SHALL equal native `PhysicalTypeUtils::getFixedTypeSize`. Types native gives no fixed size SHALL be marked variable.

#### Scenario: Widths agree with native
- **WHEN** the width column is compared with `PhysicalTypeUtils::getFixedTypeSize` of `v0.21.1`
- **THEN** `BOOL`, `INT8`, and `UINT8` are 1; `INT16` and `UINT16` are 2; `INT32`, `UINT32`, and `FLOAT` are 4; `INT64`, `UINT64`, and `DOUBLE` are 8; `INT128`, `UINT128`, `INTERVAL`, and `INTERNAL_ID` are 16; and `ANY`, `STRING`, `LIST`, `ARRAY`, `STRUCT`, and `POINTER` are variable

#### Scenario: Unaligned access is the stated rule
- **WHEN** the alignment column is read
- **THEN** every row states alignment 1, because Ladybug4j reads native and execution values without assuming address alignment

### Requirement: Arrow format column
Each logical type row SHALL state the Arrow C Data Interface format that native `ArrowConverter::setArrowFormat` of `v0.21.1` produces for it, without extension-type fallback. Types native cannot export, and types whose format depends on extra type information, SHALL state that explicitly instead of a format string.

#### Scenario: Scalar formats match native
- **WHEN** the Arrow column is read for the scalar types
- **THEN** `BOOL` is `b`, `INT64` and `SERIAL` are `l`, `INT32` is `i`, `DATE` is `tdD`, `TIMESTAMP` is `tsu:`, `TIMESTAMP_TZ` is `tsu:UTC`, `INTERVAL` is `tDu`, `INT128` is `d:38,0`, `UUID` is `w:16`, `STRING` is `u`, and `BLOB` is `z`

#### Scenario: Non-exportable and parameterized types
- **WHEN** the Arrow column is read for `ANY`, `POINTER`, `UINT128`, and `JSON`
- **THEN** each states that native cannot export it
- **AND** `DECIMAL`, `LIST`, `ARRAY`, `MAP`, `STRUCT`, `UNION`, `NODE`, `REL`, `RECURSIVE_REL`, and `INTERNAL_ID` state a nested or parameterized format rather than a fixed string

### Requirement: Type support classes
Ladybug4j type support SHALL be one of four classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN` and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, and `DATE` are `QUERY`; exactly the other types the column decoder pairs before this change are `SCAN`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

### Requirement: Support provenance
Each logical type row SHALL name the change that introduced its current support class, as the number of a change directory under `openspec/changes/archive/` or, while that change is in progress, under `openspec/changes/`.

#### Scenario: Provenance names an archived change
- **WHEN** the provenance column of every row is checked against `openspec/changes/archive/`
- **THEN** each value names exactly one change directory

#### Scenario: Raised support needs new provenance
- **WHEN** a later change raises a row's support class
- **THEN** that change also sets the row's provenance to its own number, and the hash and support-matrix updates show both edits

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
