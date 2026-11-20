## ADDED Requirements

### Requirement: One definition of each format and limit fact
Every fact in the native format and limits files SHALL have exactly one definition. No module SHALL keep its own constant, literal copy, or switch for such a fact. Structure-specific offsets, record codes, tags, and per-decoder input bounds SHALL stay next to their decoder and fixture tests.

#### Scenario: Decoder bounds stay local
- **WHEN** the catalog, WAL, and index decoders bound a declared string or payload length
- **THEN** each uses its own named bound next to its decoder, with its existing fixture tests and diagnostic text

## MODIFIED Requirements

### Requirement: Contract package placement
The contract surface SHALL be the package `io.github.semyonsinchenko.ladybug4j.common.contract` in the `common` module. A contract file SHALL reference only `java.lang` types and other contract-package types, so the module dependency table is unchanged and every runtime module can read it.

#### Scenario: Contract file references a non-contract type
- **WHEN** a contract file imports or references a type outside `java.lang` and the contract package, such as `java.util.List`, an Arrow class, or `common.compat.StableCode`
- **THEN** the contract-surface architecture test fails naming the file and the referenced type

#### Scenario: Dependency table is unchanged
- **WHEN** the dependency-edge table is read
- **THEN** `common` depends on no module

### Requirement: Logical type table
The contract SHALL contain one logical type table with exactly one row per native `LogicalTypeID` of Ladybug `v0.22.1`. Each row SHALL state the native name, native `uint8` code, physical type, Arrow format, Ladybug4j type support, and the change that introduced that support. `DECIMAL` SHALL have no physical type, because native derives it from the precision.

#### Scenario: Table matches the pinned native enumeration
- **WHEN** the logical type table is compared with the existing `LogicalTypeID` fixture test data and the `v0.22.1` serialized type fixtures
- **THEN** names, codes, and logical-to-physical pairings are identical and no native code is missing or extra

#### Scenario: Unknown native code is not in the table
- **WHEN** a serialized type carries a logical code that no row declares
- **THEN** the decoder fails with a format error

### Requirement: Codec table
The native format file SHALL contain one compression table with exactly one row per native `CompressionType` of `v0.22.1`, stating its native code, its name, and its Ladybug4j codec support with a fixed `SupportStatus`. Every codec name rendering, supported-set check, and highest-known-code check SHALL read this table.

#### Scenario: Codec rows match native
- **WHEN** the compression table is compared with `CompressionType` of tag `v0.22.1`
- **THEN** it lists `UNCOMPRESSED` 0, `INTEGER_BITPACKING` 1, `BOOLEAN_BITPACKING` 2, `CONSTANT` 3, and `ALP` 4, and no other code

#### Scenario: Codec support is unchanged
- **WHEN** the support column is read
- **THEN** codes 0 to 4 are decoded with status `IMPLEMENTED`, `ALP` with provenance `122`
- **AND** a segment declaring an unknown code fails with a format error

### Requirement: Index type table
The native format file SHALL contain the index vocabulary of `v0.22.1`: one row per builtin index type with its native type name, storage-info byte width, and the capability level that gates its native read; the native `IndexConstraintType` and `IndexDefinitionType` codes; and the logical types Ladybug4j accepts as index keys.

#### Scenario: Index rows match native
- **WHEN** the index tables are read
- **THEN** `HASH` has an 8-byte storage info gated by `F2-HASH`, `ART` has a 16-byte storage info gated by `F2-ART`, `PRIMARY` is 0, `SECONDARY_NON_UNIQUE` is 1, `BUILTIN` is 0, and `EXTENSION` is 1

#### Scenario: Index key support is unchanged
- **WHEN** the index key table is read
- **THEN** exactly `INT64`, `DATE`, and `STRING` are accepted index key types

### Requirement: Capability level vocabulary
The native format file SHALL contain one table of the published compatibility levels `F0`, `W0`, `F1`, `I0`, `F2-HASH`, `F2-ART`, `Q1`, and `A0`, each with its published name. Every report, diagnostic, and support-matrix row that names a capability level SHALL read its name from this table.

#### Scenario: Level names are published unchanged
- **WHEN** the format inspector, WAL inspector, and index reports are produced for the existing fixtures
- **THEN** every capability level they name comes from the table, spelled with its published name

### Requirement: Engine limits table
The contract SHALL contain one limits file with every engine-wide default limit as a named constant: the execution vector capacity and its maximum, the maximum fixed value width of a vector layout, the default per-query memory limit, the worker credit chunk, the default query, worker stop, code generation compile, statistics lock, index load, and memory wait timeouts, the task poll interval, the default database memory budget ratio, and the default memory pool shares.

#### Scenario: Limits are pinned
- **WHEN** a unit test reads the limits constants
- **THEN** the vector capacity is 2048, equal to native `DEFAULT_VECTOR_CAPACITY`, the default per-query memory limit is `Long.MAX_VALUE` (unlimited, as native has no per-query cap), and every other constant equals the value the limits test pins

#### Scenario: Durations are finite
- **WHEN** every timeout and poll constant is read
- **THEN** each is a positive number of milliseconds

#### Scenario: Memory pool shares
- **WHEN** the default memory pool shares are read
- **THEN** there is one share for each of `PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, and `DERIVED`, each between 1 and 100 percent, summing to 100
- **AND** the default database budget ratio equals native `DEFAULT_PHY_MEM_SIZE_RATIO_FOR_BM` of 80 percent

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
- **THEN** it renders the raw code in the stable fallback text that the inspection golden tests pin

### Requirement: Raw codes with a closed table are decoded first
A main-code switch over a raw native code whose domain a contract table or a local enum closes SHALL instead switch on that enum after decoding the code once at the read boundary. An unknown code SHALL fail at that boundary with a format error naming the code.

#### Scenario: Storage decoders switch on decoded types
- **WHEN** the catalog, storage-metadata, column, index-key, and WAL payload decoders branch on a physical or logical type
- **THEN** they switch on the contract `PhysicalTypeId` or `LogicalTypeId` with no `default`, not on its native code

#### Scenario: Column predicate kinds
- **WHEN** a column predicate is created, evaluated, or rendered
- **THEN** its comparison kind is an enum carrying the native `ExpressionType` code, every switch over it has no `default`, and the predicate's rendered text and zone-map results are unchanged

#### Scenario: Unknown code at the boundary
- **WHEN** a serialized type, compression, or WAL payload carries a code that no table row declares
- **THEN** decoding fails with a format error naming the code

### Requirement: Exhaustiveness gate
The rules on closed-type switches SHALL be checked by an architecture test that runs in `./gradlew check`, inspects the main sources of every Java subproject except generated sources, and uses only the JDK. The gate SHALL have no allowlist and SHALL add no build or test dependency.

#### Scenario: Gate runs in the standard build
- **WHEN** `./gradlew check` runs on a tree where a main-code switch over an enum or sealed type has a `default` arm
- **THEN** the build fails with the gate's report

#### Scenario: Gate detects its own canaries
- **WHEN** the gate's self-test analyzes in-memory sources containing a `default` over an enum, a `default` over a sealed interface, a statement switch missing a constant, and a `default` over an `int`
- **THEN** it reports exactly the first three, each with its line and selector type

#### Scenario: No new dependency
- **WHEN** the dependency lockfiles and verification metadata are read
- **THEN** no Error Prone or other static-analysis artifact appears in them

### Requirement: Type support classes and status
Ladybug4j type support SHALL be one of four classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN` and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read
- **THEN** exactly `NODE`, `REL`, `RECURSIVE_REL`, `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, `UNION`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DECIMAL`, `INT128`, `UINT128`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` are `QUERY`; TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ have provenance `124`; DECIMAL, INT128 and UINT128 have provenance `123`; DOUBLE and FLOAT have provenance `122`; SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 have provenance `121`; RECURSIVE_REL has provenance `114`; NODE and REL have provenance `113`; LIST and ARRAY have provenance `109`; STRUCT, MAP, and UNION have provenance `112`; no row is `SCAN`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

## REMOVED Requirements

### Requirement: Single definition of format and limit facts
**Reason**: Its scenario "No second definition" inspects the facts change 25 listed in `data/contract-facts.tsv`, which a fresh clone does not have; the contract table tests cover the rule.
**Migration**: Replaced by the added requirement "One definition of each format and limit fact".
