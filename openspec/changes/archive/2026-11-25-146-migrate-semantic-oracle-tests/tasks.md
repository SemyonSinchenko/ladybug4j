# Tasks

## 1. Baseline and native gateway (design D6)

- [x] 1.1 Record the baseline in `.agents-memory/146/`: `check` wall time and the list of tests that fail on a clean HEAD. Run `timeout 900s ./gradlew check --no-daemon`, then rerun every failure alone, using the flaky-test memories. Verify that the baseline file names every failing test with its rerun result.
- [x] 1.2 Add `main/src/test/.../main/testing/NativeFixtures` and move every native-fixture access of the `main` test sources into it:
  - the native catalogs and the binder corpus of `BinderFixtures`;
  - the databases of `PipelineFixture`, `TestDatabases`, `ReadOnlyApiTest`, `CodegenModesTest` and `PipelineExecutionTest`;
  - `OptimizerFixtureDatabase`.

  Keep the fixture-free utilities (`parse`, `MiniJson`, `repositoryRoot`, `rows`, `closeBackend`, `Run`, `Measured`) in neutral helpers, and update every caller. Verify that `grep -rl 'native-v49' main/src/test` lists only `NativeFixtures`, plus the files whose only hit is a string that opens no file (such as `VectorCapacityArchitectureTest`). Reword each of those hits or record it for the list in 6.1. Verify that `timeout 900s ./gradlew :main:test --no-daemon` has the same pass/fail set as the 1.1 baseline.

## 2. Shared schemas built in code (design D3)

- [x] 2.1 Extend `TestCatalog` with declarations that take a complete `LogicalType` (SERIAL, `DECIMAL(p, s)`, INTERVAL, LIST, ARRAY, STRUCT, MAP, UNION) for node and relationship properties. Keep native DDL refusals. Remove `InMemoryTables.withPropertyType` and move its callers to the new declarations. Add unit tests for each new type and for each refusal, and a test that `InMemoryTables.builder` still rejects a SERIAL column with its message. Verify with `timeout 600s ./gradlew :catalog:test :storage:test --no-daemon`.
- [x] 2.2 Add `catalog/testing/TestSchemas` with `benchmark()`, `intWidths()`, `floatTypes()`, `exactTypes()`, `temporalTypes()`, `intervalTypes()` and `typedDecl()`. Check whether `bench-index-db` holds an index entry that the binder reads. If it does, add an index declaration; otherwise record in design D3 that it does not. Verify that the result is recorded in D3.
- [x] 2.3 Extend `InMemoryConformanceTest.catalogsBuiltInCodeMatchTheNativeCatalogs` to compare every `TestSchemas` schema with its native schema-only catalog, including full logical types (spec scenario "Shared test schemas match their native catalogs"). Confirm that it fails when one property ID or one decimal scale in `TestSchemas` is changed, then revert the probe. Verify with `timeout 600s ./gradlew :storage:test --tests '*InMemoryConformanceTest' --no-daemon`.

## 3. Catalog-only `main` tests (design D4, D7, D8)

- [x] 3.1 Move the `binder` tests of D8 from the native catalogs to `TestSchemas`, and `BinderAuditAndDeterminismTest` to `TestSchemas` for binding while it keeps the corpus texts. Do the D9 spot check for the binder group and record it under "Spot checks". Verify that `timeout 600s ./gradlew :main:test --tests '*.main.binder.*' --no-daemon` passes, and that only `BinderOracleCorpusTest` and `BinderAuditAndDeterminismTest` still call `NativeFixtures`.
- [x] 3.2 Move `PlannerFixtures` and the catalog-only planner and optimizer tests of D8 to `TestSchemas.benchmark()`. Do the same for `IntervalHintsTest` (an interval schema in code). Move `OptimizerPipelineTest.passListMatchesTheNativeOrderOfTheManifest` and `BenchmarkOptimizationTest.everyQueryOptimizesWithTheFixtureDatabaseStatistics` into sibling classes that keep the native reads. Golden files must stay byte-identical: the IDs are checked equal by 2.3. Do the D9 spot check for the planner/optimizer group. Verify that `timeout 600s ./gradlew :main:test --tests '*.main.planner.*' --no-daemon` passes and `git diff --stat` shows no golden change.
- [x] 3.3 Move `BoundQueries`, `BenchmarkExpressionCoverageTest`, `ExpressionMapperTest`, `ParameterDifferentialTest` and `ProposalPlaceholderAuditTest` to `TestSchemas`. Do the D9 spot check for the expression-mapping group. Verify with `timeout 600s ./gradlew :main:test --tests '*.main.expression.*' --tests '*ProposalPlaceholderAuditTest' --no-daemon`.

## 4. In-memory data for execution tests (design D5, D8)

- [x] 4.1 Extend `InMemoryQueries` with the interpreted, eager and adaptive code-generation preparation of `Connection.prepare`. Extend its drift test to one query per mode against `Connection` over the same data. Confirm that the drift test fails when the eager path skips the generated stage, then revert the probe. Verify with `timeout 600s ./gradlew :main:test --tests '*InMemoryQueriesTest' --no-daemon`.
- [x] 4.2 Add `main/testing/BenchmarkData`: a seeded in-memory dataset over `TestSchemas.benchmark()` with explicit parameters for row counts, null shares, skew, hub degree and date spread. Add a unit test for determinism (same seed, same rows) and for each parameter. Verify with `timeout 600s ./gradlew :main:test --tests '*BenchmarkDataTest' --no-daemon`.
- [x] 4.3 Migrate the top-level, `expression`, `client`, `graph`, `list` and `nested` INPUT-DB classes and methods of D8. Re-derive hand-written values for the new data, or use the row reference evaluator for generated data. Give `CodegenModesTest` its volume by row count instead of `mid-scale-db`. Do the D9 spot check for the execution group. Verify with each class's focused `:main:test --tests` run under `timeout 600s`.
- [x] 4.4 Migrate the `pipeline`, `planner` and `scan` INPUT-DB classes of D8. Regenerate the data-dependent goldens once and review every hunk against the D5 rule (cardinalities, estimates and rows only). Report any class blocked by a structural difference to the maintainer before going on. Keep the methods that assert pruned pages or zone maps on the native file. Verify with the focused `:main:test --tests` runs under `timeout 600s`, and record in design D8 each golden diff accepted with its cause.
- [x] 4.5 Split the mixed classes of D8 (`ExactNumericFixtureQueriesTest`, `FloatingQueriesTest`, `TimestampKeysFixtureQueriesTest`, `ReadOnlyApiTest`, `ListResultExportTest`, `StructMapUnionExportTest`, `GraphValueCompatibilityTest`, `NativeOracleTest`, `PlannerStatisticsCollectorTest`, `PipelineExecutionTest`, `IntegerWidthQueriesTest`, `IntervalQueriesTest`, `HashJoinPipelineTest`). Each native or storage part goes into a class named for its area or reason, and each input part moves to in-memory data. Verify that every resulting class calls `NativeFixtures` in all of its tests or in none of them (grep plus reading), and that the focused runs pass.

## 5. Semantic-module exceptions (design D1, D2)

- [x] 5.1 Convert `PlannerVocabularyTest`, `BooleanKernelsTest` and `CountInputsTest` to inline hand-checked cases derived from the specification, and remove their exception entries. Do a D9 spot check for each (for example, flip one `AND` truth-table cell in the definition). Verify with `timeout 600s ./gradlew :planner:test :expression:test :function:test --no-daemon`.
- [x] 5.2 Split `ScalarKernelsTest`, `ScalarFunctionsTest` and `DefinitionsTest` per D2. The converted kinds become inline cases, and the kept kinds keep their records. Narrow `StringFixtureCoverageTest` to the record files that are still read. Do a D9 spot check for each split class. Verify with the same module tests.
- [x] 5.3 Review every kept class against the record kinds it reads. Move any class with an ordinary-value kind to split, and update the D2 table. Verify that the D2 table and the exception list name the same classes.

## 6. The check covers categories and `main` (design D1, D6)

- [x] 6.1 Extend `gradle/semantic-fixture-readers.json`:
  - add the `categories` array and a `category`/`categories` field on every semantic exception;
  - add the `mainReaders` array, with an `area` or `storage` field and a `reason` on each entry, for exactly the classes left reading after groups 3 to 5;
  - change the comment so that it names change 146 instead of "Change 117 reviews these readers".

  Extend `checkSemanticFixtureReaders` to scan `main/src/test` with the extra marker `NativeFixtures`, to validate the slugs, areas and storage reasons, and to report each entry. Verify by `timeout 300s ./gradlew checkSemanticFixtureReaders --no-daemon` passing, and by four temporary probes, each reverted:
  - an unlisted `main` reader fails, naming the class;
  - an unknown category fails, naming the entry;
  - a `main` entry with neither an area nor a storage reason fails;
  - a listed class that reads nothing fails.
- [x] 6.2 Confirm the D8 outcome against the list. Every `mainReaders` entry matches a "stay" row of D8, and every "migrate" class is absent. Update D8 for any deviation, with its reason. Verify by reading the diff of the list against D8.

## 7. Integration gates

- [x] 7.1 Run `timeout 120s openspec validate 146-migrate-semantic-oracle-tests --strict`, `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 900s ./gradlew check --no-daemon`. All must pass, apart from the 1.1 baseline failures, each rerun alone. Compare `check` wall time with 1.1 and report the difference.
- [x] 7.2 Confirm that `git diff --stat fixtures/` is empty and that no production source changed (`git diff --stat -- '*/src/main/**'` is empty). Regenerate `build-manifest.json` (`./gradlew generateBuildManifest`) if the check task change affects it, and verify that `checkBuildManifest` passes and `support-matrix.json` is unchanged. Run `git status --porcelain` and confirm that every new file belonging to the change is present for the maintainer to commit.

## Workflow follow-up

- The maintainer commits from the host; `.git` is read-only in the container.
- Archive the change and sync the `project/baseline` delta into the main spec.
- Confirm that the committed tree alone builds and passes `check`.
