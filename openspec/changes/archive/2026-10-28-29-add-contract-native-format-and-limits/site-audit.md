# Site audit

## 6.4 Node-scan JMH smoke

Scope: `timeout 1200s ./gradlew jmh -Ppreset=smoke -Pinclude='StorageReadBenchmark.nodeScan' --no-daemon`
(JMH 1.37, JDK 25.0.4.1, 1 fork, 2 × 1 s warmup, 3 × 1 s measurement, GC profiler). Smoke only;
the full matrix was not run.

Six runs, alternating where possible. "Before" is the `HEAD` tree (`a8a1a82`): run B1 in the
working tree before any source edit, runs B2 and B3 in a `git archive HEAD` export under `/tmp`.
"After" is the working tree with this change (layouts, contract reads, codec table).

| Run | `nodeScanBitpackedInt64` ns/op | B/op | `nodeScanNullableDate` ns/op | B/op | `nodeScanDictionaryString` ns/op | B/op |
|---|---:|---:|---:|---:|---:|---:|
| B1 | 6914.5 ± 1157.3 | 60.79 | 8388.1 ± 215.2 | 54.90 | 58671.3 ± 6086.6 | 126.59 |
| A1 | 9142.5 ± 2202.9 | 60.93 | 8379.3 ± 1130.4 | 54.92 | 61558.3 ± 4828.4 | 126.80 |
| A2 | 8498.6 ± 2076.8 | 60.89 | 8496.5 ± 2412.5 | 54.92 | 59888.9 ± 2545.2 | 126.74 |
| B2 | 7852.4 ± 1286.0 | 60.86 | 8647.2 ± 2029.8 | 54.95 | 63504.9 ± 21324.7 | 126.90 |
| A3 | 7121.6 ± 1796.6 | 60.82 | 8309.0 ± 1276.0 | 54.90 | 64773.1 ± 39213.6 | 126.90 |
| B3 | 8521.9 ± 1275.2 | 60.89 | 8272.6 ± 693.0 | 54.90 | 61171.1 ± 6783.1 | 126.76 |

Allocation per operation is unchanged in every case (within 0.2 B/op). Time per operation
overlaps between before and after for all three cases: the bitpacked case spans 6915–8522 ns
before and 7122–9143 ns after, and the machine drifts by more than that between runs of the same
tree. No regression is visible beyond the noise of a smoke run (1 fork, 3 × 1 s). This is a smoke
result only; the full matrix was not run.

## 6.1 Definition sites of the change 25 facts

Input: every row of
`archive/2026-10-28-25-analyze-refactoring-opportunities/data/contract-facts.tsv` whose
`proposed_home` is `NativeFormat` or `Limits` (91 rows). Status is one of **deleted** (the
definition is gone), **reads contract** (the site now reads `NativeFormat`, `Limits`, or a
contract row), or **local** (stays next to its decoder or options record, with the reason).
Locations are current; `m/.../X.java` abbreviates `m/src/main/java/io/github/semyonsinchenko/ladybug4j/m/X.java`.

### Codecs

| Fact | Status | Current site and note |
|---|---|---|
| CODEC-UNCOMPRESSED, CODEC-INTEGER_BITPACKING, CODEC-BOOLEAN_BITPACKING, CODEC-CONSTANT | deleted / reads contract | `Codecs` int constants and `name` switch deleted; `Codecs.java:28` (`BY_CODE`), `:30` (`SUPPORTED_CODES`), `:35` (`name`) and `open` switch over `CompressionType`; codec `code()` methods return `CompressionType.X.nativeCode()`; `CsrGroup.java:337`, `Column`, `ChunkedNodeGroup` compare against rows. `StorageContracts.CODECS` scope prose unchanged (`StorageContracts.java:150`). |
| CODEC-ALP | reads contract | `StorageMetadataReader.java:308,314,319` resolve the row and compare with `CompressionType.ALP`. |
| CODEC-MAX-CODE | deleted | `compressionCode > Codecs.ALP` replaced by the by-code lookup `Codecs.compressionType` (`StorageMetadataReader.java:308`); same diagnostic text. |

### Index vocabulary

| Fact | Status | Current site and note |
|---|---|---|
| INDEX-HASH, INDEX-ART | reads contract | `IndexStorageInfo.java:42,89` (`form()`), `IndexMetadataReader.java:179` (`IndexCodes.indexType`), `:450,460,479,514`, `IndexRebuilder.java:38,43,81`, `FormatInspector.java:432` (capability column) and its width switch read `IndexType`. `IndexCapabilities.java:23-24` holds the gate booleans only (code state, D5). |
| INDEX-OPAQUE | local | `IndexStorageInfo.java:99`: the `Opaque` form is a Ladybug4j inspection shape, not a native type (D5). |
| INDEX-REBUILT-HASH, INDEX-REBUILT-ORDERED | local | `RebuiltHashIndex.java:21`, `RebuiltOrderedIndex.java:20`: I0 implementations, not native format. |
| INDEX-CONSTRAINT-PRIMARY, INDEX-CONSTRAINT-SECONDARY_NON_UNIQUE | deleted | `storage/IndexConstraintType.java` deleted; rows in `NativeFormat.IndexConstraintType`; lookup `IndexCodes.constraintType`. |
| INDEX-DEFINITION-BUILTIN, INDEX-DEFINITION-EXTENSION | deleted | `storage/IndexDefinitionType.java` deleted; rows in `NativeFormat.IndexDefinitionType`; lookup `IndexCodes.definitionType`. |
| INDEX-ACCESS-NATIVE, INDEX-ACCESS-REBUILT, INDEX-ACCESS-SCAN | local | `storage/.../IndexAccessMode.java:11-13`, `planner/.../IndexAccessMode.java:9-10`: disclosure vocabulary, design Non-Goals. |
| INDEX-PK-NAME | local | `processor/.../PhysicalMapper.java:66`, also `storage/.../NodeTable.java:240`: native `PrimaryKeyIndex::DEFAULT_NAME` `"_PK"`, a catalog entry name, not part of the D2/D5 tables. |
| INDEX-NULL-HASH | deleted / reads contract | `IndexKeyCodec.NULL_HASH` and `StringKernels.NULL_HASH` deleted; `NativeFormat.HASH_NULL` read at `StringKernels.java:115`, `VectorHashFunctions.java:220,264,308,353,409`, `IndexKeyCodec`. |
| INDEX-MURMUR-MULTIPLIER | deleted / reads contract | `IndexKeyCodec`, `VectorHashFunctions` constants and the two `StringKernels` literals deleted; `NativeFormat.MURMUR64_MULTIPLIER` at `StringKernels.java:145,147`, `VectorHashFunctions.java:622,624`, `IndexKeyCodec`. |
| INDEX-COMBINE-MULTIPLIER | deleted / reads contract | `IndexKeyCodec`, `StringKernels`, `WalChecksum.WORD_MULTIPLIER` deleted; `NativeFormat.HASH_COMBINE_MULTIPLIER` at `StringKernels.java:140`, `IndexKeyCodec`, `WalChecksum`. Test-side oracles (`main/.../WalRoutingSupport.java:16`, `tools/.../WalTestSupport.java:16`) keep independent literals on purpose. `main/.../PlannerStatisticsCollector.java` `mix` uses the same number as the SplitMix64 finalizer, an unrelated Ladybug4j hash. |

### WAL, catalog, and expression codes

| Fact | Status | Current site and note |
|---|---|---|
| WAL-TABLE-TYPE | local | `storage/.../wal/WalPayloadDecoder.java:31-36`: WAL record code (design Non-Goals). |
| WAL-REL-DIRECTION | local | `WalPayloadDecoder.java:38-40`, `storage/.../RelDirection.java:18-20`, `binder/.../GraphPatternBinder.java:40`: record and binder codes (design Non-Goals). |
| CATALOG-TAG-* (15 rows) | local | `catalog/.../CatalogEntryTags.java:20-62`: catalog entry tags (design Non-Goals). |
| CATALOG-INTERNAL-OID-START | local | `catalog/.../CatalogSet.java:21` (design Non-Goals). |
| FMT-EXPRESSION-TYPE-CODES | local | `parser/.../expression/ExpressionType.java:11`, `storage/.../ColumnPredicate.java:37`, `CatalogReader`: expression-type codes (design Non-Goals). |
| FMT-BOOL-WIRE | local | `common/.../compat/ser/FormatReader.java:120` (`readBool`): serialized bool encoding (design Non-Goals). |
| FMT-HLL-REGISTERS | local | `storage/.../HyperLogLog.java:14`, `StorageMetadataReader.java:58`: register count (design Non-Goals). |
| FMT-INT128-WIDTH | reads contract | `Int128.java:17` reads `Types.PhysicalTypeId.INT128.width()` (change 28). |
| FMT-INTERNAL-ID-AOS | reads contract | `InternalId.java:23` reads `Types.PhysicalTypeId.INTERNAL_ID.width()`; the field order is the record's encoding, fixture-tested. |

### Capability levels

| Fact | Status | Current site and note |
|---|---|---|
| SUPPORT-LEVEL-F0, -W0, -F1, -I0, -F2-HASH, -F2-ART, -Q1 | reads contract | Every capability name in a `src/main` string literal now reads `CapabilityLevel.X.publishedName()` (or `IndexType.X.capability()` for index gates): `FormatInspector` (`COMPATIBILITY_LEVEL`, both scope strings, the index report), `WalInspector` (`COMPATIBILITY_LEVEL`, `PREREQUISITE_LEVEL`, opaque reason), `IndexMetadataReader` and `IndexSlot` gate reasons, `WalPayloadDecoder` and `PendingWalArtifacts` diagnostics, `StorageContracts`, `MainContracts`, `ToolsContracts` scopes, and `tools` `Inspector`/`WalInspect` reports. Text is byte-identical (fixture and golden tests). The scope sentence of `Types.TypeSupport.QUERY` ("Q1 subset") is inside the human-owned contract itself. |

### Format constants

| Fact | Status | Current site and note |
|---|---|---|
| FMT-STORAGE-VERSION | deleted | `DatabaseHeader.STORAGE_VERSION` deleted; `DatabaseHeader.java:45` reads `NativeFormat.STORAGE_VERSION`. |
| FMT-NATIVE-TAG | deleted | `FormatInspector.NATIVE_TAG` and `WalInspector.NATIVE_TAG` deleted; `FormatInspector.java:102`, `tools/.../WalInspect.java:97,394`, `function/.../FunctionRegistry.java:41,44` read `NativeFormat.NATIVE_TAG`. Prose that names the tag inside scope sentences and diagnostics ("v0.21.1 PageRange: ...", "is not defined by v0.21.1") is description, not a definition, and is unchanged. |
| FMT-MAGIC | deleted | `DatabaseHeader.MAGIC` (`byte[]`) deleted; `DatabaseHeader.java:38-41` compares against `NativeFormat.MAGIC.charAt(i)`; same diagnostic. |
| FMT-PAGE-SIZE | deleted | `SystemConfig` deleted; 15 storage readers and `tools/.../Inspector.java` read `NativeFormat.PAGE_SIZE`. |
| FMT-NODE-GROUP-SIZE | deleted | `SystemConfig` deleted; readers (for example `NodeScanMorsels.java:54,68`, `RelTableScanState`, `ChunkedNodeGroup`, `CsrGroup.MAX_HEADER_VALUES`) read `NativeFormat.NODE_GROUP_SIZE`. The geometry scope string moved to the database header entry (decision 1). |
| FMT-CHUNKED-NODE-GROUP-CAPACITY | reads contract | `NodeScanMorsels.java:24`, `PrimaryKeyScanNodeTable.java:203-204`, `NodeTableScanState.java:105,130`, `ChunkedNodeGroup.java:18` (Javadoc) read `NativeFormat.CHUNKED_NODE_GROUP_CAPACITY`: chunk alignment and range boundaries are format geometry. |
| FMT-ENDIANNESS | deleted / reads contract | All 41 per-file `withOrder(ByteOrder.LITTLE_ENDIAN)` layouts and `common/.../vector/LeLayouts.java` deleted; every user reads `NativeLayouts` (`common/.../compat/ser/NativeLayouts.java`), which derives `ORDER` from `NativeFormat.BYTE_ORDER`. `PlatformSupport.java:34`, `Int128`, `InternalId`, the Vector API loads of `VectorHashFunctions`, and the generated templates (`CodegenTemplates.java:460,477` emit `VectorOps.ORDER`, `VectorOps.java:24` reads `NativeLayouts.ORDER`) use `NativeLayouts.ORDER`. `function/.../AsciiVectorKernels.java` keeps `ByteOrder.nativeOrder()`: its ASCII high-bit word test is byte-order independent. |
| FMT-PLATFORM | reads contract | `PlatformSupport.java:24,30` read `OPERATING_SYSTEM` and `ARCHITECTURE`; the JVM spelling alias `amd64` stays local (D3). |
| FMT-NULL-MASK-POLARITY, FMT-BIT-ORDER, FMT-VALIDITY-TAIL | local (rule stated in contract) | `Validity.java:10,145,169`, `Codecs.java:22,243`: the inversion, LSB-first word order, and tail zeroing are implementation; the rules are stated in the `NativeFormat` Javadoc next to `NATIVE_NULL_MASK`, `ARROW_VALIDITY`, and `BITMAP_WORD_BYTES`, and stay enforced by the existing `Validity` and codec tests. |
| FMT-PAGE-PADDING | local (rule stated in contract) | `catalog/.../Catalog.java:16`, `CatalogReader.java:38`: rule stated in the `NativeFormat` Javadoc; enforced by the catalog/metadata tests. |
| FMT-INVALID-PAGE-IDX | deleted | `PageRange.INVALID_PAGE_IDX` deleted; `PageRange.java:23` and the index layouts read `NativeFormat.INVALID_PAGE_IDX`. |
| FMT-INVALID-ID | deleted | `InternalId.INVALID_TABLE_ID`/`INVALID_OFFSET`, `CatalogEntryId.INVALID`, `CommittedVisibility.INVALID_TRANSACTION` deleted; `InternalId.java:26`, `CatalogEntryId.java:21,34`, `CommittedVisibility.java:110,114`, `StorageMetadataReader.java:357` read `NativeFormat.INVALID_ID`. `HashIndexLayout.INVALID_OVERFLOW_SLOT` stays local: a slot-header field of the hash index layout. |

### Limits

| Fact | Status | Current site and note |
|---|---|---|
| LIMIT-VECTOR-CAPACITY | deleted / reads contract | `SystemConfig.DEFAULT_VECTOR_CAPACITY` and `VectorLayout.DEFAULT_CAPACITY` deleted; execution batches read `Limits.DEFAULT_VECTOR_CAPACITY`: `ResultCollector.java:39`, `FactorizedTableScan.java:22`, `RowBuffer.java:43`, `Task.java:247`, `IndexRebuilder.java:97`, `IndexMetadataReader.java:44`, `NodeGroup.java:145`, `NodeGroupScanState.java:43`, `NodeTableScanState.java:190`, `RelTableScanState.java:60`, and the scope strings `CommonContracts.java:354`, `ProcessorContracts.java:351`, `StorageContracts.java:231`. Local: `wal/WalPayloadDecoder.java:44` (`MAX_DECODED_VALUES`, a per-decoder count bound), `StorageMetadata.java:296` (`DELETED_VERSIONS_SLOTS`, the serialized length of a native `VectorVersionInfo` deletion array) and `CommittedVisibility.java:94` (`row >> 11`, its slot index): version-vector format geometry of the release build, pinned by the visibility fixture tests. |
| LIMIT-VECTOR-MAX-CAPACITY | deleted | `VectorLayout.MAX_CAPACITY` deleted; `VectorLayout` and `PackedChildSlices.java:187,192` read `Limits.MAX_VECTOR_CAPACITY`. |
| LIMIT-MAX-FIXED-BYTE-WIDTH | deleted | `VectorLayout.MAX_BYTE_WIDTH` deleted; `VectorLayout.java:60,63` read `Limits.MAX_FIXED_BYTE_WIDTH`. |
| LIMIT-STRING-INLINE | local | No Java definition; execution uses Arrow offsets and data (D6). |
| LIMIT-MAX-STRING-BYTES | local | Already named next to each decoder (task 5.2 needed no change): `CatalogReader.java:52` (`MAX_STRING_BYTES`, 1 MiB), `wal/WalPayloadDecoder.java:50` (`MAX_STRING_BYTES`, 64 KiB), `ArtPageStream.java:17` (`MAX_PREFIX_BYTES`, 1 MiB), `IndexKeyCodec.java:22` (`MAX_ENCODED_KEY_BYTES`, 16 MiB). |
| LIMIT-QUERY-TIMEOUT | reads contract | `ExecutionOptions.java:38` builds `DEFAULT_QUERY_TIMEOUT` from `Limits.QUERY_TIMEOUT_MILLIS`. |
| LIMIT-JOIN-TIMEOUT | reads contract | `ExecutionOptions.java:42` builds `DEFAULT_JOIN_TIMEOUT` from `Limits.WORKER_STOP_TIMEOUT_MILLIS`. The value is the worker stop deadline (decision 3). |
| LIMIT-CODEGEN-COMPILE-TIMEOUT | reads contract | `CodegenOptions.java:84`. |
| LIMIT-STATISTICS-LOCK-WAIT | reads contract | `PlannerStatisticsCollector.java:73`. |
| LIMIT-INDEX-LOAD-WAIT | reads contract | `IndexStore.java:35`. |
| LIMIT-TASK-POLL | reads contract | `Task.java:42`. |
| LIMIT-QUERY-MEMORY | reads contract | `DatabaseOptions.java:22`. |
| LIMIT-CREDIT-CHUNK | deleted | `MemoryGovernor.MAX_CREDIT_CHUNK_BYTES` deleted; `MemoryGovernor.java:137` reads `Limits.WORKER_CREDIT_CHUNK_BYTES`. |
| LIMIT-PAGE-FRAMES | local | `PageFrames.java:40`: per-scan frame setting, not an engine-wide limit. |
| LIMIT-POOL-RETENTION | local | `DataChunkPool.java:55`: data-chunk pool retention (design Non-Goals). |
| LIMIT-JOIN-MAX-ROWS | local | `JoinHashTable.java:50`: structural bound of the join table's int row ids. |
| LIMIT-JOIN-CHUNK-SHIFT, LIMIT-DIRECT-JOIN-DENSITY | local | `ExecutionOptions.java:49,52`: operator tuning (design Non-Goals). |
| LIMIT-MORSELS-PER-THREAD | local | `NodeScanMorsels.java:19` (design Non-Goals). |
| LIMIT-CODEGEN-DEFAULTS, LIMIT-CODEGEN-NODES-PER-RUN | local | `CodegenOptions.java:32,80-83`: code generation tuning (design Non-Goals). |
| LIMIT-PLANNER-DP-LEVEL, LIMIT-PLANNER-SUBGRAPHS, LIMIT-PLANNER-PLANS | local | `JoinOrderEnumerator.java:37-41`, `CanonicalRetention.java:5`: planner bounds (design Non-Goals). |
| LIMIT-SIP-MIN-EXTEND | local | `HashJoinSipOptimizer.java:47` (design Non-Goals). |

### Grep criteria

The task criteria use the pathspec `-- '*/src/main'`, which matches no file (a wildcard pathspec
must match the whole path), so those commands pass vacuously. They were run as
`-- '*/src/main/**'`:

- `git grep -n "withOrder(ByteOrder.LITTLE_ENDIAN)" -- '*/src/main/**'`: no match (`NativeLayouts`
  builds its layouts with `withOrder(ORDER)`).
- `git grep -nE '"HASH"|"ART"' -- '*/src/main/**'`: one match,
  `catalog/.../CatalogEntry.java:116` (`case 0 -> "HASH"`), the partition method (decision 2).
- `git grep -nE "\b2048\b" -- '*/src/main/**'`: the two contract constants, three comments
  (`VectorHashFunctions.java:47` measurement note, `NodeScanMorsels.java:22` native formula,
  `ScanNodeTable.java:24`), and the local sites listed under LIMIT-VECTOR-CAPACITY
  (`StorageMetadata.java:296`, `WalPayloadDecoder.java:44,52`).

## 6.3 Support matrix and manifest

`timeout 300s ./gradlew :main:writeSupportMatrix --no-daemon` and
`timeout 300s ./gradlew generateBuildManifest --no-daemon` regenerated both files. Comparison of
the `contracts` array of `support-matrix.json` against `HEAD` (by `diagnosticId`, with a Python
`json` script because `jq` is not installed in the container):

- removed: `LBJ-storage-index-constraint-type`, `LBJ-storage-index-definition-type`,
  `LBJ-storage-system-config`;
- added: `LBJ-common-limits`, `LBJ-common-native-format`, `LBJ-common-native-layouts`,
  `LBJ-storage-index-codes`;
- changed: none (every scope string rebuilt from contract constants is byte-identical);
- `types` unchanged; new top-level arrays `codecs` (5 rows) and `indexTypes` (2 rows).

`SupportMatrixTest` (byte-for-byte check and the new per-row test) and `checkBuildManifest` pass.

## Maintainer decisions (2026-10-28)

The three open questions were resolved with the proposed resolutions:

1. **Geometry scope.** The string `v0.21.1 release geometry: 4096-byte pages, 2048-slot vectors,
   131072-row node groups` is built in `StorageContracts.GEOMETRY_SCOPE` from
   `NativeFormat.PAGE_SIZE`, `Limits.DEFAULT_VECTOR_CAPACITY`, and `NativeFormat.NODE_GROUP_SIZE`,
   and appended to the `LBJ-storage-database-header` scope. The `format/native-v47` scenario names
   that entry; `StorageContractsTest.databaseHeaderScopePublishesTheReleaseGeometry` pins it. The
   `contracts` comparison therefore also shows `LBJ-storage-database-header` with the appended
   clause, and nothing else beyond the D7 registry changes.
2. **`CatalogEntry` `"HASH"`.** It renders the partition method and stays local. D5 and the 4.2
   criterion were amended; the corrected grep finds only `catalog/.../CatalogEntry.java:116`.
3. **Worker stop timeout.** The constant is `Limits.WORKER_STOP_TIMEOUT_MILLIS`; the
   `common/contract-surface` requirement says "worker stop" instead of "hash-join build", and D6
   names the former site exactly.

ALP `since` stays `"06"` (verified value, see `native-facts.md`).

## 7.1 Gates

| Command | Result |
|---|---|
| `timeout 600s ./gradlew checkFormat --no-daemon` | `BUILD SUCCESSFUL` |
| `timeout 600s ./gradlew check --no-daemon --continue` | `BUILD SUCCESSFUL` (109 tasks: 32 executed; `storage`, `processor`, `codegen`, and `main` tests up to date from runs on the same inputs earlier in this change) |
| `git diff --check` | clean; untracked new files scanned separately for trailing whitespace: clean |
| `timeout 30s openspec validate 29-add-contract-native-format-and-limits --strict` | `Change '29-add-contract-native-format-and-limits' is valid` |

`sha256sum -c contract.sha256` in the contract directory reports `OK` for all five lines.

After the maintainer decisions the gates were rerun: `checkFormat`, `check` (after regenerating
`support-matrix.json` and `build-manifest.json`), `git diff --check`, `openspec validate --strict`,
and `sha256sum -c contract.sha256` all pass.
