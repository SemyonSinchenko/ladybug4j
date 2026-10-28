# Tasks

## 1. Native facts and contract files

- [x] 1.1 Read every `NativeFormat` value from tag `v0.21.1` with `git -C ladybug show v0.21.1:<path>` (design Context): tag, storage and header versions, magic, page size, node-group and chunked-node-group sizes, invalid sentinels, `CompressionType`, `IndexConstraintType`, `IndexDefinitionType`, the hash/murmur/combine constants, the HASH and ART storage-info widths, and `DEFAULT_PHY_MEM_SIZE_RATIO_FOR_BM`. Record each with its tag path and line in `openspec/changes/29-add-contract-native-format-and-limits/native-facts.md`. Done when every constant and row of D2, D4, D5, and D6 has a cited row or is marked "Ladybug4j choice".
- [x] 1.2 Read the current value of every `Limits` constant (D6) at its definition site, and check each codec and index `since` value against the archived proposals and specs. Record both in `native-facts.md`. Done when every row has evidence. If an archived record contradicts a support class, or a current value differs from the change 25 inventory in a way that changes behavior, stop and escalate to the maintainer.
- [x] 1.3 Create `NativeFormat.java` (D1, D2, D4, D5) and `Limits.java` (D6) in `common/.../common/contract/` as column-aligned tables with the Javadoc rules for padding, validity tail, and polarity. Done when `timeout 600s ./gradlew :common:compileJava checkFormat --no-daemon` passes and the formatter leaves the contract files untouched.
- [x] 1.4 Add both files to `HUMAN_OWNED` and rewrite `contract.sha256` (five lines, sorted). Done when `sha256sum -c contract.sha256` in the contract directory reports `OK` for every line and `timeout 600s ./gradlew :common:test --tests '*ContractSurfaceTest' --no-daemon` passes.
- [x] 1.5 Add `NativeFormatTest` and `LimitsTest` (D8): every constant and row pinned against `native-facts.md`, positive timeouts, shares within 1 to 100 summing to 100, the buffer-pool percent equal to native 0.8, both 2048 values equal to native, and `since` against `openspec/changes/archive/` and `openspec/changes/`. Done when both pass and cover every row and constant.

## 2. Shared layouts and platform (common, every module)

- [x] 2.1 Add `common.compat.ser.NativeLayouts` (D3) with the little-endian unaligned layouts, `ORDER`, and the class-load check against `NativeFormat.BYTE_ORDER`, plus `NativeLayoutsTest`. Point `PlatformSupport` and `Int128` at the contract and `NativeLayouts`, keeping the `amd64` alias local. Done when `:common:test` passes and the platform-rejection messages are unchanged.
- [x] 2.2 Replace every per-file little-endian `ValueLayout` declaration with `NativeLayouts`, one module group at a time, including the codegen templates and `GeneratedRegionState`. Done when `git grep -n "withOrder(ByteOrder.LITTLE_ENDIAN)" -- '*/src/main'` finds only `NativeLayouts`, and the `codegen` template snapshot and scalar/generated differential tests pass (regenerate snapshots only with their existing task).

## 3. Format constants (storage, catalog, processor, main)

- [x] 3.1 Move `SystemConfig`'s constants to `NativeFormat`/`Limits` and delete `SystemConfig`. Point `DatabaseHeader` (version, header version, magic), `PageRange`, `InternalId`, `CatalogEntryId`, `StorageMetadata`, `NodeScanMorsels`, and the node-group readers at the contract, and build the geometry scope string from the constants, appended to the `LBJ-storage-database-header` scope. Replace the `NATIVE_TAG` literals in `FormatInspector`, `WalInspector`, and `FunctionRegistry`. Done when the format, header, catalog, node-scan, and CSR fixture tests pass unchanged and the geometry `supportedScope` string is byte-identical.
- [x] 3.2 Move the hash constants (`HASH_NULL`, `MURMUR64_MULTIPLIER`, `HASH_COMBINE_MULTIPLIER`) out of `IndexKeyCodec`, `VectorHashFunctions`, `StringKernels`, and `WalChecksum` into reads of `NativeFormat`. Done when `VectorHashFunctionsTest`, `StringKernelsTest`, the WAL checksum tests, and the index fixture tests pass unchanged.

## 4. Codec and index tables (storage, catalog)

- [x] 4.1 Rewrite `Codecs.name`, `isSupported`, `requireKnown`, `supportedCodes`, and the `StorageMetadataReader` code checks to read `CompressionType` (D4), deleting the `Codecs` int constants. Add the 0–255 codec diagnostic test (D8). Done when it and `CodecDifferentialTest`, `CsrNegativeTest`, and `StorageMetadataReaderTest` pass with unchanged diagnostic text.
- [x] 4.2 Move `IndexConstraintType` and `IndexDefinitionType` into `NativeFormat`, add `storage.IndexCodes` with the by-code lookups and `IndexCodesTest`, rename `storage.IndexKeyType` to `IndexKeyEncoding` built from `NativeFormat.IndexKeyType`, and make `IndexStorageInfo`, `IndexMetadataReader`, `IndexRebuilder`, and `catalog.CatalogEntry` read `IndexType` names and widths (D5). Done when `git grep -nE '"HASH"|"ART"' -- '*/src/main/**'` finds only the partition-method rendering in `catalog.CatalogEntry`, and the index, catalog, and index-placeholder fixture tests pass unchanged.
- [x] 4.3 Replace the capability level literals in `FormatInspector`, `WalInspector`, and the index capability-gate reasons with `CapabilityLevel` names. Done when `FormatInspectorTest`, `FormatInspectorIndexTest`, `IndexCapabilityGateTest`, and `InspectorTest` pass unchanged.

## 5. Limits (common, processor, codegen, storage, main)

- [x] 5.1 Point `VectorLayout`, `ResultCollector`, `Task`, and every other 2048 vector-capacity site, `MemoryGovernor`'s credit chunk, `DatabaseOptions`, `ExecutionOptions`, `CodegenOptions` (the unnamed compile timeout), `PlannerStatisticsCollector`, `IndexStore`, and `Task`'s poll interval at `Limits` (D6). Done when `git grep -n "\b2048\b" -- '*/src/main'` finds only format-geometry reads documented in `site-audit.md`, and the `common`, `processor`, `codegen`, and `main` tests pass, including the `PipelineRuntimeTest` allocation budget.
- [x] 5.2 Name each per-decoder string and payload bound (catalog 1 MiB, WAL 64 KiB, ART prefix 1 MiB, encoded index key 16 MiB) as a constant next to its decoder where it is still a literal (D6, "Maximum string length"). Done when the WAL, catalog, and index fixture tests pass with unchanged diagnostic text.

## 6. Site audit, support matrix, and registry

- [x] 6.1 Walk every definition site of the change 25 facts whose proposed home is `NativeFormat` or `Limits` in `data/contract-facts.tsv`. Record each as deleted, reading the contract, or decoder-local with its reason and current `file:line`, in `openspec/changes/29-add-contract-native-format-and-limits/site-audit.md`. Done when every row has a status. This is the "No second definition" scenario.
- [x] 6.2 Update `CommonContracts` and `StorageContracts` for the added, renamed, and deleted classes (D7), and update the architecture map. Done when the `*ContractsTest`, `SupportRegistryTest`, `ArchitectureMapTest`, and `OwnershipMetadataTest` suites pass.
- [x] 6.3 Add the `"codecs"` and `"indexTypes"` arrays to `SupportMatrix.toJson` (D7) with a `SupportMatrixTest` case asserting one row per table row with every field. Regenerate with `timeout 300s ./gradlew :main:writeSupportMatrix --no-daemon` and regenerate `build-manifest.json` with the existing task. Done when the byte-for-byte matrix check and the stale-manifest check pass, and a `jq` comparison of the `contracts` array shows only the D7 registry changes, recorded in `site-audit.md`.
- [x] 6.4 Run the node-scan JMH case with the `smoke` preset and the GC profiler before and after the layout change (2.2). Done when time and allocation per operation, with the exact scope, are recorded in `site-audit.md` and show no regression beyond noise; the full matrix is not run.

## 7. Integration

- [x] 7.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, `git diff --check`, and `timeout 30s openspec validate 29-add-contract-native-format-and-limits --strict`. Done when all pass and the commands and results are recorded in `site-audit.md`.
- [x] 7.2 Run `git status --porcelain` and confirm that every new file of the change is listed for the host-side commit: `NativeFormat.java`, `Limits.java`, `HUMAN_OWNED`, `contract.sha256`, `NativeLayouts`, `IndexCodes`, the new tests, `native-facts.md`, and `site-audit.md`. Done when the list is reported to the maintainer with the reminder that the pool shares and memory wait timeout are proposed values awaiting review of `contract.sha256`.

## Workflow follow-up

- The maintainer reviews `NativeFormat.java`, `Limits.java`, and `contract.sha256`, commits from the host (git is read-only in the container), and verifies that the committed tree builds on its own.
- Archive the change with `/openspec-archive-change`, syncing the three spec deltas into `openspec/specs/`.
