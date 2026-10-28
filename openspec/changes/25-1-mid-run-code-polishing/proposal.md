# Proposal

Depends on: 25-analyze-refactoring-opportunities.

## Why

Change 25's report (`openspec/changes/25-analyze-refactoring-opportunities/report.md`)
found several small defects: missing tests, wrong diagnostic or prose text, and a few
lines of dead or inconsistent code. None of them is worth a change of its own, and
leaving them in place lets the duplicates spread before changes 28–30 build the
contract surface on top of them.

## What Changes

Each item below is small and behavior-preserving for every supported query. Where
visible text changes, the change says so.

- **Differential-coverage gaps (report C1).** Extend
  `main.expression.ScalarDifferentialTest` and `Differential`:
  - flat-flat shapes for every comparison over STRING, DATE, BOOL, and INTERNAL_ID;
  - flat-flat `AND`;
  - `IS_NOT_NULL` over INTERNAL_ID, now excluded at `ScalarDifferentialTest.java:152`;
  - the generated leg under `SpeciesPolicy.of(128)`, `of(256)`, and `of(512)`, not
    only `CodegenOptions.defaults()` (`Differential.java:97`).

  Test-only. A shape that fails is a real defect: fix the template in this change if
  the fix is small, otherwise stop and report it.
- **One codec name table (report C2).** `Codecs.name` (`storage/Codecs.java:47`)
  becomes the only rendering of a native compression code:
  - add a named `ALP = 4` constant to `Codecs`, which `name` renders as `ALP`.
    `isSupported` and `supportedCodes` are unchanged, so ALP pages are still
    rejected;
  - delete `StorageMetadata.CompressionMetadata.compressionName()`
    (`StorageMetadata.java:217`). Its callers (`CsrGroup.java:342`,
    `tools/Inspector.java:675,1021`) call `Codecs.name` instead;
  - replace the raw `4` at `StorageMetadataReader.java:306,311` with `Codecs.ALP`.

  Visible text: diagnostics and `FormatInspector` codec lists that render code 4
  change from `COMPRESSION<4>` to `ALP`. Inspector output, which already says `ALP`,
  is unchanged.
- **Node-group geometry prose (report C4).** "131072-page node groups" becomes
  "131072-row node groups" in `StorageContracts.java:507` and in the
  `SystemConfig.java:5` Javadoc. This regenerates one `supportedScope` string in
  `support-matrix.json` and `build-manifest.json`.
- **Index-key widths and the INT32/DATE label (report C6).** In
  `storage/IndexKeyType.java`:
  - `fixedWidthOf` returns 16 for INT128 (code 10) and UINT128 (code 17), not 0 and 8.
    The INTERNAL_ID width (code 14) is checked against the native index key layout
    and documented;
  - an INT32 key is reported as `DATE` only when the catalog's primary-key column is
    `DATE`. Any other INT32 key gets an unsupported `INT32` descriptor and stays
    unavailable until change 60, before index content is read.

  The supported keys (INT64, DATE, STRING) behave exactly as before.
- **Dead comparison code (report H6 F1).** Delete `ColumnPredicate.matchesValue`,
  `matchesNull`, and `matchesString`, and `ColumnPredicateSet.matches` and
  `matchesString`. Nothing calls them, and `matchesString` ignores its operator. The
  zone-map checks stay. Add a property test showing that `SKIP_SCAN` implies the
  oracle predicate is false for every value in the zone's `[min, max]`.
- **Format error type for unknown index codes (report, exhaustiveness side
  findings).** `IndexConstraintType.fromNativeCode` and
  `IndexDefinitionType.fromNativeCode` reject an unknown native code with
  `FormatException` instead of `IllegalArgumentException`, like every other native
  decoder.

- **Result-set reuse wording (report C3).** The `processor/pipeline-runtime`
  requirement "Bounded result-set reuse" says each worker reuses result sets "from a
  bounded pool". The code instead allocates one set per worker and pipeline
  (`Task.java:224–231`) and reuses it for every batch, which meets the requirement's
  allocation-budget scenario. The spec delta rewords the requirement to match: one set
  per worker, created at worker start and reused for every batch. A pool stays allowed
  for pipelines with several result shapes, but only without a per-batch lock. Add a
  test for the new scenario: each worker allocates its result sets once before its
  first batch and closes them once. No production code changes; `ResultSetPool` and
  `DataChunkPool` stay as they are, and change 40 decides whether to wire or delete
  them.

Every changed diagnostic or `support-matrix.json` string is listed in `CHANGELOG.md`, which this change creates (it does not exist yet).

## Non-goals

- The larger refactoring candidates of report 25 (REF-01 to REF-11). The maintainer
  schedules those separately.
- The contract tables of changes 28–29.
- Change 30's exhaustiveness work.
- Wiring or deleting `ResultSetPool`/`DataChunkPool` (report C3; change 40 decides).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/pipeline-runtime`: "Bounded result-set reuse" describes the per-worker
  result set the code uses (report C3).

The C1 tests implement the existing "Differential coverage" requirement of
`codegen/query-specific-simd`. The other items correct code and text toward existing
requirements and native behavior.

## Impact

- Modules: `storage`, `tools`, `main` (tests only), and `processor` (one test).
- Regenerated artifacts: `support-matrix.json` and `build-manifest.json`.
- No public API change. Diagnostic text changes are listed in `CHANGELOG.md`.
