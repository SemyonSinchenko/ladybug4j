# Design

## Context

See `proposal.md` for the motivation. Change 25's report
(`openspec/changes/archive/2026-10-28-25-analyze-refactoring-opportunities/report.md`, sections
"Proposed `NativeFormat`" and "Proposed `Limits`", and `data/contract-facts.tsv`) is the input
inventory: 66 facts proposed for `NativeFormat`, 25 for `Limits`, each with its definition sites.

Change 28 built the mechanism this change reuses:
- the package `common.contract` with `HUMAN_OWNED`, `contract.sha256`, and `ContractSurfaceTest`
  (file list, hash, reflection shape, and source scan);
- final holder classes with nested enums, so the table shape and the "only `java.lang` and
  contract types" rule already hold;
- the formatter exclusion of the contract directory;
- the hand-written `SupportMatrix.toJson` with its byte-for-byte check of the committed
  `support-matrix.json`.

Report items already resolved by changes 25.1 and 28, so this change does not repeat them:
- C2: `Codecs.name` renders code 4 as `ALP`, and `StorageMetadata` no longer has its own name
  switch.
- C4: the geometry text says "131072-row node groups".
- `IndexConstraintType`/`IndexDefinitionType.fromNativeCode` already throw `FormatException`.

Native facts are read from the tag, not the checkout (`ladybug/` is at `v0.21.2-103`):
`git -C ladybug show v0.21.1:<path>`. The relevant sources are
`src/include/common/constants.h` (`BufferPoolConstants`, `StorageConstants`),
`src/include/storage/compression/compression.h` (`CompressionType`),
`src/include/storage/index/index.h` (`IndexConstraintType`, `IndexDefinitionType`), the generated
`system_config.h` values of the release build, and `StorageVersionInfo`.

## Goals / Non-Goals

**Goals:**
- Two files, `NativeFormat.java` and `Limits.java`, that a maintainer can review as tables.
- Every listed fact has one definition, and every former site reads it or is recorded as
  decoder-local (see the specs).
- One shared set of little-endian `ValueLayout`s instead of about 60 per-file declarations.
- Codec and index rows in `support-matrix.json` generated from the tables.

**Non-Goals:**
- Changing any native value, diagnostic text, or behavior.
- Structure-specific facts: WAL record and table-type codes, catalog entry tags, catalog internal
  OID start, expression-type codes, header byte counts, the serialized bool encoding, the
  HyperLogLog register count, and per-decoder count and length bounds. They stay next to their
  decoders (AGENTS.md, proposal Non-goals).
- Plan-time tuning constants: planner DP bounds, retained plans per subgraph, SIP minimum extend,
  join chunk shift, direct-join density, morsels per thread, data-chunk pool retention, and the
  code generation cache and threshold defaults. They are optimizer and operator settings, not
  engine limits, and stay with their options records.
- The index access-mode enums (`storage.IndexAccessMode` and the planner's two-value subset).
  They are disclosure vocabulary, not native format, and the planner subset is deliberate.
- Using the pool shares. Change 31 implements the pools and reads them.

## Decisions

### D1. Files and placement

`common/.../common/contract/` gains:

| File | Content |
|---|---|
| `NativeFormat.java` | final holder class: format constants and nested enums `CompressionType`, `CodecSupport`, `IndexType`, `IndexConstraintType`, `IndexDefinitionType`, `IndexKeyType`, `CapabilityLevel`, `ByteOrderKind`, `MaskPolarity` |
| `Limits.java` | final holder class with `static final` constants only |

Both are added to `HUMAN_OWNED`, and `contract.sha256` is rewritten with five lines sorted by
name. This is the last change in which an agent writes the hash file (AGENTS.md).

The storage enums `IndexConstraintType` and `IndexDefinitionType` move into `NativeFormat`
unchanged in name and code. Their `fromNativeCode` lookups move to a new storage helper
`IndexCodes` (as `LogicalTypeUtils` did for change 28), because contract files contain no
behavior. The old storage files are deleted, not aliased.

Alternative: a third file for indexes. Rejected: the index vocabulary is native format, and the
proposal names two files.

### D2. `NativeFormat` constants

| Constant | Value | Former site |
|---|---|---|
| `NATIVE_TAG` | `"v0.21.1"` | `FormatInspector`, `WalInspector`, `FunctionRegistry` literals |
| `STORAGE_VERSION` | `47L` | `DatabaseHeader.STORAGE_VERSION` |
| `HEADER_FORMAT_VERSION` | `2` | `DatabaseHeader.HEADER_FORMAT_VERSION` |
| `MAGIC` | `"LBUG"` | `DatabaseHeader.MAGIC` (`byte[]`) |
| `PAGE_SIZE` | `4096` | `SystemConfig.PAGE_SIZE` |
| `NODE_GROUP_SIZE` | `131072` (rows) | `SystemConfig.NODE_GROUP_SIZE` |
| `CHUNKED_NODE_GROUP_CAPACITY` | `2048` (rows) | literal in `NodeScanMorsels` and node-group readers |
| `INVALID_PAGE_IDX` | `-1` (`0xFFFFFFFF`) | `PageRange.INVALID_PAGE_IDX` |
| `INVALID_ID` | `-1L` (`UINT64_MAX`) | `InternalId`, `CatalogEntryId`, `StorageMetadata` |
| `OPERATING_SYSTEM`, `ARCHITECTURE` | `"Linux"`, `"x86_64"` | `PlatformSupport` literals |
| `POINTER_BYTES` | `8` (LP64) | none (unpinned) |
| `BYTE_ORDER` | `ByteOrderKind.LITTLE_ENDIAN` | per-file `ByteOrder.LITTLE_ENDIAN` |
| `NATIVE_NULL_MASK`, `ARROW_VALIDITY` | `MaskPolarity.SET_MEANS_NULL`, `SET_MEANS_VALID` | `Validity`, `Codecs` comments |
| `BITMAP_WORD_BYTES` | `8` (least-significant bit first) | `Validity`, `Codecs` |
| `VALUE_ALIGNMENT` | `1` | `Types` alignment column (the same fact, stated for readers) |
| `HASH_NULL`, `MURMUR64_MULTIPLIER`, `HASH_COMBINE_MULTIPLIER` | `-1L`, `0xd6e8feb86659fd93L`, `0xbf58476d1ce4e5b9L` | `IndexKeyCodec`, `VectorHashFunctions`, `StringKernels`, `WalChecksum` |

`MAGIC` is a `String` because contract fields may not be arrays. `DatabaseHeader` compares each
byte against `MAGIC.charAt(i)`, which is ASCII.

`CHUNKED_NODE_GROUP_CAPACITY` is native `min(DEFAULT_VECTOR_CAPACITY, NODE_GROUP_SIZE)`, a
format fact. It is a separate constant from the execution vector capacity in `Limits`, although
both are 2048. Format geometry reads the former, and execution batches read the latter. A test
pins both to the native values, so neither can drift silently, and a future change of the
execution batch size cannot change format reading.

The page padding rule ("trailing bytes of a section page are never interpreted") and the
validity tail rule ("unused tail bits are zeroed before exposure") have no value. They are stated
in the Javadoc of `NativeFormat` next to the polarity constants, and stay enforced by the
existing tests.

The hash constants are native function constants that the native hash index layout depends on
(slot choice). They are duplicated across four files in two modules today, so they move.

Alternative: an enum `Platform` with one row. Rejected: one row is not a table, and constants are
easier to read.

### D3. Shared little-endian layouts

A new non-contract class `common.compat.ser.NativeLayouts` declares the little-endian unaligned
`ValueLayout`s once (`LE_SHORT`, `LE_INT`, `LE_LONG`, `LE_FLOAT`, `LE_DOUBLE`, and the `char`
form where used). It sits outside the contract package because `ValueLayout` is not a
`java.lang` type. A static initializer check fails class loading if
`NativeFormat.BYTE_ORDER != LITTLE_ENDIAN`, so a contract edit is caught at once instead of
reading wrong bytes.

The per-file `ValueLayout....withOrder(ByteOrder.LITTLE_ENDIAN)` declarations (about 60 in 24
files) are replaced by imports. `static final` fields of another class are constants to C2 as
well, so hot loops are unchanged. The codegen templates keep emitting the layouts they emit
today, because generated source may name only trusted template text; the template text refers
to `NativeLayouts` instead of declaring its own.

`PlatformSupport` reads `OPERATING_SYSTEM`, `ARCHITECTURE`, and `BYTE_ORDER`. It keeps the JVM
spelling alias `amd64` locally, because that is a JVM property detail, not a native fact.
`ByteBuffer` users (`Int128`) map `ByteOrderKind` to `ByteOrder` through `NativeLayouts.ORDER`.

### D4. Codec table

```java
public enum CompressionType {
  //                   code  support
  UNCOMPRESSED(          0,  CodecSupport.DECODED,        "07"),
  INTEGER_BITPACKING(    1,  CodecSupport.DECODED,        "07"),
  BOOLEAN_BITPACKING(    2,  CodecSupport.DECODED,        "07"),
  CONSTANT(              3,  CodecSupport.DECODED,        "07"),
  ALP(                   4,  CodecSupport.METADATA_ONLY,  "16"),
}
```

`CodecSupport` mirrors `TypeSupport`: each class has a `SupportStatus` and a scope sentence
(`DECODED` is `IMPLEMENTED`; `METADATA_ONLY` is `PLACEHOLDER`, because no value is produced).
The constant name is the native name, and `nativeCode` is the explicit code (no ordinals). The
`since` values above are proposed and verified against the archive like change 28's D6 (for
example, ALP metadata decoding may date from change 09 or 16); a contradiction is escalated.

Readers:
- `Codecs.name` renders the row name or `COMPRESSION<n>` for unknown codes, exactly as today.
- `Codecs.isSupported`/`requireKnown` check `support() == DECODED`.
- `Codecs.supportedCodes()` builds its string from the `DECODED` rows; the text is unchanged
  and pinned by a test.
- `StorageMetadataReader` replaces `compressionCode > Codecs.ALP` with a by-code lookup, keeping
  the diagnostic text, and the ALP branch compares with the table row.
- The `Codecs.UNCOMPRESSED`…`ALP` int constants are deleted. Switch sites over raw codes keep a
  `default` arm (open domain) and use `CompressionType.X.nativeCode()` labels only where Java
  permits constant labels; otherwise they resolve the row first and switch over the enum without
  `default`. Change 30 converts the rest.

### D5. Index tables

```java
public enum IndexType {
  //       name    storage-info bytes  capability
  HASH(   "HASH",  8,                  CapabilityLevel.F2_HASH),
  ART(    "ART",   16,                 CapabilityLevel.F2_ART),
}
public enum IndexKeyType { INT64(LogicalTypeId.INT64), DATE(LogicalTypeId.DATE), STRING(LogicalTypeId.STRING) }
```

`IndexKeyType` references `Types.LogicalTypeId`, which is allowed (contract type). The storage
class of the same name is renamed `IndexKeyEncoding` (it holds codec mechanics: `KeyForm`, width,
display name) and builds its three instances from the contract rows. Its date special case
(physically INT32, logically DATE) is decoder logic and stays.

Readers of the type names: `IndexStorageInfo.Hash/Art.form()`, `IndexMetadataReader` (known-type
check and the width match), and `IndexRebuilder`. The `Opaque` form name stays local, because it is not native.
`catalog.CatalogEntry`'s `case 0 -> "HASH"` renders the table partition method (`HASH`, `RANGE`,
`LIST`), not an index type, and stays local (maintainer decision, 2026-10-28).

`CapabilityLevel` rows carry the published name as a column, since `F2-HASH` is not a Java
identifier: `F0("F0")`, `W0("W0")`, `F1("F1")`, `I0("I0")`, `F2_HASH("F2-HASH")`,
`F2_ART("F2-ART")`, `Q1("Q1")`, `A0("A0")`. Readers are the literals in `FormatInspector` and
`WalInspector` and the index capability-gate reasons.

Whether a gate is open is code state, not a contract column. The table states only which level
gates a type.

### D6. `Limits`

| Constant | Value | Former site |
|---|---|---|
| `DEFAULT_VECTOR_CAPACITY` | `2048` | `SystemConfig`, `VectorLayout.DEFAULT_CAPACITY`, 5 literals |
| `MAX_VECTOR_CAPACITY` | `1_000_000_000` | `VectorLayout` |
| `MAX_FIXED_BYTE_WIDTH` | `64` | `VectorLayout` |
| `DEFAULT_QUERY_MEMORY_BYTES` | `4L << 30` | `DatabaseOptions.DEFAULT_QUERY_MEMORY_LIMIT` |
| `WORKER_CREDIT_CHUNK_BYTES` | `1L << 20` | `MemoryGovernor` |
| `QUERY_TIMEOUT_MILLIS` | `600_000` | `ExecutionOptions` |
| `WORKER_STOP_TIMEOUT_MILLIS` | `30_000` | `ExecutionOptions.DEFAULT_JOIN_TIMEOUT`: the worker thread-join deadline after cancellation, not a hash-join build wait (maintainer decision, 2026-10-28) |
| `CODEGEN_COMPILE_TIMEOUT_MILLIS` | `30_000` | unnamed literal in `CodegenOptions` |
| `STATISTICS_LOCK_WAIT_MILLIS` | `120_000` | `PlannerStatisticsCollector` |
| `INDEX_LOAD_WAIT_MILLIS` | `120_000` | `IndexStore` |
| `TASK_POLL_MILLIS` | `20` | `Task` |
| `MEMORY_WAIT_TIMEOUT_MILLIS` | `30_000` | new; read by change 31 |
| `DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL` | `80` | new; native `DEFAULT_PHY_MEM_SIZE_RATIO_FOR_BM` |
| `PAGE_CACHE_SHARE_PERCENT` | `40` | new; read by change 31 |
| `EXECUTION_SHARE_PERCENT` | `40` | new |
| `CLIENT_RESULTS_SHARE_PERCENT` | `10` | new |
| `DERIVED_SHARE_PERCENT` | `10` | new |

The exact values of the moved constants are read from their current sites during
implementation; the table records the change 25 inventory, and a differing current value wins
and is noted in the site audit.

Durations are `long` milliseconds, because `java.time.Duration` is not a `java.lang` type. The
options records keep their `Duration` fields and build their defaults with
`Duration.ofMillis(Limits.X)`.

Percentages are `int`, not `double`: a reviewer reads `80` more easily than `0.8`, and integer
shares sum exactly. Change 31 defines what a share means (target, cap, or borrowing limit). The
values above are this design's proposal for the maintainer's review of the hash; the specs fix
only their count, range, and sum, so a maintainer may change them without a spec change.

**Maximum string length.** The proposal lists it, but native `v0.21.1` defines no engine-wide
string limit (`string_t` lengths are `uint32`), and Ladybug4j has four different bounds that
protect four structures from hostile input: catalog strings 1 MiB, WAL strings 64 KiB, the ART
prefix stream 1 MiB, and encoded index keys 16 MiB. One constant would either loosen three
bounds or break one decoder. Following the report's recommendation, they stay decoder-local
and named, and the site audit records each. `Limits` gets no string constant. This is stated
in the spec ("Decoder bounds stay local").

### D7. Support matrix

`SupportMatrix.toJson` gains two top-level arrays after `"types"`:
- `"codecs"`: one object per `CompressionType` row in native-code order, with `name`,
  `nativeCode`, `support`, `status`, `since`, and `scope`;
- `"indexTypes"`: one object per `IndexType` row in table order, with `name`,
  `storageInfoBytes`, and `capability` (the published level name).

Serialization stays hand-written and deterministic. The existing byte-for-byte check of the
committed file covers the new arrays. `build-manifest.json` is regenerated with the existing
task. The `contracts` array changes only by the registry entries this change adds, renames, or
deletes (`CommonContracts` gains `NativeFormat`, `Limits`, and `NativeLayouts`; `StorageContracts`
loses `SystemConfig`, `IndexConstraintType`, and `IndexDefinitionType`, and gains `IndexCodes`;
the `IndexKeyType` rename is internal).

`SystemConfig` is deleted: its three constants move, and its Javadoc text is in `NativeFormat`.
Its geometry scope string, built from the constants and byte-identical, moves into the
`supportedScope` of `LBJ-storage-database-header`, because a support entry must name an existing
public type (maintainer decision, 2026-10-28).

### D8. Tests

- `ContractSurfaceTest` needs no new rule. It picks up the two files through `HUMAN_OWNED`. Its
  reflection check of accessors covers the new enums.
- New `NativeFormatTest` pins every constant and row against values cited in this change's
  `native-facts.md`, including the codec support classes and `since` values against the archive
  (the same helper as `TypesTest`).
- New `LimitsTest` pins every constant, asserts that timeouts are positive, and that the four
  shares are within 1 to 100 and sum to 100.
- Storage: `IndexCodesTest` covers the by-code lookups and their `FormatException` text; a codec
  test asserts that `Codecs.name`, `supportedCodes`, and the unknown-code diagnostics are
  unchanged for every code from 0 to 255.
- `NativeLayoutsTest` asserts every layout is little-endian and unaligned.
- The existing format, catalog, node-scan, CSR, index, WAL, and inspector fixture tests must pass
  unchanged; they are the behavior gate.

## Risks / Trade-offs

- **[Wide mechanical diff: layouts in 24 files, geometry in about 25]** → One commit per module
  group with the build green after each, and nothing else changed in those files.
- **[Layout move affects hot loops]** → `static final` layout constants fold the same from any
  class. The existing allocation-budget tests and the node-scan JMH smoke case confirm no
  regression; run only the `smoke` preset.
- **[Invented values for pool shares and the memory wait]** → They have no consumer until change
  31, are flagged as proposals in this design, and are fixed only after the maintainer reviews the
  hash.
- **[Same value 2048 in two files]** → Deliberate (D2). A test pins both to native, and the
  Javadoc of each names the other.
- **[Generated source text changes]** → Codegen cache keys and golden template snapshots change.
  The template snapshot tests are regenerated by their existing task, and the differential suite
  must pass unchanged.
- **[Agent regenerates the hash later]** → After this change, `contract.sha256` is
  maintainer-owned; the failure message already says so.

## Migration Plan

None. Internal and behavior-preserving. The visible changes are the new `"codecs"` and
`"indexTypes"` arrays and the renamed or added registry entries in `support-matrix.json` and
`build-manifest.json`, recorded by this change's specs.
