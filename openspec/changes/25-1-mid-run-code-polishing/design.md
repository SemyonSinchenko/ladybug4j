# Design

## Context

See `proposal.md` for the item list and its sources in the change-25 report. This design
records only the facts and choices that the proposal leaves open.

Facts checked against the working tree when this design was written:

- `SpeciesPolicy.of(int)` and the two-argument `CodegenBackend(CodegenOptions, SpeciesPolicy)`
  constructor are package-private in `codegen`. `CodegenOptions` has no species field.
  `Differential` (package `main.expression`, test source set) therefore cannot choose a species
  today. `CodegenBackend(CodegenOptions)` always uses `SpeciesPolicy.current()`.
- The repository already uses `java-test-fixtures` (`common`, `function`, `processor`), and
  `main` already consumes `testFixtures(project(":processor"))`.
- `StorageMetadata.CompressionMetadata.compressionName()` duplicates `Codecs.name` and differs
  from it only for code 4. Its callers are `CsrGroup.java:342` and `Inspector.java:675,1021`.
- `IndexKeyType.of(int)` is called from `IndexMetadataReader` (where the key column's
  `LogicalTypeFrame` is already resolved, lines 124–162), `IndexSlot.loadNative`, and
  `IndexRebuilder` (where `table.columnType(columnId)` is available).
- Native `PhysicalTypeID` (`ladybug/src/include/common/types/types.h`): `INT128 = 10`,
  `INTERVAL = 13`, `INTERNAL_ID = 14`, `UINT128 = 17`. `internalID_t` is `{offset_t offset;
  table_id_t tableID;}`, 16 bytes. The hash index is instantiated only for `string_t` and
  `HashablePrimitive` types (integers other than bool, floating point, `int128_t`, `uint128_t`).
  Every other physical type hits `UNREACHABLE_CODE` (`hash_index.cpp`, `PrimaryKeyIndex`
  constructor). The `ladybug/` checkout is at `v0.21.2-103`, not at the pinned tag. These facts
  must be re-read at tag `v0.21.1` before the code depends on them (task 4.1).
- `ColumnPredicate.matchesValue`, `matchesNull`, and `matchesString` are called only from
  `ColumnPredicateSet.matches` and `matchesString`, which have no callers in production or test
  code.
- `support-matrix.json` is written by the `main` Gradle task that `main/build.gradle.kts:38`
  defines. `build-manifest.json` is written by `./gradlew generateBuildManifest`.

## Goals / Non-Goals

**Goals:**
- Run the C1 differential legs under 128-, 256-, and 512-bit species without widening the
  public surface of `codegen`.
- Keep one rendering of compression codes (`Codecs.name`), so that codes later added by
  changes 29 and 61 appear in exactly one place.
- Decide whether an INT32 key is reported as `DATE` from the catalog's logical type, not from
  the physical code alone.

**Non-Goals:**
- Supporting new index key types, the ALP codec, or `INTERVAL` keys.
- Changing `SpeciesPolicy.current()` selection or the codegen cache key.
- Touching `ResultSetPool`, `DataChunkPool`, or `Task` production code.

## Decisions

### D1. Species selection through a codegen test fixture
Add `java-test-fixtures` to `codegen`. Add one small public test-fixture class in package
`io.github.semyonsinchenko.ladybug4j.codegen` (for example
`CodegenBackends.withSpecies(CodegenOptions options, int vectorBits)`) that calls the
package-private `CodegenBackend(options, SpeciesPolicy.of(vectorBits))`. `main` adds
`testImplementation(testFixtures(project(":codegen")))`. `Differential` keeps one backend per
species bit size (each cache shared by all seeds) and runs the generated leg once per backend.
A failure message names the species.

*Alternatives:* making `SpeciesPolicy.of` and the constructor public widens the production
API only for tests, and the proposal declares C1 test-only. Adding a species field to
`CodegenOptions` changes a configuration record and the cache-key inputs. Both are rejected.

Species larger than the hardware's preferred size still run correctly: the Vector API emulates
them. The differential legs are correctness checks, not measurements.

### D2. Differential failure handling
A new flat-flat or `IS_NOT_NULL INTERNAL_ID` shape that disagrees between the scalar and
generated legs is a defect, not a test to skip. If the template fix stays inside one template
method and its unit test, fix it in this change and add a regression shape. Otherwise stop the
change and report the seed, shape, and species to the maintainer. Never exclude the shape.

### D3. `Codecs` owns the code table, not the support set
Add `public static final int ALP = 4` and a `case ALP -> "ALP"` arm to `Codecs.name`.
`isSupported`, `requireKnown`, `open`, and `supportedCodes` do not change, so ALP is still
rejected before a page is read. `StorageMetadataReader` uses `Codecs.ALP` for the ALP-extras
branch and the child count. Its "unknown compression type" bound (`compressionCode > 4`)
becomes `compressionCode > Codecs.ALP`. `CompressionMetadata.compressionName()` is deleted, and
its three callers call `Codecs.name(compression.compressionCode())`. `StorageMetadata` stays in
the same package as `Codecs`, so no new module edge is created; `tools` already depends on
`storage`.

### D4. INT32 keys need the catalog's logical type
`IndexKeyType.of(int physicalCode)` becomes `of(int physicalCode, boolean logicalDate)`. The
caller passes `true` only when the key column's catalog logical type is `DATE`. An INT32 key
that is not `DATE` gets a descriptor named `INT32`, with width 4, `date = false`, and
`isSupported() == false`. The existing `requireSupported`, unavailable-descriptor, and rebuild
checks then reject it before index content is read, through the same path as every other
unsupported key type. `IndexKeyType.DATE` stays a singleton. The non-DATE INT32 descriptor is
created like the other unsupported descriptors, because it is metadata built once per index at
open time.

Each call site gets the logical type from data it already holds: `IndexMetadataReader` from
`columns.byColumnId()`, and `IndexSlot` and `IndexRebuilder` from `table.columnType(columnId)`.
Where a call site has no single key column (composite keys), it passes `false`. Composite keys
are already unsupported.

*Alternative:* a separate `IndexKeyType.ofCatalog(LogicalTypeFrame)` overload. That keeps two
entry points that can disagree, so it is rejected.

### D5. Fixed widths follow native value sizes
`fixedWidthOf` returns 16 for `INT128` (10), `UINT128` (17), and `INTERNAL_ID` (14), which is
`sizeof(internalID_t)` in native code. A short comment next to the switch records that native
`v0.21.1` never builds a hash index over `INTERNAL_ID`, so the width serves only diagnostics
and memory estimates of unsupported keys. If the check at `v0.21.1` (task 4.1) disagrees with
these facts, stop and escalate before changing the table (AGENTS.md "Stop on contradiction").

### D6. Index type enums throw `FormatException`
`IndexConstraintType.fromNativeCode` and `IndexDefinitionType.fromNativeCode` throw
`FormatException` with the existing message text. When this design was written, neither method
had a caller in main or test code, so no `catch (IllegalArgumentException …)` is bypassed. A
unit test per enum pins the decoded codes and the rejection. Deleting the two methods instead is
a scope change that the maintainer decides; this change does not delete them.

### D7. Zone-map property test instead of the deleted oracle
The deleted `matches*` methods are replaced, as evidence, by a seeded property test in
`storage` tests. For random INT64 and STRING zones `[min, max]` and every supported operator
and constant, whenever the zone check returns `SKIP_SCAN`, it checks that a small independent
test oracle (written in the test, not in production) is false for every value of the zone. For
INT64 the test checks `min`, `max`, the constant, and sampled interior values. For STRING it
checks `min`, `max`, and the constant when it lies inside the zone. The seed and budget are
fixed and short (AGENTS.md "Benchmark limits").

### D8. Observing one result set per worker
The new `processor` test runs a multi-worker pipeline over many batches using existing
`TestPlans`/`PipelineRuntimeTest` helpers. It observes `ResultSet` and `DataChunk` creation
and closing through the governor's and worker scopes' allocation and release counters, which
already exist for the leak and budget tests. It asserts: for each worker, the result set, chunks,
and vectors seen at every batch are the ones created at worker start; the allocation count stops
changing after warm-up; and each worker's result-set chunks are released exactly once. If the
existing counters cannot attribute allocations to a worker, the test compares totals against
`workers × chunks per result set`.

Warm-up is bounded and defined by the chunk state, not by a batch count. Each `DataChunkState`
owns two reusable selection scratches (`DataChunkState.java:12-19`), and each one gets its buffer
lazily, the first time a selection writer uses it (`spareScratchBuffer`). A worker that refines
selections therefore allocates at most two scratch buffers per chunk during its first batches and
nothing after that. The test bounds the growth to `2 × chunks` per worker, requires the count to
stop changing once it is reached, and requires the count never to decrease while the worker runs.
This finding came up while implementing task 6.1, and the maintainer approved the "after warm-up"
wording. It must not add a production
hook.

### D9. Visible text and regenerated artifacts
The visible text changes are recorded only in this change's proposal and design, not in a
changelog (AGENTS.md: the project keeps no changelog while at 0.0.0.x). They are:
- `COMPRESSION<4>` → `ALP` in diagnostics and `FormatInspector`;
- the node-group geometry `supportedScope` string;
- the `INT32` key-type name in index diagnostics, where `DATE` was shown before;
- the exception type of an unknown index constraint or definition code.

Regenerate `support-matrix.json` and `build-manifest.json` with the checked-in Gradle tasks. Do
not hand-edit them.

## Risks / Trade-offs

- [A 512-bit leg may run slowly on hardware without AVX-512 (emulated species)] → Keep the seed
  count of the non-preferred species small, and use the preferred species' full seed budget.
  Report the runtime of `ScalarDifferentialTest` in the task notes.
- [The new differential shapes may expose a template defect larger than a small fix] → D2:
  stop and report; do not exclude the shape.
- [Native facts were read from a non-pinned checkout] → Task 4.1 re-reads them at `v0.21.1`
  before D5 is coded.
- [A support-matrix regeneration also changes unrelated strings] → Diff the regenerated files.
  Only the geometry string (plus any build-metadata fields the manifest always refreshes) may
  change. Anything else means stop and investigate.
- [`INTERVAL` (code 13, 16 bytes in native code) also gets width 0 from `fixedWidthOf`] → Out of
  this change's scope. It is recorded for the maintainer and not fixed silently.
