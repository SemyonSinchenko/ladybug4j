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
