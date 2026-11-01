# Design

## Context

See proposal.md for motivation. The binding behavior is in `specs/project/baseline/spec.md`.

There is no seam between storage and its consumers today:

- `processor` receives storage as `StorageView(Catalog, Map<Long, NodeTable>, Map<Long, RelGroup>, IndexStore)`.
- `ScanNodeTable`, `NodeScanMorsels`, `ScanRelTable`, `PrimaryKeyScanNodeTable`, `QueryPrimaryKeyLookup`, and `PhysicalMapper` call `NodeTable`, `NodeTableScanState`, `RelGroup`, `RelTable`, `RelTableScanState`, and `IndexStore` directly.
- Those are `final` classes with private or package-private constructors. Each one is opened from a real `PageFile` and native `StorageMetadata`.
- `StorageTable` is an empty marker interface. `StorageIndex` is an interface, but consumers never see it.

Two other parts are already reusable without change:

- Catalog records (`Catalog`, `CatalogSet`, `CatalogEntry`, `NodeTablePayload`, `RelGroupPayload`, `PropertyCollection`, `PropertyDefinition`) have public canonical constructors. `planner/src/test/.../TestExpressions` and `catalog/src/test/.../CatalogSnapshotTest` already build them by hand, without a shared builder.
- Value types the operators pass to storage (`SemiMask`, `ColumnPredicate`, `ColumnPredicateSet`, `IndexDescriptor`, `IndexReadContext`, `ScanMetrics`) have public factories or constructors.

Execution still needs a `ReadSnapshot` for each query. `ResultCollector` and `StreamingTask` call `requireUnchanged` on it, and that re-reads a file header. `processor/src/test/.../TestPlans.noStorage()` already handles this: it runs plans over a quiescent one-page file of zero bytes that no operator reads.

Test-side helpers already exist in `main/src/test/.../main/planner`:

- `InMemoryGraph`: rows and edges as Java objects, the data model of the row interpreter;
- `TestStatistics`: exact `PlannerStatistics` built from an `InMemoryGraph`;
- `StorageGraphLoader`: fills an `InMemoryGraph` from a native database.

Module edges allowed by `main/src/test/resources/dependency-edges.json`, which `checkDependencyEdges` enforces on every configuration including test fixtures:

- storage → catalog;
- processor → catalog, storage, transaction;
- optimizer may not see catalog or storage.

## Goals / Non-Goals

**Goals:**
- One narrow seam in production code. Native tables and in-memory tables implement it, and every scan, extend, and lookup operator is typed against it.
- Builders that let a unit test state a schema and its data in about ten lines.
- A single compatibility test proving the in-memory tables honor the seam's contracts the way native tables do.

**Non-Goals:**
- Migrating existing tests, the row interpreter's `InMemoryGraph`, or the native-built `Synthetic*Table` storage helpers (change 117).
- Secondary indexes, range scans over indexes, and pushed-predicate pruning in the in-memory tables.
- Node-group geometry other than the native one, and multi-node-group tables beyond what one test needs.
- A `Database`/`Connection` open path over in-memory tables. Query-level tests chain the stage APIs directly (D9).
- Planner statistics collected through the seam. `PlannerStatisticsCollector` keeps reading native statistics metadata.

## Decisions

### D1. Extract read interfaces from the native table classes

Four interfaces go into `storage`. Each holds exactly the methods that code outside `storage` calls today:

- `NodeTableSource`: identity, column names and types, `scanVectorLayouts`, `cardinality`, node-group geometry, `isVisible`, `primaryKeyColumnId`, `indexDescriptor`, `newIndexReadContext`, `lookupPrimaryKey`, and `scan(...)` returning `NodeTableScan`.
- `NodeTableScan` (`AutoCloseable`): `vectorLayouts`, `openRange`, `next`, `metrics`.
- `RelTableSource`: identity, endpoint table IDs, column names and types, stored directions, `degree`, `count`, and `scan(...)` returning `RelTableScan`.
- `RelTableScan` (`AutoCloseable`): `vectorLayouts`, `init`, `next`, `servedParentCount`, `servedParentPositions`, `prefixOffsets`, `metrics`.

The existing classes implement them and keep their names:

- `NodeTable` implements `NodeTableSource`;
- `NodeTableScanState` implements `NodeTableScan`;
- `RelTable` implements `RelTableSource`;
- `RelTableScanState` implements `RelTableScan`.

`RelGroup` stays concrete. `StorageView` changes to `StorageView(Catalog, Map<Long, NodeTableSource>, Map<Long, List<RelTableSource>>)`: relationship tables are listed per group ID, and the mapper reads the `_PK` descriptor through `NodeTableSource.indexDescriptor`. The `IndexStore` stays owned by `Database` and leaves the view. `PlannerStatisticsCollector`, the `tools` inspectors, and storage tests keep using the concrete classes.

The empty `StorageTable` marker is deleted, because `NodeTableSource` and `RelTableSource` take over its role. Its `STORAGE_TABLE` support entry is reworded to name the new interfaces.

Alternatives considered:

- **Write native pages into a temp file and open them through `NodeTable.open`, as `SyntheticScanTable` does.** The proposal rules this out: it would test our reader against our own writer.
- **Rename the classes into `NodeTable` interface plus `NativeNodeTable`.** This is the closest to the shape of native `Table`. It renames a class referenced by about 60 storage and main tests for no behavioral gain.
- **Fake operators at the processor level** (scripted `Source` operators, like `RegionHarness`). These bypass `ScanNodeTable`, `ScanRelTable`, and the PK lookup, which are exactly the operators the tests must exercise.
- **A mocking library.** It adds a dependency and hides behavior in reflection.

### D2. Hot-path cost of the seam

Dispatch through the interfaces is per morsel or per batch: `openRange`, `next`, and `init`. The exceptions are `lookupPrimaryKey` and `isVisible`, which are called per key.

In a production JVM, only the native implementation of each interface is ever loaded, because the in-memory classes live only in test-fixture jars. Every call site is therefore monomorphic, and C2 inlines it through class-hierarchy analysis exactly as it does for today's final classes. In tests, call sites can become bimorphic; that costs speed, never correctness.

Evidence: the existing allocation-budget tests of `ScanNodeTable`, `ScanRelTable`, and the PK lookup must still pass unchanged, and one focused JMH smoke run of the PK-lookup operator is recorded before and after the change. A regression beyond noise means the seam moves up to a per-batch lookup method rather than staying per key.

Measured (2026-11-01, dev container, smoke only, not a full benchmark): `make jmh-smoke INCLUDE='StorageReadBenchmark.rebuiltPrimaryLookup'` (smoke preset: 1 fork, 2×1 s warmup, 3×1 s measurement, GC profiler), one rebuilt `_PK` lookup per operation on the stage-10 index fixture. Before: the call on the final `NodeTable` class. After: the same call through a field typed `NodeTableSource`.

| Key | Before ns/op | After ns/op | Before B/op | After B/op |
|---|---|---|---|---|
| INT64 | 64.710 ± 10.202 | 62.070 ± 2.957 | 0.003 | 0.003 |
| STRING | 82.588 ± 18.835 | 81.355 ± 10.126 | 0.003 | 0.003 |

The difference is within noise, so the seam stays per key.

### D3. Module placement

| Source set | Contents | Edge used |
|---|---|---|
| `catalog` testFixtures | `TestCatalog` builder: node tables (name, typed properties, primary key) and relationship tables (name, source, destination, multiplicities, stored directions, properties). It assigns OIDs, property IDs, and column IDs the way native DDL does, and returns a `CatalogSnapshot`. | catalog → common |
| `storage` testFixtures | `InMemoryNodeTable`, `InMemoryRelTable`, their scan classes, and `InMemoryTables`, which builds from a `TestCatalog` schema plus rows and edge lists. | storage → catalog, common |
| `processor` testFixtures | `InMemoryStorage`, which returns a `StorageView` and a read-only `Transaction` over the quiescent file. The quiescent file moves here from `TestPlans`. | processor → catalog, storage, transaction |
| `main` test | `InMemoryStatistics`, which produces exact `PlannerStatistics`, and `InMemoryQueries`, which runs one Cypher read over an `InMemoryStorage` (D9). | main → everything |

Binder and planner tests use only the catalog fixture. Optimizer tests cannot see catalog or storage under the edge table, so they keep building `PlannerStatistics` directly.

### D4. Data layout and ownership

Builders accept Java values for convenience:

- `Long`, `Boolean`, `String`, and `LocalDate`, plus every other type the native node scan supports at build time;
- `null` for a null value;
- edges as `(srcOffset, dstOffset, properties...)`.

At `build()` the builder validates everything and freezes it into primitive struct-of-arrays storage:

- fixed-width values in `long[]`, `int[]`, or `byte[]`;
- validity as `long[]` bit words, with bit 1 meaning valid;
- strings as UTF-8 bytes in one `byte[]` with an `int[]` of offsets;
- adjacency per stored direction as CSR arrays: per-node list start, neighbor offsets, relationship offsets, property columns, and a deleted bit per edge.

No collection of boxed values survives `build()`.

Scans write into the caller's output vectors through the same `VectorView` and `ValueVector` writers the native decoders use. The tables hold only heap arrays. They lease no native memory and register nothing with a memory governor. Output vectors belong to the operator, as with native scans. Scan objects hold only primitive cursors and reusable scratch arrays sized at construction, and `close()` is idempotent.

### D5. Same batches as native, by construction

The conformance requirements compare batches one by one, so the in-memory scans follow native batching rules instead of choosing their own:

- **Node scan.** One output batch per `CHUNKED_NODE_GROUP_CAPACITY`-aligned window inside the opened range. Each batch keeps visible, unmasked offsets in ascending order. `openRange` enforces the same alignment and single-node-group rule as `NodeTableScanState`. Geometry is the contract geometry: `NODE_GROUP_SIZE` and `DEFAULT_VECTOR_CAPACITY`. `NodeScanMorsels` therefore plans in-memory tables exactly like native ones.
- **Extend.** `init` captures a bound batch. `next` fills the output with child rows bound node by bound node and splits a list across batches at the same point `RelTableScanState` does. It installs the same packed-child-slice descriptor and returns `-1` when the bound batch is exhausted. Implementation reads `RelTableScanState.next` and mirrors its packing arithmetic. Where that arithmetic is a small pure function, it is moved into a package-visible helper that both classes call, so the rule has one definition.
- **Pushed predicates.** These are hints that let native code prune whole segments, and a filter above the scan always re-applies them. The in-memory scan prunes nothing, which the contract permits. The conformance test compares scans without pushed predicates and separately checks that predicate plus filter yields equal rows.
- **Metrics.** Only rows are counted. Page, codec, and byte-copy counters stay zero, which is honest for a source that touches no pages.

### D6. Read snapshot

In-memory scans accept the `ReadSnapshot` parameter and ignore which file it belongs to, because they read no file. Tests obtain one from the quiescent zero-byte page file that `TestPlans` already uses. That file moves into processor testFixtures, and `TestPlans` calls it from there.

The alternative was an abstract snapshot for both sources. It would change `transaction.Snapshot`, `ExecutionContext`, `ResultCollector`, and `StreamingTask` in production for no test benefit. The quiescent file contains no database content, so it does not conflict with the rule against writing native bytes.

### D7. Primary-key index

When a table declares a primary key, the in-memory table builds a sorted key array at `build()`:

- INT64 keys as `long[]` with a parallel `long[]` of offsets;
- string keys as sorted offsets into the UTF-8 buffer.

A lookup is a binary search with no allocation. It returns `-1` for a miss or a deleted row, and records the probe in the `IndexReadContext` metrics.

The `_PK` descriptor reports `IndexAccessMode.REBUILT`, because the index was built in this process from committed rows. A builder option `withoutPrimaryKeyIndex()` instead yields a descriptor in `SCAN` mode, so mapper tests can reach the scan fallback. Secondary-index methods are not part of the seam (D1), so there is nothing to stub.

### D8. Conformance test (compatibility tier)

The test is one class in `storage/src/test`, in the permanent suite areas for node columns, CSR, indexes, and catalog. The in-memory side is built only from native-captured expectations that are already committed, never by scanning the native database through our own reader:

- `node-scan/scan-db`: the `person` table, 10,000 rows with INT64, BOOL, STRING, and DATE values and nulls, built from `full-projection-person.expected.json`. Also the `tag` table.
- `node-scan/scan-deletes-db`: the `dl` table with interior and tail deletions. The rows come from its capture, and the deleted offsets are the gaps in its `id(n)` column.
- `csr-scan/csr-deletes-db`: the `dr` table, stored in both directions with deleted edges. The adjacency lists come from `expectedLists` and the relationship IDs and `w` values from its captures, cross-checked against `deletedEdges`.
- `csr-scan/csr-direction-db`: the FWD-only and BWD-only tables, used for the direction refusal.

For each fixture, the test opens the native table, builds the in-memory table, and drives both with identical calls: the same projections, ranges, a semi mask selecting every third offset, the same bound batches, PK probes for every key plus absent and deleted keys, and degree and count for every node. It asserts that the results are equal. It also builds the fixture's schema with `TestCatalog` and compares the catalog fields the spec lists against the decoded native catalog.

If a needed fact turns out not to be captured, for example the relationship offsets of deleted edges, the test reconstructs it only from manifest facts and says so in a comment. It never reads it back through our own decoder.

### D9. Query-level helper without a production seam

`Connection.prepare` hard-wires `Database` parts. Instead of adding a `Database` built from parts, `main` tests get `InMemoryQueries.execute(storage, statistics, cypher)`, which chains the public stages the same way `Connection` does:

1. `Parser.parseQuery`
2. `Binder.bind`
3. `Planner.plan`
4. `Optimizer.optimize`
5. `PhysicalMapper.map`
6. processor execution through the same entry point `TestPlans` uses

It returns rows as Java values. It skips code-generation preparation and Arrow export. Interpreted execution has been the default since change 100, and those stages have their own tests.

A drift test runs one query through both `Connection` over a native fixture and `InMemoryQueries` over the same data built in memory, so the two stage chains cannot silently diverge.

### D10. Exact statistics

`InMemoryStatistics.of(InMemoryStorage)` computes the following from the frozen arrays:

- cardinalities;
- distinct counts and min/max per column, using `DistinctValues.withoutHyperLogLog` with exact counts;
- per-direction `numRows`, `numActiveBoundNodes`, and `maxDegree` for relationships;
- `PrimaryKeyIndex.of` or `scan`, following D7.

It tags them `StatisticsSource.NATIVE`, the existing "measured" tag. No `EXACT` value is added to the production enum. The existing `TestStatistics.of(InMemoryGraph)` stays for the row interpreter until change 117.

### D11. Fixture-reading check for semantic modules

A Gradle verification task wired into `check` scans the test and testFixtures Java sources of binder, planner, optimizer, expression, function, codegen, and processor. It looks for references to `fixtures/native-v49`, and to the helpers known to load them (`ExpressionCases`, `FixtureVectors`, `BinderOracleRecords`).

Its committed exception list sits next to the task, and each entry gives a class and the native fact it needs. The list starts with today's readers:

- `PlannerVocabularyTest`;
- the expression kernel tests and `FixtureVectors`;
- the function tests and `ExpressionCases`, which read native expression and string-kernel captures.

All of them belong to the semantic-oracle area that change 117 reviews. The task fails on a new reader and on a stale exception. `main` and `storage` are outside its scope: storage owns the compatibility suite, and change 117 migrates `main`.

## Risks / Trade-offs

- **[Risk] The in-memory extend drifts from native batching when `RelTableScanState` changes later.** → The conformance test runs in `check` and compares batch boundaries, so any drift fails the build. Shared packing helpers (D5) remove the drift where the rule is extractable.
- **[Risk] Interface dispatch on the per-key PK lookup slows production.** → Call sites stay monomorphic in production (D2). The existing allocation tests plus a before/after JMH smoke of the PK lookup are the evidence. If it fails, the seam moves to a per-batch lookup.
- **[Risk] The in-memory source becomes a second storage implementation that tests trust more than native.** → It implements no codec, page, or decode logic. The conformance test pins it to native for every contract it serves, and storage semantics stay tested only against native fixtures.
- **[Trade-off] `InMemoryQueries` bypasses `Connection`.** It does not cover codegen preparation, Arrow export, or the `Database` lifecycle. → The drift test (D9) keeps one end-to-end path shared, and the bypassed stages keep their own native-backed tests.
- **[Trade-off] The `StorageView` reshape touches every processor test that builds a view.** Today only `TestPlans` and the mapper tests do. → They update in the same change, as the guide requires for internal APIs.
- **[Trade-off] Native batching only, no small node groups.** Tests cannot cheaply produce multi-node-group tables. → Builders accept up to `NODE_GROUP_SIZE` × n rows when a test needs it. Smaller geometry would need a contract change and is out of scope.

## Open Questions

- The exact helper names (`TestCatalog`, `InMemoryTables`, `InMemoryStorage`, `InMemoryQueries`, `InMemoryStatistics`) and builder method spellings can be settled during implementation. They are test-only names and change no requirement.
