# Design

## Context

Stage 01 left the repo with a root multi-project build (`spike`, `parser` sources home, `benchmark`), convention plugins in `build-logic`, a launcher and `StartupValidator` living in `spike`, the sanctioned `ArrowSegmentAdapter`, pinned provenance, and the feasibility answer stage 05 builds on. `openspec/README.md` fixes the module map, toolchain decisions, compatibility levels (F0, W0, F1, I0, F2-HASH, F2-ART, Q1), and placeholder policy. See proposal.md for motivation and specs/architecture/ladybug-contracts/spec.md for the behavioral contract.

Native `v0.21.1` implementation directories are `common`, `parser`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `transaction`, `expression_evaluator`, `processor`, `graph`, `main`, `c_api`, `extension`, and build-generated `antlr4`. Their public headers are mirrored below `src/include`; `include` is a source-layout container, not another runtime layer. The roadmap renames `expression_evaluator` to `expression` and does not create `c_api`, `extension`, `antlr4`, or `include` subprojects.

## Goals / Non-Goals

**Goals:**

- One subproject and root package per roadmap layer, each carrying real stage-02 deliverables: named contract types, support metadata, ownership classification, and safe placeholder behavior.
- An explicit inventory for every Ladybug term required by the proposal, including the single runtime hierarchy and physical-mapping boundary.
- Stable identifier, enum, and type identities that never derive persisted or externally reported values from Java or Arrow ordinals.
- Support status as code metadata aggregated by one registry and surfaced in CLI/version output and the build manifest.
- A complete, default-deny dependency policy enforced by automated checks rather than a few example prohibitions.
- An architecture map that lets a reader move from every Java contract to its `v0.21.1` implementation/header counterpart and back.

**Non-Goals:**

- No detailed operator schemas, codec layouts, buffer implementations, or execution semantics; those belong to stages 03+ and 05+. Stage-02 contracts are deliberately name-level.
- No execution of queries, generated stages, storage reads, recovery, or transactions. Runtime behavioral scenarios belong to their owning later stages.
- No ArchUnit or other new verification dependency.
- No changes to the `ladybug/` checkout.

## Decisions

### D1: All named subprojects are born in stage 02; each carries contracts, not scaffolding

Stage-01 D1 recorded that subprojects appear in their roadmap stage. Stage 02 is the architecture stage, so `common`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `transaction`, `expression`, `processor`, `graph`, `main`, `tools`, and `codegen` are added now. `parser` and `benchmark` already exist; stage 02 adds the parser root package and its contracts rather than treating the grammar-only project as a completed counterpart.

Each runtime subproject contains only contract-bearing enums, records, small interfaces, its package documentation, and one explicit contract catalog. Tests cover support metadata, ownership classification, stable identities, and placeholder behavior. Implementation classes arrive with the owning later stage.

### D2: Every native and JVM-specific source area has an explicit map entry

`expression_evaluator` becomes `expression`. Native `c_api` maps to the `main` API contracts, and native `extension` maps to placeholder contracts under `function` and `catalog`. Native headers below `src/include/<layer>` map to the same Java module as their implementation directory. The build-generated `antlr4` directory maps to stage-01 parser provenance.

The map also identifies `codegen`, `tools`, and `benchmark` as deliberate JVM/project additions. It records `spike` as the temporary stage-01 feasibility module retained until stage 05 relocates the adapter. `build-logic`, `benchmark`, and `spike` are build/support projects, not runtime contract layers and do not contribute support entries unless they expose a runtime contract explicitly listed in the map.

### D3: Launcher and StartupValidator move from `spike` to `main`; the Arrow adapter stays

Native Ladybug's entry surface lives in `main`, and stage-01 D4 called the spike module the launcher home only until `main` exists. Stage 02 moves `Launcher` and `StartupValidator` there and rewires the root distribution (`installDist`, distZip/distTar, `integrationTest`) to `:main`. The `spike` module keeps `ArrowSegmentAdapter` and its tests because the adapter's permanent home is a stage-05 decision.

### D4: Support and ownership metadata use explicit registration

`common` gains:

- `SupportStatus`: `IMPLEMENTED`, `PARTIAL`, `PLACEHOLDER`;
- `StateOwnership`: `IMMUTABLE_PLAN`, `EXECUTION_GLOBAL`, `WORKER_LOCAL`, `BATCH_LOCAL`, `DURABLE`;
- `SupportEntry`: area, contract name, status, supported native versions/types, globally unique diagnostic ID, and the ownership classifications used by the contract;
- `UnsupportedFeatureException`, carrying the contract diagnostic ID;
- a public, side-effect-free `Placeholder.fail(SupportEntry)` helper usable from other packages; and
- `SupportRegistry`, a dependency-neutral collector that accepts entries and never imports a higher-layer catalog.

The statuses have fixed meanings. `IMPLEMENTED` means all behavior declared by the current contract works for the listed versions/types. `PARTIAL` means the supported subset is listed and every other public path fails through the shared placeholder mechanism. `PLACEHOLDER` means the contract has no behavior beyond metadata and deterministic rejection. Statuses are not claims about capabilities assigned to later stages.

Each runtime module exposes one explicit catalog. `main` is the composition root that constructs the complete registry from those catalogs; `common` does not discover classes or depend upward. Every public contract type appears in exactly one support entry, every diagnostic ID is stable and globally unique, and every contract documents the lifetime boundary for each ownership classification it uses. Public support infrastructure in `common` is itself covered by the common catalog. Generated ANTLR classes and documented build-only/implementation classes are not public contracts.

### D5: Dependency direction is a complete default-deny policy

A checked-in edge table lists every allowed direct runtime-project dependency; every omitted edge is forbidden. Stage 02 uses this acyclic order and only adds an edge when a contract signature actually requires it:

| Module | May directly depend on |
|---|---|
| `common` | none |
| `parser`, `catalog`, `tools` | `common` |
| `function` | `common`, `catalog` |
| `storage` | `common`, `catalog`, `function` |
| `transaction` | `common`, `storage` |
| `binder` | `common`, `parser`, `catalog`, `function` |
| `planner` | `common`, `binder`, `catalog` |
| `optimizer` | `common`, `binder`, `function`, `planner` |
| `expression` | `common`, `function` |
| `graph` | `common`, `catalog`, `storage` |
| `processor` | `common`, `binder`, `catalog`, `function`, `graph`, `planner`, `storage`, `transaction`, `expression` |
| `codegen` | `common`, `processor` |
| `main` | all runtime modules above, including `tools` and `codegen` |

`benchmark` and `spike` remain build/support projects outside this runtime graph; runtime modules may not depend on them. The architecture map records where this acyclic Java contract graph deliberately breaks native header cycles.

A root verification task checks Gradle project dependencies against the table. A test using the JDK Class-File API checks compiled type references against the same table and enforces package-specific rules: storage-format code does not reference Arrow; parser does not reference processor or codegen; generated-code packages do not reference storage internals or the sanctioned buffer-adapter internals; and no package cycle crosses modules. Fixture classes prove each rule can fail.

### D6: The compatibility package owns native encodings; all identities avoid ordinals

`common.compat` owns stable IDs and every native numeric encoding introduced by the Java implementation. Stage 02 introduces the internal identifier contract: logical `(tableId, offset)`, native AoS byte order `(offset, tableId)`, decoded in that order and later represented by named struct-of-arrays buffers during execution. Recorded `v0.21.1` constants pin its round trip.

Every stage-02 identifier, enum, and type descriptor used in metadata, serialization, or diagnostics has an explicit stable code or name. Code must not persist or report `Enum.ordinal()` or an Arrow type ordinal. Tests verify declared values directly so reordering Java enum declarations cannot change identity. Later stages add native encodings only after fixtures establish them; unknown native values remain unsupported rather than guessed.

### D7: Support matrix is generated from the registry and committed

A `main` entry point serializes the complete `SupportRegistry` to deterministically ordered JSON. `:main:writeSupportMatrix` writes it; the launcher prints the same data for `--version` and `--support-matrix`. The committed matrix is embedded into `build-manifest.json` by `tools/generate-build-manifest.py`, whose `--check` compares the manifest section with the committed matrix without spawning Gradle. Regeneration remains two explicit commands: the Gradle task, then the manifest generator.

### D8: Contract granularity and inventory are fixed at name level

Stage 02 creates the following minimum inventory without pre-empting later schemas or implementations:

| Module | Required contract terms |
|---|---|
| `common` | `ValueVector`, `SelectionVector`, `DataChunk`, stable internal identifier, support/ownership metadata |
| `parser` | statement roots and unsupported statement/GQL categories |
| `binder` | bound statement, bound expression, query graph, recursive-path placeholder |
| `catalog` | catalog entry kinds, schema/ID terms, nested/extension-type placeholders |
| `function` | scalar/aggregate/table descriptor kinds, extension and arbitrary-UDF placeholders |
| `planner` | logical operator and logical plan contracts |
| `optimizer` | optimizer pass and ordered-pass contracts |
| `storage` | table, node group, CSR group, codec, index, WAL/recovery, and spilling contracts |
| `transaction` | transaction, snapshot, and MVCC contracts |
| `expression` | scalar/vector evaluator-oracle contract |
| `processor` | `ResultSet`, physical operator, physical mapper, physical plan, pipeline, task, and local/shared state contracts |
| `graph` | graph entry and path contracts |
| `codegen` | `StageIR` and `CompiledStage`, borrowing the single runtime hierarchy |
| `main` | database, connection, prepared statement, and query result contracts |
| `tools` | shell and inspector entry contracts |

The physical-operator vocabulary keeps CSR expansion, index lookup, hash, aggregate, sort, and storage access visible as named operator kinds. `CompiledStage` can represent only an evaluator chain inside an already mapped pipeline and borrows `ValueVector`/`DataChunk`/`ResultSet`; it does not introduce an owning batch or column hierarchy. These are structural contracts only. Stages 05 and 13–17 supply their executable semantics.

### D9: Proposal-named unsupported areas are explicit registry entries

Writes, DDL execution, checkpoint application, WAL replay, recursive paths, nested/extension types, spilling, arbitrary UDFs, and behavior outside the supported read-only Cypher subset each have a correctly located `PLACEHOLDER` or `PARTIAL` entry. Any callable placeholder delegates to `Placeholder.fail` before durable-ID allocation, file access or mutation, or partial-state publication. Placeholder APIs never return fabricated empty results.

Stage 02 verifies the diagnostic metadata used by future `EXPLAIN`, CLI, and compatibility-report rendering. It does not implement an `EXPLAIN` execution path ahead of the parser and runtime stages.

## Risks / Trade-offs

- [Coarse contracts drift from later-stage needs] → Owning stages may reshape signatures while preserving the named boundaries, ownership classes, diagnostics, and architecture-map history.
- [The Java dependency graph differs from cyclic native headers] → The map records each intentional cycle break, and one default-deny edge table drives both Gradle and bytecode checks.
- [Architecture-map staleness] → Coverage compares module names and public contract identifiers, not only subproject names; source-path accuracy remains review-owned.
- [Registry entries and Javadoc disagree] → Machine-readable metadata is authoritative, while tests require every public contract and architecture-map row to reference the same contract identifier.
- [Many modules feel heavy for contract-only content] → Every runtime module carries named contracts and tests; build-only projects are explicitly excluded from runtime support claims.
- [Launcher move breaks distribution wiring] → Distribution and integration-test wiring move in the same task and receive launch smoke coverage.

## Migration Plan

New runtime subprojects only; nothing external depends on Ladybug4j yet. The one existing-behavior change is launcher relocation, verified by building and starting the distribution on a supported JVM. Rollback is a git revert; no data or on-disk formats are involved.

## Open Questions

None.
