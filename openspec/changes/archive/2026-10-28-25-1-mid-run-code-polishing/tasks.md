# Tasks

## 1. Differential coverage (report C1)

- [x] 1.1 Add `java-test-fixtures` to `codegen`, and add a public fixture `CodegenBackends.withSpecies(CodegenOptions, int)` in package `codegen` that wraps the package-private constructor (design D1). Add `testImplementation(testFixtures(project(":codegen")))` to `main`. Verify with `timeout 600s ./gradlew :codegen:compileTestFixturesJava :main:compileTestJava --no-daemon`, and check that `main/src/test/resources/dependency-edges.json` (or the architecture test that reads it) still passes.
- [x] 1.2 Change `Differential` to run the generated leg once per species of 128, 256, and 512 bits, each with its own shared backend, and to name the species in every failure message. Keep the preferred species' seed budget and use a reduced budget for the others (design D1, Risks). Verify with `timeout 600s ./gradlew :main:test --tests '*ScalarDifferentialTest' --no-daemon`, and record the test runtime in the task notes.
  - Note: the generated leg regenerates the seed's batch per species, because a generated projection writes its output into the batch. Non-preferred species run `max(1, seeds / 8)` seeds (25 of the default 200). `ScalarDifferentialTest` with 200 seeds: 12.8 s test time before the 1.3 shapes, 13.3 s after (139 tests), about 22 s wall clock for the Gradle invocation, on the agent container.
- [x] 1.3 Add to `ScalarDifferentialTest` the flat-flat shapes for every comparison over STRING, DATE, BOOL, and INTERNAL_ID, plus flat-flat `AND`. Remove the INTERNAL_ID exclusion of `IS_NOT_NULL` (`ScalarDifferentialTest.java:152`). Verify that the test passes and that the shape count rises by the expected number, which is asserted or printed in the test. Fix a disagreement only under the conditions of design D2; otherwise stop and report the seed, shape, and species.
  - Note: the shape count rises from 105 to 137, asserted by `theShapeListCoversEveryTypeOperatorAndInputForm`: 24 flat-flat comparisons over STRING, DATE, BOOL, and INTERNAL_ID, plus 6 for INT64 (the loop covers every type; before this change INT64 flat-flat had only the flat-vs-literal shape), flat-flat `AND`, and `IS_NOT_NULL` over INTERNAL_ID. No disagreement was found under any species.

## 2. One codec name table (report C2)

- [x] 2.1 Add `Codecs.ALP = 4` and its `name` arm, leaving `isSupported`, `requireKnown`, `open`, and `supportedCodes` unchanged. Replace the raw `4` in `StorageMetadataReader.readCompressionMetadata` with `Codecs.ALP` (design D3). Verify with a `Codecs` unit test that `name(4)` is `ALP`, that `name(5)` is `COMPRESSION<5>`, and that `open` with code 4 still throws `FormatException` naming the supported set.
- [x] 2.2 Delete `StorageMetadata.CompressionMetadata.compressionName()` and switch `CsrGroup` and `tools/Inspector` (both sites) to `Codecs.name`. Verify that `grep -rn compressionName --include=*.java` finds nothing outside `ladybug/`, and that `timeout 600s ./gradlew :storage:test :tools:test --no-daemon` passes with inspector golden output unchanged.

## 3. Node-group geometry prose (report C4)

- [x] 3.1 Replace "131072-page node groups" with "131072-row node groups" in `StorageContracts.java` and in the `SystemConfig` Javadoc. Verify that `grep -rn "131072-page"` finds no match outside `ladybug/` and the change directories, after the regeneration in task 7.2.

## 4. Index-key widths and the INT32/DATE label (report C6)

- [x] 4.1 Re-read, at tag `v0.21.1` of the upstream source, the `PhysicalTypeID` codes, `sizeof(internalID_t)`, and the types the hash index is instantiated for (design Context, D5). Record the result with file paths in `native-key-facts.md` in this change directory. If any fact differs from the design, stop and escalate before task 4.2. Verify that the note cites the tag and the files it was read from.
- [x] 4.2 Make `fixedWidthOf` return 16 for codes 10, 14, and 17, with a one-line comment on INTERNAL_ID (design D5). Verify with an `IndexKeyType` unit test over every fixed-width code in the table, including 10, 14, and 17.
- [x] 4.3 Change `IndexKeyType.of` to take the key column's logical-DATE flag, and add the unsupported `INT32` descriptor. Update `IndexMetadataReader`, `IndexSlot`, and `IndexRebuilder` to pass the flag from catalog data they already hold (design D4). Verify with unit tests: an INT32 key whose logical type is DATE is supported and named `DATE`; any other INT32 key is named `INT32`, is unsupported, and fails `requireSupported` and the rebuild path before index content is read. Verify also that the existing native-index fixture tests (`timeout 600s ./gradlew :storage:test --no-daemon`) pass unchanged for INT64, DATE, and STRING keys.

## 5. Dead comparison code and index decode errors (report H6 F1, exhaustiveness side findings)

- [x] 5.1 Add the seeded zone-map property test of design D7 first, and check that it passes against the current code. Then delete `ColumnPredicate.matchesValue`, `matchesNull`, and `matchesString`, and `ColumnPredicateSet.matches` and `matchesString`. Verify that `:storage:test` passes, including the property test, and that a grep finds no remaining reference.
  - Note: `ZoneMapPropertyTest` (seed `251`, 2000 zones). String columns give the zone check no value bounds (`Column.mergedBound`, `Segment.statisticBound`), as native does, so the STRING property is checked on the path the scan uses and holds without any skip.
- [x] 5.2 Make `IndexConstraintType.fromNativeCode` and `IndexDefinitionType.fromNativeCode` throw `FormatException` with the existing message (design D6). Verify with one unit test per enum that every known code decodes and that an unknown code throws `FormatException`.

## 6. Result-set reuse (report C3, spec delta)

- [x] 6.1 Add the `processor` test for the scenario "One result set per worker and pipeline" (design D8), without changing production code. Verify with `timeout 600s ./gradlew :processor:test --no-daemon`, and confirm with `git diff --stat processor/src/main` that it shows no change.
  - Note: the scenario as first written ("allocates … once, before its first batch") disagreed with the code. Each chunk state sizes its two selection scratch buffers lazily on first use, so the worker's owner count went 4 → 5 → 6 over the first two batches and then stayed flat. The maintainer approved rewording the scenario and D8 to "after warm-up". The test bounds warm-up growth to `2 × chunks` per worker and requires the count never to decrease. It also checks that the governor's total allocation equals the sum of the workers' final owner counts, and that every owner is released.

## 7. Visible text, artifacts, and integration checks

- [x] 7.1 Confirm that design D9 lists each changed diagnostic and support-matrix string. No changelog file is created (AGENTS.md: no changelog at 0.0.0.x).
- [x] 7.2 Regenerate `support-matrix.json` (the `main` task at `main/build.gradle.kts:38`) and `build-manifest.json` (`./gradlew generateBuildManifest`). Verify with `git diff` that only the geometry `supportedScope` string and the manifest's always-refreshed build fields changed.
- [x] 7.3 Run `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, and `timeout 600s ./gradlew check --no-daemon`. Verify that all three pass, and that `openspec validate 25-1-mid-run-code-polishing` reports the change as valid.
- [x] 7.4 Run `git status --porcelain` and confirm that every file belonging to this change is listed for the maintainer's commit, including the codegen test fixture, `native-key-facts.md`, and the regenerated JSON files. Verify by listing them in the completion report. Commits are made by the maintainer from the host.

## Workflow follow-up

- The maintainer commits from the host and checks that the committed tree builds on its own.
- Archive the change with `/openspec-archive-change`, which syncs the `processor/pipeline-runtime` delta into the main spec.
