# Tasks

## 1. Subproject and package structure

- [x] 1.1 Register `common`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `transaction`, `expression`, `processor`, `graph`, `main`, `tools`, and `codegen` in `settings.gradle.kts`, with build files applying the stage-01 convention plugins; verify with `./gradlew projects` and a clean `./gradlew build`
- [x] 1.2 Create the root package `io.github.semyonsinchenko.ladybug4j.<layer>` in every runtime subproject, including the existing `parser` project, with `package-info.java` naming its native counterpart or deliberate JVM-specific role
- [x] 1.3 Move `Launcher` and `StartupValidator` and their tests from `spike` to `main`, and rewire `installDist`, distZip/distTar, `installShellDist`, and `integrationTest` from `:spike` to `:main`; verify by starting the installed distribution once with and once without the documented incubator flag, with the latter exiting with the missing-module diagnostic

## 2. Common support, ownership, identity, and runtime vocabulary

- [x] 2.1 Add `SupportStatus`, `StateOwnership`, `SupportEntry`, `UnsupportedFeatureException`, the cross-package `Placeholder.fail` helper, and the dependency-neutral `SupportRegistry` under `common`; encode the design's status meanings and verify that the helper throws the entry's diagnostic before allocation, file-access, or publication probes can run
- [x] 2.2 Add the common contract catalog and validation utilities that require every public common contract to have exactly one support entry, complete ownership metadata, and a globally unique stable diagnostic ID; ensure `SupportRegistry` accepts entries without importing any higher-layer catalog
- [x] 2.3 Add `common.compat` contracts for stable IDs/enums/type descriptors and the internal identifier: logical `(tableId, offset)`, native AoS byte order `(offset, tableId)`; use explicit stable names/codes rather than Java or Arrow ordinals and verify recorded `v0.21.1` constants round-trip unchanged when enum declaration order is varied
- [x] 2.4 Add name-level `ValueVector`, `SelectionVector`, and `DataChunk` contracts, documenting their buffer-view, ordered-selection, and row/factorization-domain responsibilities and ownership classifications without implementing stage-05 buffers or selection behavior

## 3. Source-side contracts and deferred language features

- [x] 3.1 Add `parser` statement-root contracts and explicit unsupported statement/broad-GQL categories, plus the parser contract catalog; verify metadata coverage and that a callable unsupported statement path reports its stable diagnostic
- [x] 3.2 Add `binder` bound-statement, bound-expression, and query-graph contracts, including a recursive-path placeholder, and add `graph` graph-entry/path contracts; verify each module's public-contract, ownership, and placeholder metadata coverage
- [x] 3.3 Add `catalog` entry-kind, schema, and ID contracts with nested/extension-type placeholders; add `function` scalar/aggregate/table descriptor contracts with extension and arbitrary-UDF placeholders; use explicit stable identities and verify each module's metadata and placeholder behavior
- [x] 3.4 Add `planner` logical-operator/logical-plan contracts and `optimizer` pass/ordered-pass contracts with their catalogs; verify public-contract, ownership, stable-identity, and support-entry coverage

## 4. Storage and transaction contracts

- [x] 4.1 Add `storage` table, node-group, CSR-group, codec, index, WAL/recovery, and spilling contracts with one catalog; register write, checkpoint-application, WAL-replay, and spilling placeholders and verify callable mutating placeholders fail before any durable-ID allocation or file access
- [x] 4.2 Add `transaction` transaction, snapshot, and MVCC contracts with one catalog; register write behavior as a placeholder and verify it fails before durable state is allocated or published

## 5. Execution-boundary contracts

- [x] 5.1 Add the `expression` scalar/vector evaluator-oracle contract and catalog, documenting its ownership classifications but implementing no evaluation semantics; verify metadata coverage
- [x] 5.2 Add `processor` contracts for `ResultSet`, physical operators, physical plan, physical mapper, pipeline, task, and local/shared operator state; document all plan, execution-global, worker-local, batch-local, and durable lifetimes and verify every public processor contract has complete metadata
- [x] 5.3 Add named processor operator kinds for CSR expansion, index lookup, hash, aggregate, sort, and storage access, and verify the physical-operator inventory keeps them visible rather than classifying them as generated-stage operations
- [x] 5.4 Add `codegen` contracts for `StageIR` and `CompiledStage`; make `CompiledStage` borrow `ValueVector`/`DataChunk`/`ResultSet` directly and verify by contract inspection that no second owning batch/column hierarchy or parser/planner/storage substitute is introduced

## 6. API, tools, and complete placeholder audit

- [x] 6.1 Add `main` contracts for database, connection, prepared statement, and query result with support and ownership metadata; verify write and DDL placeholders throw the stable error with no durable ID, file access, or partial result publication
- [x] 6.2 Add the `tools` shell/inspector entry contracts and catalog without introducing a dependency on `main`; verify metadata coverage
- [x] 6.3 Add a table-driven proposal-placeholder audit covering writes, DDL, checkpoint application, WAL replay, recursive paths, nested/extension types, spilling, arbitrary UDFs, and unsupported GQL; verify every item resolves to exactly one correctly located `PLACEHOLDER` or bounded `PARTIAL` entry and every callable path uses `UnsupportedFeatureException`
- [x] 6.4 Add per-module/public-contract validation that rejects missing or duplicate support entries, incomplete supported-version/type scopes, missing ownership classifications, duplicate diagnostic IDs, and placeholder paths that return fabricated empty results

## 7. Architecture map

- [x] 7.1 Write `docs/architecture-map.md` linking every runtime module and public contract identifier to `v0.21.1` implementation and `src/include` paths, and document `expression_evaluator` → `expression`, `c_api` → `main`, `extension` → `function`/`catalog`, and `antlr4` → parser provenance
- [x] 7.2 Classify `codegen`, `tools`, `benchmark`, and retained `spike` explicitly in the map; document that `include` is a native header container and record every intentional Java break from a native header dependency cycle
- [x] 7.3 Add a map-coverage test that compares Gradle projects and all support-registry contract identifiers with the map, failing for an unclassified project, missing public contract, duplicate contract row, or undocumented JVM-specific area

## 8. Generated support matrix

- [x] 8.1 Assemble the complete registry explicitly in `main` from per-module catalogs without adding upward dependencies to `common`; verify every runtime contract catalog is included exactly once while build/support projects without runtime contracts are excluded
- [x] 8.2 Add deterministic registry-to-JSON serialization, `:main:writeSupportMatrix`, and `--version`/`--support-matrix` launcher output; verify a second generation is byte-identical and includes each contract's status, supported scope, ownership classes, and diagnostic ID
- [x] 8.3 Embed the matrix into `build-manifest.json` through `tools/generate-build-manifest.py`, with `--check` comparing the manifest section to the committed matrix without spawning Gradle; verify the check passes after regeneration and fails when either file is hand-edited

## 9. Complete architecture dependency enforcement

- [x] 9.1 Encode the design's complete default-deny direct-dependency table in one checked-in test fixture and add a root check that validates every Gradle project dependency against it, including the exclusion of `benchmark` and `spike` from runtime dependencies
- [x] 9.2 Implement a JDK Class-File API scanner over compiled module outputs using the same edge table; additionally reject storage-format references to Arrow, parser references to processor/codegen, generated-code-package references to storage internals or sanctioned buffer-adapter internals, and all cross-module package cycles
- [x] 9.3 Add compiled fixture classes proving that every forbidden edge and package-specific rule is detected, then run the scanner over the stage-02 tree and verify it is green

## 10. Integration verification

- [x] 10.1 Run focused module metadata and placeholder tests, then `./gradlew check`, `./gradlew build --offline`, and `git diff --check`; confirm contract inventory, architecture-map coverage, support-matrix generation, and dependency checks all participate in `check`
- [x] 10.2 Run `openspec validate "02-mirror-ladybug-contracts" --type change --strict` and confirm stage-02 tests inspect contract structure only rather than claiming query execution, generated-stage execution, storage reads, or recovery behavior

## Workflow follow-up

- Archive the change only after implementation and review requirements are satisfied.
