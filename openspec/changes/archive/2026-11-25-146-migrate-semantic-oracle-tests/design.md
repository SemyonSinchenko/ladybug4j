# Design

## Context

See proposal.md (Why) and `specs/project/baseline/spec.md` for the requirements.

The current state, read from the tree at the start of this change (2026-11-25):

- **Semantic modules.** `checkSemanticFixtureReaders` (root `build.gradle.kts`) enforces the
  exception list `gradle/semantic-fixture-readers.json` over the test and test-fixture sources of
  binder, planner, optimizer, expression, function, codegen and processor. It finds readers by
  text markers (`native-v49`, `ExpressionCases`, `FixtureVectors`, `BinderOracleRecords`). The
  list has 37 entries; each has a free-text reason and no category. The binder, planner and
  optimizer modules contain no fixture reader. Their tests build `CatalogEntry` objects by hand.
- **`main`.** The check does not cover `main`. 118 `main` test classes reach a native fixture.
  Some resolve the path themselves, but most go through shared helpers:
  - `binder/BinderFixtures`: the native catalogs `benchmarkSnapshot`, `snapshotFor`, the typed
    snapshots, and the binder oracle corpus;
  - `planner/PlannerFixtures`: binds against `benchmarkSnapshot`;
  - `planner/OptimizerFixtureDatabase`;
  - `pipeline/PipelineFixture`: its `benchmark`, `open` and `fixture` methods;
  - `expression/BoundQueries`;
  - `TestDatabases` and `ReadOnlyApiTest`: `benchmarkDatabase`, `bulkDatabase`,
    `exactNumericDatabase`;
  - `CodegenModesTest`: `database`, `midScale`;
  - `PipelineExecutionTest`: `nodeScanDatabase`, `csrDatabase`.

  The same helpers also hold fixture-free utilities: `parse`, `MiniJson`, `repositoryRoot`,
  `rows`, `closeBackend`, `Run`, `Measured`.
- **What the 118 classes take from the fixtures:**
  - about 55 use only a decoded native catalog (CATALOG-ONLY);
  - about 35 open a native database only for input rows, and assert hand-checked values or
    Java-vs-Java agreement: tiers, workers, scalar against generated (INPUT-DB);
  - the rest assert native-captured facts or need the real file for a storage reason, and
    some classes are mixed.

  The per-class verdicts are in D8.
- **In-memory sources (change 101).** `TestCatalog` lives in the `catalog` test fixtures.
  `InMemoryTables` and `InMemoryStorage` live in the `storage` and `processor` test fixtures,
  and `main/planner/InMemoryQueries` runs one read through parse, bind, plan, optimize, map and
  interpreted execution. Two gaps follow:
  - `TestCatalog` accepts only the scan scalar types. It has no SERIAL, DECIMAL, INTERVAL or
    nested types. Tests patch the missing types in afterwards with
    `InMemoryTables.withPropertyType`, which handles node properties only.
  - `InMemoryQueries` skips code-generation preparation and Arrow export, and there is no
    `Database` over in-memory tables.

  `InMemoryConformanceTest.catalogsBuiltInCodeMatchTheNativeCatalogs` checks built catalogs
  against the node-scan and CSR fixture catalogs only.
- **Constant folding.** Every `Binder.bind` call passes a `ConstantEvaluator`.
  `processor/testing/TestConstants.evaluator()` wraps the production
  `processor.ConstantExpressionEvaluator`. Binding tests therefore need `processor` (and through
  it `storage`, `transaction` and `expression`) on their classpath.
- **Changes 135.15 and 135.17:**
  - pass order, estimates, join-order transitions, the plan shape of recursive extend, and hash
    values outside native index probes are now native *defaults*, not contracts;
  - the golden tests that pin them (`NativeEstimateParityTest`, `BenchmarkNativePlanTest`, the
    pass-order test) stay as default-behaviour guards;
  - native defects that Ladybug4j does not copy are recorded with the corpus intent
    `beyond-native`.

## Goals / Non-Goals

**Goals:**
- Every native-captured semantic assertion sits in one open-question category, and every other
  semantic expectation is a hand-checked value or a comparison with the row reference
  evaluator.
- `main` tests read native fixtures only for a permanent-suite area or a storage reason. The
  check enforces this the same way it does for the semantic modules.
- No migrated test loses failure power.

**Non-Goals:**
- Changing, regenerating or deleting any committed fixture or manifest. Records that no test
  reads any more stay in the fixture; the generators are unchanged.
- Production code changes. Only test sources, test fixtures, the check task and its list change.
- New coverage, and fixing tests that are flaky for unrelated reasons.
- A `Database` or `Connection` over in-memory sources (see D5).

## Decisions

### D1. Open-question categories are a closed list in the exception file

`gradle/semantic-fixture-readers.json` gains a top-level `categories` array with one stable
slug per category of the spec requirement "Open-question categories of the semantic oracle
area":

| Slug | Covers |
|---|---|
| `error-text` | error and diagnostic text, error spans |
| `ordering` | null, NaN, signed-zero and internal-ID ordering |
| `bounds` | overflow, range limits, casts at type bounds |
| `text` | accepted input text and printed value text |
| `floating-bits` | bit-exact floating results (pow ulps, x87 `AVG`) |
| `native-index-hash` | hash values that native-format index probes depend on |
| `native-default` | estimates, plans, pass order that a later change may depart from |
| `beyond-native` | native outcomes recorded beside a divergence |

Every exception gets a `category` field; a class whose remaining records span several
categories lists them all (`categories: [...]`). The check fails on a missing or unknown slug.
Alternative: a free-text reason only, as today. Rejected: the reason cannot be checked, and the
review would not bind the next reader.

### D2. Verdicts for the semantic-module exceptions

A verdict is decided by the record kinds a class reads, not by the class as a whole.
- **convert:** the expectation follows from the specification without a native question, so
  the records become inline hand-checked cases.
- **keep:** every record read sits in a category.
- **split:** the class converts the plain kinds and keeps the rest.

Large generated matrices over the edge rows of `expression-cases.tsv` (`compare`, `arith`,
`negate`, `int-*`, `exact-*`, `float-*`, `temporal-*`, `interval-*`) are kept. Their input rows
are type bounds, NaN, signed zeros, extreme dates and multi-byte UTF-8 strings. They are not
hand-checkable at their size, and their open question is exactly native's edge behaviour.

| Class | Verdict | Converted | Kept (category) |
|---|---|---|---|
| `planner.PlannerVocabularyTest` | convert | operator vocabulary as an inline list with its pinned-source citation | — |
| `expression.BooleanKernelsTest` | convert | `and`, `or`, `not` three-valued tables | — |
| `expression.ScalarKernelsTest` | split | `is-null`, `is-not-null` | `contains`, `to-date`, `to-date-error` (`text`, `error-text`, `beyond-native`) |
| `expression.ComparisonKernelsTest` | keep | — | `compare`, `compare-id` (`ordering`, `bounds`) |
| `expression.ArithmeticKernelsTest`, `IntegerKernelsTest`, `ExactKernelsTest`, `TimestampKernelsTest` | keep | — | `bounds`, `error-text`, `beyond-native` |
| `expression.FixtureVectors` | keep while a kept class uses it | — | reader helper |
| `function.aggregate.CountInputsTest` | convert | `count` | — |
| `function.ScalarFunctionsTest` | split | `fold-and-truth-table`, string `equals` rows | `fold-contains-empty` (`beyond-native`), `contains` edge rows (`text`) |
| `function.kernel.DefinitionsTest` | split | `and`, `or`, `not`, `is-null` | comparison, `contains`, `to-date` (`ordering`, `text`, `error-text`) |
| `function.string.StringKernelsTest` | keep | — | prefix and row hashes (`native-index-hash`) |
| `function.hash.VectorHashFunctionsTest` | keep | — | string hashes (`native-index-hash`); execution key hashes (`native-default`: change 135.15 P8 lets execution tables use their own hash) |
| `function.string.StringFixtureCoverageTest` | keep, narrowed | coverage only of the string-kernel record files still read | — |
| `function.DateParserTest`, `DateParserSegmentTest`, `TimestampTextTest`, `IntervalTextTest` | keep | — | `text`, `error-text` |
| `function.FunctionMatcherTest` | keep | — | `error-text` |
| `function.AggregateEdgeValuesTest`, `ExactAggregatesTest` | keep | — | `bounds`, `floating-bits`, `error-text` |
| `function.kernel.IntegerDefinitionsTest`, `ExactDefinitionsTest`, `FloatingDefinitionsTest`, `TimestampDefinitionsTest`, `IntervalDefinitionsTest` | keep | — | `bounds`, `floating-bits`, `error-text`, `beyond-native` |
| `function.TimestampScalarsTest` | keep | — | `bounds` |
| `processor.testing.ExactReferenceTest`, `TemporalReferenceTest`, `IntervalReferenceTest` | keep | — | `bounds`, `error-text`, `beyond-native` |
| `processor.ExactOrderKeysTest`, `FloatingOrderKeysTest`, `TimestampOrderKeysTest` | keep | — | `ordering` |
| `function.testing.ExpressionCases`, `function.BinderOracleRecords` | keep | — | reader helpers |

The table is the starting map. During apply, a kept class whose record kinds turn out to hold
only ordinary values moves to split, and the design is updated. A converted kind gets its
expected values written by hand from the specification, not copied from the fixture output and
then reformatted. The fixture value may serve as a cross-check while the test is written.

### D3. Shared schemas built in code, with full logical types

`TestCatalog` gains a declaration overload that takes a complete `LogicalType`: SERIAL,
`DECIMAL(p, s)`, INTERVAL, LIST, ARRAY, STRUCT, MAP and UNION, for node and relationship
properties. It keeps refusing what native DDL refuses. Which types an in-memory *column* can
hold stays the job of the `InMemoryTables` build validation, which still rejects, for example,
a SERIAL column with its deterministic message. A catalog-only test can therefore declare a
SERIAL key, and a test that builds tables cannot. A SERIAL property gets native's default
`NEXTVAL('<table>_<property>_serial')`. The sequence entry native also writes is not modelled,
because no binder, planner, processor or storage code reads the sequences set. SERIAL is refused
on relationship properties. Callers of `InMemoryTables.withPropertyType` declare the complete
type directly. The method stays only for the 11 catalog-only declarations of types `TestCatalog`
refuses (`UUID`, a `UNION` with a `NODE` member, and nested `UUID`). Binder tests declare these
to reach their unsupported-type diagnostics, and its Javadoc says so (found during apply).

New class `catalog/testing/TestSchemas` (catalog test fixtures) builds the shared schemas in
DDL order:
- `benchmark()`: the 8 node and 23 relationship tables of `bench-schema-only-db`;
- `intWidths()`, `floatTypes()`, `exactTypes()`, `temporalTypes()`, `intervalTypes()`,
  `typedDecl()`.

The `TIMESTAMP_S` alias of `temporal-types` is declared as TIMESTAMP_SEC, which is what native
stores. `bench-index-db` does hold an index entry, but its only use is in `BinderScenarioTest`,
where it serves as a catalog with another version for the stale-binding check. The binder reads
no index entry there. That use moves to any second `TestCatalog`, and `TestCatalog` gains no
index declaration (found during apply).

Native stores its table set in hash-map iteration order, not in DDL order, and the planner
breaks some ties by entry order. Apply found this: optimizer tests chose other SIP placements
over a declaration-ordered benchmark catalog. `TestCatalog.entryOrder(...)` therefore states the
stored order. `TestSchemas.benchmark()` and the existing conformance schemas state their native
order, and the conformance test compares entry order and full default expressions. The
`toString()` comparison of default expressions used before had hidden the SERIAL default.

`InMemoryConformanceTest.catalogsBuiltInCodeMatchTheNativeCatalogs` (storage, catalog area)
compares each `TestSchemas` schema with its native schema-only catalog. It compares every field
of the requirement, including full logical types. This is the one place where the native
catalog stays the oracle for these schemas, so table, property and column IDs, which bound
expressions and unique names carry, cannot drift.

Alternatives:
- Keep decoding the native catalogs in `main`. Rejected: that is the convenience dependency the
  proposal removes.
- Hand-built `CatalogEntry` objects, as the planner module does. Rejected: IDs would be
  hand-assigned and unchecked.

### D4. Binder oracle corpus stays native

`BinderOracleCorpusTest` keeps reading `binder/expected.json` and the native catalogs of each
entry (`snapshotFor`). The capture and the catalog it was bound against come from the same
native database. Pairing captures with a code-built catalog would add a second link to trust.
Its assertions are column names, type IDs, folded values, error text and spans. The corpus
intent column already marks `beyond-native` entries. It is on the `main` list under the
semantic oracle area. `BinderAuditAndDeterminismTest` uses only the corpus query texts. It
binds them against `TestSchemas` (the audit asserts no native value), and so it still reads
`expected.json` for the texts. It stays on the list under the semantic oracle area with the
reason "corpus query texts", because the texts are part of the oracle.

### D5. Input data from in-memory sources; the test chain gains the generated tiers

INPUT-DB classes build their data with `InMemoryTables` and run through `InMemoryQueries`.
`InMemoryQueries` gains the code-generation preparation of `Connection.prepare`: the
interpreted, eager and adaptive modes, with the codegen backend from the `codegen` test
fixtures. Tier-comparison tests (`CodegenModesTest`, `NotCodegenModesTest`,
`ListCodegenModesTest`, `StructMapUnionCodegenModesTest`, `PathCodegenModesTest`,
`RecursiveCodegenModeTest`) can then run over in-memory data. The existing drift test, which
keeps `InMemoryQueries` equal to `Connection` on one query, grows to one query per mode.

A `Database` over in-memory tables was rejected: it is a production seam (`main` would branch
on its storage source), and the proposal is test-only. Tests whose subject is the database or
client API itself keep a real file under the storage reason (D8).

Expected values:
- Java-vs-Java comparisons (tiers, 1 vs 4 workers, scalar vs generated) carry over unchanged.
- Hand-written values that were derived from native data are re-derived for the in-memory data
  and written inline.
- Where a test asserts over many generated rows, the expectation is the row reference
  evaluator (`processor.testing.RowReferenceEvaluator`), which is the semantic oracle from
  change 105 on.

New class `main/testing/BenchmarkData` (main test sources) generates a seeded in-memory dataset
over `TestSchemas.benchmark()`, with the skew and nulls the tests rely on. It is not a port of
`tools/generate-optimizer-fixtures.py`: Python's Mersenne Twister draw order is not reproduced.
Tests that relied on a property of the native data state it as a builder parameter, for example
the `creationDate` spread of `ScanPredicateOrderTest` or the degree of a hub. Volume tests (the
adaptive switch of `CodegenModesTest`, which used `mid-scale-db`) set a row count instead of
opening a larger file.

Goldens whose content depends on data (`HashJoinPipelineTest`, `BenchmarkFragmentEquivalenceTest`
explain goldens, `PhysicalMappingTest` statistics) are regenerated once and reviewed line by
line. Every difference must be explained by the data change: cardinalities, estimates, and
rows. A structural difference (another operator, another join order caused by anything other
than statistics) blocks the migration of that class, which is then reported.

### D6. One native gateway per test tree; markers cover `main`

Every native-fixture access in `main` test sources moves into one class,
`main/testing/NativeFixtures`. It takes over the native catalogs, the binder corpus, the native
databases of `PipelineFixture`/`TestDatabases`/`ReadOnlyApiTest`/`CodegenModesTest`/
`PipelineExecutionTest`, and the optimizer fixture database. The fixture-free utilities stay
where they are, or move to a neutral helper: `parse`, `MiniJson`, `repositoryRoot`, `rows`,
`closeBackend`, `Run`, `Measured`. `BinderFixtures` and `OptimizerFixtureDatabase` disappear
once they are empty. The check's `projects` list gains `main` with the marker `NativeFixtures`
in addition to `native-v49`. A class that calls the gateway is a reader, and a class that uses
only the neutral helpers is not.

The `main` entries live in the same JSON file, in a second array `mainReaders`. Each entry has
either `area` (one of the permanent-suite areas of the spec) and `reason`, or `storage` (one
of `pages`, `api-over-file`, `native-index`, `measured-native-decode`) and `reason`. The check
validates both enums and reports each entry.

Alternative: a separate file and task for `main`. Rejected: two checks of one rule would drift.

### D7. No test moves out of `main`

The proposal moves binder and optimizer tests into their own modules "where the dependency
direction allows". It allows none. Every bind needs a `ConstantEvaluator`, and the only one is
the production `processor` evaluator, so a binder or planner test would put `processor`,
`storage`, `transaction` and `expression` on the test classpath of a lower module. Writing a
second constant evaluator for tests would duplicate an operation's definition, against the
single-definition invariant. The interpreter-based planner tests also need
`LogicalPlanInterpreter` and `RowReferenceEvaluator`. The catalog-only tests therefore stay in
`main`, bind against `TestSchemas`, and stop reading native fixtures, which was the purpose of
the move. A module move becomes possible only once a change moves constant folding below
`processor`, which is not on the order table.

### D8. Verdicts for the `main` readers

Grouped by outcome. A mixed class splits by test method. Where a split leaves one class with
both kinds, the native part moves to a sibling class named for its area, so the list names a
class whose every test reads fixtures for that reason.

**Migrate to `TestSchemas`, catalog only (stop reading):**
- `binder`: `BenchmarkBindingGoldenTest`, `BinderExamplesTest`, `BinderScenarioTest` (see D3 on
  `bench-index-db`), `BooleanArithmeticCaseBindingTest`, `NestedBindingTest`,
  `OptionalMatchBindingTest`, `SubqueryBindingTest`, `WithBindingTest`, `ListBindingTest`,
  `RecursiveBindingTest`, `IntegerWidthBindingTest`, `FloatingBindingTest`,
  `IntervalBindingTest`;
- `planner` (all `PlannerFixtures` users): `CastPredicatePushDownTest`,
  `JoinOrderEnumerationTest`, `OptimizablePlanTest`, `OptionalMatchPlanningTest`,
  `PlannerDeterminismTest`, `RecursiveExplainGoldenTest`, `RecursiveExtendPlanTest`,
  `StatisticsSnapshotTest`, `SubqueryPlanningTest`, `TimestampHintsTest`,
  `UnsupportedPlansTest`, `CardinalityEstimatorTest`, `BenchmarkPlanGoldenTest`,
  `PlanAssemblyTest`, `JoinOrderTest`, `OptimizerPlanShapesTest`,
  `OptionalMatchOptimizerTest`, `RecursiveExtendOptimizerTest`, `RewritePassesTest`,
  `RewriteShapesTest`, `SubqueryOptimizerTest`, `WithOptimizerTest`, `WorkCountersTest`,
  `InterpreterOrderTest`, `PlanEquivalenceTest`, `ReferencePlanTest`,
  `PhysicalAlternativesTest`, `PlannerExamplesTest`, `RecursiveExtendInterpreterTest`,
  `IntervalHintsTest` (catalog of `interval-db` → `TestSchemas.intervalTypes()` or an inline
  schema);
- `expression`: `BenchmarkExpressionCoverageTest`, `ExpressionMapperTest`,
  `ParameterDifferentialTest`;
- `architecture.ProposalPlaceholderAuditTest`;
- `OptimizerPipelineTest` and `BenchmarkOptimizationTest`, except the methods listed below.

**Migrate to in-memory data (stop reading):**
- top level: `BinderDivergenceQueriesTest`, `QueryParametersTest`, `CodegenModesTest`,
  `SingleWorkerPipelinesTest`, `WorkersFromSourceWorkTest`, `OperatorTimingTest`,
  `TimestampEndToEndTest`, `EmptyNeedleQueriesTest`, `IntegerWidthQueriesTest` (except its
  serial-key index test);
- `expression`: `NotCodegenModesTest`, `TemporalColumnsTest`, `TemporalFunctionsQueryTest`,
  `IntervalQueriesTest` (value tests);
- `client`: `ClientParametersTest`, `PathCodegenModesTest`;
- `graph.AbsentPropertyScanTest` (query tests);
- `list`: `ListQueriesTest`, `QuantifierQueriesTest` (they open a database only to have one);
  `ListCodegenModesTest`;
- `nested`: `StructMapUnionCodegenModesTest`, `StructMapUnionQueriesTest`;
- `pipeline`: `HashJoinPipelineTest` (goldens, workers), `PhysicalMappingTest`,
  `RecursiveCodegenModeTest`;
- `planner`: `BenchmarkFragmentEquivalenceTest`, `FilterAcrossFlattenTest`,
  `IdFunctionQueriesTest`, `InMemoryQueriesTest` (its drift test keeps one native-vs-in-memory
  query under `api-over-file`);
- `scan`: `ScanPredicatesTest` and `ScanPredicateOrderTest`, unless a method asserts pruned
  pages or zone maps (`pages`);
- the INPUT-DB methods of the mixed classes `ExactNumericFixtureQueriesTest`,
  `FloatingQueriesTest`, `TimestampKeysFixtureQueriesTest`, `ReadOnlyApiTest`,
  `ListResultExportTest`, `StructMapUnionExportTest`, `GraphValueCompatibilityTest` and
  `NativeOracleTest`.

**Stay on the `main` list:**

| Class or methods | Entry |
|---|---|
| `binder.BinderOracleCorpusTest`, `BinderAuditAndDeterminismTest` | area semantic oracle (D4) |
| `NativeEstimateParityTest`, `BenchmarkNativePlanTest`, `OptimizerPipelineTest.passListMatchesTheNativeOrderOfTheManifest` (moved to a sibling class), `BenchmarkOptimizationTest.everyQueryOptimizesWithTheFixtureDatabaseStatistics` | area semantic oracle, `native-default` |
| `PlannerStatisticsCollectorTest.statisticsReproduceTheNativeOracle` | area node columns (statistics read from native columns and CSR degrees) |
| `client.NativeValueTextTimestampTest`, `NativeValueTextIntervalTest` | area semantic oracle, `text` |
| `pipeline.NativeOracleTest` (oracle methods), `client.GraphValueCompatibilityTest` (oracle methods), the native-row methods of `ExactNumericFixtureQueriesTest`, `TimestampKeysFixtureQueriesTest` (order and `window-*` counts) | area end-to-end query set; queries listed in their fixture manifests |
| `FloatingQueriesTest.alpScansOfNodeAndRelationshipPropertiesEqualNative` | area codecs |
| `pipeline.PipelineExecutionTest.highDegreeListsAreEmittedOnceInAdjacencyOrder` | area CSR |
| `ListResultExportTest`, `StructMapUnionExportTest` native-column methods | area node columns |
| `SecondaryIndexScanTest`, `IntegerWidthQueriesTest.aSerialPrimaryKeyLookupReadsTheNativeIndex` | storage `native-index` |
| `DatabasePageCacheTest`, `pipeline.MaskConsumerTest`, the zone-map skip of `TimestampKeysFixtureQueriesTest`, `HashJoinPipelineTest.maskedScansReadNoPage…`, the remaining `PlannerStatisticsCollectorTest` and `PipelineExecutionTest` methods | storage `pages` |
| `DatabaseMemoryTest`, `CheckpointDetectionTest`, `InterruptSafeDatabaseTest`, `ConnectionCloseTest`, `ExclusiveReadsTest`, `LauncherTest`, `JfrEventsTest`, `RetainedChunksTest`, `StringBatchAfterEvictionTest`, the remaining `ReadOnlyApiTest` methods, and the client lifetime tests (`ArrowBridgeStressTest`, `ArrowJniLoadFailureTest`, `ArrowNestedBridgeTest`, `ClientExportTest`, `ClientResultArenaClosesTest`, `ClientResultsGovernorModeTest`, `ClientSessionOpenOptionsTest`, `ClientSessionTest`, `QueryResultExportTest`), `IntervalQueriesTest` bulk export and cancel | storage `api-over-file` |
| `HotLoopJitTest`, `PerExecutionSetupTest`, `PointLookupArenaClosesTest`, `ExecutionAllocationBudgetTest`, `ExecutionOwnerBudgetTest` | storage `measured-native-decode` |

The table is the starting map for apply. When a class turns out otherwise, apply updates it and
records the reason here.

**Outcome of apply.** `gradle/semantic-fixture-readers.json` (`mainReaders`) is the binding list;
it holds 67 entries. Departures from the starting map:

- **Reclassified to stay (`api-over-file`).** Their subject is the database or client API:
  - `CodegenModesTest`: `Database` code-generation hooks, status and report, the compile cache,
    interrupt and memory status. This overrides task 4.3's "volume by row count".
  - `QueryParametersTest` and `ClientParametersTest`: the parameter APIs.
  - `SingleWorkerPipelinesTest`: a `DatabaseOptions` seam.
  - `OperatorTimingTest`: profile requests.
  - `IntervalQueriesTest`: values through Arrow export with the counted conversion.
    `IntervalInMemoryQueriesTest` covers the values in memory.
  - `CodegenExplainTest` and `CodegenParametersTest`: the code-generation report and parameters
    through `Database`.
- **Reclassified to stay (area node columns).** `TimestampEndToEndTest`, `FloatingQueriesTest`,
  `ExactNumericFixtureQueriesTest` and the rest of `IntegerWidthQueriesTest` compare with native
  stored values (`expected-values.json`, `api-captures.json`). They also assert that query memory
  returns to its baseline, and migrating them would drop that assertion.
- **New sibling classes from splits.** `ListCopiesQueryEventTest`, `TemporalSessionZoneTest`,
  `AbsentPropertyQueriesTest`, `TimestampGroupKeysTest`, `NativeValueTextFixedTest`,
  `ExtendPredicateOrderTest`, `HashJoinMaskedPagesTest`, `PhysicalMappingSideEffectsTest`,
  `BenchmarkShapesTest`, `PlannerStatisticsNativeOracleTest`, `CsrAdjacencyOrderTest` and
  `SerialKeyIndexLookupTest`.
- **Readers in the `main` test tree outside the `main` package.** `processor.InMemoryStorageExecutionTest`
  checks the change 101 operator conformance and is filed under area CSR.
  `processor.QueryPrimaryKeyLookupExecutionTest` checks lease and pin release over native deleted
  rows (storage `pages`).
- **Open: two test-infrastructure gaps.** Both are listed with their reason starting `BLOCKED`,
  because no area or storage reason fits.
  - `PathCodegenModesTest` needs the two-pair `LIKES` relationship group of `graph-values-db`.
    `TestCatalog` and `InMemoryTables` hold single-pair groups only.
  - `ExtendPredicateOrderTest` needs relationship-property value ranges, which
    `InMemoryStatistics` does not derive.

  Closing either gap is new in-memory source capability and needs the maintainer's decision.

Accepted golden regenerations (D5 review):
- `golden/pipeline/benchmark-fragments.txt`, `benchmark-fragment-explain.txt`,
  `benchmark-codegen-status.txt` and `benchmark-operator-variants.txt`: q09 takes another
  hash-join order. Apply confirmed that the order follows from statistics: q09 bound against the
  in-memory catalog with the native collector's statistics gives exactly the native plan.
- The primary-key scans now print `mode=REBUILT` instead of `mode=NATIVE`. This is the honest
  index-mode disclosure of in-memory tables, not another operator.
- `hash-join-explain.txt` is unchanged.

### D9. Failure power is spot-checked, not assumed

For each migrated group (binder, planner/optimizer, expression mapping, execution over in-memory
data, each split semantic-module class), apply picks one known fix from the history of the code
under test. It reverts the fix locally, confirms that the migrated test fails, and restores the
fix. Without a usable fix, apply mutates one line instead (for example, it flips a three-valued
`AND` result, or swaps a join side). The group, the fix or mutation, and the failing test are
recorded in this design under "Spot checks" during apply. No spot-check edit is ever left in
the tree.

## Risks / Trade-offs

- [Execution tests stop covering native scans under codegen tiers] → The node-scan, CSR and
  index compatibility tests cover native decode. The change 101 conformance tests keep the two
  sources equal, and the end-to-end query set runs every tier over native files.
- [A code-built catalog drifts from native in a field no test compares] → D3 compares every
  field the binder, planner and storage read, with full logical types.
- [Data-dependent goldens change] → D5 review rule: only cardinality, estimate and row
  differences are accepted; a structural difference blocks that class.
- [Scale: about 100 classes touched] → Grouped by helper (D6 first, then catalogs, then data),
  so each group builds and passes on its own. The check is switched on for `main` only after
  the last group, with the list as it then stands.
- [Re-derived hand values copy an implementation bug] → Values over generated data come from
  the row reference evaluator, not from the engine under test. Inline values are derived from
  the specification.
- [`check` time] → In-memory data replaces page-cache reads. The added `InMemoryQueries` codegen
  path compiles the same stages as before. Compare `check` wall time with the baseline run of
  task 1.1 and report the difference.

## Migration Plan

Test-only. Each task group lands on its own, so a group can be reverted without the others.
The check covers `main` only in the last group, so earlier groups never fail it.

## Spot checks

Filled during apply (D9). No usable single fix was found in history; the commits bundle whole
changes, so each check uses a one-line mutation of production code, reverted afterwards.

| Group | Mutation | Migrated tests that failed |
|---|---|---|
| binder (3.1) | `GraphPatternBinder`: `PropertyInfo` primary-key flag inverted | `BenchmarkBindingGoldenTest` (24 cases) |
| planner/optimizer (3.2) | `TopKOptimizer.apply` returns its input | `RewritePassesTest`, `StatisticsSnapshotTest`, `WorkSavingsReportTest` |
| expression mapping (3.3) | `ExpressionMapper.integerConstant`: INT64 constant + 1 | `BenchmarkExpressionCoverageTest` (10), `ParameterDifferentialTest` (5) |
| execution over in-memory data (4.3) | `processor/Filter.next`: the change 118.1 edited-selection fix disabled (`if (edited && false)`) | `FilterAcrossFlattenTest` (2 of 3, 17 rows instead of 34) |
| `BooleanKernelsTest`, `DefinitionsTest` (5.1, 5.2) | `BooleanDefinitions.and`: `&` to `\|` | `BooleanKernelsTest` (2), `DefinitionsTest` (1) |
| `ScalarKernelsTest` (5.2) | `NullDefinitions.isNull` returns its validity | `ScalarKernelsTest` |
| `CountInputsTest` (5.1) | `CountInputs.countValid` counts one extra valid row | `CountInputsTest` (4) |
