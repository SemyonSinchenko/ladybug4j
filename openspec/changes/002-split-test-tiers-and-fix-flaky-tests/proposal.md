# Proposal

Depends on: 001-reset-roadmap-and-compact-specs.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

The full gate is too slow to run per change, and part of it is red or flaky for reasons nobody owns:

- A clean `check` took 16 min 37 s on AWS c7i host A (HEAD of 2026-11-20) and 15 min 20 s on
  2026-12-02, against a 900 s gate; `main:test` alone is about 14 min, single JVM, and declares
  every module's classes as inputs (`main/build.gradle.kts:81-104`), so any change reruns it.
  Laptop sums (JUnit XML, close to HEAD, not exact): `main` 474 s, all `allocationTest` 590 s
  (serial across the build), `pythonTest` 368 s. The seeded differential suites are about 207 s,
  44 % of `main`.
- `checkDatasetManifest` (LSQB LICENSE/NOTICE pin) has failed deterministically at HEAD since about
  change 125 (recorded in changes 125 and 160 progress notes).
- Eight classes measure allocated bytes without the `allocation` tag and run under parallel load:
  `PathAllocationTest`, `WithAllocationTest`, `CountChainAllocationTest`, `AggregateAllocationTest`,
  `OrderByAllocationTest`, `OrderByNestedMemoryTest`, `SemiMaskerTest`, `ResultStreamTest`.
- Suspected real result-release race, filed so far as "load-flaky": `ClientExportTest`
  `concurrentReleasesReturnTheBytesExactlyOnce` and `everyReleaseOrderReturnsTheBytesOnce` (bytes
  not zero after every release future was joined), `ResultDrainTest` (1.3 MB still allocated after
  the drain), a `StructMapUnionExportTest` null-map-key leak report, and `SpillAllocationTest`
  (serial, still failed). All appeared after change 124.8 made regions the default and pass alone.
  Evidence: agent notes from laptop full-check runs on 2026-11-25..12-01, not reproduced on AWS.
- `test_timestamps.py::test_arrays_and_stream_released_in_either_order` asserts more than one batch,
  which depends on scheduling (fails about 2 of 3 local runs, also at HEAD e11badd1).
  `PipelineExecutionTest` compares OUTPUT_ROWS under LIMIT (scalar 6,144 vs generated 8,192), which
  depends on early-stop timing.
- Fixtures: `fixtures/native-v49` is 232.7 MB. 37 `negatives/*` databases (42.3 MB) each differ
  from their base by one byte; 177 `*.raw.txt` captures (11.5 MB) are read by no test; captures
  exist in three renderings; the 4.8 MB `expression-fixture-manifest.json` body is read by no test
  (tests read the tsv). Estimated after cleanup: 60-90 MB.
- Parity-only tests block plans beyond native (018): `BenchmarkNativePlanTest`,
  `NativeEstimateParityTest`, `OptimizerPassOrderTest`, `BenchmarkOptimizationStatisticsTest`,
  `PlannerStatisticsNativeOracleTest`, `LdbcCompatibilityTest` (about 1.05k LOC), and the
  `checkSemanticFixtureReaders` gate (698-line `gradle/semantic-fixture-readers.json`).
- 40 `*QueriesTest` classes (15,154 LOC) each re-declare catalog and `assertRows` helpers (16
  copies). Binder (13k main LOC) has 300 test LOC in its module and optimizer (7.2k) has 26; their
  tests live in `main` only because `TestCatalog` and `InMemoryTables` are `main` test helpers.

## What Changes

- A fast `check` (target at most 5 min on AWS c7i) and a nightly `slowCheck` (full seeded
  differentials, all allocation suites, JIT-stability tests, mid-scale tests, capacity runs, full
  pytest, fixture generator checks, `repeatTest` over the open flaky list), with `make` targets.
- Fix the `checkDatasetManifest` pin; tag the eight untagged allocation tests.
- Investigate the release family above as a possible defect in result-stream epoch close; fix the
  cause or record why it is a test defect. Fix the Python timestamp and LIMIT/OUTPUT_ROWS tests so
  they do not assert scheduling.
- Retire the `spike` module (289 tests, 78 s laptop, 49 s of it allocation).
- Fixtures: negatives become `(base, offset, bytes)` patch records applied into a temp directory;
  drop unread raw captures, keep one capture rendering, shrink the expression manifest to
  provenance and hashes; mid-scale database generated on demand or nightly only.
- Delete parity-only tests as far as the compacted specs allow.
- A data-driven query corpus (query, expected rows, error class) run against in-memory sources at
  one and several workers, replacing hand-written `*QueriesTest` harnesses; one shared assertion
  helper; one oracle-corpus reader instead of three.
- Move binder and planner tests next to their code through `testFixtures` in `catalog` and
  `processor`; move the architecture scanners out of `main:test`.

- Native error text is no longer binding (maintainer decision 2026-12-12; specs bind `BinderException`/
  `LBJ-client-binder`, `ParserException`/`LBJ-client-parser` and evaluation-error kinds plus the facts a
  message names). Relax the tests that compare exact native message text (about 230 lines) to those facts;
  drop or redefine the binder-corpus kind `error-message` and its fixtures, and the `error-text`
  category of `gradle/semantic-fixture-readers.json` (21 entries, checked by `build.gradle.kts`).
  Parser syntax-error positions no longer need to equal the native parser's (maintainer decision
  2026-12-13): relax the syntax-error corpus test to "the position lies on the offending token".

## Non-goals

- Weakening any test to make it pass, or quarantining the release family without a cause.
- Changing storage-format fixtures beyond their packaging; the format corpus stays the native
  provider's suite.

## Capabilities

### Modified Capabilities
- `project/test-policy`: tiers, tagging, the hermetic fast gate, corpus runner.
- `project/build`: composition of `check` and `slowCheck`.
- `testing/storage-fixtures`: patch-record negatives, one rendering, manifests.
- `testing/native-oracle-corpus`: the data-driven query corpus.
- `common/memory` or `main/arrow-export`: only if the release investigation finds a defect.

## Impact

`build-logic`, root `build.gradle.kts`, `Makefile`, `main` (tests), `binder`, `planner`,
`optimizer`, `catalog` and `processor` test source sets, `spike` (removed), `fixtures/native-v49`,
`tools/*.py`, `python/tests`.
