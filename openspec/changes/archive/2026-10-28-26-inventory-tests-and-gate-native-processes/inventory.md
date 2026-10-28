# Test tier inventory

Change 26, design D6. Every JUnit test class in the repository (274 `*Test.java` classes in
16 Gradle subprojects; `benchmark` has none) appears exactly once. The inventory is archived
with the change and is not a live artifact: change 53 re-reads the sources and uses it as its
starting map.

## How it was produced

`inventory_helper.py` (throwaway, in this directory) lists the classes and greps each source
for `fixtures/native-v47/…` paths and the shared fixture loaders (`Fixtures`, `CatalogFixtures`,
`NodeScanFixtures`, `CsrFixtures`, `IndexFixtures`, `MidScaleFixtures`, `OptimizerFixtures`,
`FormatLedger`, `WalFixtures`, `WalLedger`, `BinderFixtures`, `BoundQueries`, `PlannerFixtures`,
`OptimizerFixtureDatabase`, `PipelineFixture`, `OracleCorpus`, `BinderOracleRecords`,
`ExpressionCases`). Tiers and marks were then assigned by reading each class.
`python3 inventory_helper.py verify inventory.md` checks that every class appears exactly once
and that no row names a missing class.

## Tier rules and columns

- `compatibility`: asserts values captured from native `v0.21.1` (oracle JSON, manifest facts,
  native output), or asserts decode of native bytes against native-reported facts.
- `golden`: compares against a Java-produced snapshot (plans, explain output, AST dumps).
- `unit`: everything else, including tests that open a native-built database but assert
  hand-checked values or self-consistency.

The fifth column is one of:
- a permanent-suite area, for `compatibility` rows (see "Permanent compatibility suite");
- `semantic oracle; review (53)`, for compatibility rows in the semantic oracle area;
- `migrate (53)`, for `unit`/`golden` rows that read a native-built database only to obtain
  input data (see "Migration targets for change 53");
- `keep: <area>`, for `unit` rows that need a native fixture for a storage reason an in-memory
  source cannot supply: real page or codec layout, negative native files, or no-mutation of a
  real native file;
- `—`, for rows that read no native fixture.

Totals: 225 unit, 9 golden, 40 compatibility.

## Per-subproject tables

### `:spike` (6)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `spike.ArrowInteropRoundTripTest` | unit | none | — | — | Arrow interop round trips share buffers; close-order matrix returns bytes |
| `spike.ArrowSegmentAdapterTest` | unit | none | — | — | Sanctioned Arrow segment adapter lease lifetime and bounds |
| `spike.JaninoCompiledStageTest` | unit | none | — | — | Janino-compiled stage operates on Arrow segments |
| `spike.JaninoVectorMaskStageTest` | unit | none | — | — | Vector mask templates compile and equal scalar on tail and sliced |
| `spike.SanctionedBoundaryTest` | unit | none | — | — | Source scan: forbidden APIs appear only in sanctioned adapter |
| `spike.VectorApiSmokeTest` | unit | none | — | — | Vectorized add matches scalar including tail |

### `:parser` (14)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `parser.AstImmutabilityTest` | unit | none | — | — | AST records copy inputs, unmodifiable lists, arity checks |
| `parser.BenchmarkAstTest` | golden | none native; `benchmark/harness/workload/queries/q*.cypher`, `parser/src/test/resources/golden/benchmark/*.ast` | — | — | Benchmark query AST renderings equal Java-produced goldens (updateGoldens) |
| `parser.ExpressionTransformTest` | unit | none | — | — | Expression precedence, associativity, raw names |
| `parser.LiteralTransformTest` | compatibility | `parser/expected.json` | native-captured expected values | semantic oracle; review (53) | Literal typing, escapes; conversion and empty-token messages vs oracle |
| `parser.NativeEnumCodesTest` | unit | none | — | — | Parser enum codes match hand-transcribed v0.21.1 headers |
| `parser.NativeHookMessagesTest` | unit | none | — | — | Six parser hooks report inline-copied native messages |
| `parser.OracleCorpusTest` | compatibility | `parser/expected.json` | native-captured expected values | semantic oracle; review (53) | Every corpus entry accepted or rejected exactly as native, with columns |
| `parser.ParserContractsTest` | unit | none | — | — | Contract support entries and unsupported-syntax identifiers |
| `parser.ParserDeterminismTest` | unit | none native; `benchmark/harness/workload/queries/q*.cypher` | — | — | Repeated and concurrent parses of benchmark queries render identically |
| `parser.ParserEntryTest` | compatibility | `parser/expected.json` | native-captured expected values | semantic oracle; review (53) | Input trim, statement splitting, spans; error messages/offsets vs oracle |
| `parser.ParserExamplesTest` | unit | none native; `parser/src/test/resources/examples/parser-examples.md` | — | — | Documented parser examples behave as annotated (hand-written expectations) |
| `parser.PatternTransformTest` | unit | none | — | — | Match-clause and pattern AST transformation |
| `parser.ProjectionTransformTest` | unit | none | — | — | RETURN projection body transformation |
| `parser.UnsupportedSyntaxTest` | unit | none | — | — | Unsupported syntax fails at first construct, no partial result |

### `:common` (42)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `common.CommonContractsTest` | unit | none | — | — | Contract types each have one support entry; registry assembles |
| `common.compat.InternalIdTest` | unit | none | — | — | Internal ID byte order and sentinels vs inline native byte constants |
| `common.compat.StableCodesTest` | unit | none | — | — | Stable code lookup independent of ordinals; unknown codes rejected |
| `common.compat.TypeDescriptorTest` | unit | none | — | — | Type descriptor identity validation |
| `common.compat.ser.FormatPrimitiveFixturesTest` | compatibility | `primitives/*/*.bin` | pinned-source native encoding bytes (manifest-hashed) | format and primitives | Primitive codecs decode and re-encode byte-identically to v47 fixtures |
| `common.compat.ser.FormatReaderTest` | unit | none | — | — | Little-endian unaligned reads, slices, value ranges, float bits |
| `common.compat.ser.Int128RoundTripTest` | unit | none | — | — | Int128 halves little-endian encode/decode on inline bytes |
| `common.compat.ser.NativeUuidTest` | unit | none | — | — | UUID native rendering and byte round trip on inline values |
| `common.memory.MemoryBoundaryTest` | unit | none | — | — | Source scan: forbidden memory APIs only in audited internal package |
| `common.memory.MemoryGovernorTest` | unit | none | — | — | Governor reserve/release/high-water accounting and concurrency |
| `common.memory.MemoryOwnerLeaseTest` | unit | none | — | — | Owner/lease lifecycle, bounds, close orders, exactly-once release |
| `common.memory.MemoryOwnerRaceTest` | unit | none | — | — | Concurrent owner close, retain, final release race safety |
| `common.memory.MemoryScopeTest` | unit | none | — | — | Scope hierarchy, reverse cleanup, leak diagnostics, result transfer |
| `common.memory.MemorySizesTest` | unit | none | — | — | Checked size arithmetic and alignment |
| `common.memory.MemoryTransactionTest` | unit | none | — | — | Admission and rollback on closed scopes and failures |
| `common.memory.MemoryValuesTest` | unit | none | — | — | Memory enum stable codes and metrics reconciliation |
| `common.memory.QueryCancellationHarnessTest` | unit | none | — | — | Query-shaped cancellation returns to baseline, no published result |
| `common.memory.ResidentSlotsTest` | unit | none | — | — | Scope residency slots removal order and reuse |
| `common.memory.SegmentLifetimeModeEquivalenceTest` | unit | none | — | — | All segment lifetime modes agree on values and metrics |
| `common.support.SupportEntryTest` | unit | none | — | — | Support entry claim/scope validation and stable IDs |
| `common.support.SupportRegistryTest` | unit | none | — | — | Registry sorting, duplicates, placeholder failure before side effects |
| `common.testing.AllocationBudgetTest` | unit | none | — | — | ThreadMXBean allocation-budget harness self-test |
| `common.types.LogicalTypeTest` | unit | none | — | — | Type codes match hand-transcribed v0.21.1 header values |
| `common.vector.ArrowVectorViewTest` | unit | none | — | — | Arrow publication boundary layouts, no-copy, unsupported rejection |
| `common.vector.CompactionTest` | unit | none | — | — | Explicit compaction over every selection form, values and validity |
| `common.vector.CrossThreadPublicationTest` | unit | none | — | — | Lease publication through queues outlives producer scope |
| `common.vector.DataChunkPoolReuseStressTest` | unit | none | — | — | Deterministic pool reuse stress with bounded allocation |
| `common.vector.DataChunkPoolTest` | unit | none | — | — | Chunk-slot pool generations, return, discard on publish |
| `common.vector.DataChunkStateTest` | unit | none | — | — | Batch state selection, count, domain validation |
| `common.vector.DataChunkTest` | unit | none | — | — | DataChunk insert, close, reset semantics |
| `common.vector.PackedChildSlicesTest` | unit | none | — | — | Packed parent/child slices recovery and invariants |
| `common.vector.PoolConcurrencyRaceTest` | unit | none | — | — | Multi-worker pool races, retain and stale views |
| `common.vector.PooledScanAllocationBudgetTest` | unit | none | — | — | Pooled fixed-width scan steady-state allocation budget |
| `common.vector.SelectionAllocationBudgetTest` | unit | none | — | — | Selection refinement and packed slices allocate nothing per batch |
| `common.vector.SelectionCursorTest` | unit | none | — | — | Cursor iteration agrees with random access for every form |
| `common.vector.SelectionVectorTest` | unit | none | — | — | Selection forms, validation, equivalence, iteration |
| `common.vector.SelectionWriterTest` | unit | none | — | — | In-place selection refinement between forms |
| `common.vector.ValidityTest` | unit | none | — | — | Arrow-polarity validity bitmaps, native mask inversion, tail clearing |
| `common.vector.ValueVectorTest` | unit | none | — | — | Vector typed LE access, validity, slices, close orders |
| `common.vector.VectorLayoutTest` | unit | none | — | — | Layout identities, sizing, rejection before reservation |
| `common.vector.VectorViewTest` | unit | none | — | — | Batch views, null flag, primitive internal-ID access |
| `common.vector.WritableRegionTest` | unit | none | — | — | Writable-region tokens, overlap rejection, idempotent close |

### `:binder` (3)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `binder.BinderContractsTest` | unit | none | — | — | Support-registry entry per public binder contract type; registry assembles |
| `binder.BinderModelTest` | unit | none | — | — | Bound expression identity by unique name, scope rules, value rendering |
| `binder.BinderPlaceholdersTest` | unit | none | — | — | Recursive paths and unsupported binding features fail with stable diagnostics |

### `:catalog` (3)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `catalog.CatalogContractsTest` | unit | none | — | — | Support-registry entries and explicit stable entry-kind codes |
| `catalog.CatalogPlaceholdersTest` | unit | none | — | — | Nested and extension types fail with stable diagnostics |
| `catalog.CatalogSnapshotTest` | unit | none | — | — | In-memory catalog snapshot lookup, OID ordering, tags, type frames, immutability |

### `:function` (21)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `function.DateParserSegmentTest` | unit | none | — | — | Segment and array DateParser overloads agree; no allocation |
| `function.DateParserTest` | compatibility | `binder/expected.json` | native-captured expected values | semantic oracle; review (53) | DATE parse results and error messages equal native oracle entries |
| `function.FunctionContractsTest` | unit | none | — | — | Contract support entries, registry, stable function-kind codes |
| `function.FunctionMatcherTest` | compatibility | `binder/expected.json` | native-captured expected values | semantic oracle; review (53) | Overload mismatch messages equal oracle; cast costs and matching hand-checked |
| `function.FunctionMetadataTest` | unit | none | — | — | Descriptor/overload immutability and stable metadata codes |
| `function.FunctionPlaceholdersTest` | unit | none | — | — | Unsupported function categories fail with stable diagnostics |
| `function.FunctionRegistryTest` | unit | none native; main resource `native-function-names-v0.21.1.txt` (source-extracted) | — | — | Registry lookup, metadata, pinned fingerprint, native entry kinds hand-checked |
| `function.KernelDescriptorsTest` | unit | none | — | — | Kernel descriptors match overloads; pinned kernel versions |
| `function.ScalarFunctionsTest` | compatibility | `string-kernels/oracle-equals.jsonl`, `string-kernels/oracle-contains.jsonl`, `binder/expected.json` | native-captured expected values | semantic oracle; review (53) | Truth tables, comparisons; string equality/contains and folded rows vs oracle |
| `function.aggregate.CountInputsTest` | compatibility | `expression/expression-cases.tsv` | native-captured expected values | semantic oracle; review (53) | COUNT with multiplicity equals native counts; selection forms hand-checked |
| `function.hash.VectorHashFunctionsTest` | compatibility | `expression/expression-cases.tsv`, `string-kernels/oracle-prefix-hashes.jsonl` | native-captured string hashes + source-derived hash values | semantic oracle; review (53) | Vector key hashes and combine equal manifest and native prefix hashes |
| `function.hash.VectorIdHashTest` | unit | none | — | — | Vector internal-ID hash equals scalar hash; allocation budget |
| `function.hash.VectorKeyEqualityTest` | unit | none | — | — | Key equality null rules, internal IDs, rejection, allocation |
| `function.string.ByteStringViewAndConstantTest` | unit | none | — | — | Byte views bounds/close; constant hashes vs inline native values |
| `function.string.DictionaryAndPolicyTest` | unit | none | — | — | Dictionary evaluation, fallback, no partial output, policy |
| `function.string.StringDifferentialHarnessTest` | unit | none | — | — | Seeded scalar/vector/dictionary string paths agree |
| `function.string.StringFixtureCoverageTest` | compatibility | `string-kernels/string-kernel-manifest.json`, `string-kernels/oracle-*.jsonl`, `string-kernels/string-kernel-db` (sha256 only) | native-captured expected values + manifest facts | semantic oracle; review (53) | Manifest corpus/hashes, native storage_info layout, kernel results vs oracle |
| `function.string.StringKernelAllocationBudgetTest` | unit | none | — | — | String kernel steady-state allocation budget |
| `function.string.StringKernelPolicyTest` | unit | none | — | — | Checked-in kernel policy matrix decisions and reasons |
| `function.string.StringKernelsTest` | compatibility | `string-kernels/oracle-prefix-hashes.jsonl` | native-captured expected values | semantic oracle; review (53) | String hash vs native oracle; scalar/vector equality and contains differential |
| `function.string.StringMorselKernelsTest` | unit | none | — | — | String projections and filters preserve positions and selections |

### `:planner` (11)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `planner.CostBasedRetentionTest` | unit | none | — | — | SubgraphPlans addPlan retention: cheaper replaces, ties keep, key cap |
| `planner.GroupDependencyAnalyzerTest` | unit | none | — | — | Factorization group dependencies and flatten-all-but-one choices |
| `planner.LogicalOperatorSchemaTest` | unit | none | — | — | Schema derivation of logical operators: groups, flattening rules, validation |
| `planner.PlanPrinterTest` | unit | none | — | — | Inline hand-written explain layout, encodeJoin, pre-order operator IDs |
| `planner.PlanRewritesTest` | unit | none | — | — | Copy-on-write rewrites, positional operator IDs, estimates handling |
| `planner.PlanValidatorTest` | unit | none | — | — | Plan validator accepts complete plans, rejects malformed ones at checkpoints |
| `planner.PlannerContractsTest` | unit | none | — | — | Support-registry entry per planner contract type; registry assembles |
| `planner.PlannerVocabularyTest` | compatibility | planner/planner-fixture-manifest.json | native-captured manifest facts (enum source lines) | semantic oracle; review (53) | Logical operator ordinals and enum codes match native v0.21.1 headers |
| `planner.SchemaDerivationArchitectureTest` | unit | none | — | — | Architecture check: schema derivation methods call no require checks |
| `planner.SemiMaskTest` | unit | none | — | — | SIP info, semi maskers, accumulates validity and unsupported shapes |
| `planner.SubqueryGraphTest` | unit | none | — | — | Subquery graph levels, implication, canonical order and retention |

### `:optimizer` (1)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `optimizer.OptimizerContractsTest` | unit | none | — | — | Support-registry entry per optimizer contract type; registry assembles |

### `:storage` (80)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `storage.ArtIndexMultiPageTest` | unit | none | — | — | Synthetic two-page ART tree loads, traverses, and validates across page boundary |
| `storage.CatalogReaderTest` | unit | `databases/fixture-db`, `databases/fixture-db-multi`, `header/valid-page-zero.bin` | native bytes + hand-checked facts; mutated native files | keep: catalog | Catalog decode of native files, hand-checked entries, mutated-byte rejections, synthetic catalogs |
| `storage.CatalogSnapshotVersionTest` | unit | `catalog/catalog-manifest.json`, `catalog/bench-db`, `catalog/bench-index-db`, `catalog/bench-schema-only-db` | native catalog sections rebuilt into files (input only) | migrate (53) | Snapshot version equal for same bytes, differs for different catalog bytes |
| `storage.CodecDifferentialTest` | unit | `node-scan/scan-db`, `node-scan/scan-deletes-db`, `node-scan/scan-multi-group-db`, `csr-scan/csr-scan-db` | real native segment bytes, compared to Java reference decoder | keep: codecs | Production codecs agree with reference codecs on native segments and seeded corpus |
| `storage.CodecReferenceTest` | compatibility | `node-scan/scan-db`, `node-scan/scan-db/full-projection-person.txt`, `node-scan/scan-multi-group-db`, `node-scan/scan-multi-group-db/full-projection-big.txt` | native bytes + native-captured expected values | codecs | Reference decoder reproduces native CSV captures for fixed-width and boolean columns |
| `storage.CodecsTest` | unit | none | — | — | Codec names for native codes; ALP rejected before page reads |
| `storage.ColumnOpenValidationTest` | unit | none | — | — | Column open rejects impossible value counts, null bodies, overflow, compressed dictionaries |
| `storage.CsrFailureDisciplineTest` | unit | none | — | — | Synthetic CSR: pending artifacts, corrupt IDs, closed sources fail without partial batches |
| `storage.CsrFixtureManifestTest` | unit | `csr-scan/csr-scan-manifest.json`, `csr-scan/csr-scan-db`, `csr-scan/csr-direction-db`, `csr-scan/csr-deletes-db`, `csr-scan/negatives` | manifest provenance, hashes, coverage checklist | keep: CSR | CSR fixture manifest provenance, file hashes, required-case coverage, consuming tests exist |
| `storage.CsrHeaderAccessTest` | unit | `csr-scan/csr-scan-db` | native-built database only | migrate (53) | Header page reads and decoded-value counts per bound batch match derived expectations |
| `storage.CsrNegativeTest` | unit | `csr-scan/negatives`, `csr-scan/csr-scan-manifest.json` | negative native files | keep: CSR | Mutated native CSR files and synthetic corruptions fail before publication, unchanged |
| `storage.CsrPlaceholdersTest` | unit | none | — | — | Synthetic CSR unsupported endpoints, properties, operations fail with stable diagnostic |
| `storage.CsrScanDifferentialTest` | compatibility | `csr-scan/csr-scan-db`, `csr-scan/csr-direction-db`, `csr-scan/csr-deletes-db`, `csr-scan/csr-scan-manifest.json`, `csr-scan/*/*.expected.json` | native bytes + native-captured expected values | CSR | CSR expansion, degrees, deletes, directions match manifest facts and oracle captures |
| `storage.CsrSyntheticExpansionTest` | unit | none | — | — | Synthetic CSR long lists drain in batches and resume before next parent |
| `storage.DatabaseHeaderFormatTest` | compatibility | `header/valid-page-zero.bin`, `header/corrupt-magic.bin`, `header/storage-version-48.bin`, `header/header-format-version-1.bin`, `header/truncated-to-*.bin`, `databases/fixture-db-multi` | native bytes + native-reported facts (format ledger); negative native files | format and primitives | Header decode equals ledger-recorded native values; corrupt and truncated headers rejected |
| `storage.FormatCorruptionFuzzTest` | unit | `databases/fixture-db` | negative native files (seeded mutations of native database) | keep: format and primitives | Seeded corruptions inspect cleanly or fail via stable format diagnostic |
| `storage.FormatInspectorIndexTest` | unit | `indexes/index-db`, `indexes/index-manifest.json` | native bytes + hand-checked facts | keep: indexes | Inspector index section reports declarations and modes without reading pages, no mutation |
| `storage.FormatInspectorTest` | compatibility | `databases/fixture-db`, `databases/fixture-db-multi`, `header/*.bin`, `csr-scan/csr-scan-db` | native bytes + native-reported facts; negative native files | format and primitives | Inspector reports recorded native header values; corrupt files rejected; no file mutation |
| `storage.FormatLedgerTest` | compatibility | `format-ledger.json`, `header/*.bin`, `databases/*` | native bytes + native-reported facts (ledger observed bytes) | format and primitives | Ledger entries cite source and tests; observed-byte claims match native fixture bytes |
| `storage.FormatReadOnlyArchitectureTest` | unit | none | — | — | Format code exposes no raw address or writable native API |
| `storage.IndexCancellationTest` | unit | `indexes/index-db`, `indexes/index-manifest.json` | native-built database only | migrate (53) | Interrupted loads, rebuilds, traversals publish nothing; timeouts and scope closure deterministic |
| `storage.IndexCapabilityGateTest` | unit | `indexes/index-db`, `indexes/index-manifest.json` | native-built database only; manifest required-case flags | migrate (53) | Closed gates rebuild without native page reads; open gates select native loaders |
| `storage.IndexContractTest` | unit | none | — | — | Index declaration and storage values have content equality; malformed shapes rejected |
| `storage.IndexCorruptionTest` | unit | `indexes/negatives`, `indexes/index-db`, `indexes/index-manifest.json` | negative native files (manifest-recorded triggers and mutations) | keep: indexes | Corrupt native hash and ART index files fail with recorded diagnostic |
| `storage.IndexFixtureDifferentialTest` | compatibility | `indexes/index-db`, `indexes/index-manifest.json` | native-captured expected values (oracle-validated lookup and range offsets) | indexes | Native, rebuilt, and SCAN lookups and ranges equal manifest expected offsets |
| `storage.IndexFixtureManifestTest` | unit | `indexes/index-manifest.json`, `indexes/index-db`, `indexes/negatives` | manifest provenance, hashes, coverage checklist | keep: indexes | Index manifest provenance, hashes, required cases, and case evidence are complete |
| `storage.IndexFullTraversalTest` | compatibility | `indexes/index-db`, `indexes/index-manifest.json` | native bytes + native-captured expected values | indexes | Every hash entry and ART leaf reachable; Chain lookups equal manifest offsets |
| `storage.IndexI0AcceptanceTest` | compatibility | `indexes/index-db`, `indexes/index-manifest.json` | native-captured expected values (manifest lookup and range offsets) | indexes | Benchmark indexes work via NATIVE or REBUILT with disclosed modes and manifest offsets |
| `storage.IndexKeyCodecTest` | unit | none | — | — | Hash fingerprints, string hash, order-preserving key encodings match pinned native rules |
| `storage.IndexKeyTypeTest` | unit | none | — | — | Key widths follow native sizes; INT32 DATE keys; non-DATE rebuild rejected |
| `storage.IndexMetadataReaderTest` | unit | `indexes/index-db` | native-built database only (catalog and metadata as base, mutated in memory) | migrate (53) | Index metadata reader rejects malformed declarations; opaque storage info stays inspectable |
| `storage.IndexMetricsTest` | unit | `indexes/index-db` | native-built database only | migrate (53) | Index read and rebuild metrics stable, governed, and disclose denied rebuilds |
| `storage.IndexPlaceholderTest` | unit | `indexes/index-db` | native-built database only | migrate (53) | Index DDL and mutation hooks fail as placeholders; opaque and extension indexes unselectable |
| `storage.IndexRebuildTest` | unit | `indexes/index-db` | native-built database only (one test) | migrate (53) | Rebuild growth, duplicate PK and key-type rejection, denied-rebuild reservation release |
| `storage.IndexStoreSmokeTest` | unit | `indexes/index-db`, `indexes/index-manifest.json`, `indexes/negatives/hash-invalid-validity-mask` | native bytes + hand-checked facts; read-only file checks | keep: indexes | Native hash and ART lookups hand-checked; no file mutation; pending artifacts refused |
| `storage.IndexTypeCodesTest` | unit | none | — | — | Native index constraint and definition type codes are pinned |
| `storage.IndexVisibilityTest` | unit | `node-scan/scan-deletes-db/scan-deletes-db`, `indexes/index-db` | native bytes (checkpointed deletes in native hash slots) + hand-checked facts | keep: indexes | Native and rebuilt lookups honor checkpointed deletes and visibility filters |
| `storage.MidScaleCsrTest` | compatibility | `mid-scale/mid-scale-db`, `mid-scale/mid-scale-manifest.json` | native-captured expected values (oracle query checksums) | CSR | Mid-scale expansions, degrees, counts both directions equal oracle-derived manifest checksums |
| `storage.MidScaleNodeScanTest` | compatibility | `mid-scale/mid-scale-db`, `mid-scale/mid-scale-manifest.json` | native-captured expected values (oracle query checksums) | node columns | Mid-scale node table rows, nulls, checksums, distinct counts equal oracle facts |
| `storage.NativeCatalogComparisonTest` | compatibility | `catalog/catalog-manifest.json`, `catalog/bench-db`, `catalog/bench-schema-only-db`, `catalog/bench-index-db`, `catalog/negatives` | native bytes + native-reported facts (show_tables, table_info captures, manifest schema facts), negative native files | catalog | Decoded catalog and metadata match native captures; recorded mutations fail at their stage |
| `storage.NodeScanFixtureDifferentialTest` | compatibility | `node-scan/scan-db`, `node-scan/scan-deletes-db`, `node-scan/scan-multi-group-db`, `node-scan/node-scan-manifest.json` | native-captured expected values (CLI projection captures) | node columns | Full and partial scans, multi-group, deletes equal native output; files unchanged |
| `storage.NodeScanNegativeTest` | unit | `node-scan/negatives` | negative native files | keep: node columns | Corrupted native files fail deterministically, no rows, no leaks, bytes unchanged |
| `storage.NodeScanPageAccessTest` | unit | `node-scan/scan-db` | native-built database only | keep: node columns | Multi-morsel scan reads each projected native page once; frame eviction bounds |
| `storage.NodeScanRangeTest` | unit | `node-scan/scan-db`, `node-scan/scan-multi-group-db`, `node-scan/scan-deletes-db` | native-built database only | keep: node columns | Range scans concatenate to sequential scan; invalid ranges rejected before page access |
| `storage.NodeScanSemiMaskTest` | unit | none | — | — | Semi-mask intersection on synthetic tables emits masked rows, skips empty pages |
| `storage.NodeScanValidityTest` | compatibility | `node-scan/scan-db` | native-captured expected values (null positions in projection capture) | node columns | Decoded validity equals native nulls; zero tails; no InternalId construction in storage |
| `storage.NodeScanVisibilityTest` | unit | none | — | — | Committed-visibility status branches and deleted-row exclusion on synthetic tables |
| `storage.NodeScanWideBitpackingTest` | unit | `indexes/index-db`, `indexes/index-manifest.json` | native-built database only (real bitpacked bytes, hand-checked values) | keep: codecs | Bitpacked INT64 extremes in native Comment column decode without truncation |
| `storage.NodeScanZoneMapTest` | unit | none | — | — | Chunk and segment zone-map skipping with counted pages on synthetic tables |
| `storage.NodeTableScanTest` | unit | none | — | — | Synthetic node-table scans: morsels, boundaries, codecs, geometry failures, projections |
| `storage.PageFileTest` | unit | `databases/fixture-db`, `databases/fixture-db-multi`, `header/valid-page-zero.bin` | native-built database only (geometry, page-zero bytes) | keep: format and primitives | Page file geometry, lease bounds, deferred close, idempotence, leak reports |
| `storage.PageFramesTest` | unit | none | — | — | Page frame pinning, clock eviction, budget, bounds, deferred release on synthetic file |
| `storage.PageRangeReaderTest` | unit | none | — | — | Page-spanning primitive reads, bounds, diagnostics, idempotent close on synthetic pages |
| `storage.PageRangeTest` | unit | none | — | — | PageRange bounds, absent marker, subrange, overflow checks |
| `storage.PendingWalArtifactsTest` | unit | none | — | — | Pending WAL/shadow artifact detection refuses open without mutation |
| `storage.PlannerTableStatisticsTest` | compatibility | `optimizer/benchmark-small-db`, `optimizer/optimizer-fixture-manifest.json` | native-captured expected values (row counts, HLL distinct estimates) | node columns | Node cardinality and HLL distinct estimates equal native; malformed stats fail; PK availability |
| `storage.ReadSnapshotTest` | unit | `databases/fixture-db`, `node-scan/scan-db`, `csr-scan/csr-scan-db` | native-built database only | keep: WAL inspection | Pending-artifact refusal at open and snapshot only; one check per snapshot; bytes unchanged |
| `storage.RelDirectionStatisticsTest` | compatibility | `optimizer/benchmark-small-db`, `optimizer/optimizer-fixture-manifest.json` | native-captured expected values (per-direction rows, active nodes, max degree) | CSR | Rel direction stats equal native and full expansion; header-only reads; cancellation |
| `storage.ScanAllocationBudgetTest` | unit | `mid-scale/mid-scale-db`, `mid-scale/mid-scale-manifest.json` | native-built database only | keep: CSR | Node scan and CSR expansion batches stay within per-thread allocation budget |
| `storage.ScanCopyAccountingTest` | unit | `node-scan/scan-db` | native-built database only | keep: node columns | Copy counters reconcile with emitted batches; dictionary bytes copied once |
| `storage.SemiMaskRangeTest` | unit | none | — | — | Semi-mask range checks, bounds, counts, read-only reads, concurrent readers |
| `storage.StorageContractsTest` | unit | none | — | — | Every public storage contract type has one support entry; registry assembles |
| `storage.StorageMetadataReaderTest` | unit | `databases/fixture-db`, `databases/fixture-db-multi` | native bytes with hand-checked expectations, byte-mutated native files | keep: catalog | Storage metadata decode of native sections; mutated references fail; no data page read |
| `storage.StoragePlaceholdersTest` | unit | none | — | — | Write, checkpoint, replay, spill placeholders fail before any file access |
| `storage.StorageReadPathContractTest` | unit | `node-scan/scan-db`, `csr-scan/csr-scan-db` | native-built database only | keep: node columns | Source structure guards; node and CSR outputs never alias page frames |
| `storage.SyntheticCsrTableTest` | unit | `csr-scan/csr-scan-db` | native-built database only (synthetic-vs-native agreement) | keep: CSR | Synthetic CSR builder agrees with native bulkrel; synthetic CSR edge cases |
| `storage.ZoneMapPropertyTest` | unit | none | — | — | Skipped INT64 and string zones hold no matching value |
| `storage.wal.SerializedValueVectorTest` | unit | none | inline native WAL vector bytes, hand-checked values | keep: WAL inspection | Serialized value vector decode of native bytes; null flags; negatives |
| `storage.wal.WalChecksumTest` | compatibility | none | native-captured expected values (inline stored checksum words) | WAL inspection | Java checksum port reproduces native stored checksums; streaming; flip detection |
| `storage.wal.WalFixtureChecksumTest` | compatibility | `wal/wal-manifest.json`, `wal/enabled`, `wal/disabled` | native bytes + stored native checksums | WAL inspection | Every checksummed object in native WAL corpus verifies; all length classes covered |
| `storage.wal.WalFixtureManifestTest` | compatibility | `wal/wal-manifest.json`, `wal/enabled`, `wal/disabled` | native bytes + manifest expected facts | WAL inspection | WalInspector reproduces manifest header, records, suffix, checkpoint, diagnostics per fixture |
| `storage.wal.WalFrameTest` | unit | none | — | — | WAL frame decode and checksum failures on synthetic WALs |
| `storage.wal.WalHeaderTest` | unit | none | — | — | WAL header decode, database ID rendering, negatives on inline bytes |
| `storage.wal.WalInputTest` | unit | none | — | — | Bounded WAL input reads at long offsets; bounds checked before access |
| `storage.wal.WalInspectorTest` | unit | none | — | — | WalInspector suffix classes and diagnostics on synthetic WALs |
| `storage.wal.WalLedgerTest` | unit | `wal/wal-ledger.json`, `wal/enabled`, `wal/disabled` | native bytes vs ledger observed-byte claims | keep: WAL inspection | Ledger entries cite v0.21.1 evidence; observed bytes match corpus files |
| `storage.wal.WalMutationProbeTest` | unit | none | — | — | WAL inspection never mutates synthetic artifacts |
| `storage.wal.WalNativeFieldsTest` | unit | `wal/enabled` | native bytes with hand-checked values (oracle-written fields) | keep: WAL inspection | Native update, sequence, insert records decode exact oracle-written field values |
| `storage.wal.WalReadOnlyArchitectureTest` | unit | none | — | — | WAL code exposes no writable, mapped, or raw-address APIs |
| `storage.wal.WalRecordTest` | unit | none | — | — | Record type codes, sealed model, exhaustive visitor |

### `:transaction` (3)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `transaction.ReadOnlyTransactionTest` | unit | node-scan/scan-db/scan-db | native-built database only | keep: format and primitives | Snapshot per open, pending WAL refusal leaves real native file unchanged |
| `transaction.TransactionContractsTest` | unit | none | — | — | Support-registry entry per transaction contract type; registry assembles |
| `transaction.TransactionPlaceholdersTest` | unit | none | — | — | Write behavior fails with stable diagnostic before durable state |

### `:expression` (9)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `expression.BooleanKernelsTest` | compatibility | expression/expression-cases.tsv | native-captured expected values | semantic oracle; review (53) | AND truth table vs native cases; word-at-a-time agreement; error order |
| `expression.CancellationTest` | unit | none | — | — | Cancelled or failed filter loops stop between batches without leaks |
| `expression.ComparisonKernelsTest` | compatibility | expression/expression-cases.tsv | native-captured expected values | semantic oracle; review (53) | Comparisons and internal-ID comparisons vs native cases under all selection forms |
| `expression.EvaluatorLifecycleTest` | unit | none | — | — | Evaluator state sharing, flat results, placeholders, close-once, worker independence |
| `expression.ExpressionAllocationBudgetTest` | unit | none | — | — | Warmed batches allocate only view shells (ThreadMXBean budget) |
| `expression.ExpressionContractsTest` | unit | none | — | — | Support-registry entries; unimplemented evaluator families are placeholders |
| `expression.ExpressionDescriptionTest` | unit | none | — | — | Expression descriptions structural equality, cached hashes, validation |
| `expression.ScalarKernelsTest` | compatibility | expression/expression-cases.tsv | native-captured expected values and error messages | semantic oracle; review (53) | IS_NOT_NULL, CONTAINS, TO_DATE vs native cases, native date error messages |
| `expression.SelectTest` | unit | none | — | — | Filter selection refinement keeps order and form; error leaves selection unchanged |

### `:processor` (13)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `processor.HashJoinTest` | unit | none | — | — | Hash join vs naive join across selections; failure cleanup; allocation budget |
| `processor.JoinHashTableTest` | unit | none | — | — | Join hash table combine, governor denial, duplicates, multi-key, tag filter |
| `processor.OperatorPrototypeTest` | unit | none | — | — | Implemented operators are immutable prototypes with cached hashes |
| `processor.PipelineRuntimeTest` | unit | none | — | — | Pipeline scheduling, finalize order, failures, cancellation, bounded joins |
| `processor.ProcessorContractsTest` | unit | none | — | — | Support-registry entries; physical operator kinds and stable codes |
| `processor.RegionStageTest` | unit | none | — | — | Delegating region stage equals unbound run; no leaked native bytes |
| `processor.ResultSetPerWorkerTest` | unit | none | — | — | Each worker allocates and closes its result set exactly once |
| `processor.ResultSetPoolAllocationBudgetTest` | unit | none | — | — | Pooled result loop stays within shell allocation constant |
| `processor.ResultSetPoolReuseStressTest` | unit | none | — | — | Alternating result shapes reuse bounded shells; counters reconcile |
| `processor.ResultSetPoolTest` | unit | none | — | — | Result set pool slots, generations, stale access, leaks, ceilings |
| `processor.ResultSetTest` | unit | none | — | — | Tuple counts, overflow checks, validation, close idempotence, reset |
| `processor.SemiMaskerTest` | unit | none | — | — | Semi masker pass-through, mask union, null keys, ordering invariants |
| `processor.testing.RowReferenceEvaluatorIndependenceTest` | unit | none | — | — | Source check: row oracle imports nothing from expression module |

### `:graph` (1)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `graph.GraphContractsTest` | unit | none | — | — | Support-registry entry per graph contract type; registry assembles |

### `:main` (50)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `main.CodegenExplainTest` | golden | `optimizer/benchmark-small-db` | native-built database only | migrate (53) | Codegen explain reports for filter, island, and fallback queries match src/test/resources/golden/codegen. |
| `main.CodegenModesTest` | unit | `optimizer/benchmark-small-db` | native-built database only | migrate (53) | Interpreted, eager, tiered, cache, compile-failure fallback, and verify modes return scalar rows. |
| `main.LauncherTest` | unit | `databases/fixture-db` | native-built database only | keep: format and primitives | Launcher version, support-matrix, wal inspect routing; inspect on a copied native file reports F0 and its ID. |
| `main.MainContractsTest` | unit | none | — | — | Every public main contract type has exactly one support entry; registry assembles. |
| `main.MainPlaceholdersTest` | unit | none | — | — | Write path and DDL placeholders fail with stable diagnostics before side effects. |
| `main.PlannerStatisticsCollectorTest` | compatibility | `optimizer/benchmark-small-db`, `optimizer/optimizer-fixture-manifest.json` | native-captured expected values | semantic oracle; review (53) | Collected cardinalities, distinct counts, degrees equal native facts; caching, failure, cancellation, lock timeout. |
| `main.ReadOnlyApiTest` | unit | `optimizer/benchmark-small-db`, `csr-scan/csr-scan-db`, benchmark/harness/workload/queries/q12.cypher | native-built database only | migrate (53) | Typed rows, repeated execution, prepare diagnostics, interrupt, pending-WAL refusal, close joins, busy connection. |
| `main.StartupValidatorTest` | unit | none | — | — | Platform gate rejects non-Linux, big-endian, non-x86 hosts before native file access. |
| `main.SupportMatrixTest` | unit | none | — | — | Support matrix JSON is deterministic and lists every contract with all fields. |
| `main.architecture.ArchitectureMapTest` | unit | none | — | — | Architecture map classifies every Gradle project and support contract area. |
| `main.architecture.DependencyScannerTest` | unit | none | — | — | Bytecode dependency scanner detects forbidden module edges, address extraction, cycles; tree is green. |
| `main.architecture.NativeProcessGateTest` | unit | none | — | — | No compiled class starts a process or loads a native library; scanner detects probes. |
| `main.architecture.OwnershipMetadataTest` | unit | none | — | — | Every support contract has its exact ownership classification. |
| `main.architecture.ProposalPlaceholderAuditTest` | unit | `catalog/bench-schema-only-db` | native-built schema only | migrate (53) | Proposal placeholder areas resolve to entries; placeholder paths fail stably; optimizer placeholders are no-ops. |
| `main.binder.BenchmarkBindingGoldenTest` | golden | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only, query texts | migrate (53) | Bound renderings of q01..q30 match golden/binder/benchmark; perturbed golden detected. |
| `main.binder.BinderAuditAndDeterminismTest` | unit | `catalog/bench-schema-only-db`, `binder/expected.json`, benchmark/harness/workload/queries/q01..q30 | native-built schema only, query texts only | migrate (53) | Bound graphs hold no parser nodes or string constants; pattern state consistent; deterministic binding. |
| `main.binder.BinderExamplesTest` | unit | `catalog/bench-schema-only-db` | native-built schema only | migrate (53) | binder-examples.md examples bind or fail exactly as annotated. |
| `main.binder.BinderOracleCorpusTest` | compatibility | `catalog/bench-schema-only-db`, `binder/expected.json` | native-captured expected values | semantic oracle; review (53) | Corpus binds with native columns, type IDs, folded values, and exact native error messages and spans. |
| `main.binder.BinderScenarioTest` | unit | `catalog/bench-schema-only-db`, `catalog/bench-index-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Binder scenarios: label resolution, unique names, self-loops, constants, nullability, aggregates, catalog dependencies. |
| `main.expression.BenchmarkExpressionCoverageTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only, query texts | migrate (53) | Every benchmark expression maps and evaluates like the row oracle over seeded batches. |
| `main.expression.ExpressionMapperTest` | unit | `catalog/bench-schema-only-db` | native-built schema only | migrate (53) | Expression mapper references inputs, maps kernels, rejects unresolvable properties and kernel-less overloads. |
| `main.expression.ScalarDifferentialTest` | unit | none | — | — | Scalar evaluator shapes agree with the row oracle; flipped operator fails the differential. |
| `main.pipeline.HashJoinPipelineTest` | golden | `optimizer/benchmark-small-db`, benchmark/harness/workload/queries/q01..q30 | native-built database only | migrate (53) | Hash-join and SIP mapping explain golden, build-before-probe order, worker-count equality, masks reduce work. |
| `main.pipeline.MaskConsumerTest` | unit | `csr-scan/csr-scan-db` | native-built database only | migrate (53) | Masked node scans and extensions emit exactly masked rows, skip pages, stay within shell budget. |
| `main.pipeline.NativeOracleTest` | compatibility | `optimizer/benchmark-small-db`, `pipeline/pipeline-fixture-manifest.json`, benchmark/harness/workload/queries/q12.cypher, q30.cypher | native-captured expected values | end-to-end query set | All 22 pipeline-manifest oracle queries match liblbug rows with 1 and 4 workers; q12/q30 fail at prepare. |
| `main.pipeline.PhysicalMappingTest` | golden | `optimizer/benchmark-small-db`, benchmark/harness/workload/queries/q01..q30 | native-built database only | migrate (53) | Physical mapper variants golden, deterministic IDs, schema descriptors, deferred operators and invalid masks rejected. |
| `main.pipeline.PipelineExecutionTest` | compatibility | `node-scan/scan-db`, `node-scan/scan-multi-group-db`, `node-scan/scan-deletes-db`, `csr-scan/csr-scan-db`, `optimizer/benchmark-small-db`, `optimizer/optimizer-fixture-manifest.json` | native-captured expected values | CSR | Exact-once scans, CSR lists vs native knows-*-list-N.expected.json order, PK scans, profiles, allocation budgets. |
| `main.planner.BenchmarkFragmentEquivalenceTest` | golden | `optimizer/benchmark-small-db`, benchmark/harness/workload/queries/q01..q30 | native-built database only | migrate (53) | Benchmark plan fragments equal the reference interpreter; fragment lists and explanations match goldens. |
| `main.planner.BenchmarkOptimizationTest` | unit | `optimizer/benchmark-small-db`, `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built database only | migrate (53) | Optimized q01..q30 carry one estimate per operator by cost formula; seeded graphs match reference results. |
| `main.planner.BenchmarkPlanGoldenTest` | golden | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only, query texts | migrate (53) | Logical plans of q01..q30 match golden/planner/benchmark; perturbed golden detected. |
| `main.planner.CardinalityEstimatorTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q30.cypher | native-built schema only | migrate (53) | Estimator and cost formulas evaluated by hand with fixed statistics, including saturation. |
| `main.planner.FactorizationTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Flatten strip and reconstruction keep results on seeded in-memory graphs. |
| `main.planner.JoinOrderEnumerationTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Join-order alternatives enumerated for every benchmark query graph. |
| `main.planner.JoinOrderTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Cost-based join order, tie handling, reference results, SIP prohibitions under test statistics. |
| `main.planner.NativeEstimateParityTest` | compatibility | `optimizer/benchmark-small-db`, `optimizer/optimizer-fixture-manifest.json` | native-captured expected values | semantic oracle; review (53) | Final-plan operator estimates equal native EXPLAIN LOGICAL cardinalities for small manifest queries. |
| `main.planner.OptimizablePlanTest` | golden | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only, query texts | migrate (53) | Copy-on-write rewrites, operator IDs, estimates; q09 rendering matches planner golden. |
| `main.planner.OptimizerPipelineTest` | compatibility | `optimizer/optimizer-fixture-manifest.json`, `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native pass order (source-pinned manifest fact) | semantic oracle; review (53) | Pass list equals manifest native order; checkpoints, no-op passes, determinism under concurrency. |
| `main.planner.OptimizerPlanShapesTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Capped distinct, direct rel count, early exit shapes keep reference results. |
| `main.planner.PhysicalAlternativesTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Physical alternatives (PK lookup, intersect, existence) are recorded but never chosen. |
| `main.planner.PlanAssemblyTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Plan assembly and cost-based retention of complete plans keep results. |
| `main.planner.PlanEquivalenceTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Reference plans and enumerated alternatives agree with direct evaluation on seeded graphs. |
| `main.planner.PlannerDeterminismTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Plans are identical across repeated and concurrent planning. |
| `main.planner.PlannerExamplesTest` | unit | `catalog/bench-schema-only-db` | native-built schema only | migrate (53) | planner-examples.md examples plan or fail as documented. |
| `main.planner.ReferencePlanTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Reference-plan shapes of benchmark queries, conjunct order, no repetition. |
| `main.planner.RewritePassesTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Each optimizer rewrite pass scenario by scenario, keeping reference results. |
| `main.planner.RewriteShapesTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Optimizer-only plan shapes validate at rewrite checkpoints and keep reference results. |
| `main.planner.StatisticsSnapshotTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Missing, stale, partial statistics keep reference order and report heuristics in trace. |
| `main.planner.UnsupportedPlansTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Unsupported plans fail before any plan is produced. |
| `main.planner.WorkCountersTest` | unit | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only | migrate (53) | Interpreter work counters on seeded in-memory graphs. |
| `main.planner.WorkSavingsReportTest` | golden | `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 | native-built schema only, query texts | migrate (53) | Optimized vs reference logical work per benchmark query matches golden/optimizer/work-savings.txt. |

### `:tools` (3)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `tools.InspectorTest` | compatibility | databases/fixture-db, databases/fixture-db-multi, indexes/index-db, indexes/index-manifest.json, csr-scan/csr-scan-db/csr-scan-db, header/corrupt-magic.bin, header/storage-version-48.bin | native-built databases plus pinned native facts (ids, page geometry, manifest hash) | format and primitives | Inspector JSON/human output of native files; deterministic failures; no mutation |
| `tools.ToolsContractsTest` | unit | none | — | — | Support-registry entry per tools contract type; registry assembles |
| `tools.WalInspectTest` | unit | none | — | — | WAL inspect CLI on synthesized WAL: usage, output, corrupt tail |

### `:codegen` (14)

| Class | Tier | Native fixtures read | What it takes from them | Suite area or migration | Notes |
|---|---|---|---|---|---|
| `codegen.CapabilitiesTest` | unit | none | — | — | Kernel classification table under every species policy |
| `codegen.CodegenBoundaryTest` | unit | none | — | — | Compiled stage shape; no batch/column hierarchy in codegen API |
| `codegen.CodegenContractsTest` | unit | none | — | — | Contract types each have one support entry; registry assembles |
| `codegen.CodegenTemplatesTest` | unit | none | — | — | Templates render trusted source and compile; literals stay in slots |
| `codegen.GeneratedRegionSemanticsTest` | unit | none | — | — | Generated predicates/projections equal scalar, errors, cancellation |
| `codegen.GeneratedRegionStateTest` | unit | none | — | — | Generated regions equal scalar operators; counters, no copies |
| `codegen.GeneratedStageAllocationTest` | unit | none | — | — | Generated filter/projection/string steady-state allocation budget |
| `codegen.PartitionTest` | unit | none | — | — | Block/island partitioning, liveness, fallible placement |
| `codegen.RuntimeHelpersTest` | unit | none | — | — | Generated runtime frame, date conversion errors, string dispatch |
| `codegen.StageCacheTest` | unit | none | — | — | Canonical cache key, bounded single-flight cache, failure caching |
| `codegen.StageCompilerTest` | unit | none | — | — | Source budgets, method splitting, class-loader filter, field audit |
| `codegen.StageIRTest` | unit | none | — | — | StageIR validation, constant slots, canonical form, CSE |
| `codegen.StatementStagesTest` | unit | none | — | — | Fallback reasons report, empty regions, bounded compile waits |
| `codegen.StringTemplatePathTest` | unit | none | — | — | String template takes the policy-decided vector path |

## Permanent compatibility suite

Each `compatibility` class belongs to exactly one area below. `keep:` rows are unit tests that
stay on native fixtures for the same area; they are listed for completeness and are not
compatibility tests.

### format and primitives

- Compatibility: `storage.DatabaseHeaderFormatTest`, `storage.FormatInspectorTest`, `storage.FormatLedgerTest`, `common.compat.ser.FormatPrimitiveFixturesTest`, `tools.InspectorTest`
- Kept unit tests: `storage.FormatCorruptionFuzzTest`, `storage.PageFileTest`, `main.LauncherTest`, `transaction.ReadOnlyTransactionTest`

### WAL inspection

- Compatibility: `storage.wal.WalChecksumTest`, `storage.wal.WalFixtureChecksumTest`, `storage.wal.WalFixtureManifestTest`
- Kept unit tests: `storage.ReadSnapshotTest`, `storage.wal.SerializedValueVectorTest`, `storage.wal.WalLedgerTest`, `storage.wal.WalNativeFieldsTest`

### codecs

- Compatibility: `storage.CodecReferenceTest`
- Kept unit tests: `storage.CodecDifferentialTest`, `storage.NodeScanWideBitpackingTest`

### node columns

- Compatibility: `storage.MidScaleNodeScanTest`, `storage.NodeScanFixtureDifferentialTest`, `storage.NodeScanValidityTest`, `storage.PlannerTableStatisticsTest`
- Kept unit tests: `storage.NodeScanNegativeTest`, `storage.NodeScanPageAccessTest`, `storage.NodeScanRangeTest`, `storage.ScanCopyAccountingTest`, `storage.StorageReadPathContractTest`

### CSR

- Compatibility: `storage.CsrScanDifferentialTest`, `storage.MidScaleCsrTest`, `storage.RelDirectionStatisticsTest`, `main.pipeline.PipelineExecutionTest`
- Kept unit tests: `storage.CsrFixtureManifestTest`, `storage.CsrNegativeTest`, `storage.ScanAllocationBudgetTest`, `storage.SyntheticCsrTableTest`

### indexes

- Compatibility: `storage.IndexFixtureDifferentialTest`, `storage.IndexFullTraversalTest`, `storage.IndexI0AcceptanceTest`
- Kept unit tests: `storage.FormatInspectorIndexTest`, `storage.IndexCorruptionTest`, `storage.IndexFixtureManifestTest`, `storage.IndexStoreSmokeTest`, `storage.IndexVisibilityTest`

### catalog

- Compatibility: `storage.NativeCatalogComparisonTest`
- Kept unit tests: `storage.CatalogReaderTest`, `storage.StorageMetadataReaderTest`

### end-to-end query set

- Compatibility: `main.pipeline.NativeOracleTest`
- Kept unit tests: none

### End-to-end query set

`main.pipeline.NativeOracleTest` runs the 22 oracle queries recorded in
`pipeline/pipeline-fixture-manifest.json` on `optimizer/benchmark-small-db`, with 1 and 4
workers, and compares rows against the native captures. The set is bounded to these queries:

| Name | Query |
|---|---|
| `scan-filter-string` | `MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID, p.lastName;` |
| `scan-filter-int64` | `MATCH (c:Comment) WHERE c.length > 1500 RETURN c.ID, c.length;` |
| `scan-filter-contains` | `MATCH (f:Forum) WHERE f.title CONTAINS 'title 1' RETURN f.ID, f.title;` |
| `scan-filter-date` | `MATCH (p:Person) WHERE p.birthday > date('1995-01-01') RETURN p.ID, p.gender;` |
| `scan-all-strings` | `MATCH (t:Tag) RETURN t.ID, t.name, t.url;` |
| `primary-key-hit` | `MATCH (p:Person) WHERE p.ID = 1000042 RETURN p.firstName, p.lastName;` |
| `primary-key-miss` | `MATCH (p:Person) WHERE p.ID = 7 RETURN p.firstName;` |
| `one-hop-forward-rel-property` | `MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE a.firstName = 'First002' RETURN a.ID, s.classYear;` |
| `one-hop-backward-rel-property` | `MATCH (o:Organisation)<-[w:workAt]-(p:Person) RETURN o.ID, w.workFrom;` |
| `one-hop-backward-multiplicity` | `MATCH (p:Person)<-[:commentHasCreator]-(c:Comment) WHERE p.firstName = 'First003' RETURN p.ID;` |
| `knows-both-directions` | `MATCH (a:Person)-[:knows]-(b:Person) WHERE a.firstName = 'First001' RETURN a.ID;` |
| `two-hop-knows` | `MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) WHERE a.firstName = 'First001' RETURN a.ID;` |
| `two-hop-rel-property` | `MATCH (a:Person)-[:knows]->(b:Person)-[s:studyAt]->(o:Organisation) WHERE a.firstName = 'First001' RETURN a.ID, s.classYear;` |
| `limit` | `MATCH (p:Person) RETURN p.ID LIMIT 5;` |
| `skip-limit` | `MATCH (p:Person) RETURN p.ID SKIP 3 LIMIT 4;` |
| `hj-neighbour-property` | `MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place) WHERE pl.name = 'Place_7' RETURN p.ID, p.firstName, pl.name;` |
| `hj-duplicate-build-keys` | `MATCH (p:Person)-[:hasInterest]->(t:Tag) WHERE t.name CONTAINS 'a' RETURN p.firstName, t.name;` |
| `hj-two-key-cycle` | `MATCH (a:Person)-[:knows]->(b:Person), (a)-[:workAt]->(o:Organisation)<-[:workAt]-(b) RETURN a.ID, b.ID, o.ID;` |
| `hj-two-key-triangle` | `MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a) RETURN a.ID, b.ID, c.ID;` |
| `hj-stacked-joins` | `MATCH (c:Comment)-[:commentHasCreator]->(p:Person)-[:personIsLocatedIn]->(pl:Place) WHERE pl.name = 'Place_7' RETURN c.ID, p.ID;` |
| `hj-multi-key-two-maskers` | `MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:studyAt]->(o:Organisation)<-[:studyAt]-(c) WHERE a.firstName = 'First000' RETURN a.ID, b.ID, c.ID, o.ID;` |
| `hj-empty-build` | `MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place) WHERE pl.name = 'NoSuchPlace' RETURN p.ID, pl.name;` |

`main.pipeline.PipelineExecutionTest` also runs Cypher, but compares only the CSR adjacency
order against `csr-scan/csr-scan-db/knows-*.expected.json`, so it is filed under CSR.

### Semantic oracle area

Compatibility classes that assert native-captured parser, binder, function, expression,
planner, or optimizer facts. Each is marked `review (53)`: change 53 keeps only the assertions
where native behavior is the open question (error text, null ordering, overflow) and converts
the rest to hand-checked unit tests on in-memory sources.

| Class | Native fixtures read |
|---|---|
| `main.PlannerStatisticsCollectorTest` | `optimizer/benchmark-small-db`, `optimizer/optimizer-fixture-manifest.json` |
| `main.binder.BinderOracleCorpusTest` | `catalog/bench-schema-only-db`, `binder/expected.json` |
| `main.planner.NativeEstimateParityTest` | `optimizer/benchmark-small-db`, `optimizer/optimizer-fixture-manifest.json` |
| `main.planner.OptimizerPipelineTest` | `optimizer/optimizer-fixture-manifest.json`, `catalog/bench-schema-only-db`, benchmark/harness/workload/queries/q01..q30 |
| `function.DateParserTest` | `binder/expected.json` |
| `function.FunctionMatcherTest` | `binder/expected.json` |
| `function.ScalarFunctionsTest` | `string-kernels/oracle-equals.jsonl`, `string-kernels/oracle-contains.jsonl`, `binder/expected.json` |
| `function.aggregate.CountInputsTest` | `expression/expression-cases.tsv` |
| `function.hash.VectorHashFunctionsTest` | `expression/expression-cases.tsv`, `string-kernels/oracle-prefix-hashes.jsonl` |
| `function.string.StringFixtureCoverageTest` | `string-kernels/string-kernel-manifest.json`, `string-kernels/oracle-*.jsonl`, `string-kernels/string-kernel-db` (sha256 only) |
| `function.string.StringKernelsTest` | `string-kernels/oracle-prefix-hashes.jsonl` |
| `parser.LiteralTransformTest` | `parser/expected.json` |
| `parser.OracleCorpusTest` | `parser/expected.json` |
| `parser.ParserEntryTest` | `parser/expected.json` |
| `expression.BooleanKernelsTest` | expression/expression-cases.tsv |
| `expression.ComparisonKernelsTest` | expression/expression-cases.tsv |
| `expression.ScalarKernelsTest` | expression/expression-cases.tsv |
| `planner.PlannerVocabularyTest` | planner/planner-fixture-manifest.json |

## Migration targets for change 53

`unit`/`golden` classes that read a native-built database only to obtain input data. Each
would stop reading the native fixtures named here once change 52's in-memory sources exist.
Benchmark query texts (`benchmark/harness/workload/queries`) are not native fixtures and may stay.

| Class | Tier | Native fixtures it would stop reading |
|---|---|---|
| `storage.CatalogSnapshotVersionTest` | unit | `catalog/catalog-manifest.json`, `catalog/bench-db`, `catalog/bench-index-db`, `catalog/bench-schema-only-db` |
| `storage.CsrHeaderAccessTest` | unit | `csr-scan/csr-scan-db` |
| `storage.IndexCancellationTest` | unit | `indexes/index-db`, `indexes/index-manifest.json` |
| `storage.IndexCapabilityGateTest` | unit | `indexes/index-db`, `indexes/index-manifest.json` |
| `storage.IndexMetadataReaderTest` | unit | `indexes/index-db` |
| `storage.IndexMetricsTest` | unit | `indexes/index-db` |
| `storage.IndexPlaceholderTest` | unit | `indexes/index-db` |
| `storage.IndexRebuildTest` | unit | `indexes/index-db` |
| `main.CodegenExplainTest` | golden | `optimizer/benchmark-small-db` |
| `main.CodegenModesTest` | unit | `optimizer/benchmark-small-db` |
| `main.ReadOnlyApiTest` | unit | `optimizer/benchmark-small-db`, `csr-scan/csr-scan-db` |
| `main.architecture.ProposalPlaceholderAuditTest` | unit | `catalog/bench-schema-only-db` |
| `main.binder.BenchmarkBindingGoldenTest` | golden | `catalog/bench-schema-only-db` |
| `main.binder.BinderAuditAndDeterminismTest` | unit | `catalog/bench-schema-only-db`, `binder/expected.json` |
| `main.binder.BinderExamplesTest` | unit | `catalog/bench-schema-only-db` |
| `main.binder.BinderScenarioTest` | unit | `catalog/bench-schema-only-db`, `catalog/bench-index-db` |
| `main.expression.BenchmarkExpressionCoverageTest` | unit | `catalog/bench-schema-only-db` |
| `main.expression.ExpressionMapperTest` | unit | `catalog/bench-schema-only-db` |
| `main.pipeline.HashJoinPipelineTest` | golden | `optimizer/benchmark-small-db` |
| `main.pipeline.MaskConsumerTest` | unit | `csr-scan/csr-scan-db` |
| `main.pipeline.PhysicalMappingTest` | golden | `optimizer/benchmark-small-db` |
| `main.planner.BenchmarkFragmentEquivalenceTest` | golden | `optimizer/benchmark-small-db` |
| `main.planner.BenchmarkOptimizationTest` | unit | `optimizer/benchmark-small-db`, `catalog/bench-schema-only-db` |
| `main.planner.BenchmarkPlanGoldenTest` | golden | `catalog/bench-schema-only-db` |
| `main.planner.CardinalityEstimatorTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.FactorizationTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.JoinOrderEnumerationTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.JoinOrderTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.OptimizablePlanTest` | golden | `catalog/bench-schema-only-db` |
| `main.planner.OptimizerPlanShapesTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.PhysicalAlternativesTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.PlanAssemblyTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.PlanEquivalenceTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.PlannerDeterminismTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.PlannerExamplesTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.ReferencePlanTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.RewritePassesTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.RewriteShapesTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.StatisticsSnapshotTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.UnsupportedPlansTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.WorkCountersTest` | unit | `catalog/bench-schema-only-db` |
| `main.planner.WorkSavingsReportTest` | golden | `catalog/bench-schema-only-db` |

By fixture: `catalog/bench-schema-only-db` (28), `optimizer/benchmark-small-db` (7), `indexes/index-db` (6), `csr-scan/csr-scan-db` (3), `catalog/bench-index-db` (2), `indexes/index-manifest.json` (2), `catalog/catalog-manifest.json` (1), `catalog/bench-db` (1), `binder/expected.json` (1).
## Dependency review

`NativeProcessGateTest` scans only Ladybug4j's own classes (design D1). The third-party jars on
the `runtimeClasspath`/`testRuntimeClasspath` of every module (from the `gradle.lockfile`s) were
checked once with the same forbidden-call set, plus a search for bundled native libraries
(`.so`, `.dll`, `.dylib`, `.jnilib` entries):

| Jars | Native library entries | Forbidden calls |
|---|---|---|
| `arrow-memory-core`, `arrow-memory-unsafe`, `arrow-vector`, `arrow-format` 19.0.0, `flatbuffers-java` 25.2.10 | none | none |
| `janino`, `commons-compiler` 3.1.12 | none | none |
| `antlr4-runtime` 4.13.2 | none | none |
| `antlr4` 4.13.2 (tool), `antlr-runtime` 3.5.3, `ST4` 4.3.4, `org.abego.treelayout.core` 1.0.3, `icu4j` 72.1 | none | `org/antlr/v4/codegen/target/GoTarget.gofmt` calls `ProcessBuilder.start` |
| `jackson-core`, `jackson-databind`, `jackson-annotations`, `jackson-datatype-jsr310` 2.21, `commons-codec` 1.21.0, `slf4j-api` 2.0.17 | none | none |
| JUnit Jupiter 5.14.4, JUnit Platform 1.14.4, `opentest4j` 1.3.0 | none | none |

No third-party runtime dependency loads a native library. `arrow-c-data` (JNI) is not a
dependency. The ANTLR tool jar reaches the runtime classpaths of `parser` and its dependents
because the Gradle `antlr` plugin makes `parser`'s classpaths extend the `antlr`
configuration. Its only process start, `GoTarget.gofmt`, formats generated Go code: Ladybug4j
runs the tool only at build time with the Java target, and the parse path uses
`antlr4-runtime`. Recorded here; the build is unchanged.

## Judgement calls

- Classes whose expectations are native-derived constants copied into the source, rather than
  read from a fixture, are `unit` with no fixture: `function.string.ByteStringViewAndConstantTest`,
  `parser.NativeHookMessagesTest`, `common.compat.InternalIdTest`, `common.compat.ser.NativeUuidTest`,
  `common.compat.ser.Int128RoundTripTest`, `storage.wal.WalHeaderTest`.
- `common.compat.ser.FormatPrimitiveFixturesTest`: the `primitives/*.bin` files are written by
  `tools/generate-format-fixtures.py` from the pinned source encodings and hashed in the native
  manifest; filed as compatibility under format and primitives.
- Index and WAL manifest facts that a Python reference decoder produced and the generator then
  checked against native oracle captures count as native-captured (`storage.Index*DifferentialTest`,
  `storage.IndexFullTraversalTest`, `storage.IndexI0AcceptanceTest`, `storage.wal.WalFixtureManifestTest`).
- `storage.PlannerTableStatisticsTest` is filed under node columns. `main.PlannerStatisticsCollectorTest`,
  which spans node columns and CSR degrees to feed the planner, is in the semantic oracle area.
- `main.planner.OptimizerPipelineTest` asserts a pass order that the generator pins from native
  source lines; it is in the semantic oracle area, and change 53 may make it a plain unit test.
- `planner.PlanPrinterTest` compares explain output with an inline, hand-written text block and
  has no snapshot file, so it is `unit`, not `golden`.
- Mixed classes with a few oracle assertions among mostly hand-checked ones are `compatibility`,
  because of the oracle assertions (`function.FunctionMatcherTest`, `function.ScalarFunctionsTest`,
  `function.aggregate.CountInputsTest`, `parser.LiteralTransformTest`, `parser.ParserEntryTest`).
