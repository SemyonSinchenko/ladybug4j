# Change 25 report: refactoring opportunities and contract-surface inventory

## Scope and reproduction

- **Analyzed commit:** `903658244d24446c2ede10c3736381a16f949e54` (`9036582`, "chore: update the plan"). Every `data/` file starts with a `# commit:` and `# command:` header.
- **Build used:** `timeout 600s ./gradlew classes testClasses --no-daemon` (exit 0). Bytecode tools come from `/usr/lib/jvm/temurin-25-jdk-amd64/bin` (`javap`, `jdeps`).
- **Regeneration:** `timeout 1800s scripts/regenerate.sh` rebuilds `data/` from an empty directory and compares it with the previous copy (`diff -r`). It runs, in order, with stdlib Python 3, reading the tree only:
  - `loc.py`: `loc.tsv`, `loc-files.tsv`;
  - `type_facts.py`: `types.tsv`, `single-impl-interfaces.tsv`;
  - `deps.py`: `class-edges.tsv`, `fan.tsv`, `module-edges.tsv`;
  - `large_classes.py`: `large-classes.tsv`;
  - `registry.py`: `registry.tsv`, `registry-entries-outside-contracts.tsv`;
  - `inventory.py`: `dead-code.tsv`, `placeholders-all.tsv`, `placeholders-unreferenced.tsv`, `test-location.tsv`;
  - `sites.py`: `defaults.tsv`, `hot-path-sites.tsv`;
  - `hand_tables.py`: `oracle-implementations.tsv`, `contract-facts.tsv`.

  The Error Prone probe (`timeout 2400s scripts/errorprone_probe.sh`) is separate. It works on scratch copies under `/tmp` only, and its timings vary per run.
- **Hand judgments** live in `scripts/judgments/*.tsv`, keyed by `file:line` or type name. The scripts join them with the mechanically found sites and fail when a site has no judgment or a judgment names no site, so `data/` always covers every site.
- **Notes on method:**
  - The type script is `scripts/type_facts.py` (task 1.3 updated to match). A script called `types.py` shadows the Python stdlib `types` module and cannot start.
  - "Code line" means a line with any non-comment, non-blank character, including text-block content (lexer in `scripts/loc.py`). The class sizes quoted in the proposal are raw `wc -l` lines; the report uses raw lines for the 600-LOC threshold so the numbers match.
- **Not run:** benchmarks and JMH (out of scope, design non-goal). Hot/cold verdicts are static.

## Verdict summary

| Hypothesis (proposal) | Verdict | Evidence |
|---|---|---|
| Registry/contract ceremony | PARTIAL | [H1](#h1-registry-ceremony) |
| Oversized classes | PARTIAL: 7 of 21 classes over 600 LOC have one separable part; none needs a full split | [H2](#h2-oversized-classes) |
| Near-empty modules `graph`, `transaction` | `graph` CONFIRMED (keep: 69–74 fill it); `transaction` REJECTED as a merge target | [H3](#h3-near-empty-modules) |
| Optimizer and binder tests live in `main` | CONFIRMED (37 `main` test classes target lower modules) | [H4](#h4-tests-living-in-main) |
| `Optional`/`StringBuilder`/`synchronized` all off hot paths | REJECTED: 23 of 253 sites are hot; 7 run in production (plan-time `uniqueName`/`Optional`, `PageFile` lease per index page), 16 sit in unwired code | [H5](#h5-optional-stringbuilder-synchronized-sites) |
| Exactly one scalar semantic oracle | PARTIAL | [H6](#h6-one-scalar-oracle) |
| Error Prone runs cleanly on JDK 25 | CONFIRMED, but its two checks cannot find the hiding `default` arms | [Error Prone probe](#error-prone-probe) |

## Human part: proposed contract surface

Input for changes 28 (`Types`) and 29 (`NativeFormat`, `Limits`). Source: `data/contract-facts.tsv`, 242 facts, one row each. Every row records:
- the value;
- every definition site (`file:line`);
- the readers (a grep approximation: files naming the symbol, excluding definition files);
- the pinning test, tagged `[fixture]` or `[unit]`;
- the proposed home;
- a flag.

`scripts/hand_tables.py` checks mechanically that:
- every `file:line` resolves;
- every constant of `LogicalTypeId` (37), `PhysicalTypeId` (24), the `Codecs` IDs, the `IndexStorageInfo` kinds, `IndexConstraintType`, `IndexDefinitionType`, and `IndexAccessMode` has a row. A negative test of the check, with rows removed, reports them.

The draft generator the inventory came from is archived as provenance in `scripts/judgments/contract-facts-src/`; it reproduces the table byte for byte. No `.java` file was created.

| Category | Rows | | Flag | Rows |
|---|---:|---|---|---:|
| type | 91 | | `-` | 85 |
| limit | 44 | | `DUPLICATE` | 100 |
| format | 24 | | `UNPINNED` | 47 |
| catalog | 23 | | `DISAGREE` | 10 (Contradictions C4, C6, and the list below) |
| wal | 21 | | | |
| index | 17 | | | |
| support-level | 16 | | | |
| codec | 6 | | | |

Proposed homes: `Types` 94, `NativeFormat` 66, `Limits` 25. The other 57 rows stay `decoder-local`, following the AGENTS.md rule that structure-specific binary offsets stay next to their decoder and fixture tests. They include the WAL record codes (only the WAL decoder reads them), header byte counts, catalog payload bounds, and per-decoder count limits.

What the duplicates mean for 28–30:
- **Logical type codes** are defined up to four times:
  - `common/types/LogicalTypeId.java:13`;
  - the `SerializedLogicalType.logicalName()` switch (`:121`) and its `isKnownLogicalCode` ranges;
  - the `CatalogReader.expectedPhysicalType` literals (`:712`);
  - literal codes in `Column`.
- **Physical type codes** are defined three times: `PhysicalTypeId.java:11`, the `SerializedLogicalType` `PHYSICAL_*` constants plus `physicalName()` (`:165`), and `CatalogReader`.
- **Widths** come from up to six independent tables: `SerializedLogicalType`, `IndexKeyType.fixedWidthOf`, `VectorLayouts`, `Column.pairing`, `CastRules.fixedSize`, and the evaluators. They disagree for INT128 and UINT128 (C6).
- **The native murmur and combine constants** are copied across `IndexKeyCodec`, `VectorHashFunctions`, `StringKernels`, and `WalChecksum`.
- **Little-endian `ValueLayout`s** are re-declared per file, about 45 times.
- **Vector capacity 2048** is defined in `SystemConfig` and `VectorLayout`, plus 5 literal copies.
- **The `"HASH"`/`"ART"` index-type strings** appear as literals in 4 files.
- **ALP (codec 4)** has no constant at all; it is a raw `4` at `StorageMetadataReader.java:306,311` (and see C2).

### Placement of the `contract` package

**Recommendation: a package `io.github.semyonsinchenko.ladybug4j.common.contract` in `common`, not a new subproject.**
- **Effect on `dependency-edges.json`: none.** `common` already has `"common": []`, and every runtime module lists `common`.
- A separate `contract` subproject would need a new `"contract": []` entry and an edge from each of the 15 runtime modules, including `common → contract`. `LogicalTypeId`, `PhysicalTypeId`, and `SupportStatus` live in `common` today and would have to move into it or depend on it. `DependencyScannerTest.allowedEdges` (`assertEquals(15, edges.size())`) would change as well.
- Several duplicates exist only because `common` cannot see `storage`: `VectorLayout.DEFAULT_CAPACITY` copies `storage.SystemConfig.DEFAULT_VECTOR_CAPACITY`, and `SerializedLogicalType` copies the type codes. A `common.contract` package removes that cause directly. `SystemConfig`'s page size, node-group size, and vector capacity move down into `NativeFormat`/`Limits`.
- **Cost:** `common` depends on Arrow and `jdk.incubator.vector`, so Gradle cannot keep the contract files import-free. The architecture test that change 28 requires must check that `contract` files import only `java.lang` and each other, and contain only enums, records, and `static final` constants (AGENTS.md). For the same reason the Arrow mapping in `Types` should be a small contract enum (`ArrowKind`), not `org.apache.arrow` classes.
- If the maintainer wants the import rule enforced by the build rather than by a test, the subproject is the alternative, with the edge changes above.

### Proposed `Types`

One row per `LogicalTypeId` constant. Native codes, physical types, and today's level come from the `value` column of the cited `fact_id`.
- **Width:** from `TYPE-WIDTH-*`.
- **Arrow type:** a **proposal**. The current code maps every fixed-width layout to a signed `Int` by width (`TYPE-ARROW-FIXED`, `ArrowVectorView.java:408`); see below.
- **Level today:** derived from where the type is accepted (expression → SUPPORTED within the Q1 subset; storage scan or vector layout only → PARTIAL; vocabulary only → PLACEHOLDER).
- **Next level in:** the order-table change that raises the level.
- **Alignment:** 1 for every type (`TYPE-ALIGNMENT`: unaligned access everywhere).

| fact_id | Logical type | Native code | Physical type | Width (bytes) | Arrow type (proposed) | Level today | Next level in |
|---|---|---:|---|---|---|---|---|
| `TYPE-ANY` | `ANY` | 0 | ANY | n/a (nested or none) | - | internal | - |
| `TYPE-NODE` | `NODE` | 10 | STRUCT | n/a (nested or none) | - | PLACEHOLDER | 80 |
| `TYPE-REL` | `REL` | 11 | STRUCT | n/a (nested or none) | - | PLACEHOLDER | 80 |
| `TYPE-RECURSIVE_REL` | `RECURSIVE_REL` | 12 | STRUCT | n/a (nested or none) | - | PLACEHOLDER | 70/80 |
| `TYPE-SERIAL` | `SERIAL` | 13 | INT64 | 8 | Int(64,signed) | PARTIAL (scan/layout only) | 80 |
| `TYPE-BOOL` | `BOOL` | 22 | BOOL | 1 bit (vector) / 1 byte (wire) | Bool | SUPPORTED (Q1 subset) | - |
| `TYPE-INT64` | `INT64` | 23 | INT64 | 8 | Int(64,signed) | SUPPORTED (Q1 subset) | - |
| `TYPE-INT32` | `INT32` | 24 | INT32 | 4 | Int(32,signed) | PARTIAL (scan/layout only) | 60 |
| `TYPE-INT16` | `INT16` | 25 | INT16 | 2 | Int(16,signed) | PARTIAL (scan/layout only) | 60 |
| `TYPE-INT8` | `INT8` | 26 | INT8 | 1 | Int(8,signed) | PARTIAL (scan/layout only) | 60 |
| `TYPE-UINT64` | `UINT64` | 27 | UINT64 | 8 | Int(64,unsigned) | PARTIAL (scan/layout only) | 60 |
| `TYPE-UINT32` | `UINT32` | 28 | UINT32 | 4 | Int(32,unsigned) | PARTIAL (scan/layout only) | 60 |
| `TYPE-UINT16` | `UINT16` | 29 | UINT16 | 2 | Int(16,unsigned) | PARTIAL (scan/layout only) | 60 |
| `TYPE-UINT8` | `UINT8` | 30 | UINT8 | 1 | Int(8,unsigned) | PARTIAL (scan/layout only) | 60 |
| `TYPE-INT128` | `INT128` | 31 | INT128 | 16 | FixedSizeBinary(16)/Decimal | PLACEHOLDER | 62 |
| `TYPE-DOUBLE` | `DOUBLE` | 32 | DOUBLE | 8 | FloatingPoint(DOUBLE) | PARTIAL (scan/layout only) | 61 |
| `TYPE-FLOAT` | `FLOAT` | 33 | FLOAT | 4 | FloatingPoint(SINGLE) | PARTIAL (scan/layout only) | 61 |
| `TYPE-DATE` | `DATE` | 34 | INT32 | 4 | Date(DAY) | SUPPORTED (Q1 subset) | - |
| `TYPE-TIMESTAMP` | `TIMESTAMP` | 35 | INT64 | 8 | Timestamp(MICROSECOND) | PARTIAL (scan/layout only) | 58 |
| `TYPE-TIMESTAMP_SEC` | `TIMESTAMP_SEC` | 36 | INT64 | 8 | Timestamp(SECOND) | PARTIAL (scan/layout only) | 58 |
| `TYPE-TIMESTAMP_MS` | `TIMESTAMP_MS` | 37 | INT64 | 8 | Timestamp(MILLISECOND) | PARTIAL (scan/layout only) | 58 |
| `TYPE-TIMESTAMP_NS` | `TIMESTAMP_NS` | 38 | INT64 | 8 | Timestamp(NANOSECOND) | PARTIAL (scan/layout only) | 58 |
| `TYPE-TIMESTAMP_TZ` | `TIMESTAMP_TZ` | 39 | INT64 | 8 | Timestamp(MICROSECOND,"UTC") | PARTIAL (scan/layout only) | 58 |
| `TYPE-INTERVAL` | `INTERVAL` | 40 | INTERVAL | 16 | Interval(MONTH_DAY_NANO) | PLACEHOLDER | 59 |
| `TYPE-DECIMAL` | `DECIMAL` | 41 | none(DECIMAL by precision) | n/a (nested or none) | - | PLACEHOLDER | 62 |
| `TYPE-INTERNAL_ID` | `INTERNAL_ID` | 42 | INTERNAL_ID | 16 (SoA 8+8) | Struct(offset,table) or unpublishable | SUPPORTED (Q1 subset) | - |
| `TYPE-UINT128` | `UINT128` | 43 | UINT128 | 16 | FixedSizeBinary(16) | PLACEHOLDER | 62 |
| `TYPE-STRING` | `STRING` | 50 | STRING | variable | Utf8 | SUPPORTED (Q1 subset) | - |
| `TYPE-BLOB` | `BLOB` | 51 | STRING | variable | Binary | PARTIAL (scan/layout only) | 80 |
| `TYPE-LIST` | `LIST` | 52 | LIST | n/a (nested or none) | - | PLACEHOLDER | 75 |
| `TYPE-ARRAY` | `ARRAY` | 53 | ARRAY | n/a (nested or none) | - | PLACEHOLDER | 75 |
| `TYPE-STRUCT` | `STRUCT` | 54 | STRUCT | n/a (nested or none) | - | PLACEHOLDER | 76 |
| `TYPE-MAP` | `MAP` | 55 | LIST | n/a (nested or none) | - | PLACEHOLDER | 76 |
| `TYPE-UNION` | `UNION` | 56 | STRUCT | n/a (nested or none) | - | PLACEHOLDER | 76 |
| `TYPE-POINTER` | `POINTER` | 58 | POINTER | n/a (nested or none) | - | internal | - |
| `TYPE-UUID` | `UUID` | 59 | INT128 | 16 | FixedSizeBinary(16) | PLACEHOLDER | 80 |
| `TYPE-JSON` | `JSON` | 60 | JSON | variable | - | PLACEHOLDER | parked |

Physical types (`TYPE-PHYS-*`, `PhysicalTypeId`):

| fact_id | Physical type | Native code | Fixed width |
|---|---|---:|---|
| `TYPE-PHYS-ANY` | `ANY` | 0 | variable |
| `TYPE-PHYS-BOOL` | `BOOL` | 1 | 1 bit / 1 byte |
| `TYPE-PHYS-INT64` | `INT64` | 2 | 8 |
| `TYPE-PHYS-INT32` | `INT32` | 3 | 4 |
| `TYPE-PHYS-INT16` | `INT16` | 4 | 2 |
| `TYPE-PHYS-INT8` | `INT8` | 5 | 1 |
| `TYPE-PHYS-UINT64` | `UINT64` | 6 | 8 |
| `TYPE-PHYS-UINT32` | `UINT32` | 7 | 4 |
| `TYPE-PHYS-UINT16` | `UINT16` | 8 | 2 |
| `TYPE-PHYS-UINT8` | `UINT8` | 9 | 1 |
| `TYPE-PHYS-INT128` | `INT128` | 10 | 16 |
| `TYPE-PHYS-DOUBLE` | `DOUBLE` | 11 | 8 |
| `TYPE-PHYS-FLOAT` | `FLOAT` | 12 | 4 |
| `TYPE-PHYS-INTERVAL` | `INTERVAL` | 13 | 16 |
| `TYPE-PHYS-INTERNAL_ID` | `INTERNAL_ID` | 14 | 16 |
| `TYPE-PHYS-ALP_EXCEPTION_FLOAT` | `ALP_EXCEPTION_FLOAT` | 15 | decoder-local |
| `TYPE-PHYS-ALP_EXCEPTION_DOUBLE` | `ALP_EXCEPTION_DOUBLE` | 16 | decoder-local |
| `TYPE-PHYS-UINT128` | `UINT128` | 17 | 16 |
| `TYPE-PHYS-STRING` | `STRING` | 20 | variable |
| `TYPE-PHYS-JSON` | `JSON` | 21 | variable |
| `TYPE-PHYS-LIST` | `LIST` | 22 | variable |
| `TYPE-PHYS-ARRAY` | `ARRAY` | 23 | variable |
| `TYPE-PHYS-STRUCT` | `STRUCT` | 24 | variable |
| `TYPE-PHYS-POINTER` | `POINTER` | 25 | variable |

Support sets that the table must replace, because they are today separate per layer (`TYPE-SUPPORT-*`):
- expression: `INTERNAL_ID, BOOL, INT64, STRING, DATE`;
- storage scan: 14 types;
- vector layout: 13 physical types;
- index key: `INT64, DATE(INT32), STRING`.

Change 28's per-row level should replace them. The rows `SUPPORT-LEVEL-IMPLEMENTED/PARTIAL/PLACEHOLDER` (`SupportStatus.java:17`) carry today's level names (see C5).

Java-shaped sketch (illustrative only, not a file; stage numbers are placeholders):

```java
public enum Types {
  //           native physical                width     arrow               level
  BOOL(        22, PhysicalType.BOOL,         1,        ArrowKind.BOOL,     IMPLEMENTED),
  INT64(       23, PhysicalType.INT64,        8,        ArrowKind.INT64,    IMPLEMENTED),
  DATE(        34, PhysicalType.INT32,        4,        ArrowKind.DATE_DAY, IMPLEMENTED),
  TIMESTAMP(   35, PhysicalType.INT64,        8,        ArrowKind.TS_MICRO, PARTIAL),
  STRING(      50, PhysicalType.STRING,       VARIABLE, ArrowKind.UTF8,     IMPLEMENTED),
  INTERNAL_ID( 42, PhysicalType.INTERNAL_ID, 16,        ArrowKind.NONE,     IMPLEMENTED),
  LIST(        52, PhysicalType.LIST,         VARIABLE, ArrowKind.LIST,     PLACEHOLDER),
  // ... one row per LogicalTypeId constant above
}
```

### Proposed `NativeFormat`

Facts with proposed home `NativeFormat` (codecs, index kinds and hash constants, format geometry and polarity, catalog tags, WAL table types, capability levels):

| fact_id | Fact | Value | Flag |
|---|---|---|---|
| `CODEC-UNCOMPRESSED` | native CompressionType::UNCOMPRESSED | 0; SUPPORTED | DUPLICATE |
| `CODEC-INTEGER_BITPACKING` | native CompressionType::INTEGER_BITPACKING | 1; SUPPORTED | DUPLICATE |
| `CODEC-BOOLEAN_BITPACKING` | native CompressionType::BOOLEAN_BITPACKING | 2; SUPPORTED | DUPLICATE |
| `CODEC-CONSTANT` | native CompressionType::CONSTANT | 3; SUPPORTED | DUPLICATE |
| `CODEC-ALP` | native CompressionType::ALP | 4; metadata decoded, pages rejected (UNSUPPORTED) | DUPLICATE |
| `CODEC-MAX-CODE` | highest known native compression code | 4 | DUPLICATE |
| `INDEX-HASH` | native primary-key hash index type name and storage-info width | "HASH"; 8-byte storage info; NATIVE (F2-HASH) | DUPLICATE |
| `INDEX-ART` | native ART index type name and storage-info width | "ART"; 16-byte storage info; NATIVE (F2-ART) | DUPLICATE |
| `INDEX-OPAQUE` | any other (extension) index type | IndexStorageInfo.Opaque; SCAN only | - |
| `INDEX-REBUILT-HASH` | I0 in-memory rebuilt hash index | REBUILT (I0) | - |
| `INDEX-REBUILT-ORDERED` | I0 in-memory rebuilt ordered (ART-equivalent) index | REBUILT (I0) | - |
| `INDEX-CONSTRAINT-PRIMARY` | native IndexConstraintType::PRIMARY | 0 | - |
| `INDEX-CONSTRAINT-SECONDARY_NON_UNIQUE` | native IndexConstraintType::SECONDARY_NON_UNIQUE | 1 | - |
| `INDEX-DEFINITION-BUILTIN` | native IndexDefinitionType::BUILTIN | 0 | - |
| `INDEX-DEFINITION-EXTENSION` | native IndexDefinitionType::EXTENSION | 1 | - |
| `INDEX-ACCESS-NATIVE` | index access mode NATIVE (honest disclosure) | NATIVE | DISAGREE |
| `INDEX-ACCESS-REBUILT` | index access mode REBUILT (honest disclosure) | REBUILT | DUPLICATE |
| `INDEX-ACCESS-SCAN` | index access mode SCAN (honest disclosure) | SCAN | DISAGREE |
| `INDEX-PK-NAME` | native primary-key index name | "_PK" | - |
| `INDEX-NULL-HASH` | hash of a NULL key | 0xFFFFFFFFFFFFFFFF (-1) | DUPLICATE |
| `INDEX-MURMUR-MULTIPLIER` | native murmur64 multiplier for key hashing | 0xd6e8feb86659fd93 | DUPLICATE |
| `INDEX-COMBINE-MULTIPLIER` | native hash-combine multiplier | 0xbf58476d1ce4e5b9 | DUPLICATE |
| `WAL-TABLE-TYPE` | native TableType codes in WAL payloads | UNKNOWN 0, NODE 1, REL 2, FOREIGN 5 | - |
| `WAL-REL-DIRECTION` | native RelDataDirection codes | FWD 0, BWD 1 (invalid 255; binder BOTH 2) | DUPLICATE |
| `SUPPORT-LEVEL-F0` | capability level F0 | F0 (openspec/README.md capability level) | DUPLICATE |
| `SUPPORT-LEVEL-W0` | capability level W0 | W0 (openspec/README.md capability level) | UNPINNED |
| `SUPPORT-LEVEL-F1` | capability level F1 | F1 (openspec/README.md capability level) | UNPINNED |
| `SUPPORT-LEVEL-I0` | capability level I0 | I0 (openspec/README.md capability level) | - |
| `SUPPORT-LEVEL-F2-HASH` | capability level F2-HASH | F2-HASH (openspec/README.md capability level); no Java constant | UNPINNED |
| `SUPPORT-LEVEL-F2-ART` | capability level F2-ART | F2-ART (openspec/README.md capability level); no Java constant | UNPINNED |
| `SUPPORT-LEVEL-Q1` | capability level Q1 | Q1 (openspec/README.md capability level); no Java constant | UNPINNED |
| `FMT-STORAGE-VERSION` | native storage version | 47 | - |
| `FMT-NATIVE-TAG` | pinned native tag | v0.21.1 | DUPLICATE |
| `FMT-MAGIC` | database header magic bytes | 'L','B','U','G' | - |
| `FMT-PAGE-SIZE` | native page size | 4096 | - |
| `FMT-NODE-GROUP-SIZE` | native node-group size (rows) | 131072 (1<<17 rows) | DISAGREE |
| `FMT-CHUNKED-NODE-GROUP-CAPACITY` | native CHUNKED_NODE_GROUP_CAPACITY | min(2048, NODE_GROUP_SIZE) | UNPINNED |
| `FMT-ENDIANNESS` | little-endian byte order of native and Arrow buffers | LITTLE_ENDIAN (one ValueLayout per file, not shared) | DUPLICATE |
| `FMT-PLATFORM` | supported platform (LP64) | x86-64 Linux/POSIX little-endian | UNPINNED |
| `FMT-NULL-MASK-POLARITY` | native null mask polarity and the inversion rule | native bit 1 = NULL; Arrow bit 1 = valid; invert once at decode | DUPLICATE |
| `FMT-BIT-ORDER` | bitmap bit order | LSB-first in little-endian 64-bit words (native NullMask order) | - |
| `FMT-VALIDITY-TAIL` | unused validity tail bits | zeroed before exposure | - |
| `FMT-PAGE-PADDING` | catalog/metadata page padding | trailing bytes of a section page are unverified zero/recycled padding, never interpreted | - |
| `FMT-INVALID-PAGE-IDX` | native INVALID_PAGE_IDX | 0xFFFFFFFF (-1 as int) | - |
| `FMT-INVALID-ID` | native INVALID_TABLE_ID / INVALID_OFFSET / invalid OID / invalid transaction | -1 (UINT64_MAX) | - |
| `FMT-INTERNAL-ID-AOS` | native internalID_t byte layout | 16 bytes AoS: offset u64 then tableId u64 | - |
| `FMT-INT128-WIDTH` | native int128_t width (also UUID) | 16 | - |
| `FMT-BOOL-WIRE` | serialized bool byte values | 0 false, 1 true | - |
| `FMT-HLL-REGISTERS` | HyperLogLog register count / bytes | 64 | DUPLICATE |
| `FMT-EXPRESSION-TYPE-CODES` | native ExpressionType codes (catalog defaults, zone-map predicates) | EQUALS 10..LESS_THAN_EQUALS 15, IS_NULL 50, IS_NOT_NULL 51, PROPERTY 60, LITERAL 70, VARIABLE 90, PARAMETER 100, FUNCTION 110, SUBQUERY 190, CASE_ELSE 200 | DUPLICATE |
| `CATALOG-TAG-NODE_TABLE` | native CatalogEntryType::NODE_TABLE_ENTRY tag | 0 | - |
| `CATALOG-TAG-REL_GROUP` | native CatalogEntryType::REL_GROUP_ENTRY tag | 2 | - |
| `CATALOG-TAG-FOREIGN_TABLE` | native CatalogEntryType::FOREIGN_TABLE_ENTRY tag | 4 | - |
| `CATALOG-TAG-SCALAR_MACRO` | native CatalogEntryType::SCALAR_MACRO_ENTRY tag | 10 | - |
| `CATALOG-TAG-AGGREGATE_FUNCTION` | native CatalogEntryType::AGGREGATE_FUNCTION_ENTRY tag | 20 | UNPINNED |
| `CATALOG-TAG-SCALAR_FUNCTION` | native CatalogEntryType::SCALAR_FUNCTION_ENTRY tag | 21 | UNPINNED |
| `CATALOG-TAG-REWRITE_FUNCTION` | native CatalogEntryType::REWRITE_FUNCTION_ENTRY tag | 22 | UNPINNED |
| `CATALOG-TAG-TABLE_FUNCTION` | native CatalogEntryType::TABLE_FUNCTION_ENTRY tag | 23 | UNPINNED |
| `CATALOG-TAG-COPY_FUNCTION` | native CatalogEntryType::COPY_FUNCTION_ENTRY tag | 25 | UNPINNED |
| `CATALOG-TAG-STANDALONE_TABLE_FUNCTION` | native CatalogEntryType::STANDALONE_TABLE_FUNCTION_ENTRY tag | 26 | UNPINNED |
| `CATALOG-TAG-SEQUENCE` | native CatalogEntryType::SEQUENCE_ENTRY tag | 40 | - |
| `CATALOG-TAG-TYPE` | native CatalogEntryType::TYPE_ENTRY tag | 41 | - |
| `CATALOG-TAG-INDEX` | native CatalogEntryType::INDEX_ENTRY tag | 42 | - |
| `CATALOG-TAG-GRAPH` | native CatalogEntryType::GRAPH_ENTRY tag | 50 | - |
| `CATALOG-TAG-DUMMY` | native CatalogEntryType::DUMMY_ENTRY tag | 100 | - |
| `CATALOG-INTERNAL-OID-START` | native internal catalog set start OID | 1<<63 | - |

### Proposed `Limits`

Facts with proposed home `Limits` (vector capacity, string limits, timeouts, budgets, planner bounds):

| fact_id | Fact | Value | Flag |
|---|---|---|---|
| `LIMIT-VECTOR-CAPACITY` | default vector/batch capacity | 2048 (1<<11) | DUPLICATE |
| `LIMIT-VECTOR-MAX-CAPACITY` | maximum vector capacity | 1_000_000_000 | - |
| `LIMIT-MAX-FIXED-BYTE-WIDTH` | maximum fixed byte width of a layout | 64 | UNPINNED |
| `LIMIT-STRING-INLINE` | native string_t inline/prefix lengths | not defined in Java (native PREFIX_LENGTH 4, INLINED_SUFFIX_LENGTH 8, SHORT_STR 12); execution uses Arrow offsets+data | UNPINNED |
| `LIMIT-MAX-STRING-BYTES` | maximum decoded string length | catalog 1 MiB; WAL 64 KiB; ART prefix 1 MiB; encoded index key 16 MiB | DISAGREE |
| `LIMIT-QUERY-TIMEOUT` | default query timeout | 10 min | - |
| `LIMIT-JOIN-TIMEOUT` | default hash-join build wait | 30 s | - |
| `LIMIT-CODEGEN-COMPILE-TIMEOUT` | default codegen compile timeout | 30 s (unnamed literal) | UNPINNED |
| `LIMIT-STATISTICS-LOCK-WAIT` | planner statistics lock wait | 2 min | UNPINNED |
| `LIMIT-INDEX-LOAD-WAIT` | index load wait | 2 min | - |
| `LIMIT-TASK-POLL` | task poll interval | 20 ms | UNPINNED |
| `LIMIT-QUERY-MEMORY` | default per-query memory limit | 4 GiB | UNPINNED |
| `LIMIT-CREDIT-CHUNK` | max worker credit chunk | 1 MiB | UNPINNED |
| `LIMIT-PAGE-FRAMES` | default page frame count | 64 | - |
| `LIMIT-POOL-RETENTION` | DataChunkPool retention factor | 4 | UNPINNED |
| `LIMIT-JOIN-MAX-ROWS` | hash join table max rows | Integer.MAX_VALUE - 1 | - |
| `LIMIT-JOIN-CHUNK-SHIFT` | default join chunk shift | 14 | UNPINNED |
| `LIMIT-DIRECT-JOIN-DENSITY` | default direct-join density | 4 | UNPINNED |
| `LIMIT-MORSELS-PER-THREAD` | node scan morsels per thread | 8 | UNPINNED |
| `LIMIT-CODEGEN-DEFAULTS` | codegen tiered threshold / cache capacity / max source chars | 2 / 256 / 200000 (unnamed literals) | UNPINNED |
| `LIMIT-CODEGEN-NODES-PER-RUN` | nodes per generated method | 64 | - |
| `LIMIT-PLANNER-DP-LEVEL` | native MAX_LEVEL_TO_PLAN_EXACTLY | 7 | UNPINNED |
| `LIMIT-PLANNER-SUBGRAPHS` | native MAX_NUM_SUBGRAPH | 128 | UNPINNED |
| `LIMIT-PLANNER-PLANS` | native MAX_NUM_PLANS per subgraph | 16 | - |
| `LIMIT-SIP-MIN-EXTEND` | min extend output for probe-to-build SIP | 10000 | UNPINNED |

Notes:
- `LIMIT-CODEGEN-COMPILE-TIMEOUT`, `LIMIT-CODEGEN-DEFAULTS`, and the other `UNPINNED` limits are unnamed literals or constants with no test. Change 29 should name each one and pin it with a unit test.
- `LIMIT-MAX-STRING-BYTES` has no single value: 1 MiB in `CatalogReader`, 64 KiB in `WalPayloadDecoder`, and 16 MiB for an encoded index key. Each is a decoder bound, not an engine limit. Recommendation: keep them `decoder-local` and drop the idea of one string limit, unless native defines one.

### Other DISAGREE facts (not escalated as contradictions)

- **`TYPE-SUPPORT-VECTOR-LAYOUT`.** The layers accept different type sets: `VectorLayouts` admits 13 physical types, the evaluators about 5, and the binder 5 logical types. This is staging, not an error: each layer is ahead of the next. It is the reason for one per-type level in `Types`.
- **`INDEX-ACCESS-NATIVE`/`INDEX-ACCESS-SCAN`.** `storage.IndexAccessMode` is `NATIVE`/`REBUILT`/`SCAN`, while `planner.IndexAccessMode` is `NATIVE`/`REBUILT`. The planner copy is deliberately narrower ("Planner-local because the planner cannot see storage", `planner/IndexAccessMode.java`): `SCAN` means no primary-key scan was chosen. With `common.contract`, one enum serves both.
- **`TYPE-ARROW-FIXED`.** `ArrowVectorView.fieldOf` (`:408`) builds `new ArrowType.Int(layout.byteWidth() * Byte.SIZE, true)`, because `VectorLayout` carries no logical type. DOUBLE, FLOAT, DATE, TIMESTAMP, and the unsigned types would export as signed integers. It is latent: no production caller (Dead code). Change 35 must read the Arrow kind from `Types` before wiring the export.
- **`LIMIT-MAX-STRING-BYTES`:** above.
- The remaining DISAGREE rows are C4 (`FMT-NODE-GROUP-SIZE`), C5 (`SUPPORT-LEVEL-IMPLEMENTED`), and C6 (`TYPE-WIDTH-INT128`, `TYPE-WIDTH-UINT128`, `TYPE-SUPPORT-INDEX-KEY`).



## Agent part: refactoring candidates

The candidates are behavior-preserving and ranked by expected benefit over risk; the maintainer numbers and orders the accepted ones. Each fits one change and adds no capability from a later change. None changes the public API of `main` (`Database`, `Connection`, `PreparedStatement`, `QueryResult`, `DatabaseOptions`), the Arrow export contract, or the Python package. Several remove or rename `support-matrix.json` entries; that file is regenerated, not public API, but each such change should list the removed entries in `CHANGELOG.md`, because `--support-matrix` prints it.

Inputs for changes 28–30 are not REFs. They are the Human part above, `data/defaults.tsv` (change 30's site list and starting allowlist), and the Error Prone result.

### REF-01. Cache unique names and hash codes of bound expressions

- **Evidence:** H5, `data/hot-path-sites.tsv` rows `uncached-uniquename-in-enumeration` and `optional-in-enumeration`.
  - `ScalarFunctionExpression.uniqueName()` (`binder/.../BoundExpression.java:425–427`) concatenates recursively, and its `equals`/`hashCode` (`:451–458`) call it.
  - `PropertyExpression.uniqueName()` (`:290`) concatenates on every call, and its `equals`/`hashCode` (`:332–338`) call it.
  - Join-order enumeration hashes candidate plans that contain these expressions.
- **Scope:** compute `uniqueName` once for `PropertyExpression` and `ScalarFunctionExpression`, the way `NodeExpression`, `RelExpression`, and `AggregateFunctionExpression` already carry it as a component (`:107`, `:174`, `:467`), and use the stored value in `equals`/`hashCode`. In a record that means a private component or a cached field computed in the canonical constructor. Optionally drop the capturing `ifPresent` lambda in `PlanValidator.validateGraphPlan`. Modules: `binder` (and `planner`).
- **Behavior preserved:** unique names are rendered identically, and plans are byte-identical. Tests: `main.binder.BinderOracleCorpusTest`, `BinderScenarioTest`, `BinderAuditAndDeterminismTest`; `main.planner.JoinOrderEnumerationTest`, `PlannerDeterminismTest`, `BenchmarkPlanGoldenTest`; `binder.BinderModelTest`.
- **Risk:** low. The records are immutable, so a stored name cannot go stale. Watch record `equals` semantics: the explicit overrides stay.
- **Estimated diff:** 40–80 LOC.
- **Ordering:** any time. Best before 40, which enlarges enumeration with aggregates. A JMH case under 27 can confirm the gain.

### REF-02. One scalar definition each for the internal-ID hash and key equality

- **Evidence:** H6 F2, F3, F4; `data/oracle-implementations.tsv` rows `unjustified-second-oracle`.
  - `JoinHashTable.idHash` (`processor/.../JoinHashTable.java:122`) types out the formula of `VectorHashFunctions.idHash` (`function/.../VectorHashFunctions.java:408`) again, and build and probe mix the two (`HashJoinBuild.java:377`, `HashJoinProbe.java:607`).
  - `VectorKeyEquality` (`:120–305`) has no agreement check with the comparison oracle.
  - String equality is defined twice (`ScalarFunctions.java:82` vs `StringKernels.java:43`).
- **Scope:**
  - expose one package-public scalar `idHash(tableId, offset)` in `function.hash` and call it from `JoinHashTable`;
  - make `ScalarFunctions` string `EQUALS`/`NOT_EQUALS` call `StringKernels.equals`, or the reverse, and record which in the function spec;
  - add a seeded test showing `VectorKeyEquality` equals the oracle's equality on valid pairs.
  - Modules: `function`, `processor`.
- **Behavior preserved:** hash values are unchanged; this is pinned by the native `hash` records in the expression fixtures and by `function.hash.VectorIdHashTest`. Also `processor.HashJoinTest.everyFlatAndUnflatBuildKeyArrangementHashesLikeTheProbe`, `processor.JoinHashTableTest` (its line 138 must stop using the function under test as its own expectation), `function.hash.VectorKeyEqualityTest`, and `main.expression.ScalarDifferentialTest`.
- **Risk:** low to medium. A hash mistake drops join matches silently, which is the reason to consolidate. The error type on corrupt offsets may change from `IndexOutOfBoundsException` to the `checkRange` exception; state it in the change.
- **Estimated diff:** 60–150 LOC plus about 80 test LOC.
- **Ordering:** before 40 (hash aggregate reuses key hashing and equality) and before 48 (spilled hash-join build).

### REF-03. Close the differential-coverage gaps

- **Evidence:** H6 F6, F7; Contradictions C1.
- **Scope:** in `main.expression.ScalarDifferentialTest`/`Differential`:
  - add flat-flat shapes for every comparison × {STRING, DATE, BOOL, INTERNAL_ID}, flat-flat `AND`, and `IS_NOT_NULL` over INTERNAL_ID (now excluded at `ScalarDifferentialTest.java:152`);
  - run the generated leg under `SpeciesPolicy.of(128)`, `of(256)`, and `of(512)` instead of only `CodegenOptions.defaults()` (`Differential.java:97`).
  - Test-only.
- **Behavior preserved:** no production change. If a new shape fails, that is a real defect for the owning change, not something to tune the test around.
- **Risk:** low. Test time grows by roughly the shape count × 3 species. Keep seed counts bounded.
- **Estimated diff:** 80–200 test LOC.
- **Ordering:** before 49 (SIMD justification relies on this suite) and ideally before 26 counts tests. Moving the suite out of `main` stays with 52/53.

### REF-04. Remove unused production types and members

- **Evidence:** Dead code (confirmed unused), H6 F1.
  - `common.compat.TypeDescriptor`, `common.compat.StableCodes`, and `processor.PhysicalOperatorKind`, with their support entries and their own unit tests;
  - `ColumnPredicate.matchesValue/matchesNull/matchesString` and `ColumnPredicateSet.matches/matchesString` (`storage/.../ColumnPredicate.java:152,167,183`; `ColumnPredicateSet.java:68,78`; no callers, and `matchesString` ignores the operator).
  - Optional: `WalPayloadDecoder.ArrayPayloadReader` (`:409–522`) with its test entry `vectorAt`, if `SerializedValueVectorTest` can reach the same decode through `decode`.
  - `SelectionVector.convertTo` (`:545–663`) is **not** in scope: 21 tests use it as a conversion oracle, and 42 and 51 may need a form conversion. Re-check it at 51.
- **Scope:** `common`, `processor`, `storage`; `support-matrix.json` loses 3 entries.
- **Behavior preserved:** nothing reachable changes. Tests: `ContractCoverage`-based `CommonContractsTest`, `ProcessorContractsTest`, `StorageContractsTest`; `SupportRegistryTest`; `main.SupportMatrixTest`; `storage.NodeScanZoneMapTest` (zone-map pruning stays); the full `check`.
- **Risk:** low. A removed entry is a visible support-matrix change, so record it in `CHANGELOG.md`.
- **Estimated diff:** −350 to −500 LOC.
- **Ordering:** before 28, so `TypeDescriptor`/`StableCodes` do not compete with the new `Types` table. Coordinate with 26's test inventory, because the removed tests disappear from it.

### REF-05. Move test support out of main source sets

- **Evidence:** Dead code (test-only).
  - `common.support.ContractCoverage` has 15 test users and no main caller; its Javadoc calls it "Test-side validation".
  - `common.compat.ser.FormatWriter` is round-trip support for tests, by its Javadoc.
- **Scope:**
  - Move both to `common/src/testFixtures` (same packages), and add `testImplementation(testFixtures(project(":common")))` to the modules that lack it (6 already have it).
  - Remove their support entries, `CommonContracts` `CONTRACT_COVERAGE` and the `FormatWriter` entry if any, since test fixtures are not shipped contracts.
  - Modules: `common`, plus build files of up to 9 modules.
- **Behavior preserved:** the production jar loses two test-only classes. Tests: every `*ContractsTest`, `FormatReaderTest`, `FormatPrimitiveFixturesTest`, `NativeUuidTest`; `main.architecture.DependencyScannerTest` (testFixtures edges are outside the runtime allowlist).
- **Risk:** low. Build-file edits only touch test configurations, and lockfiles may need regeneration through the documented bootstrap.
- **Estimated diff:** 30–80 LOC changed (mostly moves).
- **Ordering:** before 26, so 26 inventories them as test infrastructure, or together with 26.

### REF-06. Take the per-batch and per-row locks out of the unwired kernels and pools before they are wired

- **Evidence:** H5 latent rows (`pool-sync-per-batch`, `write-token-sync-per-batch`, `string-kernel-sync-per-value`); Contradictions C3.
- **Scope:**
  - `WritableRegion.checkWrite` (`common/.../WritableRegion.java:50`): validate the write window once per region and drop the per-row monitor.
  - `DictionaryStringFilter` (`:43,49`): replace the synchronized `HashMap<Integer,…>` encoding cache with a worker-local primitive array sized by the dictionary.
  - `ByteStringView.confirmEncoding` (`:81`) and `BufferLease.slice` (`:95`) per value: confirm once per batch on the owning view.
  - `ValueVector.openWrite/releaseWriteToken` (`:471,494`): once per batch is acceptable only if uncontended. Keep it, but state it in the allocation-budget test.
  - For the pool island (`DataChunkPool`, `ResultSetPool`), the decision belongs with C3: wire it (40 is the first operator with alternating result shapes) or delete it.
  - Modules: `common`, `function` (`processor` if the pools are wired).
- **Behavior preserved:** results are unchanged. Tests: `function.string.StringKernelAllocationBudgetTest`, `StringDifferentialHarnessTest`, `DictionaryAndPolicyTest`, `common.vector.PoolConcurrencyRaceTest`, `DataChunkPoolReuseStressTest`, `processor.ResultSetPoolReuseStressTest`. The race tests guard against losing a needed happens-before edge when a monitor is removed.
- **Risk:** medium (concurrency). Each removed monitor needs its publication edge documented, through scheduler state or queues as AGENTS.md requires.
- **Estimated diff:** 100–250 LOC.
- **Ordering:** after 27 (JMH/JFR harness, to measure), and before 40 (pools), 55 (`DictionaryStringFilter`), and 56 (`StringMorselKernels` flavors), whichever wires them first.

### REF-07. Replace `WalRecord.Visitor` with pattern switches

- **Evidence:** single-implementation interfaces.
  - `WalRecord` is a sealed interface with 16 record variants (`storage/.../wal/WalRecord.java:17`) and also carries a `Visitor<T>` (`:288`) with 17 `accept` overrides.
  - Its only main implementation is `tools.WalInspect$RecordFieldCollector`.
  - The two `instanceof` chains over `WalRecord` (`WalInspector.java:238`, `WalInspect.java:436`) are `hides-exhaustiveness` rows in `data/defaults.tsv`.
  - AGENTS.md: "Avoid … visitor hierarchies where a clear switch is enough."
- **Scope:** delete `Visitor` and the `accept` methods, and rewrite `RecordFieldCollector` and the two chains as exhaustive pattern switches with no `default`. Modules: `storage`, `tools`.
- **Behavior preserved:** WAL inspection output is byte-identical. Tests: `storage.wal.WalRecordTest`, `WalInspectorTest`, `WalReadOnlyArchitectureTest`; `tools.WalInspectTest` (JSON/human renderings against fixtures).
- **Risk:** low. The WAL fixtures pin the output.
- **Estimated diff:** −80 to −150 LOC.
- **Ordering:** before 30, which then has three fewer sites to fix. Independent of 68.

### REF-08. Extract pipeline decomposition from `PhysicalMapper`

- **Evidence:** H2 `PhysicalMapper` (PARTIAL). Lines 873–1115, about 240 LOC, only read the finished operator list, `sinkLayouts`, and `inputFlatChunks`.
- **Scope:** a package-private `PipelineDecomposer.decompose(rootSink, operators, sinkLayouts, inputFlatChunks)` called from `mapRoot` (`:427`). Module: `processor`.
- **Behavior preserved:** pipelines and regions are identical. Tests: `main.pipeline.PhysicalMappingTest`, `PipelineExecutionTest`, `HashJoinPipelineTest`, `MaskConsumerTest`; the `processor` tests; codegen explain goldens.
- **Risk:** low (plan time, no hot path).
- **Estimated diff:** 250–300 LOC moved, net about +20.
- **Ordering:** before 40. Changes 40–51 each add operators to the mapper, and the separation keeps those diffs on the construction side.

### REF-09. Extract the dictionary-string decoder from `Column`

- **Evidence:** H2 `Column` (PARTIAL). Lines 818–1018 hold only the three dictionary child columns (`:66–68`).
- **Scope:** a final `DictionaryStringDecoder` held by `Column`. `Column.scan` keeps its per-batch `form == STRING` branch (`:665`, `:683`) and delegates, so the call sites in `NodeGroupScanState`/`RelTableScanState` stay monomorphic. Do not introduce a `Column` subclass hierarchy. Module: `storage`.
- **Behavior preserved:** decoded bytes, validity, and copy accounting are identical. Tests: `storage.NodeScanFixtureDifferentialTest`, `NodeScanValidityTest`, `NodeScanRangeTest`, `ScanCopyAccountingTest`, `ScanAllocationBudgetTest`, `ColumnOpenValidationTest`, `CsrScanDifferentialTest`.
- **Risk:** medium. It sits on a hot decode path; the allocation-budget test must stay green, and a smoke JMH case (27) should show no regression.
- **Estimated diff:** 220–280 LOC moved, net about +30.
- **Ordering:** after 27 (measurement) and before 54 (publish encoding facts) and 55 (dictionary predicates), which extend exactly this code.

### REF-10. Extract `LogicalTypeFrameReader` from `CatalogReader`

- **Evidence:** H2 `CatalogReader` (PARTIAL).
  - LogicalType frame decoding (`:621–764`, constants `:81–86`) is a general serialization primitive.
  - It has a second production consumer, `StorageMetadataReader.java:229`, so storage metadata depends on the catalog-section reader.
- **Scope:** a static `LogicalTypeFrameReader` in `storage` (same package). It updates the call sites at `CatalogReader.java:179,252,834` and `StorageMetadataReader.java:229`. Module: `storage`.
- **Behavior preserved:** decoded frames are identical. Tests: `storage.CatalogReaderTest`, `StorageMetadataReaderTest`, `NativeCatalogComparisonTest`, `CatalogSnapshotVersionTest`.
- **Risk:** low (open-time, fixture-pinned).
- **Estimated diff:** 150–200 LOC moved.
- **Ordering:** before 28. Change 28 then points one reader at the `Types` table, not two.

### REF-11. Compact the support registry

- **Evidence:** H1.
  - The entries take 2471 initializer lines plus 367 lines that list the same fields again in `all()`.
  - 337 of 387 entries are never referenced as constants.
  - `ParserContracts` already uses a one-line helper form.
  - `CatalogSchema` and `StorageTable` are empty marker interfaces that exist only to carry entry names.
- **Scope:**
  - In each `*Contracts`, declare one ordered `List<SupportEntry>` built with short helpers, and keep named constants only for the 50 entries other code references.
  - Remove the per-field Javadoc, and the two marker interfaces with their entries.
  - Diagnostic IDs stay explicit strings (68 of 387 are hand-shortened).
  - Modules: all 15 with a `*Contracts` class.
- **Behavior preserved:** `support-matrix.json` is byte-identical except for the two removed marker entries. Tests: all `*ContractsTest` (`ContractCoverage` pairing), `SupportRegistryTest`, `main.SupportMatrixTest`, `ProposalPlaceholderAuditTest`, `main.architecture.ArchitectureMapTest`.
- **Risk:** medium. The diff is wide, across every module. It is mechanical but conflicts with any concurrent change that adds entries, so it must run between changes.
- **Estimated diff:** −1300 to −1800 LOC.
- **Ordering:** after 28–29. If the support status moves into the contract surface, the helpers should use it. Before 40, which starts adding entries in volume. `ContractCoverage` must have moved first (REF-05).

### Considered and not proposed

- **Splitting `ValueVector`, `LogicalOperator`, `CodegenTemplates`, `SelectionVector`, or `JoinHashTable`.** H2 rejects each: one state machine or data definition each.
- **The other PARTIAL parts:**
  - `RelTableScanState`'s degree counter needs a page-frame borrowing contract.
  - The `Inspector` JSON family only moves code.
  - `WalPayloadDecoder`'s cursor layer is cold.
  - `VectorHashFunctions`' vector ID kernel is change 49's decision.
  - Revisit them if those changes touch the code anyway.
- **Moving tests out of `main`:** owned by 52/53.
- **Tightening the five unused allowlist edges:** 69–72 need two of them.
- **Merging `graph` or `transaction`:** H3.
- **Package-splitting `storage`/`processor`:** a large move with little behavioral gain, against the package-private design.
- **`PageFile` lease monitor per index page:** left to 32, which redesigns page access under the shared cache.
- **The `JoinPayloads`/`RowBuffer` width defaults that treat unknown widths as 1 byte:** change 30's site list carries them (`closed-primitive`, "default must throw").



## Contradictions

Design D8: each entry quotes both texts and gives a recommended resolution. Nothing is fixed in this change. All are reported to the maintainer before this change is declared complete.

**Maintainer decisions (2026-10-28):**
- C1, C2, C4, and C6 go to the new change `25-1-mid-run-code-polishing` (order-table row 25.1). It also takes the small parts of REF-03 (the differential gaps) and REF-04 (the dead `ColumnPredicate` match methods), plus the `FormatException` fix for unknown index codes.
- C5: `IMPLEMENTED` is used everywhere; `openspec/changes/28-add-contract-type-table/proposal.md` was updated.
- C3: the requirement text is corrected by a MODIFIED delta of `processor/pipeline-runtime` "Bounded result-set reuse" in `25-1-mid-run-code-polishing` (one set per worker and pipeline; pools allowed only without per-batch synchronization). Change 40's proposal now carries the wire-or-delete decision for `ResultSetPool`/`DataChunkPool`.

### C1. Differential coverage requirement vs the seeded suite (main spec vs tests)

- **Spec:** `openspec/specs/codegen/query-specific-simd/spec.md:267`: "Every generated template SHALL be differentially tested against the scalar evaluators and the row reference evaluator over seeded inputs covering nulls, empty and multibyte strings, dates, extreme values, all selection forms, tails, slices, flat and unflat inputs, errors, and multi-worker execution."
- **Tests:**
  - `main/src/test/java/io/github/semyonsinchenko/ladybug4j/main/expression/ScalarDifferentialTest.java:199`: the only flat-only shape is `"only flat inputs"`, `call("LESS_THAN", fi, Shapes.int64(1))` (INT64).
  - The flat-batch template `flatComparison` (`codegen/.../CodegenTemplates.java:709`) for STRING, DATE, BOOL, and INTERNAL_ID is only compiled, in `CodegenTemplatesTest.everyTemplateRendersTrustedSourceAndCompilesUnderEveryPolicy` (`CodegenTemplatesTest.java:127`). Its values are never compared.
  - `ScalarDifferentialTest.java:152`: `if (type != LogicalTypeId.INTERNAL_ID)` excludes `IS_NOT_NULL` over INTERNAL_ID from the seeded suite, although `CodegenTemplatesTest.java:94` generates that template.
  - `Differential.java:97`: `new CodegenBackend(CodegenOptions.defaults())`. The generated leg runs only under the host's default species, so the 128- and 512-bit lane templates are value-checked only on hosts whose preferred size they are.
- **Recommended resolution:** fix the tests, not the spec (REF-03). The requirement is right, and the gaps are on templates that change 49 will be asked to justify.

### C2. Two codec name tables disagree on code 4 (contract fact vs contract fact)

- `storage/src/main/java/io/github/semyonsinchenko/ladybug4j/storage/Codecs.java:47–55`: `name(int compressionCode)` maps 0–3 and then `default -> "COMPRESSION<" + compressionCode + ">"`, so code 4 renders as `COMPRESSION<4>`.
- `storage/src/main/java/io/github/semyonsinchenko/ladybug4j/storage/StorageMetadata.java:217–225`: `compressionName()` maps `case 4 -> "ALP";`.
- The same native codec renders differently depending on which report path prints it: the inspector's metadata section, or a codec-rejection diagnostic.
- **Recommended resolution:** change 29's `NativeFormat` codec table becomes the one source of codec IDs and names, including ALP(4) as known-but-unsupported until change 61, and both methods read it. Until then, do nothing, because only the diagnostic text differs.

### C3. "Bounded pool" requirement vs per-worker allocation (main spec vs code)

- **Spec:** `openspec/specs/processor/pipeline-runtime/spec.md:144`: "Each worker SHALL reuse its result sets and vectors from a bounded pool for the whole pipeline."
- **Code:** `processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/Task.java:224–231` allocates the worker's result set and chunks directly, once per worker and pipeline: `resultSet = ResultSet.create();` … `DataChunk.create(SystemConfig.DEFAULT_VECTOR_CAPACITY, context.governor(), scope)`.
- `processor.ResultSetPool` and `common.vector.DataChunkPool` implement the bounded pool, and `support-matrix.json` marks them `IMPLEMENTED`. But no production code reaches them: they form an unreachable island in `data/dead-code.tsv`.
- The scenario under the requirement (steady-state allocation budget) is still met, because the per-worker set is reused across batches. The mechanism the requirement names is not the one that runs.
- **Recommended resolution:** amend the requirement text in the change that next touches pipeline allocation (40 is the first with several result shapes per worker) to "reuses one bounded set of result sets and vectors per worker for the whole pipeline". That change then either wires `ResultSetPool` or deletes the pool island (REF-06). Do not edit the main spec outside a change.

### C4. Published geometry text says "pages" where native and the code count rows (support claim vs code)

- `storage/src/main/java/io/github/semyonsinchenko/ladybug4j/storage/StorageContracts.java:507`, published as `support-matrix.json:2946`: `"v0.21.1 release geometry: 4096-byte pages, 2048-slot vectors, 131072-page node groups"`. The same wording is in `SystemConfig.java:5`.
- **Code:** `SystemConfig.java:20` `NODE_GROUP_SIZE = 131072`, used as a row count. For example `NodeGroupCollection.java:39`: `long groupIndex = offset / SystemConfig.NODE_GROUP_SIZE;`. Native `NODE_GROUP_SIZE` is `1 << 17` rows.
- **Recommended resolution:** correct both prose strings to "131072-row node groups" in change 29, when `NODE_GROUP_SIZE` moves to `NativeFormat`. That regenerates one `supportedScope` string (list it in `CHANGELOG.md`). The behavior is right; only the published text is wrong.

### C5. Support-level names: change 28's proposal vs the code

- `openspec/changes/28-add-contract-type-table/proposal.md:18`: "Ladybug4j support level (`SUPPORTED`, `PARTIAL` or `PLACEHOLDER`)".
- `common/src/main/java/io/github/semyonsinchenko/ladybug4j/common/support/SupportStatus.java:17` onward: `IMPLEMENTED, PARTIAL, PLACEHOLDER`. These names are published as the `status` of all 387 `support-matrix.json` entries.
- **Recommended resolution:** change 28 reuses `SupportStatus` and its published name `IMPLEMENTED`, and its proposal is reworded. A second level vocabulary with a different word for the same level would make `support-matrix.json` and `Types` disagree. If a distinct per-type level is intended, the proposal should say why it differs from the contract-level status. This is the maintainer's call before 28 starts.

### C6. Index-key widths disagree with the type widths (contract fact vs contract fact)

- `storage/src/main/java/io/github/semyonsinchenko/ladybug4j/storage/IndexKeyType.java:51–57` `fixedWidthOf`: `case 2, 6, 11, 14, 17 -> 8;` and `default -> 0;`.
  - Physical code 17 is `UINT128` (`PhysicalTypeId.java`), whose width is 16 in `CastRules.fixedSize`.
  - Code 10 (`INT128`, 16 in `Int128` and `CastRules`) falls into `default -> 0`, meaning variable width.
  - Code 14 (`INTERNAL_ID`) gets 8: the on-disk offset width, not the 16-byte in-memory pair.
- `IndexKeyType.java:42`: `case PHYSICAL_INT32 -> DATE;`. Every physical INT32 key is labeled `DATE`, so INT32 and DATE keys are not distinguished.
- **Impact today:** none observed. Only INT64, DATE, and STRING keys are supported, and the other descriptors are built unsupported (`IndexKeyType.java:43–46`). They are diagnostic, and wrong.
- **Recommended resolution:** change 28 derives `fixedWidthOf` from `Types`. INT32 keys get their own descriptor when change 60 adds integer widths. Not fixed here.



## Inventory

### LOC per module

Source: `data/loc.tsv` (per module, source set, and package) and `data/loc-files.tsv` (per file). The raw totals equal `wc -l` over the same files for all 39 module/source-set pairs (checked by a loop over `find … | xargs cat | wc -l`).

| Module | Main raw | Main code | Main comment | Test raw (test+fixtures) | Main packages |
|---|---:|---:|---:|---:|---:|
| storage | 20187 | 15952 | 2609 | 21813 | 2 |
| processor | 10972 | 8429 | 1606 | 6570 | 1 |
| common | 10604 | 7266 | 2424 | 10353 | 8 |
| planner | 6622 | 5107 | 851 | 1985 | 1 |
| codegen | 5951 | 4791 | 753 | 3062 | 2 |
| function | 4905 | 3856 | 623 | 4434 | 5 |
| optimizer | 3481 | 2695 | 506 | 26 | 1 |
| binder | 3425 | 2619 | 449 | 169 | 1 |
| parser | 2370 | 1800 | 309 | 1974 | 3 |
| expression | 2093 | 1570 | 309 | 1660 | 1 |
| tools | 1556 | 1386 | 77 | 474 | 1 |
| main | 1522 | 1101 | 283 | 16090 | 1 |
| catalog | 1343 | 830 | 336 | 276 | 1 |
| transaction | 229 | 112 | 85 | 151 | 1 |
| graph | 61 | 22 | 30 | 26 | 1 |
| spike | 0 | 0 | 0 | 1144 | 0 |
| **total** | 75321 | 57536 | 11250 | 70207 | 30 |

JMH sources (`jmh` source set, 1269 raw lines in 5 modules) are listed in `data/loc.tsv` and not in the table. Two observations:
- `storage` holds 87 main files in two packages (`storage`, `storage.wal`), and `processor` 67 files in one. Native Ladybug splits these trees (`storage/{buffer_manager,compression,index,table,wal,stats}`, `processor/operator/...`). No REF proposes a package split: 25 of the 86 top-level `storage` types are package-private and depend on that visibility, so a split is a large move with little behavioral gain.
- Comment density is highest in `common` (23 % of raw lines) and `catalog` (25 %), in line with their role as documented contracts.

### Types

Source: `data/types.tsv` (1670 class files from `javap -v -p -c`; javac switch-map holders are marked `synthetic`).

| Module | Top-level types | public / package | Nested public/package/private/anonymous | Interfaces | Sealed | Records | Enums |
|---|---:|---:|---|---:|---:|---:|---:|
| storage | 86 | 61 / 25 | 73/13/11/0 | 13 | 2 | 74 | 12 |
| processor | 66 | 54 / 12 | 7/12/16/12 | 6 | 1 | 15 | 5 |
| common | 64 | 58 / 6 | 6/1/0/0 | 2 | 1 | 11 | 11 |
| planner | 47 | 38 / 9 | 31/1/0/0 | 4 | 2 | 36 | 13 |
| parser | 44 | 38 / 6 | 205/0/0/0 | 5 | 3 | 26 | 7 |
| function | 37 | 36 / 1 | 12/0/2/0 | 2 | 0 | 10 | 11 |
| binder | 33 | 22 / 11 | 13/5/0/0 | 3 | 3 | 25 | 0 |
| optimizer | 29 | 10 / 19 | 9/0/1/0 | 1 | 0 | 9 | 3 |
| codegen | 27 | 12 / 15 | 13/9/6/0 | 2 | 1 | 16 | 11 |
| expression | 25 | 13 / 12 | 4/0/0/0 | 3 | 2 | 2 | 1 |
| catalog | 17 | 17 / 0 | 27/0/0/0 | 4 | 3 | 31 | 2 |
| main | 13 | 13 / 0 | 1/0/0/0 | 0 | 0 | 1 | 0 |
| transaction | 5 | 5 / 0 | 0 | 2 | 0 | 0 | 0 |
| tools | 4 | 4 / 0 | 0/10/1/0 | 1 | 0 | 0 | 0 |
| graph | 3 | 3 / 0 | 0 | 2 | 0 | 0 | 0 |

384 of 500 main top-level types are public. Much of this is required, not accidental: `ContractCoverage` demands one support entry per public top-level type, and cross-module use needs `public` because the project uses no JPMS modules. The 205 public nested types in `parser` are ANTLR-generated parser contexts.

Spot checks against source (task 1.3), all matching:
- `binder.BoundExpression`: `sealed interface`, six permitted records (`BoundExpression.java:27`).
- `binder.BoundExpression$LiteralExpression`: nested public record (`:343`; nested in an interface, so implicitly public).
- `binder.BinderScope`: package-private final class (`BinderScope.java:13`).
- `codegen.CodegenTemplates$RunWriter`: private nested final class (`CodegenTemplates.java:143`).
- `catalog.LogicalTypeFrame$ExtraTypeInfo$None`: nested enum (`LogicalTypeFrame.java:28`).
- `binder.ConstantFolder$1`: `ACC_SYNTHETIC` switch-map holder, correctly not counted as an anonymous class.

### Interfaces with exactly one implementation

Source: `data/single-impl-interfaces.tsv`. A lambda or method reference counts as an implementation (from `invokedynamic` call sites), and test implementations are counted separately.

| Interface | Main implementation | Test impls | Verdict |
|---|---|---:|---|
| `binder.BoundStatement` (sealed) | `BoundRegularQuery` | 0 | keep: native statement family; 79 adds `CALL` |
| `parser.Statement` | `query.RegularQuery` | 0 | keep: same family on the AST side |
| `parser.query.ReadingClause` (sealed) | `MatchClause` | 0 | keep: 64 (UNWIND) adds the second permit |
| `parser.antlr.CypherVisitor` | `CypherBaseVisitor` | 0 | generated by ANTLR; not hand code |
| `codegen.CompiledStage` | `RegionCompilation$DroppingStage` | 0 | keep: Janino-generated classes implement it at runtime |
| `planner.PlanCostModel` | `optimizer.NativeCostModel` | 4 | keep: module boundary plus test seam |
| `storage.StorageIndex$Visibility` | lambda in `NodeTable` | 3 | keep: test seam |
| `transaction.Transaction` | `ReadOnlyTransaction` | 3 | keep: test seam; write transactions parked |
| `catalog.CatalogSchema` | `Catalog` | 0 | **ceremony**: empty marker `public interface CatalogSchema {}` (`CatalogSchema.java:13`); no code uses it as a type (REF-11) |
| `storage.wal.WalRecord$Visitor` | `tools.WalInspect$RecordFieldCollector` | 1 | **ceremony**: a visitor over a sealed interface with 16 records (`WalRecord.java:17,288`); a pattern switch replaces it (REF-07) |

Empty marker interfaces in main code, found by `grep -E 'interface \w+ \{\}'`: `CatalogSchema`, `StorageTable` (3 implementers, never used as a type), and the placeholders `GraphEntry`, `GraphPath`, `WriteAheadLog`, `Shell`, `Mvcc`, `StorageIndex.{Insert,Delete,Update}State`. The placeholders are required by the placeholder policy. `CatalogSchema` and `StorageTable` exist only to carry a support-entry name.

### Fan-in and fan-out

Source: `data/fan.tsv` (main code; nested classes fold into their top-level class; `fan_in_test` counts test classes) and `data/class-edges.tsv` (7347 edges).

| Highest fan-in (main) | in / out | Highest fan-out (main) | in / out |
|---|---|---|---|
| `common.support.SupportEntry` | 79 / 2 | `processor.PhysicalMapper` | 1 / 80 |
| `common.support.UnsupportedFeatureException` | 66 / 1 | `binder.QueryBinder` | 1 / 39 |
| `common.compat.ser.FormatException` | 55 / 0 | `binder.ExpressionBinder` | 5 / 38 |
| `common.memory.MemoryScope` | 51 / 7 | `planner.PlanValidator` | 4 / 36 |
| `binder.BoundExpression` | 48 / 9 | `processor.HashJoinProbe` | 1 / 36 |
| `common.memory.MemoryGovernor` | 47 / 4 | `codegen.GeneratedRegionState` | 2 / 34 |
| `common.vector.ValueVector` | 45 / 20 | `main.Connection` | 1 / 34 |
| `common.support.Placeholder` | 42 / 3 | `parser.Transformer` | 1 / 34 |

The highest-fan-in package is `common.support` (18 packages depend on it); the registry types are the most widely shared code in the tree.

**Module edges (task 1.4).** `data/module-edges.tsv` compares three sets per module: the allowlist in `main/src/test/resources/dependency-edges.json`, the `implementation(project(...))` edges in each `build.gradle.kts`, and the edges derived from main bytecode. The bytecode edges equal the declared Gradle edges exactly (52 of 52), and none is outside the allowlist. Five allowlist entries are neither declared nor used: `function→catalog`, `graph→catalog`, `graph→storage`, `processor→graph`, and `storage→function`. The allowlist is a default-deny upper bound (its own `comment` field says so), so this is not a contradiction. `processor→graph` and `graph→storage` will be needed by 69–72; no REF proposes tightening.

### Dead code

Source: `data/dead-code.tsv`. A candidate is a main top-level type that either has no inbound class edge from other main code, or cannot be reached over main-to-main edges from the entry points. The entry points are the public API of `main`, the CLI `main` methods, and `codegen.runtime`, which generated Janino source imports. The second test catches islands of types that only reference each other. Each candidate was checked by grep over `*/src/main` (including the string templates in `CodegenTemplates`), resources, and build files; verdicts are in `scripts/judgments/dead-code.tsv`.

- **36 candidates:** 23 test-only reachable, 7 unreferenced, 5 unreachable islands, and 1 CLI entry.
- **Dropped, 22:**
  - 17 placeholders. `jdeps` sees no edge because the `*Contracts` classes name them by string. The placeholder policy requires them. `storage.wal.WalReplayPlan` is the companion description of the `WalReplayer` placeholder.
  - `codegen.runtime.DateOps` and `VectorOps`: generated Janino source imports them (`CodegenTemplates.java:111,115`). `VectorOps` has no direct unit test.
  - `parser.antlr.CypherBaseVisitor`: ANTLR output.
  - `main.Launcher`: the `mainClass` of the distribution.
- **Confirmed, 14:**
  - Test support in main: `common.support.ContractCoverage` (15 test users; Javadoc calls it "Test-side validation") and `common.compat.ser.FormatWriter` (round-trip test support, by its Javadoc) (REF-05).
  - Unused: `common.compat.TypeDescriptor` (superseded stage-02 type identity), `common.compat.StableCodes` (lookup helpers used only by tests), `processor.PhysicalOperatorKind` (coarse vocabulary next to `PhysicalOperatorType`) (REF-04). All three are still `IMPLEMENTED` in `support-matrix.json`.
  - Built ahead of a consumer: `common.vector.ArrowVectorView` (35), `common.vector.Compaction`, `function.aggregate.CountInputs` (40), `function.string.DictionaryStringFilter` (55), `function.string.StringMorselKernels`. They are tested, but no production path calls them (see H6, F8).
  - Unwired island: `common.vector.DataChunkPool`, `common.vector.PooledBatch`, `processor.ResultSetPool`, `processor.PooledResult`. `Task.runWorker` allocates one `ResultSet` and its `DataChunk`s per worker directly (`Task.java:224–231`); see Contradictions C3.
  - The support entries of the built-ahead and unwired types say `IMPLEMENTED` with a component-level scope (for example `ResultSetPool`: "bounded result-slot reuse on the common chunk-pool slot protocol"). The claims are true of the class but say nothing about whether a query uses it.
- **Dead members found during the class breakdowns** (not type-level, so not in the TSV):
  - `ColumnPredicate.matchesValue/matchesNull/matchesString` and `ColumnPredicateSet.matches/matchesString` (H6 F1);
  - `SelectionVector.convertTo` (`SelectionVector.java:545–663`, 21 test callers, no main caller);
  - `WalPayloadDecoder.ArrayPayloadReader` (`:409–522`), which exists only for the test entry `vectorAt`.

### Placeholders that no change references

Source: `data/placeholders-unreferenced.tsv` (14 rows) and `data/placeholders-all.tsv` (all 52 `PLACEHOLDER` entries, each with the proposals its keyword regex matched and the owning change chosen by hand).

- **Unreferenced (14).** All are write-path or extension features that `openspec/README.md` lists as parked:
  - `catalog.CatalogDdl`, `catalog.CatalogTransactions`, `main.DdlExecution`, `main.WritePath`, `storage.WritePath`, `storage.CheckpointApplication`, `transaction.Mvcc`, `parser.UnsupportedStatements`;
  - `catalog.ExtensionTypes`, `function.ExtensionFunctions`, `optimizer.ForeignJoinPushDownOptimizer`, `processor.SecondaryIndexScan`;
  - `function.ArbitraryUserFunctions`;
  - plus one read-path operator: `processor.CountRelTable`. This is the native count over a rel table without a scan, and no change names it.
- **Owned only by topic (8).** No proposal names these, so the owning change must remember to retire them:
  - `optimizer.{AggKeyDependency,GroupKeyPredicatePushDown}Optimizer` (40), `OrderByPushDownOptimizer` (42), `UnwindDedupOptimizer` (64), `CorrelatedSubqueryUnnestSolver` (67);
  - `binder.UnsupportedCasts` (57–62);
  - `expression.{LambdaParam,ListLambda}Evaluator` (75);
  - `common.NestedVectors` (75–76).
- **Owner withdrawn.** `tools.Shell` was the subject of the withdrawn stage 23. The Python CLI/TUI (36–38) replaces it, so the Java placeholder has no owner.

### Test location vs tested module

Source: `data/test-location.tsv` (268 test classes; the tested module is the module of the main class whose name matches the test, else the module with most referenced main classes, ignoring `common` when others exist).

- 223 `ok`, 45 `MISMATCH`.
- 37 of the mismatches are in `main`. They test `planner` (22), `binder` (7), `processor` (4), `optimizer` (3), and `function` (1); for example `main.planner.JoinOrderEnumerationTest`, `main.binder.BinderScenarioTest`, and `main.planner.CardinalityEstimatorTest` (the name matches `optimizer.CardinalityEstimator`). None uses the public `Database`/`Connection` API.
- The other 8: `codegen` tests of `processor`/`function` helpers (2), `planner.SemiMaskTest` (1, references storage masks), `spike` tests (3, a feasibility module), and `storage` tests of catalog decoding (2) that need the storage fixtures.

## Hypotheses

### H1. Registry ceremony

**Verdict: PARTIAL.** The registry is data written as Java. It is not code-heavy logic, and it could be about half as long.

Source: `data/registry.tsv` (per `*Contracts` class and `SupportMatrix`; code lines only, comments and blanks excluded) and `data/registry-entries-outside-contracts.tsv`.

| Measure | Value |
|---|---:|
| Registry classes (15 `*Contracts` + `SupportMatrix`) | 4153 raw lines |
| Support entries declared as `static final SupportEntry` fields | 343 (+5 `SUPPORT` fields in `CsrGroup`, `CsrPlaceholders`, `RelGroup`, `RelTable`, `RelTableScanState`) |
| Entries built inline in lists (`ParserContracts` 25, `OptimizerContracts` 19) | 44 |
| Entries in `support-matrix.json` | 387 (314 IMPLEMENTED, 21 PARTIAL, 52 PLACEHOLDER) |
| Code lines inside entry initializers (data) | 2471, about 7.2 per field entry |
| Code lines re-listing the same fields in `all()` | 367 |
| Other code lines (imports, class shells, helpers) | 435, of which `SupportMatrix` 75 |
| Distinct `XxxContracts.FIELD` constants referenced from other main code | 50, in 56 files |

The evidence:
- The data dominates: 2838 of 3273 code lines are entries or their listing. The listing repeats every field name a second time by hand, and `ContractCoverage` (test-side) is what catches an omission.
- Only 50 of the 387 entries are used as Java constants. Examples: `StorageContracts.STORAGE_INDEX` (9 references) and `CatalogContracts.CATALOG_DDL` (4), passed to `UnsupportedFeatureException`. The other 337 exist only to be serialized.
- `ParserContracts` already uses a compact helper form, `ast("ReturnClause", "LBJ-parser-return-clause")` (`ParserContracts.java:100`). That is one line per entry where other classes use seven or more.
- 319 of 387 diagnostic IDs equal `LBJ-<area>-<kebab(contract)>`. The other 68 are hand-shortened, for example `LBJ-binder-exception` for `BinderException`. IDs are stable public diagnostics, so they stay explicit data and must not be derived.
- `SupportMatrix` (`main/SupportMatrix.java`, 75 code lines) is only a deterministic serializer over the in-memory registry. Reading a data table instead would remove the compile-checked constants that the 50 throw sites use, and the `ContractCoverage` pairing of public types with entries. It is not worth it.
- Two empty marker interfaces exist only to carry an entry name: `CatalogSchema` and `StorageTable` (see the Types section).

The breakdowns of `StorageContracts` and `CommonContracts` under H2 count Javadoc lines as data too, so their data/code splits (589/66 and 546/62 lines) are larger than the code-line counts here; `data/registry.tsv` is the reproducible measure.

What would shrink it without losing checks: keep the entries in Java, declare the unreferenced ones inline in one ordered list per module (the parser form), and keep named constants only for the 50 that code references. That removes the duplicate listing and most per-field Javadoc (REF-11).

### H2. Oversized classes

**Verdict: PARTIAL.** 21 main classes exceed 600 raw lines (`data/large-classes.tsv`): the 8 named in the proposal and 13 more. Verdicts:
- **REJECTED, 14 (one coherent state machine or data definition):** `ValueVector`, `LogicalOperator`, `CodegenTemplates`, `PlanValidator`, `Transformer`, `SelectionVector`, `HashJoinProbe`, `GeneratedRegionState`, `StorageContracts`, `CardinalityEstimator`, `StageIR`, `JoinHashTable`, `StorageMetadataReader`, `CommonContracts`.
- **PARTIAL, 7 (one separable part each):** `Column`, `PhysicalMapper`, `Inspector`, `RelTableScanState`, `CatalogReader`, `WalPayloadDecoder`, `VectorHashFunctions`.
- **CONFIRMED (independent responsibilities throughout): none.**

The PARTIAL parts that are worth a change are `Column`'s dictionary-string decoder, `PhysicalMapper`'s pipeline decomposition, and `CatalogReader`'s LogicalType frame reader (REF-09, REF-08, REF-10). The rest are low value: `Inspector`'s JSON family, `WalPayloadDecoder`'s cursor layer, `VectorHashFunctions`' vector ID kernel (which change 49 decides on anyway), and `RelTableScanState`'s degree counter (which shares page frames, so a split needs a borrowing contract).

| Class | Module | Raw | Code | Methods | Fields | Nested | Fan-in main/test | Fan-out | Verdict |
|---|---|---:|---:|---:|---:|---:|---|---:|---|
| `ValueVector` | common | 1525 | 1149 | 94 | 32 | 1 | 45/86 | 20 | REJECTED |
| `Column` | storage | 1319 | 1105 | 39 | 19 | 3 | 7/7 | 23 | PARTIAL |
| `PhysicalMapper` | processor | 1240 | 1081 | 41 | 8 | 5 | 1/3 | 80 | PARTIAL |
| `LogicalOperator` | planner | 1197 | 953 | 8 | 0 | 20 | 42/34 | 17 | REJECTED |
| `CodegenTemplates` | codegen | 1176 | 1070 | 7 | 9 | 2 | 3/2 | 7 | REJECTED |
| `Inspector` | tools | 1031 | 955 | 5 | 0 | 7 | 2/1 | 16 | PARTIAL |
| `RelTableScanState` | storage | 1002 | 838 | 36 | 45 | 0 | 4/15 | 30 | PARTIAL |
| `CatalogReader` | storage | 1000 | 881 | 28 | 21 | 0 | 3/15 | 19 | PARTIAL |
| `PlanValidator` | planner | 832 | 701 | 35 | 3 | 2 | 4/11 | 36 | REJECTED |
| `Transformer` | parser | 758 | 668 | 48 | 5 | 0 | 1/0 | 34 | REJECTED |
| `SelectionVector` | common | 747 | 552 | 36 | 13 | 1 | 30/38 | 10 | REJECTED |
| `HashJoinProbe` | processor | 685 | 590 | 9 | 13 | 4 | 1/2 | 36 | REJECTED |
| `GeneratedRegionState` | codegen | 684 | 608 | 22 | 36 | 2 | 2/3 | 34 | REJECTED |
| `StorageContracts` | storage | 673 | 531 | 2 | 61 | 0 | 19/1 | 7 | REJECTED |
| `WalPayloadDecoder` | storage | 673 | 573 | 13 | 13 | 4 | 1/3 | 8 | PARTIAL |
| `CardinalityEstimator` | optimizer | 666 | 518 | 33 | 11 | 3 | 7/3 | 17 | REJECTED |
| `StageIR` | codegen | 659 | 511 | 27 | 9 | 12 | 10/8 | 11 | REJECTED |
| `JoinHashTable` | processor | 650 | 537 | 28 | 38 | 3 | 4/3 | 17 | REJECTED |
| `VectorHashFunctions` | function | 635 | 530 | 28 | 7 | 1 | 4/4 | 10 | PARTIAL |
| `StorageMetadataReader` | storage | 634 | 556 | 20 | 9 | 0 | 3/13 | 15 | REJECTED |
| `CommonContracts` | common | 627 | 501 | 2 | 57 | 0 | 3/1 | 2 | REJECTED |

Methods and fields are top-level members from `javap -p`; nested types are counted as class files. The responsibility breakdowns follow, in table order.

#### `ValueVector` (common, 1525 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Construction / adoption | 89–378 | `allocate`, `adoptBuffers`, `validateAdoptedContent` | all owners, leases, segments, `nulls` |
| Window, write tokens, views | 379–731 | `setBaseAndCount`, `openWrite`, `view`, `openWriteView`, `checkedView`, `clearPublicationTail` | `base`, `count`, `writeTokenLock`, `writeTokens`, all segments, `nulls` |
| Checked typed / null access | 732–873 | `getInt`..`setDouble`, `getBoolean`, `isNull`, `setNull` | `value`, `validity`, `base`, `nulls` |
| Internal-ID components | 874–1021 | `tableIdAt`, `offsetAt`, `copyIds`, `importNativeAos`, `importNativeNullMask` | `tableIds`, `idOffsets`, `validity` |
| UTF-8 append + growth | 1022–1232 | `appendUtf8`, `reserveUtf8`, `commitUtf8`, `ensureDataCapacity` | `offsets`, `value`, `valueOwner`, `valueLease`, `utf8Cursor`, `utf8ReservedEnd` |
| Slice / reset / close | 1233–1391 | `slice`, `resetForReuse`, `close`, `closeLeases`, `leaseAndCache`, `ensureOpen` | every lease/segment, `closed`, `poolGuard`, `poolGeneration` |
| Pool shell wiring | 1392–1464 | `attachPoolGuard`, `freshBorrowShell`, `hasExtraAuthority` | `poolGuard`, `poolGeneration`, all owners/leases |
| Static helpers | 1465–1525 | `rejectUnsupported`, `newOwner`, `getBit`/`setBit` | none |

**Split assessment:** The groups all read and write one set of owner/lease/segment triples (ValueVector.java:57–75). The lifecycle groups (`closeLeases` 1319, `leaseAndCache` 1364, borrow-shell copy constructor 1409) touch every one of them, and UTF-8 growth swaps `valueOwner`/`valueLease`/`value` in place (1179–1218). So the state is not independent. A per-layout split (for example `Utf8Vector`, `InternalIdVector`) would bring back the subclass hierarchy that the class Javadoc rules out ("one concrete closeable metadata shell ... with no subclass hierarchy", lines 18–19). It would also make the 45 main-source callers' call sites polymorphic. A helper `Utf8Appender` would have to mutate the vector's private value-buffer fields, so it would only move about 200 LOC. Hot kernels already go through `VectorView` (lines 38–42), so the size of this class does not cost anything per row. This is one coherent buffer-shell state machine (open, write window, slice, borrow generation, close).

#### `Column` (storage, 1319 raw LOC) — Verdict: PARTIAL

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Open / codec pairing (mostly static) | 77–537 | `open` (x2), `openInternalId`, `openSingle`, `layoutOf`, `pairing`, `openSegments` | constructor sets all; `dictionary*` built at 174–242 |
| Metadata / zone maps | 538–633 | `layout`, `pageCount`, `zoneMapProvesIrrelevant`, `mergedBound`, `nullConstantBit` | `segments`, `form` |
| Fixed-width / bool / ID run decode | 634–817 | `requireSegment`, `scan` (x2), `decodeRun`, `fillTableIds`, `decodeTo`, `valueAt` | `segmentArray`, `lastSegment`, `form`, `valueWidth`, `signed`, `commonTableId` |
| String dictionary decode | 818–1018 | `scanStrings`, `copyStrings`, `resolveDenseRanges`, `resolveSparseRanges`, `validateOffsets` | `dictionaryIndex`, `dictionaryOffset`, `dictionaryData`, `scratch`, `metrics`, `STRING_DENSE_SPAN_FACTOR` |
| Raw bytes body (dictionary data) | 1019–1050 | `copyBytes` | `segments`, `frames` |
| `Segment` (nested) | 1051–1319 | `decodeValues`, `decodeBooleans`, `decodeNulls`, `decodeOne`, `skippableBy` | own `data`, `codec`, `nullCodec`, `frames` |

**Split assessment:** The separable part is the string dictionary path, 818–1018, about 200 LOC. Its state is only the three child `Column`s (`dictionaryIndex/Offset/Data`, 66–68, set at 188–193), and it uses the parent only through `requireSegment`/`writeValidity`. It could become a final `DictionaryStringDecoder` held by `Column`, which matches native `DictionaryColumn`/`StringColumn`. That keeps `Column.scan` monomorphic: the existing per-batch `form == STRING` branch (665, 683) would just delegate. Do not use a subclass, because a `Column`/`StringColumn` hierarchy would make the `scan` call sites in `NodeGroupScanState`/`RelTableScanState` bimorphic. The core (open, segment chain, run decode, `Segment`) is one coherent decoder over one segment chain. Moving the static factory (about 460 LOC) to its own file would only move code. Callers do not change (all 7 users are in `storage`).

#### `PhysicalMapper` (processor, 1240 raw LOC) — Verdict: PARTIAL

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Entry | 76–121 | `map` (x2) | `storage` |
| Pre-construction validation | 122–415 | `rejectDeferred`, `rejectHashJoin`, `resolveMaskers`, `rejectScan`, `requirePlannedAccessMode`, `rejectExtend` | `storage`, `maskerTargets`, `maskerDirections` |
| Operator construction | 416–872 | `mapRoot`, `register`, `build`, `nodeScan`, `extend`, `hashJoin`, `semiMasker`, `projection`, `collector` | `operators`, `sinkLayouts`, `mappedTargets`, `maskerTargets`, `maskerDirections`, `inputFlatChunks`, `storage` |
| Pipeline DAG decomposition | 873–991 | `Draft`, `pipelines`, `draft`, `order` | `operators`, `sinkLayouts` (read only) |
| Expression-stage regions | 992–1115 | `expressionStages`, `RegionDraft`, `collectReferences` | `inputFlatChunks` (read only) |
| Storage lookup / predicate helpers | 1116–1240 | `relScans`, `nodeColumn`, `relColumn`, `columnPredicate` | `storage` |

**Split assessment:** Validation and construction share the masker maps (`maskerTargets` 225 and 695, `maskerDirections` 226 and 724) and follow native `PlanMapper` (Javadoc 47–58). Keep them together. Pipeline decomposition plus expression regions (873–1115, about 240 LOC) only read the finished operator list, `sinkLayouts`, and `inputFlatChunks` (899, 980, 1005). It could become a `PipelineDecomposer.decompose(rootSink, operators, sinkLayouts, inputFlatChunks)` called from `mapRoot` (427). No external caller changes, because `Connection.java:68` keeps calling `PhysicalMapper.map`. The gain is modest but real: the code splits along the logical-to-physical vs physical-to-pipeline boundary that `AGENTS.md` names. This is plan-time code only, so there is no hot-path impact.

#### `LogicalOperator` (planner, 1197 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Sealed interface contract | 33–80 | `type`, `children`, `schema`, `withChildren`, `checked`, `sameChildren` | none |
| Scan / extend / label filter records | 81–299 | `ScanNodeTable`, `Extend`, `NodeLabelFilter` | own record components |
| Unary records | 300–708 | `Flatten`, `Filter`, `Projection`, `Aggregate`, `Distinct`, `OrderBy`, `MultiplicityReducer`, `Limit` | own record components |
| Binary / mask records | 709–975 | `HashJoin`, `Intersect`, `CrossProduct`, `SemiMasker` | own record components |
| Sink / leaf records | 976–1197 | `Accumulate`, `CountRelTable`, `DummyScan`, `EmptyResult` | own record components |

**Split assessment:** This is a sealed hierarchy of 20 immutable records, one cohesive data definition. There is no shared mutable state, and each record only owns its components plus the schema-derivation check (`checked`, line 55). Moving the records into separate files would only move code. It would weaken the one-place view of the native operator set that 42 main-source users (mostly optimizer passes) pattern-switch over without `default`. No hot path is involved (plan-time only).

#### `CodegenTemplates` (codegen, 1176 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Entry / class skeleton | 29–142 | `render`, `stringTemplateNodes`, `source` | `ir`, `partition`, `policy`, `classes`, `stringNodes`, `usesLongs`, `usesInts` |
| `RunWriter` loop scaffold | 143–253 | `declare`, `loop` | `run`, `declarations`, `prelude`, `body`, `epilogue`, `refinedSteps`, `localBatch` |
| Dense vector nodes | 254–485 | `vectorNode`, `comparisonWord`, `laneMask`, `lanes`, `idLanes` | `declarations`, `body`, outer `policy`, `ir` |
| Island (per-row) nodes | 486–588 | `islandNode`, `islandPredicate` | `body`, `declarations` |
| Batch / flat refine nodes | 589–708 | `batchNode`, `finishBatch`, `flatRefine` | `prelude`, `epilogue`, `refinedSteps`, `localBatch` |
| Value / validity expression fragments | 709–1149 | `flatComparison`, `rowValue`, `scalarValid`, `boolWord`, `storeWord`, `flatValue`, `column` | `declarations`, outer `usesLongs`/`usesInts`, `ir` |
| Static operator tables | 1150–1176 | `orderTest`, `javaOperator`, `mirror` | none |

**Split assessment:** This is one trusted template table and renderer (Javadoc lines 1–16). Every emitter group writes into the same per-run `RunWriter` buffers (`declarations`/`prelude`/`body`/`epilogue`, 145–150) and reads the same `ir`/`partition`/`policy`. Splitting it into `VectorEmitter`/`IslandEmitter`/`BatchEmitter` would mean passing that shared writer state around, so it moves code without separating state. Keeping all templates in one file also keeps the generated-source safety boundary (no interpolated user text) reviewable in one place. Render happens at compile time per stage, not per batch, so there is no hot-path effect.

#### `Inspector` (tools, 1031 raw LOC) — Verdict: PARTIAL

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| CLI entry / failure rendering | 31–94 | `main`, `run`, `usage`, `renderFailure` | none (stateless) |
| JSON top-level + escape | 95–197 | `Json.render`, `consumedBytesFor`, `Json.escape` | none |
| JSON section renderers | 198–356, 715–1031 | `NodeScanJson`, `CsrScanJson`, `IndexJson`, `CatalogJson`, `MetadataJson` `.render` | none |
| Human renderer | 357–714 | `Human.render`, `appendNodeScan`, `appendIndexScan`, `appendCsrScan`, `appendCatalogEntries`, `appendStorageDetails` | none |

**Split assessment:** The class has no state at all. It is a CLI over two independent renderers of the same `FormatInspector.Report`: JSON (about 580 LOC across six nested classes) and human-readable (about 360 LOC). The separable part is the JSON family. `WalInspect.java:195` already reaches into `Inspector.Json.escape`, so a top-level `InspectorJson` (or a small shared JSON writer) would remove that cross-tool dependency on a nested class. Callers that change: `WalInspect`, `InspectorTest` (184–185), and `Inspector.run` (61). `Launcher.java:33` does not change. Because nothing stateful is separated, most of the value is file navigation. Low priority, and there is no hot path.

#### `RelTableScanState` (storage, 1002 raw LOC) — Verdict: PARTIAL

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Construction / accessors | 127–239 | constructor, `vectorLayouts`, `servedParentPositions`, `prefixOffsets`, `frames` | `table`, `data`, `projection`, `mask`, `frames`, `scratch`, `columns` |
| Bound-batch init | 240–324 | `init`, `sortByOffset` | `boundCursor`, `boundPositions`, `boundOffsets`, `boundCount`, `parentCursor`, `resumeRow`, `initialized`, `failed` |
| Packed expansion | 325–529 | `next`, `expand`, `expandRun`, `neighborOutOfRange` | `servedParents`, `prefixOffsets`, `servedCount`, `childCount`, `parentStart`, `parentLength`, `headerGroup`, `neighborSlot`, `parentDomain` |
| CSR header decode | 530–660 | `decodeHeaders`, `decodeDenseHeaders`, `publishHeader`, `validateHeader`, `nodeInGroup` | `headerGroup`, `headerFrom`, `headerTo`, `parentStart`, `parentLength`, `offsetColumn`, `lengthColumn`, `headerColumnsGroup` |
| Close / batch decode / column cache | 661–803 | `close`, `decodeBatch`, `validateRelationshipIds`, `openHeaderColumns`, `openColumns`, `neighborColumnForCount`, `openColumn` | `closed`, `rowScratch`, `columnsGroup`, `columns`, `headerColumnsGroup`, `headerCount`, `offsetColumn`, `lengthColumn`, `countNeighborGroup`, `countNeighborColumn` |
| Degree / range count helpers | 804–1002 | `degree`, `count`, `accumulateDegreeStatistics`, `countRange`, `countInGroup`, `countVisible` | `table`, `data`, `mask`, `scratch`, `frames`, `boundRowCount`, `offsetColumn`, `lengthColumn`, `headerCount`, `countNeighborColumn` |

**Split assessment:** The core (init, expansion, header decode, batch decode) is one per-worker cursor state machine over the bound batch and served-parent arrays (92–114, 103–104), and it is coherent. The separable part is the degree/range-count helpers (804–1002, about 200 LOC plus `neighborColumnForCount` 759–770 and `countNeighborGroup/Column` 124–125). They never touch the cursor or the served/prefix arrays. Their only external callers are `RelTable.java:499` and `RelDirectionStatistics.java:62`. However, they share the owned `PageFrames`/`DecodeScratch` and the header-column cache (`openHeaderColumns` is called from 429, 876, and 931). A `CsrDegreeCounter` would have to borrow those frames from a shared owner or open its own, which means a second whole-file lease and more frame memory. The split is clean in logic but needs an explicit borrowing contract. Expansion stays in one final class, so the per-batch `next`/`expand` path gets no extra indirection.

#### `CatalogReader` (storage, 1000 raw LOC) — Verdict: PARTIAL

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Entry points and section decode | 88–143 | `read`, `readSnapshot`, `decode` | none (static; `PageRangeReader` argument) |
| Set and entry framing | 145–230 | `readSet`, `readEntry`, `entryFailure`, `readTablePrefix` | `MAX_ENTRIES_PER_SET`, `MAX_STRING_BYTES` |
| Table payloads (properties, node, rel group) | 231–558 | `readPropertyCollection`, `validatePropertyCollection`, `readNodeTablePayload`, `readRelGroupPayload`, `checkMultiplicity` | `MAX_PROPERTIES`, `MAX_REL_INFOS` |
| Macro / sequence / index payloads | 559–620 | `readMacroPayload`, `readSequencePayload`, `readIndexPayload` | `MAX_ARGUMENTS`, `MAX_INDEX_AUX_BYTES` |
| LogicalType frame decoding | 621–764 | `readLogicalType`, `validateTypePair`, `expectedPhysicalType`, `decimalPhysicalType` | `TYPE_CATEGORY_*`, `PHYSICAL_*`, `LOGICAL_DECIMAL` (81–86) |
| Parsed-expression / literal decoding | 765–893 | `readExpression`, `readLiteral`, `readOpaqueValueBody` | `EXPRESSION_*`, `MIN_EXPRESSION_BYTES`, `MAX_CASE_ALTERNATIVES` (69–79) |
| Post-decode catalog validation | 894–1000 | `isInternalSetName`, `validate`, `requireDeclaredNodeTable` | none (works on decoded `Catalog`) |

**Split assessment:** The class is stateless (private constructor, line 88; only static constants), so no split separates state; every group threads the same `PageRangeReader`. The core (sets, entries, table/macro/sequence/index payloads, expressions, validation) mirrors the single native catalog-section grammar and should stay together. The one separable part is LogicalType frame decoding (621–764 plus constants 81–86, about 150 LOC): it is a general serialization primitive, not catalog-specific, and already has a second production consumer, `StorageMetadataReader.java:229` (`CatalogReader.readLogicalType(reader, "column chunk")`), which makes storage metadata depend on the catalog reader. Extracting it to a static `LogicalTypeFrameReader` changes only that call site and the internal calls at 179, 252, 834. Cold path (open-time decode); no hot-path implications.

#### `PlanValidator` (planner, 832 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Checkpoint enum and representable set | 69–117 | `Checkpoint.checksFlatness`, `allowsRewriteShape` | `REPRESENTABLE`, `NO_RESULT` |
| Statement- and graph-level entry points | 128–215 | `validate` (x2), `validateGraphPlan` | `NO_RESULT` |
| Per-operator rules | 217–452 | `validateOperators`, `requireSupportedKind`, `checkOperator`, `rewriteShape`, `requireEvaluable`, `requireInScope`, `requireNoTopKBelow` | none (static) |
| SIP / mask / pushed-predicate rules | 453–549 | `checkSip`, `checkMaskTargets`, `checkPrimaryKeyScan`, `checkPushedPredicates` | none |
| Coverage and conjunct placement | 550–740 | `requireCoverage`, `boundNodes`, `requireSameConjuncts`, `requireRewrittenConjuncts`, `primaryKeyConjunct` | none |
| Result columns and empty-result helpers | 741–832 | `requireResultColumns`, `walk`, `collectEmptyResults`, `replacingEmptyResult`, `uniqueNames` | none |

**Split assessment:** No instance state exists; all groups are static functions over one `LogicalPlan` and one `Checkpoint`, and every rule is gated by the same checkpoint semantics (`allowsRewriteShape`/`checksFlatness`, lines 81–87, used at 222, 297, 380). The statement-level path calls the operator rules first (`validateOperators` at 133 and 197), and coverage/conjunct checks share `walk`/`collectPrimaryKeyScans`/`uniqueNames` (654–691, 767). Splitting into e.g. `OperatorRules` and `CoverageRules` would only move static methods, and both halves would still need `Checkpoint` and the same error-wrapping (`PlannerInvariantException` re-thrown with the checkpoint prefix at 185–187, 207–210, 236–246). It is one cohesive invariant table for one spec requirement; callers (`Planner.java:131,203`, optimizer `PassSequence`, tests) would gain nothing. Plan-time only; no hot-path effect.

#### `Transformer` (parser, 758 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Statements and unsupported-statement mapping | 54–133 | `transform`, `transformStatement`, `statementFeature` | `positions`, `tokens` (via `unsupported`/`span`) |
| Query, reading clauses, MATCH, patterns | 134–305 | `transformQuery`, `transformSingleQuery`, `transformMatch`, `transformNodePattern`, `transformRelationshipPattern`, `transformProperties` | `positions`, `tokens` |
| RETURN / projection body | 306–342 | `transformReturn`, `transformProjectionBody` | `positions`, `tokens` |
| Expression precedence ladder | 343–617 | `transformOrExpression` … `transformAtom`, `transformFunctionInvocation` | `positions`, `tokens` |
| Literals and numbers | 618–690 | `transformLiteral`, `transformNumberLiteral`, `integerValue`, `doubleValue` | `INT64_MIN`, `INT64_MAX` |
| Names | 691–734 | `transformVariable`, `transformLabelName`, `transformSchemaName`, `transformSymbolicName` | none / `tokens` |
| Spans and unsupported errors | 735–758 | `span` (x2), `unsupported` (x2) | `positions`, `tokens` |

**Split assessment:** The only state is two immutable fields (`positions`, `tokens`, lines 51–52) that every group reaches through `span`/`unsupported` (735–758), so there is no independent state to separate. The class is a recursive-descent mirror of one grammar: each method corresponds to one ANTLR rule, and the order of transformation defines the "first unsupported construct in source order" contract. An `ExpressionTransformer` (343–690, about 350 LOC) is the only plausible cut, but it would need both fields and the span/error helpers, and the clause half calls into it at many sites; it only moves code. Its sole caller is `Parser`. Parse-time only.

#### `SelectionVector` (common, 747 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Construction and pooled reuse | 65–184 | ctor, `all`, `uninitialized`, `reusable`, `declareRowCount`, `installSinglePosition` | `form`, `start`, `count`, `selectedCount`, `domainCount`, `reusableDomain`, `governor`, `scope` |
| Heap-array test factories | 192–293 | `indexed`, `bitmask` | `owner`, `lease`, `segment`, `readOnly`, `form`, `selectedCount` |
| Accessors and cold random access | 296–505 | `form`, `count`, `positionAt`, `positionsSegment`, `bitmaskWords`, `nextPosition` | `form`, `segment`, `readOnly`, `start`, `count`, `closed` |
| Writer hooks (package-private) | 421–454 | `representation`, `scratchBuffer`, `installWritten`, `bitmaskStorageBytes` | `segment`, `form`, `selectedCount`, `domainCount` |
| Reset and form conversion | 514–663 | `reset`, `convertTo` (x2), `writeRepresentation` | all representation fields of source and destination |
| Ownership and close | 665–746 | `install`, `releaseOwned`, `allocateOwned`, `close`, `ensureOpen`, `restoreReusableDomain` | `owner`, `lease`, `segment`, `readOnly`, `closed`, `governor`, `scope` |

**Split assessment:** Every group reads or rewrites the same representation tuple (`form`/`start`/`count`/`selectedCount` plus `owner`/`lease`/`segment`, lines 41–63); this is one state machine over ALL/INDEXED/BITMASK with one ownership lifecycle, so a split would only move code and would require exposing the representation fields across classes. Moving the test factories (192–293) to `testFixtures` is not clean either, because they install owned native buffers through private `allocateOwned`/`install`. Side finding: `convertTo` (545–663, about 120 LOC) has no production caller; all 21 call sites are tests (`SelectionVectorTest`, pool stress tests). That is a dead-code-in-main question, not a split. Hot paths read `positionsSegment`/`bitmaskWords` per batch via `SelectionCursor`; adding a delegate class would add indirection on those accessors.

#### `HashJoinProbe` (processor, 685 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Immutable operator prototype | 49–171 | ctor, `createLocalState`, `describe`, `equals`, `hashCode` | `id`, `probe`, `build`, `keyNames`, `keys`, `unflatKey`, `payloadOutputs`, `listOutputs`, `flatGroupChunk`, `flatGroupSingleState`, `sipDirection`, `outputScope`, `hash` |
| Shared probe state base | 172–249 | `ProbeState` ctor, `install`, `writePayload`, `writeFlatPayload` | own: `table`, `chunks`, `payloadVectors`, `payloadKinds`, `payloadWidths`; outer: `build`, `payloadOutputs` |
| Unflat-key state | 250–535 | `UnflatKeyState.next`, `probe`, `probeChained`, `refineSelection`, `close` | own: `keyVector`, `saved`, position/row scratch arrays, `hashes`, `buildKeys`, `positionsOwner`, `positionsLease`; outer: `keys`, `probe`, `outputScope` |
| Flat-key state | 536–685 | `FlatKeyState.next`, `readKeys`, `collect`, `keysEqual`, `emit` | own: `keyVectors`, `keyTables`, `keyOffsets`, `matches`, `listVectors`, `matchIndex`, `cursor`; outer: `keys`, `listOutputs`, `flatGroupChunk`, `flatGroupSingleState`, `outputScope` |

**Split assessment:** The two worker-local state machines do have disjoint state, but they are already separated as nested classes sharing a 78-line base (`ProbeState`, 172–249). The choice between them is fixed at mapping time (`createLocalState`, 131–133). Promoting them to top-level files would only move code and would force the outer plan fields they read (`keys` 274/553–560, `listOutputs` 564–567, `outputScope` 354/682, `flatGroupSingleState` 657, `probe` 338/360) through constructors or accessors, with no change in ownership. Hot-path: the per-batch `next()` dispatch is the same whether the classes are nested or top-level, and the inner loops (`probeChained`, 411–492) are monomorphic within one state. The structure matches native `hash_join_probe.cpp`; leave as is.

#### `GeneratedRegionState` (codegen, 684 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Construction / input binding / output allocation | 116–334 | ctor, `scratchBytes`, `step`, `ints`, `allocateOutput` | nearly all finals (65–95): `inputs`, `inputChunks`, `outputs`, `ownedChunks`, `scratchOwner`, `scratchLease`, `strings`, `steps`, `chunks`, `counts` |
| Pull loop | 335–382 | `getNextTuple`, `next` | `input`, `savedMultiplicity`, `outputs`, `pipeline`, `profile` |
| Per-batch evaluation and verifier hooks | 383–413 | `evaluateBatch`, `failingOperator`, `frame`, `output`, `inputForm` | `frame`, `steps`, `outputs`, `inputForm` |
| Frame refresh from batch views | 414–525 | `refresh`, `stringConstant`, `buildMask` | `inputs`, `inputDomain`, `inputForm`, `inputSelected`, `outputViews`, `strings`, `frame` |
| Publication | 526–567 | `publish` | `refined`, `domainChunks`, `outputs`, `outputDomain` |
| Profiling / tuple accounting | 568–637 | `account`, `tupleCount` | `profile`, `steps`, `counts`, `chunks`, `strings` |
| Close | 638–684 | `strings`, `close`, `closeOutputs` | `outputs`, `ownedChunks`, `scratchOwner`, `scratchLease`, `closed` |

**Split assessment:** This is one worker-local state machine (bind, then refresh, evaluate, publish, and account for each batch, then close), and every per-batch group reads arrays built by the constructor (`outputs` is touched in 7 groups at 171–676, `counts`/`chunks` at 250–251 and 567–632). Accounting (568–637) is the only self-contained piece, but it depends on `steps`, `counts`, and `chunks` populated by the same batch, so extracting it adds a shared-state holder and no separation. The second caller, `VerifyingRegionStage.java:45,88,197`, drives the same instance through `evaluateBatch`/`inputForm`, which confirms that one cohesive object is the right shape. Hot-path: `refresh`/`publish`/`account` run per batch; splitting them across objects would add field indirection and extra lifetime coupling for no benefit.

#### `WalPayloadDecoder` (storage, 673 raw LOC) — Verdict: PARTIAL

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Native code constants and bounds | 27–50 | — | `TABLE_TYPE_*`, `DIRECTION_*`, `MAX_DECODED_*`, `MAX_STRING_BYTES`, `MAX_LOGICAL_TYPE_DEPTH`, `MAX_STRUCT_FIELDS`, `MAX_VALUE_CHILDREN` |
| Record dispatch | 55–152 | `decode` (x2), `hasWholeOpaqueBody`, `decodeTableInsertion` | `MAX_DECODED_VECTORS` (static; `PayloadReader` argument) |
| Value-vector / value / logical-type grammar | 154–372 | `vectorAt`, `decodeVector`, `decodeValue`, `skipValue`, `decodeLogicalType`, `valuePayloadSkipBytes`, `readPrimitive` | bound constants only |
| Bounded payload cursors | 373–673 | `PayloadReader` (interface), `ArrayPayloadReader`, `InputPayloadReader` (`readU8` … `skip`) | own: `reader`, `base`, `end` / `input`, `end`, `scratch`, `position` |

**Split assessment:** The decoder itself is stateless and is one grammar for the sealed `WalRecord` variants (dispatch plus value-vector walk), which should stay together. The separable part is the bounded-cursor layer (373–673, about 300 LOC, 45% of the file): it is the only mutable state in the file (`InputPayloadReader.position`/`scratch`, `ArrayPayloadReader.base`/`end`), it has no dependency on record semantics, and it could become a package-private `WalPayloadReader` (interface plus two implementations) with no caller change outside the package (`WalInspector.java:211` calls only `decode`). Note that `ArrayPayloadReader` (409–522, about 115 LOC) exists only for the test-side entry `vectorAt` (154–156, used by `SerializedValueVectorTest.java:200`). That test-only production path could be dropped instead of moved. The `PayloadReader` call sites are bimorphic, but WAL inspection runs once per open on a cold path, so hot-path impact is nil.

#### `StorageContracts` (storage, 673 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Header (package, imports, class Javadoc) | 1–16 | none | none |
| Support-entry data table (60 constants: 55 `implemented`/`placeholder` calls, 5 aliases of owner-class `SUPPORT` fields) | 17–605 | none (static initialisers) | `PENDING_ARTIFACTS` … `STORAGE_METADATA` |
| Catalog-order list | 607–672 | `StorageContracts()` (607), `all()` (610–672) | all 60 constants |

**Line count, data vs code:** 589 lines are data entries (17–605, including each entry's Javadoc). 66 lines are code (607–672). Of those 66, 60 are the item lines of the `List.of(...)` literal in `all()` (612–671), which is data too. Only about 6 lines are real logic. The other 18 lines are the header, blank line 606, and the closing brace. The class has no builders, validation or helpers. The builders are `SupportEntry.implemented/placeholder` in `common.support` (imported at 3–4).

**Split assessment:** This is one cohesive data definition: the storage module's support catalog. There is no mutable state and no behaviour. `LadybugSupportRegistry` aggregates one `*Contracts.all()` per module, and `StorageContractsTest` checks that the catalog has exactly one entry per public type. You could split it by sub-area, e.g. `WalContracts` (390–500) and `IndexContracts` (233–389). That would add a second catalog per module and change the registry and the test, but every entry would still be the same shape. It only moves data and does not reduce complexity. Five entries already delegate to their owner class (`CsrGroup.SUPPORT` and others at 110, 113, 116, 129, 132). Moving the rest the same way would be the only structural option, and it is a convention change, not a size fix. Small inconsistency: declaration order differs from `all()` order. `SPILLING` is declared at 560 but listed before `SYSTEM_CONFIG`, and `PAGE_RANGE_READER` is declared at 565 but listed after `PAGE_FILE`. Not a hot path.

#### `CardinalityEstimator` (optimizer, 666 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Mode, native knobs, `Estimate` record, state | 82–118 | `Mode`, `EQUALITY_SELECTIVITY`, `SIP_RATIO`, `Estimate` | (declarations) |
| Construction | 120–157 | constructor, `of` | `statistics`, `nodeDomains`, `mode` |
| Public estimate API | 159–252 | `cardinality`, `cost`, `planningCardinality`, `estimates`, `heuristics`, `filterCardinality`, `extensionRate`, `multiply` | `cache`, `planningCardinalities`, `mode`, `equalitiesWithoutDistinctCount`, `propertiesWithoutHyperLogLog` |
| Bottom-up operator estimation (pattern switch) | 255–468 | `estimate`, `extend`, `hashJoin`, `probeKeyGroup`, `flatKeyCardinality`, `intersect`, `crossProduct` | `cache`, `mode` |
| Statistics lookups (distinct counts, domains, rates) | 469–589 | `aggregate`, `groupKeyDomain`, `distinctValues`, `isPrimaryKey`, `oneHopRate`, `domain` | `statistics`, `nodeDomains`, `propertiesWithoutHyperLogLog` |
| Factorization multipliers | 590–627 | `multiplier`, `carried`, `put` | none (static) |
| Saturating `cardinality_t` arithmetic | 628–666 | `domainProduct`, `exactQuotient`, `atLeastOne`, `truncate`, `add`, `saturatingMultiply` | none (static) |

**Split assessment:** One state machine: a memoised, mode-dependent, bottom-up estimate over one plan. Every estimation group reads the same `cache` (108, 256/314) and `mode`, and recursion runs back through `estimate`. The lookup group feeds the same disclosed-heuristic sets that `heuristics()` renders (206–211, 229, 523). Splitting estimation from the statistics lookups would pass `statistics`, `nodeDomains` and both heuristic sets across a new boundary. That is moving code, not separating state. The only stateless pieces are the static arithmetic helpers (642–666, about 25 LOC). `PlannerSipProhibitions` also uses them (48, 74), but they encode the estimator's own native `cardinality_t` semantics. Moving them to a `CardinalityArithmetic` class would be cosmetic and would not change the class's size class. The code is plan-time hot: DP join-order enumeration calls `cardinality`/`cost`. The single identity-keyed cache is what keeps that cheap, which is another reason not to fragment it.

#### `StageIR` (codegen, 659 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| IR vocabulary (enums, records, sealed `Action`) | 42–216 | `Encoding`, `Op`, `ValiditySource`, `SlotType`, `Column`, `Node` (+`fallible`, `validitySource`, `withLastUse`), `Action`, `RefineSelection`, `WriteColumn`, `Slot`, `Event` | none (nested data) |
| Frozen state and construction | 218–254 | `StageIR(...)` | `region`, `columns`, `nodes`, `actions`, `slots`, `domains`, `events`, `canonical` |
| Accessors | 256–322 | `columns`, `nodes`, `events`, `domainIndex`, `writes`, `canonical`, `toString` | all final fields |
| Constructor-time validation | 324–490 | `validateNodes`, `validateColumn`, `validateLiteral`, `validateCall`, `anyNullable`, `validateActions` | `columns`, `slots`, `actions`, `region` |
| Derived analyses (domains, events, last use) | 491–538 | `domainsOf`, `eventsOf`, `withLastUses` | none (static, return the frozen lists) |
| Canonical render (cache-key text) | 539–627 | `render`, `domain` | `columns`, `nodes`, `actions`, `domains`, `events` |
| Helpers | 628–658 | `valueSlotType`, `slotHolds`, `name`, `invariant` | none |

**Split assessment:** This is one cohesive immutable data definition: the typed SSA IR, its vocabulary, and the invariants checked in its constructor (232–254). Validation runs on the exact lists the constructor freezes. `render()` produces `canonical`, which `StageCacheKey:36` uses as the cache key. Separating either part would let an IR exist without its proof of validity, or let the cache-key text drift from the fields it summarises. You could extract a `StageIRValidator` (about 165 LOC, 324–490) and move the nested records to top level. That would only move code, and it would change callers that use `StageIR.Node`/`StageIR.Event` (`Partition:117/230`, `RegionCompilation:201`, `GeneratedRegionState:196`, `StageIRBuilder:165`). No disjoint state exists. This is plan-time code only. Generated stages read slots, not this class.

#### `JoinHashTable` (processor, 650 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Variant, limits, chunk layout geometry | 42–71, 92–119 | constructor | `chunkShift/Rows/Mask`, `keyTablesBase`, `keyOffsetsBase`, `hashBase`, `nextBase`, `listStartBase`, `listCountBase`, `controlBytes` |
| Native ID hash helpers | 121–133 | `idHash`, `combine` | none (static) |
| Build-side lifecycle (open/publish) | 135–165 | `openPartition`, `publish` | `partitions`, `pipelineId`, `context` |
| Finalize: combine partitions, pick probe structure | 166–343 | `finalizeState`, `buildDirect`, `buildChained`, `requireNewKey`, `sameKeys`, `allocateStructure`, `releaseStructure`, `rowsIn` | `partitions`, `controls`, `payloads`, `chunkLists`, `variant`, `directory`, `slotMask`, `direct*`, `structureOwner/Lease`, `tableScope`, `rows` |
| Probe accessors (per-row) | 344–425 | `head`, `next`, `directRow`, `hash`, `keyTableId`, `keyOffset`, `payloadChunk`, `list`, `listStart`, `listCount` | `directory`, `slotMask`, `controls`, `payloads`, `chunkLists`, `direct*`, layout bases |
| Close | 427–450 | `close` | `closed`, `partitions`, `structureOwner/Lease`, `tableScope` |
| Nested `Chunk` and `Partition` (worker-local build buffers) | 451–650 | `Partition.append`, `appendList`, `track`, `writableChunk`, `close` | own fields `chunks`, `current`, `rows`, `min/maxOffset`, `tableId`, `mixedTables`; reads `table.chunkShift`, `table.*Base`, `table.controlBytes`, `table.payload/listLayouts` |

**Split assessment:** One state machine: build partitions, publish, finalize once, probe read-only, close exactly once. Ownership passes from each `Partition` to the table inside `finalizeState`, which reads `partition.chunks/rows/minOffset/tableId/mixedTables` directly (179–193). Every Partition write uses the table's layout bases. The worker-local state is already separated as the nested `Partition`/`Chunk` (451–650). Moving it to a top-level `JoinHashPartition` (about 200 LOC) would only change the file and widen package-private access to the layout fields. The probe accessors are per-row hot (`HashJoinProbe` calls `head`/`next`/`keyTableId`). Today they are small final methods on one class over local `controls[]`/`directory` fields, and they inline well. Splitting probe structure from build state would add an indirection, or a second class at the probe call site, in the per-row loop. Not worth it.

#### `VectorHashFunctions` (function, 635 raw LOC) — Verdict: PARTIAL

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Layouts and vector-path policy (measured machine, default) | 43–77 | `vectorIdHashMeasured` | `INT_LE`, `LONG_LE`, `LONGS`, `VECTOR_ID_HASH_MEASURED`, `VECTOR_ID_HASH_DEFAULT`, `MURMUR_MULTIPLIER` (71) |
| Public entry and per-batch dispatch | 90–186 | `computeHash` x2, `combineHash`, `hash`, `requireKeyLayout`, `store`, `isNull` | none (static) |
| Scalar per-type x selection-form loops | 188–426 | `hashBool`, `hashInt64`, `hashInt32`, `hashString`, `hashInternalId` (+ `boolHash`, `int64Hash`, `int32Hash`, `stringHash`, `idHash`) | `INT_LE`, `LONG_LE` |
| Vector API internal-ID path | 427–635 | `hashIdsVector`, `sameTable`, `hashAllSingleTable`, `hashAll`, `hashMaskedSingleTable`, `hashMasked`, `selected`, `firstSelected`, `murmur` | `LONGS`, `MURMUR_MULTIPLIER`, `LONG_LE` |

**Split assessment:** The class is stateless, so no state can be separated. The core (dispatch plus the scalar loops) is one coherent kernel family. The five near-identical ALL/INDEXED/BITMASK loops (188–426) are deliberate monomorphic primitive loops, as AGENTS.md "Hot paths" requires. The separable part is the Vector API internal-ID kernel (427–635) together with its measurement policy (55–77, `MURMUR_MULTIPLIER` 71), about 240 LOC. It has its own test (`VectorIdHashTest`), its own benchmark (`VectorIdHashBenchmark`) and its own switch (`ExecutionOptions` reads `VECTOR_ID_HASH_DEFAULT`). Its only entry point from the core is one per-batch call at the `INTERNAL_ID` case (149–153). A `VectorIdHash` class would make the "remove the kernel if it loses its decision record" rule a one-file deletion. Callers that change: `ExecutionOptions` and `VectorIdHashTest` (constant/policy references). `HashJoinBuild`/`HashJoinProbe` would be unchanged. Hot-path cost: none. The call is a static call to a final class, made once per batch, not per row.

#### `StorageMetadataReader` (storage, 634 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Allocation bounds and format codes | 39–62 | none | `MAX_GROUPS`, `MAX_SEGMENTS`, `MAX_VECTORS`, `MAX_INDEXES`, `MAX_PAGE_MANAGER_ENTRIES`, `STORAGE_VALUE_BYTES`, `HLL_BYTES`, `FORMAT_REGULAR/CSR` |
| Entry: three sections in order | 71–98 | `read` | `MAX_GROUPS`, `MAX_PAGE_MANAGER_ENTRIES` |
| Node-table section decode | 100–389 | `readNodeTable`, `readIndexStorageInfo`, `readNodeGroup`, `readChunkedGroupBody`, `readColumnChunk`, `readColumnChunkData`, `readChunkMetadata`, `readCompressionMetadata`, `readStorageValue`, `readVersionInfo`, `readTableStats` | bounds constants, `FORMAT_*`, `HLL_BYTES`, `STORAGE_VALUE_BYTES` |
| Rel-group section decode | 390–470 | `readRelGroup`, `readRelDirection` (reuses `readNodeGroup`) | `MAX_GROUPS` |
| Validation | 471–634 | `requireAscendingGroupIndexes`, `requireCatalogTable`, `requireValidFreeRanges`, `validateCrossReferences` | none |

**Split assessment:** A stateless recursive-descent decoder over one `PageRangeReader` that is passed down. It has no fields besides constants, so there is no state to separate. The groups are not independent. The rel-group section reuses the node-group/column-chunk decoders (`readNodeGroup` at 462). Validation is interleaved with decode (`requireCatalogTable` at 104/394, `requireAscendingGroupIndexes` at 111/464) and needs the reader's position for error locations. You could split it into `NodeTableMetadataReader`, `RelGroupMetadataReader` and `StorageMetadataValidator` (about 165 LOC). That would move code and add package-private cross-calls for the shared chunk decoders. It would not separate responsibilities. This runs once at open, not on a hot path.

#### `CommonContracts` (common, 627 raw LOC) — Verdict: REJECTED

| Group | Lines | Main methods | Fields touched |
|---|---|---|---|
| Header (package, imports, class Javadoc) | 1–17 | none | none |
| Support-entry data table (56 constants: `implemented`/`placeholder`/`partial` calls, no aliases) | 18–563 | none (static initialisers) | `SUPPORT_STATUS` … `COMPACTION` |
| Catalog-order list | 565–626 | `CommonContracts()` (565), `all()` (568–626) | all 56 constants |

**Line count, data vs code:** 546 lines are data entries (18–563, including Javadoc). 62 lines are code (565–626). Of those 62, 56 are the `List.of(...)` item lines (570–625), which is data too. About 6 lines are real logic. The other 19 lines are the header, blank line 564, and the closing brace. The class has no builders, validation or helpers. The builders are `SupportEntry.implemented/partial/placeholder` (imported at 3–5).

**Split assessment:** Same shape as `StorageContracts`: one immutable support catalog for the `common` module. `LadybugSupportRegistry` aggregates it, and `CommonContractsTest` checks it. Its only other users are `ArrowVectorView` and `NestedVectors`, which reference single entries. Splitting by area (memory/lease entries vs vector/selection entries) would give two lists of the same record type and add a second catalog for the registry to aggregate. That moves data and gives no separation. Not a hot path.

### H3. Near-empty modules

Sources: `data/loc-files.tsv`, `data/class-edges.tsv`, `data/module-edges.tsv`, proposals 68–74.

**`graph`: CONFIRMED near-empty; keep.**
- Contents (61 raw / 22 code lines):
  - `GraphContracts` (2 entries);
  - `GraphEntry` and `GraphPath`, both empty placeholder interfaces (`GraphEntry.java:11`, `GraphPath.java:12`);
  - `package-info`.
- Dependents: one main edge, `main.LadybugSupportRegistry → graph.GraphContracts`. `processor` declares no Gradle dependency on `graph`, although the allowlist permits it.
- Fillers: proposals 69, 70, 71, 72, 73, 74, and 82 all name the `graph` module (69: "`graph` (gaining real content)").
- Merging it now and splitting it again in 69 is churn. Keep it.

**`transaction`: REJECTED as a merge target.**
- Contents (229 raw / 112 code lines):
  - `Transaction` (interface), `ReadOnlyTransaction`, and `Snapshot`, which carry the read snapshot;
  - `Mvcc` (placeholder) and `TransactionContracts` (4 entries).
- Dependents: `processor.ExecutionContext → Snapshot, Transaction`; `main.Connection → Transaction, ReadOnlyTransaction`; test fixtures in `processor` and `main`.
- Fillers: no change names the module. 68 decides WAL replay, and MVCC writes are parked.
- It is small but real: two runtime modules depend on it, and it mirrors native `src/transaction`. Merging it into `storage` would make `processor`'s snapshot dependency point at the whole storage layer for three types. Keep it unless the maintainer prefers fewer modules.

### H4. Tests living in `main`

**Verdict: CONFIRMED.** Source: `data/test-location.tsv`.
- `main` has 66 test classes and 16090 raw test lines, against 1522 raw main lines.
- 37 of those test classes target lower modules. Examples: `main.planner.JoinOrderEnumerationTest`, `main.planner.RewritePassesTest`, and `main.planner.CardinalityEstimatorTest` (`optimizer`); `main.binder.BinderScenarioTest` and `main.binder.BinderOracleCorpusTest` (`binder`).
- `optimizer` (26 test lines) and `binder` (169) have almost no tests of their own.
- None of the 37 uses the public `Database`/`Connection` API. They sit in `main` because they need a parsed, bound, and planned query over a catalog decoded from storage fixtures, and only `main` depends on every module.
- Moving them is owned by changes 52 (in-memory test sources) and 53 (migrate semantic oracle tests). No REF here duplicates that work.

### H5. `Optional`, `StringBuilder`, and `synchronized` sites

**Verdict: REJECTED.** 23 of the 253 sites are hot. 7 run in production (plan-time enumeration and per index page); the other 16 sit in code no production path calls yet.

Source: `data/hot-path-sites.tsv`, 253 rows. The rows equal `grep -rnE '\bOptional\b|\bStringBuilder\b|\bsynchronized\b' --include=*.java */src/main/java | grep -vE '^[^:]+:[0-9]+:import ' | wc -l`, which also gives 253. Import lines are excluded; Javadoc mentions are kept and judged `cold (comment only)`. Every row has a call chain.

| Token | hot | cold | uncertain |
|---|---:|---:|---:|
| `synchronized` | 18 | 53 | 0 |
| `Optional` | 4 | 102 | 0 |
| `StringBuilder` | 1 | 75 | 0 |
| **total** | **23** | **230** | **0** |

Hot sites by refactoring group:
- **Production, plan time:**
  - `uncached-uniquename-in-enumeration`, 1 row: `BoundExpression.java:95`. Each join-order candidate's `plan.hashCode()` reaches `ScalarFunctionExpression.hashCode/equals` (`BoundExpression.java:451–458`). That calls `uniqueName()`, which concatenates `overload.name() + "(" + uniqueNames(children) + ")"` (`:425–427`) recursively on every call. `PropertyExpression.uniqueName()` (`:290`, used by its `equals`/`hashCode` at `:332–338`) also concatenates on every call, though it falls outside the grep. AGENTS.md: "Cache hash codes and unique names" (REF-01).
  - `optional-in-enumeration`, 4 rows: `CardinalityEstimator.java:560` (`Optional<DirectionStatistics>` per `Extend` per candidate), `PlannerStatistics.java:125–126` (the stored components; reading them allocates nothing), and `LogicalOperator.java:86` (`primaryKeyScan().ifPresent(lambda)` per complete candidate, with a capturing lambda). The cost is small. It is folded into REF-01 and needs a JFR check once change 27 exists.
- **Production, per index page:** `pagefile-lease-sync-per-index-page`, 2 rows. `PageFile.java:132` (`lease`) and `:206` (`releaseLease`) are `synchronized` and run once per index page read: HashIndex probe chain → `IndexPageReader.readPage` → `leasePage`, and one per lookup for `ArtPageStream`. Today primary-key lookups happen about once per query, next to a positioned file read. It becomes per-row once index-backed joins or multi-key lookups land, so it is noted for 32 (shared page cache), which redesigns this path. No separate REF.
- **Unwired code, latent (16 rows).** No main execution path reaches these today (see Dead code):
  - `pool-sync-per-batch`, 8 rows: `DataChunkPool.java:189/205/219/241/396` and `ResultSetPool.java:167/181/289` take a monitor per acquired or returned batch.
  - `write-token-sync-per-batch`, 3 rows: `ValueVector.java:471/494` and `WritableRegion.java:63`.
  - `string-kernel-sync-per-value`, 5 rows: `WritableRegion.java:50` (`checkWrite(row)` is synchronized per row), `DictionaryStringFilter.java:43/49` (a synchronized `HashMap<Integer, …>` encoding cache per distinct entry, which also boxes), `ByteStringView.java:81`, and `BufferLease.java:95` (`slice` per value).
  - These violate AGENTS.md ("Keep these out of inner loops: `synchronized`, locks …"; no boxed keys in data-sized state) as soon as they are wired. REF-06 fixes them before 40, 55, and 56 wire them.

The cold verdicts include the lease and memory machinery. `BufferLease`, `MemoryOwner`, and `MemoryScope` are synchronized, but in main code they run only at setup, during geometric growth (`JoinHashTable.writableChunk`, once per 2^14 build rows), and at close.




### H6. One scalar oracle

Source: `data/oracle-implementations.tsv` (68 implementations, one row each, classified `oracle`, `test-reference`, `generated-support`, or `unjustified-second-oracle`).


Verdict: PARTIAL. Each implemented function has a single per-value definition in `function`:
`ScalarFunctions` for the comparisons, `AND`, and `IS_NOT_NULL`; `StringKernels.contains`; `DateParser`;
`CountInputs`; and `StringKernels`/`VectorHashFunctions` for hashing. Constant folding, the row
oracle (`RowReferenceEvaluator`), and the codegen runtime helpers (`StringOps.compareBytes`,
`DateOps`) call these definitions. The hypothesis still fails as stated, for three reasons:

1. The "scalar execution" engine (`expression`) is not a thin caller of that oracle. `ComparisonKernels`
   re-implements INT64/INT32/BOOL/INTERNAL_ID ordering inline, and `BooleanAlgebra` re-implements
   `AND` as word formulas. The differential harness checks these kernels against
   `RowReferenceEvaluator` → `ScalarFunctions`; it does not use them as the oracle. In practice,
   then, the oracle is `ScalarFunctions` and not "scalar execution" as AGENTS.md phrases it.
2. Several production implementations of the same semantics either have no differential test or
   cannot be called at all: `ColumnPredicate.match*`, `VectorKeyEquality`, `JoinHashTable.idHash`,
   and a second definition of string equality.
3. Some generated template variants are only checked for compilation, not for values. These are
   flat-batch comparisons other than INT64, `IS_NOT_NULL` over INTERNAL_ID, and the 128/512-bit
   species. Full row list: `data/oracle-implementations.tsv`.

| operation | oracle | other implementations | coverage |
|---|---|---|---|
| compare INT64 / DATE | `ScalarFunctions.compareInt64/compareDate` | `ComparisonKernels` (inline); codegen `laneMask`, `scalarComparison`, `flatComparison`; `ColumnPredicate.matchesValue` (dead) | seeded differential for unflat-unflat, unflat-flat, flat-unflat; flat-flat only INT64 `LESS_THAN`; `ColumnPredicate` none |
| compare BOOL | `ScalarFunctions.compareBool` | `ComparisonKernels.compareBoolAt`; codegen BOOL word formulas | seeded differential; flat-flat not covered |
| compare STRING order | `ScalarFunctions.compareBytes` | `ComparisonKernels` (delegates); `StringOps.compareBytes` (delegates) | seeded differential |
| compare STRING `=`/`<>` | `compareBytes == 0` | `StringKernels.equals`; `AsciiVectorKernels.equals`; `StringMorselKernels`; `DictionaryStringFilter`; `ColumnPredicate.matchesString` (dead); `VectorKeyEquality` | engine vs generated legs indirectly; vector vs `StringKernels` in `StringKernelsTest` and `StringDifferentialHarnessTest` |
| compare INTERNAL_ID | `ScalarFunctions.compareInternalId` | `ComparisonKernels.compareIdAt`; codegen ID lanes and `idOrder`; `VectorKeyEquality.equalIds` | seeded differential, except `VectorKeyEquality` |
| `AND` | `ScalarFunctions.and` | `BooleanAlgebra` (engine); codegen word formula and flat formula (typed out again) | seeded differential; flat-flat `AND` only in one hand-built region |
| `IS_NOT_NULL` | `ScalarFunctions.isNotNull` | `NullKernels`; codegen validity word; `ColumnPredicate` (dead) | seeded differential, INTERNAL_ID excluded |
| `CONTAINS` | `StringKernels.contains` | `ScalarFunctions`, `StringContainsKernel`, `StringOps` (all delegate); `AsciiVectorKernels`; `StringMorselKernels` | seeded differential and string harness |
| `TO_DATE` / `DATE` | `DateParser.parse(segment)` | `DateCastKernel`, `DateOps` (delegate; error wrapping) | seeded differential including the first error; `RuntimeHelpersTest` |
| filter truth | `Selections.select` | codegen refine word / `flatRefine` | seeded generated filter leg |
| `COUNT` / `COUNT_STAR` | `CountInputs` | none (and no production caller) | native fixture |
| ID hash | `VectorHashFunctions.idHash` | `hashIdsVector` (Vector API); `JoinHashTable.idHash` (typed out again) | `VectorIdHashTest`; `JoinHashTable` only indirectly |

#### Findings

F1. **Dead second comparison oracle in storage** (unjustified-second-oracle).
`ColumnPredicate.matchesValue` (`storage/src/main/java/io/github/semyonsinchenko/ladybug4j/storage/ColumnPredicate.java:152`),
`matchesNull` (`:167`) and `matchesString` (`:183`), plus `ColumnPredicateSet.matches` and
`matchesString` (`ColumnPredicateSet.java:68,78`), re-implement the six comparisons and
`IS_NULL`/`IS_NOT_NULL` row semantics. A grep of all `src` trees finds no callers.
`matchesString` ignores the operator and always tests equality, so it would diverge if any
non-equality string predicate were ever built. Only `checkZoneMap` and `checkNullZoneMap` are used,
and they only prune: `PushedPredicate` never replaces the filter
(`planner/.../PushedPredicate.java`). Fix: delete the `match*` methods. Keep the zone-map checks,
and add a property test showing that `SKIP_SCAN` implies the `ScalarFunctions` result is false for
every value in `[min, max]`.

F2. **`VectorKeyEquality` is a second equality definition with no differential test.**
`function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/hash/VectorKeyEquality.java:120-305`
uses inline `==` for BOOL, INT64, INT32 and INTERNAL_ID, and `StringKernels.equals` for strings,
with its own `nullsEqual` rule. Its only test is the hand-written table in
`VectorKeyEqualityTest.equalityWithNullsFollowsTheSpecTablePerType`. Fix: add a seeded test showing
that, for valid pairs, the result equals `ScalarFunctions.compare*(EQUALS, ...)` /
`compareBytes == 0`. The main spec already defines key equality as its own requirement ("Aggregate
inputs: key equality", `scalar-engine/spec.md:198`), so the gap is the missing agreement check with
the comparison oracle, not a missing contract.

F3. **Internal-ID hash formula typed out twice in production** (unjustified-second-oracle).
`processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/JoinHashTable.java:122`
repeats `mm(offset) ^ mm(tableId)` from `VectorHashFunctions.idHash` (`VectorHashFunctions.java:408`).
The join builds unflat keys with `VectorHashFunctions` but builds flat keys and probes with
`JoinHashTable.idHash` (`HashJoinBuild.java:377`, `HashJoinProbe.java:607`). A divergence would drop
matches silently. The only check is end-to-end
(`HashJoinTest.everyFlatAndUnflatBuildKeyArrangementHashesLikeTheProbe`), and
`JoinHashTableTest:138` uses `JoinHashTable.idHash` as its own expected value. Fix: expose one
scalar `idHash(tableId, offset)` in `VectorHashFunctions`, call it from `JoinHashTable`, and check
it against the `hash` records of `expression-cases.tsv`.

F4. **String equality has two scalar definitions.**
The oracle and the scalar engine use `ScalarFunctions.compareBytes(...) == 0`
(`ScalarFunctions.java:82`, `ComparisonKernels.java:270`). Codegen (`StringOps.java:112`),
`StringMorselKernels`, and `VectorKeyEquality` use `StringKernels.equals` (`StringKernels.java:43`),
which compares lengths first and has its own `checkRange` exception path.

The values agree, and the generated leg of
`ScalarDifferentialTest.everyShapeAgreesWithTheRowOracle` covers them indirectly. Error type and
order on corrupt offsets may still differ: a `checkRange` exception versus a segment
`IndexOutOfBoundsException`. Fix: pick one definition, for example make the `ScalarFunctions`
string `EQUALS` call `StringKernels.equals`, so that the vector kernels have exactly one scalar
reference.

F5. **The scalar engine re-implements the oracle instead of calling it.**
`ComparisonKernels.java:225-303` uses inline `Long.compare`, `Integer.compare`, `Boolean.compare`
and `compareUnsigned`; `BooleanAlgebra.java:14-21` implements `AND`; `NullKernels.java:28`
implements `IS_NOT_NULL`.

These have seeded differential coverage and native-fixture tests, so they are classified as
generated-support, not as second oracles. This matches the main spec: the `scalar-engine` purpose
says the engine "is the semantic oracle and complete fallback ... and it is checked against an
independent row reference evaluator" (`openspec/specs/expression/scalar-engine/spec.md:5`), and the
"Row reference evaluator" requirement (`:205`) allows it to call the fixture-pinned per-value leaf
helpers. So this is not a contradiction. The duplication is still real: the per-value semantics
are typed out in both `ScalarFunctions` and the `expression` kernels. An optional cleanup is to
have the kernels' per-row helpers call `ScalarFunctions` (C2 inlines them), measured once change 27
provides the harness.

F6. **The codegen `AND` formula is a third copy.** `CodegenTemplates.java:271-286` (word) and
`:604-622` (flat) type the same formula out again instead of reusing `BooleanAlgebra`. Covered by
`ScalarDifferentialTest`, but the flat-flat `AND` is checked only in
`GeneratedRegionSemanticsTest.flatPredicatesAndFlatProjectionsEqualScalar`. Fix: add seeded
flat-flat `AND` shapes, or have the template call a shared runtime helper.

F7. **Gaps in the differential suite.**
(a) `ScalarDifferentialTest.java:152` leaves out `IS_NOT_NULL` over INTERNAL_ID, although
`CodegenTemplatesTest:94` generates it. (b) The only flat-only shape is `"only flat inputs"` (`ScalarDifferentialTest.java:199`, INT64
`LESS_THAN`). The flat-batch template `flatComparison` (`CodegenTemplates.java:709`) for STRING,
DATE, BOOL and INTERNAL_ID is only checked for compilation, in
`CodegenTemplatesTest.everyTemplateRendersTrustedSourceAndCompilesUnderEveryPolicy`.
(c) `Differential.java:97` uses `CodegenOptions.defaults()`, so the lane templates for 128-bit
and 512-bit species are compiled but their values are never checked.

Fix: add the flat-flat × type × operator shapes and INTERNAL_ID `IS_NOT_NULL`, and run the
generated leg under `SpeciesPolicy.of(128/256/512)`. (b) and (c) fall short of the codegen
"Differential coverage" requirement; see Contradictions C1.

F8. **Dormant production kernels.** No module outside `function` calls `StringMorselKernels`,
`DictionaryStringFilter` or `CountInputs`; `Aggregate` is a placeholder. They are differentially
or fixture tested, but they define semantics no query path uses. Fix: record them as
not-yet-wired in `support-matrix.json` scope, or wire them in through their owning change.

Not counted as oracles: `CastRules` (bind-time metadata); `IndexKeyCodec.compareUnsigned` and the primary-key lookup (storage index semantics, fixture-tested); `LogicalPlanInterpreter.compare` (`main/src/test/.../LogicalPlanInterpreter.java:782`, test-only ORDER BY reference that delegates to `compareBytes` for strings); `VerifyingRegionStage` (runtime generated-vs-scalar check, verification mode only).


## Exhaustiveness audit

Source: `data/defaults.tsv`, which joins mechanically found sites with `scripts/judgments/defaults.tsv`.
- **Default labels:** 157 rows, one per `default ->`/`default:` in main code. `grep -rnE "default ->|default:" --include=*.java */src/main/java | wc -l` also gives 157.
- **If/else chains:** 3 rows for chains of three or more branches over an enum constant (`==`) or a sealed subtype (`instanceof`).
  - The line heuristic in `scripts/sites.py` found them, and a manual search with looser rules found no others: multi-line and `&&` conditions, sibling ifs, windows up to 300 lines. `scripts/judgments/manual-chains.tsv` therefore has only its header.
  - The rejected hits were repeated tests of one constant, two-branch tests, or tests spread across methods.
- The `switch_kind` and `default_action` columns are line heuristics. The judgment columns (`subject_type`, `domain`, `classification`, `contract_table`, `change_30_action`) were set by reading each site.

| Module | hides-exhaustiveness | closed-primitive | open-domain | total |
|---|---:|---:|---:|---:|
| function | 23 | 0 | 1 | 24 |
| codegen | 21 | 0 | 2 | 23 |
| planner | 19 (incl. 1 chain) | 0 | 0 | 19 |
| optimizer | 11 | 0 | 1 | 12 |
| processor | 8 | 4 | 2 | 14 |
| storage | 2 (incl. 1 chain) | 25 | 10 | 37 |
| expression | 6 | 0 | 1 | 7 |
| catalog | 0 | 0 | 6 | 6 |
| common | 2 | 3 | 2 | 7 |
| binder | 2 | 0 | 1 | 3 |
| tools | 1 (chain) | 0 | 4 | 5 |
| parser | 0 | 0 | 2 | 2 |
| main | 0 | 0 | 1 | 1 |
| **total** | **95** (92 defaults + 3 chains) | **32** | **33** | **160** |

By subject:
- **`hides-exhaustiveness`, 95.** The subject is an enum or sealed type, and a new constant or subtype would silently take the default.
  - `LogicalOperator` 25 + 1 chain: optimizer passes, `PlanValidator` (7, of which `:281` and `:379` skip support/invariant checks), `PhysicalMapper:141/496`, and `PlanPrinter`.
  - `LogicalTypeId` 21: 18 in `CastRules`, plus `LogicalTypeId:120/144`, `ExpressionDescription:54`, and `LiteralExpressionEvaluator:57`.
  - `PhysicalTypeId` 14, and `ScalarImplementation` 13 (codegen comparison templates, `Capabilities`, `ComparisonKernels`).
  - `BoundExpression`/`BoundValue`/`ExpressionDescription` 8; `WalRecord` chains 2; other enums 12.
  - The 35 sites over a contract type (`LogicalTypeId`, `PhysicalTypeId`) become compile-checked once changes 28–30 land. The `LogicalOperator` and `ScalarImplementation` sites are not contract types, but AGENTS.md's rule ("Every behavioral switch over a contract enum or a sealed type") covers `LogicalOperator` as a sealed type.
- **`closed-primitive`, 32.** Raw `int` codes:
  - 25 in `storage`: physical/logical type codes in `CatalogReader`, `StorageMetadataReader`, and `SerializedLogicalType`, and the 5 `ColumnPredicate` predicate codes;
  - 4 in `processor`: `JoinPayloads:114/173` and `RowBuffer:266/390`, where every width other than 8/4/2 is silently treated as 1 byte instead of failing;
  - 3 in `common`.
  - 27 depend on the proposed `Types` table. The 5 `ColumnPredicate` codes have no contract table and need a local enum.
- **`open-domain`, 33 (legitimate):** `String` keyword tables (9), `char` escapes (3), raw native codes that fail with `FormatException` or render `CODE<n>` (18), and `Object` pattern switches (3).

Side findings from the audit:
- `Codecs.name` and `StorageMetadata.compressionName` render codec 4 differently (Contradictions C2).
- `IndexConstraintType.fromNativeCode` and `IndexDefinitionType.fromNativeCode` reject unknown native codes with `IllegalArgumentException`, not `FormatException`. That breaks the AGENTS.md rule that unsupported native content fails deterministically under the format error type. Change 29 should fold this into the `NativeFormat` index enums.

### Error Prone probe

Script: `scripts/errorprone_probe.sh` (design D5). It uses two scratch copies made with `git archive HEAD`: `/tmp/ep-base` (unchanged) and `/tmp/ep-probe` (with the plugin). Dependency locking is commented out in both copies, and the runs pass `--dependency-verification=off`, so the real tree, its lockfiles, and `.git` are untouched.

| Item | Value |
|---|---|
| Error Prone | `com.google.errorprone:error_prone_core:2.51.0` (latest release on Maven Central, 2026-10-28) |
| Gradle plugin | `net.ltgt.errorprone` 5.1.1 |
| JDK / Gradle | toolchain JDK 25 (forked javac; the plugin adds the `--add-exports`/`--add-opens` and `-XDcompilePolicy=simple` flags itself), Gradle 9.8.1 |
| Checks | `disableAllChecks = true`; `MissingCasesInEnumSwitch`, `UnnecessaryDefaultInEnumSwitch` as **warnings**, so every module compiles and all findings are collected; `excludedPaths = .*/build/generated.*` (ANTLR) |
| Command | `./gradlew compileJava --no-daemon --no-build-cache --rerun-tasks --dependency-verification=off` |
| Outcome | `BUILD SUCCESSFUL` in both copies, in two runs |
| Compile time | run 1: 22 s baseline, 26 s probe; run 2: 21 s baseline, 24 s probe; about +3–4 s (+14–18 %) for all 15 modules' `compileJava` |
| Findings in real code | **0** |
| Canary | an extra `EpCanary.java` in the probe copy: `MissingCasesInEnumSwitch` at line 7 and `UnnecessaryDefaultInEnumSwitch` at line 24 fired as expected, so the checks were active |

**Cross-check with `data/defaults.tsv`.** Zero findings is consistent with the audit, and it shows that the two checks do not cover change 30's need:
- `MissingCasesInEnumSwitch` fires only on statement switches with no `default`. The project's enum switches either have a `default` or are switch expressions, which javac already checks for exhaustiveness.
- `UnnecessaryDefaultInEnumSwitch` fires only when the cases already cover every constant. It is silent here, which means none of the 59 `hides-exhaustiveness` enum defaults is merely redundant: each one either hides at least one missing constant or has a form the check does not inspect.
- The canary's third method, a switch expression with `case RED -> 1; default -> 0;`, is the exact pattern behind the 92 hiding defaults, and neither check reports it.
- Neither check looks at sealed-type pattern switches (33 sites) or if-chains (3).

Verdict: Error Prone **runs cleanly on JDK 25 with Gradle 9.8.1** (VERIFIED), at a modest cost. With only these two checks it would enforce nothing for the 95 sites. Change 30 needs its architecture-test fallback, or a custom check: a `default` arm in a switch whose selector is an enum or sealed type, allowed only through an explicit allowlist of open-domain sites. That is a bytecode or source scan; `data/defaults.tsv` gives the starting allowlist (33 open-domain rows).



## Verification log

Commands run on commit `9036582` inside the dev container (JDK 25 toolchain, Gradle 9.8.1). Container-only paths (`/tmp`) are not archived.

| Check (task) | Result |
|---|---|
| `git status --porcelain` before any work (1.1) | only the untracked change documents of this directory |
| `timeout 600s ./gradlew classes testClasses --no-daemon` (1.2) | exit 0 |
| LOC raw totals vs `wc -l` per module and source set (1.2) | 39 of 39 equal |
| `type_facts.py` spot checks against source (1.3) | 6 of 6 match (record, sealed interface, nested record, package-private class, private nested class, synthetic switch map) |
| Module edges from bytecode vs `dependency-edges.json` and Gradle (1.4) | bytecode = Gradle-declared (52/52), ⊆ allowlist; 5 allowlist edges unused (`data/module-edges.tsv`) |
| Large classes (2.1) | 21 classes > 600 raw lines; all 8 named in the proposal and the 13 others have a breakdown and verdict |
| Dead-code candidates verified by grep (2.2) | 36 candidates; 22 dropped with reasons, 14 confirmed (`scripts/judgments/dead-code.tsv`) |
| Verdicts cite evidence (2.3) | H1 and H3 cite `data/registry.tsv`, `data/loc-files.tsv`, `data/class-edges.tsv`, and `file:line` |
| Hot-path rows vs grep (2.4) | 253 = 253; all 23 `hot` rows map to REF-01 or REF-06, or are explicitly deferred to 32 (`PageFile`) |
| Oracle mapping (2.5) | 68 implementations: 18 oracle, 12 test-reference, 31 generated-support with a named test, 7 unjustified (findings F1–F4, F6) |
| `default` rows vs grep (3.1) | 157 = 157 (`grep -rnE "default ->\|default:" --include=*.java */src/main/java \| wc -l`), plus 3 chains; totals per module and classification in the report |
| Error Prone probe (3.2) | VERIFIED: two runs, 0 findings, canary 2 of 2; real tree untouched |
| Contract-fact coverage (4.1) | `scripts/hand_tables.py`: every `LogicalTypeId`, `PhysicalTypeId`, codec ID, and index kind has a row; every `file:line` resolves; a negative test with rows removed reports them |
| Human tables trace to facts (4.2) | each table row carries its `fact_id`; tables generated from `data/contract-facts.tsv`; `find . -name '*.java'` in this directory is empty |
| REF format (4.3) | 11 candidates, each with evidence, scope, tests, risk, size, ordering, and API impact (none on the public API; support-matrix changes flagged for `CHANGELOG.md`) |
| Contradictions (4.4) | C1–C6, each quoting both texts with `file:line` and a recommended resolution |
| `scripts/regenerate.sh` from an empty `data/` (5.1) | second run: "data/ regenerated identically" (the first run differed only in `registry.tsv` and `placeholders-all.tsv`, which predated a script fix) |
| `timeout 600s ./gradlew checkFormat --no-daemon` (5.1) | exit 0 |
| `timeout 600s ./gradlew check --no-daemon` (5.1) | exit 0, `BUILD SUCCESSFUL` (18 tasks executed, 80 up to date or from the build cache; the tree is unchanged, so cached test results apply) |
| `git diff --check`; `git status --porcelain` (5.1) | no output from `git diff --check`; only this change directory is untracked or changed |
| `timeout 60s openspec validate 25-analyze-refactoring-opportunities` (5.2) | "Change '25-analyze-refactoring-opportunities' is valid", with `skip_specs` |

Not run: benchmarks, JMH, and JFR (design non-goal; the harness arrives in 27). Hot/cold verdicts are static and should get a JFR check after 27. No commit was made: `.git` is read-only in the container, and commits are the maintainer's.

