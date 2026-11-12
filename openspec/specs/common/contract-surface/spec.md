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

### Requirement: Type support classes
Ladybug4j type support SHALL be one of four classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN` and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `NODE`, `REL`, `RECURSIVE_REL`, `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, `UNION`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DECIMAL`, `INT128`, `UINT128`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` are `QUERY`; TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ have provenance `124`; DECIMAL, INT128 and UINT128 have provenance `123`; DOUBLE and FLOAT have provenance `122`; SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 have provenance `121`; RECURSIVE_REL has provenance `114`; NODE and REL have provenance `113`; LIST and ARRAY have provenance `109`; STRUCT, MAP, and UNION have provenance `112`; no row is `SCAN`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

#### Scenario: Limited contract authorization for integer widths
- **WHEN** the contract hash and type table are compared with the state before change 121
- **THEN** only the support and provenance fields of the SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 rows change, to `QUERY` and `121`; only the Types.java hash entry changes, apart from changes 122, 123, 124 and 124.4; and `SupportStatus` and `HUMAN_OWNED` are byte-identical, `Limits` differs only in change 124.4's default per-query memory limit, and `NativeFormat` differs only in change 122's `ALP` row

#### Scenario: Limited contract authorization for floating types
- **WHEN** the contract hash, the type table and the compression table are compared with the state before change 122
- **THEN** only the support and provenance fields of the DOUBLE and FLOAT type rows change, to `QUERY` and `122`, and only the support and provenance fields of the `ALP` compression row change, to decoded and `122`; only the Types.java and NativeFormat.java hash entries change, apart from the edits of changes 123, 124 and 124.4; and `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `Limits` differs only in change 124.4's default per-query memory limit

#### Scenario: Limited contract authorization for exact numerics
- **WHEN** the contract hash and the type table are compared with the state before change 123
- **THEN** only the support and provenance fields of the DECIMAL, INT128 and UINT128 rows change, to `QUERY` and `123`, and the `RESULT` constant is removed from the type support vocabulary; every other row, including `UUID`, is unchanged apart from change 124's timestamp rows; only the Types.java hash entry changes, apart from change 124.4's Limits.java entry; and `NativeFormat`, `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `Limits` differs only in change 124.4's default per-query memory limit

#### Scenario: Limited contract authorization for timestamps
- **WHEN** the contract hash and the type table are compared with the state before change 124
- **THEN** only the support and provenance fields of the TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ rows change, to `QUERY` and `124`; their physical types and Arrow formats are unchanged; `DATE`, `INTERVAL` and every other row are unchanged; only the Types.java hash entry changes, apart from change 124.4's Limits.java entry; and `NativeFormat`, `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `Limits` differs only in change 124.4's default per-query memory limit

#### Scenario: Limited contract authorization for the default per-query memory limit
- **WHEN** the contract hash and the limits file are compared with the state before change 124.4
- **THEN** only `DEFAULT_QUERY_MEMORY_BYTES` and its Javadoc change, to `Long.MAX_VALUE` (unlimited); only the Limits.java hash entry changes; and `Types`, `NativeFormat`, `SupportStatus` and `HUMAN_OWNED` are byte-identical

### Requirement: Support provenance
Each logical type row SHALL name the change that introduced its current support class, as the number of a change directory under `openspec/changes/archive/` or, while that change is in progress, under `openspec/changes/`.

#### Scenario: Provenance names an archived change
- **WHEN** the provenance column of every row is checked against `openspec/changes/archive/`
- **THEN** each value names exactly one change directory

#### Scenario: Raised support needs new provenance
- **WHEN** a later change raises a row's support class
- **THEN** that change also sets the row's provenance to its own number, and the hash and support-matrix updates show both edits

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
- **THEN** codes 0 to 4 are decoded with status `IMPLEMENTED`, `ALP` with provenance `122`
- **AND** a segment declaring an unknown code fails with the same diagnostic text as before this change

### Requirement: Index type table
The native format file SHALL contain the index vocabulary of `v0.22.1`: one row per builtin index type with its native type name, storage-info byte width, and the capability level that gates its native read; the native `IndexConstraintType` and `IndexDefinitionType` codes; and the logical types Ladybug4j accepts as index keys.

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
- **THEN** the vector capacity is 2048, equal to native `DEFAULT_VECTOR_CAPACITY`, the default per-query memory limit is `Long.MAX_VALUE` (unlimited, as native has no per-query cap; change 124.4), and every other constant moved from an existing definition site equals the value that site held before this change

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

### Requirement: No default over closed types
A `switch` in main code whose selector's static type is an enum or a sealed type SHALL have no `default` arm, including `case null, default`. Each constant or permitted subtype SHALL be handled by its own label, so adding one makes the build fail at every switch that must handle it.

#### Scenario: Default arm over an enum
- **WHEN** a main-code switch expression or statement over an enum selector, such as `LogicalTypeId` or `ScalarImplementation`, has a `default` arm
- **THEN** the exhaustiveness gate fails naming the source file, line, and selector type

#### Scenario: Default arm over a sealed type
- **WHEN** a main-code pattern switch over a sealed type, such as `LogicalOperator`, `BoundExpression`, or `WalRecord`, has a `default` arm, including one that a guarded case seems to require
- **THEN** the exhaustiveness gate fails naming the source file, line, and selector type

#### Scenario: A new contract constant
- **WHEN** a constant is added to a contract enum such as `PhysicalTypeId`
- **THEN** compilation or the exhaustiveness gate fails at every main-code switch over that enum that does not handle the new constant

### Requirement: Statement switches over enums cover every constant
A `switch` statement in main code over an enum selector SHALL name every constant of the enum in its labels. Constants that need no action SHALL be listed with an empty body.

#### Scenario: Statement switch missing a constant
- **WHEN** a main-code `switch` statement over an enum selector names only some constants and has no `default`
- **THEN** the exhaustiveness gate fails naming the source file, line, selector type, and the missing constants

#### Scenario: Statement switch listing every constant
- **WHEN** a main-code `switch` statement over an enum selector lists every constant, some with empty bodies
- **THEN** the exhaustiveness gate accepts it

### Requirement: Open-domain defaults are explicit
A `default` arm SHALL remain only in a switch over an open domain: a primitive, boxed primitive, `String`, or non-sealed class or interface selector. Such a `default` SHALL throw a deterministic exception or return a value that only means "unknown"; it SHALL NOT return or act as a member of the closed domain.

#### Scenario: Unknown fixed width in a join payload or row buffer
- **WHEN** a hash-join payload or row-buffer column declares a fixed width other than 1, 2, 4, or 8 bytes
- **THEN** the operation fails with a deterministic exception naming the width, instead of copying the value as one byte

#### Scenario: Open-domain switches are not flagged
- **WHEN** the exhaustiveness gate inspects a main-code switch over an `int`, `char`, `String`, or `Object` selector that has a `default` arm
- **THEN** it does not report that switch

#### Scenario: Unknown raw native code in a diagnostic rendering
- **WHEN** a format or WAL inspection report renders a raw native code that no table declares
- **THEN** it renders the same raw-code fallback text as before this change

### Requirement: Raw codes with a closed table are decoded first
A main-code switch over a raw native code whose domain a contract table or a local enum closes SHALL instead switch on that enum after decoding the code once at the read boundary. An unknown code SHALL fail at that boundary with the same error type and text as before this change.

#### Scenario: Storage decoders switch on decoded types
- **WHEN** the catalog, storage-metadata, column, index-key, and WAL payload decoders branch on a physical or logical type
- **THEN** they switch on the contract `PhysicalTypeId` or `LogicalTypeId` with no `default`, not on its native code

#### Scenario: Column predicate kinds
- **WHEN** a column predicate is created, evaluated, or rendered
- **THEN** its comparison kind is an enum carrying the native `ExpressionType` code, every switch over it has no `default`, and the predicate's rendered text and zone-map results are unchanged

#### Scenario: Unknown code at the boundary
- **WHEN** a serialized type, compression, or WAL payload carries a code that no table row declares
- **THEN** decoding fails with a format error and the same diagnostic text as before this change

### Requirement: Exhaustiveness gate
The rules on closed-type switches SHALL be checked by an architecture test that runs in `./gradlew check`, inspects the main sources of every Java subproject except generated sources, and uses only the JDK. The gate SHALL have no allowlist and SHALL add no build or test dependency.

#### Scenario: Gate runs in the standard build
- **WHEN** `./gradlew check` runs on a tree where a main-code switch over an enum or sealed type has a `default` arm
- **THEN** the build fails with the gate's report

#### Scenario: Gate detects its own canaries
- **WHEN** the gate's self-test analyzes in-memory sources containing a `default` over an enum, a `default` over a sealed interface, a statement switch missing a constant, and a `default` over an `int`
- **THEN** it reports exactly the first three, each with its line and selector type

#### Scenario: No new dependency
- **WHEN** the dependency lockfiles and verification metadata are compared with those before this change
- **THEN** they are identical, and no Error Prone or other static-analysis artifact appears

### Requirement: Maximum execution nesting depth
The human-owned engine limits SHALL include MAX_NESTING_DEPTH with value 32. Scalar leaves SHALL have depth zero and each parent-to-child edge SHALL add one level. Execution shapes deeper than this limit SHALL fail before allocating buffers; every nested execution consumer SHALL use the same constant.

#### Scenario: Depth boundary
- **WHEN** execution layouts with maximum root-to-leaf depths 32 and 33 are requested
- **THEN** depth 32 is accepted and depth 33 fails deterministically before reserving memory

#### Scenario: Approved contract update is isolated
- **WHEN** the contract hash guard runs after adding the approved nesting constant
- **THEN** its committed hashes match, no other contract constant or type-support row changes, and no duplicate execution depth limit exists outside the contract

### Requirement: Recursive list and array support admission
Nested query support SHALL require a complete type whose every descendant is LIST, ARRAY, STRUCT, MAP, UNION or an existing QUERY scalar leaf, `DECIMAL(p, s)` of any valid precision and scale included. A scan-only leaf SHALL stay scan-only inside any nested type. Graph, extension and other unsupported descendants SHALL fail before execution. A STRUCT SHALL have at least one field, and a UNION at most 128 members. A parent support row SHALL never promote its children.

#### Scenario: Supported nested shape
- **WHEN** a property of type INT64[][], STRING[2][], STRUCT(a INT64, b STRING[]), MAP(STRING, INT64)[], or UNION(x INT64, y STRUCT(z DATE)) is projected
- **THEN** it binds with its complete child types, field names, array sizes and members, executes, and exports successfully

#### Scenario: Integer-width leaves in nested shapes
- **WHEN** a property of type UINT8[], INT16[2], STRUCT(a INT32, b UINT64) or MAP(UINT32, INT8) is projected
- **THEN** it binds with its complete child types, executes, and exports with the integer leaf Arrow formats

#### Scenario: Floating leaves in nested shapes
- **WHEN** a property of type DOUBLE[], FLOAT[3], STRUCT(a FLOAT, b DOUBLE) or MAP(STRING, DOUBLE) is projected
- **THEN** it binds with its complete child types, executes, and exports with the `g` and `f` leaf Arrow formats

#### Scenario: Exact numeric leaves in nested shapes
- **WHEN** a property of type DECIMAL(9, 2)[], STRUCT(a DECIMAL(38, 10), b INT128) or MAP(STRING, DECIMAL(4, 1)) is projected
- **THEN** it binds with its complete child types, executes, and exports with `decimal128` leaf Arrow formats carrying each leaf's precision and scale

#### Scenario: Timestamp leaves in nested shapes
- **WHEN** a property of type TIMESTAMP[], TIMESTAMP_NS[2], STRUCT(a TIMESTAMP_TZ, b TIMESTAMP_SEC) or MAP(STRING, TIMESTAMP_MS) is projected
- **THEN** it binds with its complete child types, executes, and exports with the `tsu:`, `tsn:`, `tsu:UTC`, `tss:` and `tsm:` leaf Arrow formats

#### Scenario: Child support remains independent
- **WHEN** a query projects LIST(UUID), MAP(STRING, INTERVAL), UNION(a INT64, b NODE), or a STRUCT holding a UUID value
- **THEN** binding rejects it with the stable unsupported-types diagnostic before execution, and the scalar support rows are unchanged

#### Scenario: Union member limit
- **WHEN** a stored column of a UNION type with 129 members is projected
- **THEN** binding fails with the stable unsupported-types diagnostic naming the member count, before any allocation, while the column's catalog declaration still opens

#### Scenario: Limited contract authorization
- **WHEN** the contract hash and type table are compared with the state before change 114
- **THEN** only the RECURSIVE_REL support and provenance fields change, to QUERY and `114`, apart from changes 121, 122, 123 and 124; only the Types.java hash entry changes, apart from change 122's edits; NODE and REL keep QUERY with provenance `113`; and `Limits`, `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `NativeFormat` differs only in change 122's `ALP` row

### Requirement: Top-level graph value admission
A NODE or REL type SHALL be query-admitted only as a complete type: fields `_ID` (INTERNAL_ID) and `_LABEL` (STRING) for a node, `_SRC`, `_DST` (INTERNAL_ID), `_LABEL` (STRING) and `_ID` (INTERNAL_ID) for a relationship, in that order, then property fields. Each property field SHALL be a QUERY or SCAN scalar leaf or a query-admitted nested type. A complete NODE or REL SHALL be admitted at the top level, as the element type of a top-level graph list, and inside an admitted path value. A field-less NODE or REL, and any other NODE, REL or RECURSIVE_REL below another type, SHALL stay rejected.

#### Scenario: Admitted value shapes
- **WHEN** `NODE(_ID INTERNAL_ID, _LABEL STRING, id INT64, score INT32, tags STRING[])` and `REL(_SRC INTERNAL_ID, _DST INTERNAL_ID, _LABEL STRING, _ID INTERNAL_ID, w DOUBLE)` are checked
- **THEN** both are query-admitted

#### Scenario: Integer-width property fields
- **WHEN** a NODE with a `SERIAL` primary key and `INT8`, `UINT16` and `UINT64` property fields is checked
- **THEN** it is query-admitted

#### Scenario: Exact numeric property fields
- **WHEN** a NODE with `DECIMAL(18, 2)`, `INT128` and `UINT128` property fields is checked
- **THEN** it is query-admitted

#### Scenario: Timestamp property fields
- **WHEN** a NODE with `TIMESTAMP` and `TIMESTAMP_TZ` property fields and a REL with a `TIMESTAMP_NS` property field are checked
- **THEN** both are query-admitted

#### Scenario: Rejected value shapes
- **WHEN** a NODE with an INTERVAL or UUID property field, a NODE without fields, a NODE whose first field is not `_ID`, `NODE[][]`, `STRUCT(a NODE)`, `MAP(STRING, REL)` or `RECURSIVE_REL[]` is checked
- **THEN** each is rejected with a detail naming the rejected path, and the reason for the nested cases is a graph value below another type

### Requirement: Graph list admission
A LIST whose element type is a complete, admitted NODE or REL SHALL be query-admitted at the top level and as a field of an admitted path value. A graph list below any other type, or a list of graph lists, SHALL be rejected with a detail naming the rejected path.

#### Scenario: Lists of graph values
- **WHEN** `LIST(NODE(_ID INTERNAL_ID, _LABEL STRING, id INT64))` and `LIST(REL(_SRC INTERNAL_ID, _DST INTERNAL_ID, _LABEL STRING, _ID INTERNAL_ID))` are checked
- **THEN** both are query-admitted

#### Scenario: Nested graph lists
- **WHEN** `LIST(LIST(NODE(...)))` or `STRUCT(a LIST(REL(...)))` is checked
- **THEN** it is rejected as a graph value below another type

### Requirement: Path value admission
A RECURSIVE_REL type SHALL be query-admitted only as a complete top-level type with exactly the fields `_NODES` LIST(NODE) and `_RELS` LIST(REL), in that order, whose element types are admitted complete NODE and REL types. A field-less RECURSIVE_REL, other fields or field order, and a RECURSIVE_REL below another type SHALL be rejected with a detail naming the rejected path.

#### Scenario: Admitted path shape
- **WHEN** `RECURSIVE_REL(_NODES LIST(NODE(_ID, _LABEL, id INT64)), _RELS LIST(REL(_SRC, _DST, _LABEL, _ID, w INT64)))` is checked
- **THEN** it is query-admitted

#### Scenario: Rejected path shapes
- **WHEN** a RECURSIVE_REL without fields, one with `_RELS` before `_NODES`, one whose `_NODES` element has a UUID property, or `LIST(RECURSIVE_REL(...))` is checked
- **THEN** each is rejected with a detail naming the rejected path
