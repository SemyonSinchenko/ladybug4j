# Native facts for the native format and limits tables

Every native value below was read at tag `v0.22.1` (commit
`9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`, storage version 49) in the `ladybug/` checkout, which is
at that tag. Paths are relative to `ladybug/`; line numbers are at `v0.22.1`. Release build values of
`system_config.h` come from the template `cmake/templates/system_config.h.in` and the defaults of
the top-level `CMakeLists.txt`. Values that differ from the previous target `v0.21.1` say so.

## D2. `NativeFormat` constants

| Constant | Value | Native source (tag path:line) |
|---|---|---|
| `NATIVE_TAG` | `"v0.22.1"` | `CMakeLists.txt:3` (`project(Lbug VERSION 0.22.1 ...)`); `src/include/storage/storage_version_info.h:59` (`{"0.22.1", STORAGE_VERSION_49}`) |
| `STORAGE_VERSION` | `49` | `src/include/storage/storage_version_info.h:43` (`STORAGE_VERSION_49 = 49`), `:59` (0.22.1 maps to it; 0.22.0 also maps to 49 at `:58`), `src/storage/storage_version_info.cpp:22-24` (`getStorageVersion` looks up `LBUG_CMAKE_VERSION`). Was 47 at `v0.21.1`; 48 (`:38`, column min/max in table statistics) has no release of its own. Native `canReadStorageVersion` (`:63-69`) also reads 40-48, and the next checkpoint restamps the header with 49 (`src/storage/checkpointer.cpp:238`, `:298`); Ladybug4j accepts only 49 |
| `HEADER_FORMAT_VERSION` | `2` | `src/storage/database_header.cpp:61` (`HEADER_FORMAT_VERSION_WITH_DATAFILE_NUM_PAGES = 2`), written at `:84`, checked at `:107` |
| `MAGIC` | `"LBUG"` | `src/include/storage/storage_version_info.h:71` (`MAGIC_BYTES = "LBUG"`); written at `src/storage/database_header.cpp:63-69`, read byte by byte at `:37-42` |
| `PAGE_SIZE` | `4096` | `cmake/templates/system_config.h.in:30-31` (`LBUG_PAGE_SIZE = 1 << PAGE_SIZE_LOG2`); `CMakeLists.txt:169-171` (default log2 12) |
| `NODE_GROUP_SIZE` | `131072` | `cmake/templates/system_config.h.in:47-48` (`NODE_GROUP_SIZE = 1 << NODE_GROUP_SIZE_LOG2`); `CMakeLists.txt:181-183` (default log2 17) |
| `CHUNKED_NODE_GROUP_CAPACITY` | `2048` | `cmake/templates/system_config.h.in:54-55` (`min(2048, NODE_GROUP_SIZE)`) |
| `INVALID_PAGE_IDX` | `-1` (`0xFFFFFFFF`) | `src/include/common/types/types.h:33` (`page_idx_t = uint32_t`), `:36` (`INVALID_PAGE_IDX = UINT32_MAX`) |
| `INVALID_ID` | `-1L` (`UINT64_MAX`) | `src/include/common/types/types.h:64` (`INVALID_OID`), `:83` (`INVALID_TABLE_ID = INVALID_OID`), `:87` (`INVALID_OFFSET`), `:69` (`INVALID_TRANSACTION`) |
| `OPERATING_SYSTEM` | `"Linux"` | Ladybug4j choice: the pinned target of `openspec/README.md` and AGENTS.md ("x86-64 Linux/POSIX"); the release asset is `lbug_cli-linux-x86_64.tar.gz` |
| `ARCHITECTURE` | `"x86_64"` | Ladybug4j choice, as above |
| `POINTER_BYTES` | `8` | Ladybug4j choice: the LP64 target of AGENTS.md ("little-endian LP64 on x86-64 Linux/POSIX") |
| `BYTE_ORDER` | `LITTLE_ENDIAN` | Ladybug4j choice: the x86-64 target; native writes host-order values (`Serializer::serializeValue` copies raw bytes) |
| `NATIVE_NULL_MASK` | `SET_MEANS_NULL` | `src/include/common/null_mask.h:75` (`NO_NULL_ENTRY = 0`), `:117-119` (`isNull` tests a set bit) |
| `ARROW_VALIDITY` | `SET_MEANS_VALID` | Arrow C Data Interface validity bitmap; Ladybug4j internal polarity (AGENTS.md "Validity, selection, and bounds") |
| `BITMAP_WORD_BYTES` | `8` | `src/include/common/null_mask.h:77-79` (`NUM_BITS_PER_NULL_ENTRY = 1 << 6`, `NUM_BYTES_PER_NULL_ENTRY = 8`); bit `pos % 64` of word `pos / 64`, least-significant bit first |
| `VALUE_ALIGNMENT` | `1` | Ladybug4j choice: every reader uses unaligned access; equals the `Types.PhysicalTypeId` alignment column of change 28 |
| `HASH_NULL` | `-1L` (`UINT64_MAX`) | `src/include/function/hash/hash_functions.h:18` (`NULL_HASH = UINT64_MAX`) |
| `MURMUR64_MULTIPLIER` | `0xd6e8feb86659fd93L` | `src/include/function/hash/hash_functions.h:23,25` (`murmurhash64`) |
| `HASH_COMBINE_MULTIPLIER` | `0xbf58476d1ce4e5b9L` | `src/include/function/hash/hash_functions.h:31` (`combineHashScalar`, `(a * 0xbf58476d1ce4e5b9) ^ b`); `src/common/checksum.cpp:14` (`checksum(x) = x * 0xbf58476d1ce4e5b9`) |

The page padding and validity tail rules have no value. They are stated in the `NativeFormat`
Javadoc and stay enforced by the existing catalog/metadata page tests (padding) and the
`Validity` tail tests.

## D4. `CompressionType`

`src/include/storage/compression/compression.h:115-121` (`enum class CompressionType : uint8_t`):

| Row | Code | Line |
|---|---:|---:|
| `UNCOMPRESSED` | 0 | 116 |
| `INTEGER_BITPACKING` | 1 | 117 |
| `BOOLEAN_BITPACKING` | 2 | 118 |
| `CONSTANT` | 3 | 119 |
| `ALP` | 4 | 120 |

No other code exists at the tag. `compression.h` is byte-identical between `v0.21.1` and `v0.22.1`.

### Support class and `since` (task 1.2)

| Row | Support | Status | `since` | Evidence |
|---|---|---|---|---|
| `UNCOMPRESSED`, `INTEGER_BITPACKING`, `BOOLEAN_BITPACKING`, `CONSTANT` | `DECODED` | `IMPLEMENTED` | `"07"` | `archive/2026-10-21-07-read-node-columns/proposal.md:11` ("Implement required compression decoders ... uncompressed, constant, integer bit-packing, boolean bit-packing"); `git log -S INTEGER_BITPACKING -- storage/src/main` first shows `62efbbe` ("feat: node scan", change 07). Matches `Codecs.isSupported` today. |
| `ALP` | `METADATA_ONLY` | `PLACEHOLDER` | `"06"` | `catalog-and-metadata-wire-facts.md:204-208` (CompressionMetadata layout with the ALP extras and one child); `git log -S exceptionCapacity -- storage/src/main` first shows `a94a3b5` ("feat: catalog", change 06). `archive/2026-10-21-07-read-node-columns/design.md:59` keeps ALP pages unsupported; `archive/2026-10-26-16-optimize-native-read-paths/proposal.md:33` adds no codec. Matches `Codecs.isSupported` (false) and `StorageMetadataReader` (extras parsed) today. |

The design proposed `"16"` for ALP and asked for verification. Change 16 added no codec; the
metadata decoding the `METADATA_ONLY` class describes dates from change 06. The verified value
`"06"` wins (same rule as change 28 D6). The support class itself is not contradicted.

## D5. Index tables

| Fact | Value | Native source (tag path:line) |
|---|---|---|
| `IndexType.HASH` name | `"HASH"` | `src/include/storage/index/hash_index.h:568` (`HASH_INDEX_TYPE{"HASH", ...}`) |
| `IndexType.HASH` storage-info bytes | `8` | `src/include/storage/index/hash_index.h:348-349` (two `page_idx_t`, 4 bytes each); read at `src/storage/index/hash_index.cpp:511-519` |
| `IndexType.ART` name | `"ART"` | `src/include/storage/index/art_index.h:117` (`ART_INDEX_TYPE{"ART", ...}`) |
| `IndexType.ART` storage-info bytes | `16` | `src/storage/index/art_index.cpp:302-304` (`page_idx_t`, `page_idx_t`, `uint64_t`), `:312-313` (`TREE_INFO_SIZE == 16`). At `v0.22.1` a buffer of any other size is a 0.17 entry list (`:360-361`, `:308-311`, no storage-version gate); Ladybug4j rejects it (`index-wire-facts.md`, section 3) |
| `IndexConstraintType.PRIMARY` | `0` | `src/include/storage/index/index.h:24-25` |
| `IndexConstraintType.SECONDARY_NON_UNIQUE` | `1` | `src/include/storage/index/index.h:26` |
| `IndexDefinitionType.BUILTIN` | `0` | `src/include/storage/index/index.h:29-30` |
| `IndexDefinitionType.EXTENSION` | `1` | `src/include/storage/index/index.h:31` |
| capability column (`F2_HASH`, `F2_ART`) | `F2-HASH`, `F2-ART` | Ladybug4j choice: the capability levels of `openspec/README.md` |
| `IndexKeyType` rows | `INT64`, `DATE`, `STRING` | Ladybug4j choice: the key types `storage.IndexKeyType` accepts today (`fromLogicalType`), unchanged |

## `CapabilityLevel`

Ladybug4j choice: the published levels of `openspec/README.md` ("Capability levels"): `F0`, `W0`,
`F1`, `I0`, `F2-HASH`, `F2-ART`, `Q1`, `A0`. The published name is a column because `F2-HASH` is
not a Java identifier.

## D6. `Limits`

Current value at each definition site, read before this change (task 1.2), and the native fact
where one exists. Every current value equals the change 25 inventory
(`archive/2026-10-28-25-analyze-refactoring-opportunities/data/contract-facts.tsv`).

| Constant | Value | Current site (before) | Native / choice |
|---|---|---|---|
| `DEFAULT_VECTOR_CAPACITY` | `2048` | `storage/.../SystemConfig.java:17`; `common/.../vector/VectorLayout.java:29` (`DEFAULT_CAPACITY`) | native `DEFAULT_VECTOR_CAPACITY`: `cmake/templates/system_config.h.in:21,25` (`1 << VECTOR_CAPACITY_LOG_2`), `CMakeLists.txt:174-176` (default log2 11) |
| `MAX_VECTOR_CAPACITY` | `1_000_000_000` | `common/.../vector/VectorLayout.java:32` (`MAX_CAPACITY`) | Ladybug4j choice |
| `MAX_FIXED_BYTE_WIDTH` | `64` | `common/.../vector/VectorLayout.java:35` (`MAX_BYTE_WIDTH`) | Ladybug4j choice |
| `DEFAULT_QUERY_MEMORY_BYTES` | `4L << 30`; `Long.MAX_VALUE` (unlimited) since change 124-4 | `main/.../DatabaseOptions.java:21` (`DEFAULT_QUERY_MEMORY_LIMIT`) | Ladybug4j choice; since change 124-4 as native, which has no per-query cap and bounds memory only by its buffer pool (maintainer decision 2026-11-12) |
| `WORKER_CREDIT_CHUNK_BYTES` | `1L << 20` | `common/.../memory/MemoryGovernor.java:22` (`MAX_CREDIT_CHUNK_BYTES`) | Ladybug4j choice |
| `QUERY_TIMEOUT_MILLIS` | `600_000` | `processor/.../ExecutionOptions.java:37` (`Duration.ofMinutes(10)`) | Ladybug4j choice |
| `WORKER_STOP_TIMEOUT_MILLIS` | `30_000` | `processor/.../ExecutionOptions.java:40` (`Duration.ofSeconds(30)`) | Ladybug4j choice |
| `CODEGEN_COMPILE_TIMEOUT_MILLIS` | `30_000` | `codegen/.../CodegenOptions.java:83` (unnamed `Duration.ofSeconds(30)`) | Ladybug4j choice |
| `STATISTICS_LOCK_WAIT_MILLIS` | `120_000` | `main/.../PlannerStatisticsCollector.java:71` (`Duration.ofMinutes(2)`) | Ladybug4j choice |
| `INDEX_LOAD_WAIT_MILLIS` | `120_000` | `storage/.../IndexStore.java:34` (`Duration.ofMinutes(2)`) | Ladybug4j choice |
| `TASK_POLL_MILLIS` | `20` | `processor/.../Task.java:42` (`TimeUnit.MILLISECONDS.toNanos(20)`) | Ladybug4j choice |
| `MEMORY_WAIT_TIMEOUT_MILLIS` | `30_000` | new | Ladybug4j choice, proposed for maintainer review (read from change 31) |
| `DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL` | `80` | new | native `DEFAULT_PHY_MEM_SIZE_RATIO_FOR_BM = 0.8`: `src/include/common/constants.h:56` |
| `PAGE_CACHE_SHARE_PERCENT` | `40` | new | Ladybug4j choice, proposed for maintainer review |
| `EXECUTION_SHARE_PERCENT` | `40` | new | Ladybug4j choice, proposed |
| `CLIENT_RESULTS_SHARE_PERCENT` | `10` | new | Ladybug4j choice, proposed |
| `DERIVED_SHARE_PERCENT` | `10` | new | Ladybug4j choice, proposed |

No current value differs from the inventory, so nothing was escalated.
