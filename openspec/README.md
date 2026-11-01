# Ladybug4j OpenSpec roadmap

Ladybug4j is a read-only Java library for databases written by Ladybug tag `v0.22.1` (storage version 49). It aims at feature parity with the native **read path**: types, codecs, Cypher read clauses, operators, functions, and graph algorithms. Its package boundaries, names, state ownership, logical planning, physical mapping, and storage concepts intentionally follow native Ladybug. The main Java divergence is at the execution tail: straight-line regions of an optimized physical pipeline may be lowered into query-specific compiled Java with explicit Vector API SIMD. That backend must justify itself per operation through recorded measurements (change 52 and later). A companion Python package embeds the JVM, provides a TUI, and receives results as zero-copy Arrow.

Parity is claimed in versioned tranches through `support-matrix.json`, never as an unqualified statement. Features not yet implemented remain explicit placeholders that fail with a stable unsupported-feature diagnostic; they must never silently emulate different semantics.

History: stages 01–21 (archived) built the baseline under an earlier plan whose acceptance target was the 30-query LDBC workload from `prrao87/graph-benchmark-ldbc`. That workload remains a useful regression and profiling set (`benchmark/harness/workload/`), but it is no longer the acceptance target or a go/no-go gate. The former stages 22–24 (benchmark operators, Java shell with seeded fuzzing, go/no-go benchmark) were withdrawn on 2026-10-28; their content is redistributed over the changes below, and their text remains in git history only.

The order was replanned on 2026-10-31, after change 45. Breadth now comes before tuning, in this order:
1. hygiene and a retarget to Ladybug `v0.22.1` (storage version 49);
2. full type support;
3. spilling;
4. node and relationship values;
5. the common Cypher operators;
6. the function library;
7. optimization: kernel flavors, SIMD and generated stages.

Generated-stage coverage is frozen from change 89 until the optimization phase. The general graph-algorithm layer is deferred. Changes 87–96 were added by this replan.

## Document authority

OpenSpec is the single source of rules. The main specs under `openspec/specs/` (requirements with BDD scenarios) are the normative constraints of the project; this roadmap fixes target, order, and cross-cutting invariants; active change proposals under `openspec/changes/` define the next work. Human documentation under `docs/` is explanatory and never normative. `docs/not-for-humans/` holds the few maintainer-approved documents that cannot be requirements with scenarios; its `INDEX.md` lists each one. Archived changes are the record of accepted behavior; their design documents explain history and do not direct current work. Native behavior—including enum values, metadata, codecs, indexes, optimizer behavior, and file layouts—must be validated against tag `v0.22.1` and golden fixtures.

## Source and module shape

The Gradle modules and Java packages follow the native `src/` tree rather than inventing a benchmark-specific layout. Each top-level name below is a Gradle subproject and the corresponding root Java package unless stage 01 records a specific build-only exception:

```text
ladybug4j
├── common          # types, vectors, chunks, selection, serialization, memory, filesystem
├── parser          # copied/adapted grammar, AST, transform, visitors
├── binder          # scopes, bound expressions, query graph, statement binding
├── catalog         # entries, schemas, IDs, immutable snapshots
├── function        # scalar/aggregate/table descriptors and implementations
├── planner         # logical operators, schemas, join-order alternatives
├── optimizer       # ordered native-shaped rewrite passes and statistics
├── storage         # buffer/page manager, compression, tables, CSR, indexes, WAL
├── transaction     # snapshot/MVCC contracts; write behavior initially placeholder
├── expression      # native-style scalar/vector evaluator fallback
├── processor       # physical mapper, operators, pipelines, tasks, results
├── graph           # graph entry points and graph-specific contracts
├── main            # database, connection, prepared statement, query result API
├── tools           # shell and inspectors
├── codegen         # StageIR, Janino backend, generated SIMD helpers (Java divergence)
├── benchmark       # workload resources, dataset build scripts, JMH/JFR harness entry points
└── graph-jgrapht   # parked: optional read-only JGraphT view over projected graphs
python/             # companion Python package (not a Gradle subproject): JPype embedding, Arrow import, CLI, TUI
```

Stage 01 records one build-only exception to the one-module-per-native-directory
mapping: Gradle subprojects are introduced in their roadmap stage, not scaffolded
empty upfront. Stage 01 creates the root build, `build-logic` (build
infrastructure, not a runtime module), `spike` (a temporary feasibility module
for the Arrow/FFM/Vector question and the launcher home until `main` exists),
`parser` (early only because the copied grammar is stage-01 provenance
material; no parser behavior), and `benchmark` (Python harness packaging).
Runtime packages appear only in subprojects created by their own stage.

Java classes should preserve recognizable Ladybug names and responsibilities where Java semantics allow it. They need not reproduce C++ header/source separation, pointer ownership, templates, or naming conventions mechanically. Cross-module dependencies follow the native direction and are enforced by architecture tests.

The execution flow remains:

```text
parser → binder → logical planner → optimizer → physical mapper → pipeline DAG
                                                               ├─ reusable storage/graph/barrier operators
                                                               └─ StageIR → scalar fallback or fused Janino/Vector API stage
```

Thus code generation is an alternative implementation of eligible evaluator chains at the final physical execution layer, not an alternative parser, planner, optimizer, CSR engine, or index subsystem.

Results leave the engine through `QueryResult`. In-process clients, including the Python package, receive them as Arrow C Data Interface structs whose release callbacks close the result's leases. An out-of-process server (Arrow Flight) is optional and later.

The JVM concept vocabulary maps to the native-shaped runtime as follows; implementations must not create a second parallel hierarchy:

- `ColumnView` is the buffer-view role implemented or contained by `ValueVector`.
- `DataChunk` is the batch for one row/factorization domain: vectors, row count, shared selection, and state.
- `ResultSet` groups `DataChunk`s, multiplicities, and factorization domains for one operator pipeline.
- `CompiledStage` borrows `DataChunk`/`ResultSet` views directly and never adapts them through a second owning `Batch` type.

A generated-block boundary, a physical-operator boundary, and a pipeline/task boundary are distinct. CSR expansion always ends a straight-line generated block, remains a visible physical operator, and cuts a pipeline only when its variable-cardinality/state contract requires a separate source or sink.

Any WAL or shadow artifact causes normal database open to refuse without mutation. In-memory WAL replay for reading un-checkpointed data is not scheduled: change 71 decided to keep requiring a checkpointed database (option (a)), and its design records the measured WAL inventory and replay estimate. Reconsider only when the maintainer needs Ladybug4j to read a database a native writer is still using, or when a common workload leaves a WAL after a clean close with default native settings.

## Fixed decisions

- Group: `io.github.semyonsinchenko`
- Root artifact: `ladybug4j`
- JDK: 25
- Build: Gradle 9.8.1
- Apache Arrow Java: 19.0.0
- Janino: 3.1.12
- ANTLR: 4.13.2
- Initial platform: little-endian x86-64 Linux/POSIX
- Python package: CPython 3.11+, JPype (in-process JVM), pyarrow, Textual; versions pinned in `python/` lockfiles
- Valhalla (JEP 401) is not adopted; it is a JDK 28 preview feature, and its spike (change 86) is deferred
- Native compatibility target and oracle: Ladybug tag `v0.22.1`, storage version 49
- Original Ladybug4j code license: WTFPL version 2
- Copied/adapted third-party material retains its upstream notices and license obligations

Dependencies are pinned and locked. “Latest stable” is resolved only through a reviewed dependency-update change, never dynamically during a build.

## Compatibility claims

Compatibility is advertised by explicit level:

- **F0 format inspect:** validate version-49 database headers, primitive serialization, page references, and geometry. WAL is not part of F0.
- **W0 WAL read:** parse and validate a `v0.22.1` WAL without mutating durable files. This does not imply replay/recovery or shadow support.
- **F1 benchmark read:** read the catalog, node columns, CSR, visibility, and types required by the benchmark.
- **I0 functional indexes:** provide correct read-only primary/equality/range indexes, including explicitly disclosed in-memory rebuilds.
- **F2-HASH native hash read:** consume the supported native primary-hash index layout directly.
- **F2-ART native ART read:** consume the supported native ART index layout directly.
- **Q1 query read:** execute the declared read-only Cypher subset against a clean database.
- **A0 Arrow export:** results exported through the Arrow C Data Interface with documented zero-copy and copy cases.

Read-path parity is tracked per tranche (change ID) in `support-matrix.json`. Each tranche declares the types, clauses, operators, and functions it adds.

The project must never claim unqualified “binary compatible.” Pending WAL/shadow recovery, checkpoints, and writes are placeholders until separately implemented.

## Placeholder policy

A placeholder consists of the correctly located public contract, semantic documentation, support-status metadata, and a deterministic `UnsupportedFeatureException`. A placeholder must not allocate durable IDs, mutate files, return empty data, or guess a binary layout. `EXPLAIN`, CLI errors, and compatibility reports identify the exact unsupported contract.

## Rules: source of truth and contradictions

- The main specs (`openspec/specs/**/spec.md`) are the binding constraints. A requirement with its scenarios is enough to define a constraint; rules that cannot be checked by a scenario belong in `AGENTS.md` (working process) or in this roadmap (target and order), not in `docs/`.
- When an agent finds a contradiction between a request, a proposal, a main-spec requirement, `AGENTS.md`, code, or pinned native behavior, it stops before implementing, and escalates to the maintainer with the conflicting texts quoted and a recommended resolution. It never picks the convenient interpretation silently.
- A change that alters a constraint does so through a spec delta (`ADDED`/`MODIFIED`/`REMOVED` requirements) and is synced into the main specs at archive time. Main specs are not edited outside a change except for maintainer-directed corrections.

## Change order

Changes run strictly one at a time, in the order of this table. Numbers are stable identifiers; the table is the execution order. A change may rely only on the archived stage 01–21 baseline and on changes earlier in this table (its proposal names the direct dependencies). New changes — for example refactorings accepted from change 25's report, or a storage defect found by change 47 — receive the next free number and are inserted into this table by the maintainer. Analysis, inventory, decision, and smoke-measurement outputs are written into the change's own directory and archived with it; they never go to `docs/`.

| # | Change | Milestone |
|---:|---|---|
| 25 | `25-analyze-refactoring-opportunities` | M0 reset |
| 25.1 | `25-1-mid-run-code-polishing` | M0 reset |
| 26 | `26-inventory-tests-and-gate-native-processes` | M0 reset |
| 27 | `27-add-jmh-jfr-harness` | M0 reset |
| 28 | `28-add-contract-type-table` | M1 contract and memory foundation |
| 29 | `29-add-contract-native-format-and-limits` | M1 contract and memory foundation |
| 30 | `30-enforce-exhaustive-switches` | M1 contract and memory foundation |
| 31 | `31-add-database-memory-manager` | M1 contract and memory foundation |
| 32 | `32-share-page-cache-under-memory-manager` | M1 contract and memory foundation |
| 33 | `33-account-derived-structures-and-client-results` | M1 contract and memory foundation |
| 34 | `34-add-client-session` | M1 client session, Python, TUI |
| 35 | `35-export-results-via-arrow-c-data` | M1 client session, Python, TUI |
| 35.1 | `35-1-mid-run-follow-ups` | M1 mid-run follow-ups |
| 35.2 | `35-2-slim-dependencies-and-fat-jar` | M1 mid-run follow-ups |
| 36 | `36-generalize-hash-table` | M1 mid-run follow-ups |
| 37 | `37-stream-results-via-arrow-stream` | M1 mid-run follow-ups |
| 38 | `38-detect-concurrent-checkpoints` | M1 mid-run follow-ups |
| 39 | `39-add-python-package-and-bridge` | M1 client session, Python, TUI |
| 40 | `40-add-python-cli-and-config` | M1 client session, Python, TUI |
| 41 | `41-add-tui-editor-and-results` | M1 client session, Python, TUI |
| 42 | `42-add-tui-completion-explain-and-schema` | M1 client session, Python, TUI |
| 42.1 | `42-1-add-int128-result-type` | M1 blocking operators and dataset |
| 43 | `43-add-hash-aggregate` | M1 blocking operators and dataset |
| 44 | `44-add-distinct` | M1 blocking operators and dataset |
| 45 | `45-add-order-by-and-top-k` | M1 blocking operators and dataset |
| 87 | `87-stabilize-cancellation-and-allocation-tests` | M2 hygiene and retarget |
| 46 | `46-add-existence-early-stop` | M2 hygiene and retarget |
| 88 | `88-retarget-native-v0-22-1` | M2 hygiene and retarget |
| 71 | `71-decide-wal-replay` | M2 hygiene and retarget |
| 47 | `47-add-ldbc-sf01-dataset-and-profiles` | M2 hygiene and retarget |
| 47.1 | `47-1-decode-multi-segment-string-chunks` | M2 hygiene and retarget |
| 89 | `89-default-to-interpreted-execution` | M2 hygiene and retarget |
| 55 | `55-add-in-memory-test-sources` | M2 hygiene and retarget |
| 90 | `90-add-java-benchmark-runner` | M2 hygiene and retarget |
| 91 | `91-consolidate-per-type-value-operations` | M3 types |
| 60 | `60-add-boolean-and-arithmetic-expressions` | M3 types |
| 92 | `92-add-query-parameters` | M3 types |
| 63 | `63-add-integer-widths-and-unsigned` | M3 types |
| 64 | `64-add-float-double-and-alp` | M3 types |
| 65 | `65-add-decimal-and-int128` | M3 types |
| 61 | `61-add-timestamp-types` | M3 types |
| 62 | `62-add-interval-type` | M3 types |
| 93 | `93-add-nested-value-vectors` | M3 types |
| 78 | `78-add-list-and-array-types` | M3 types |
| 79 | `79-add-struct-map-union-types` | M3 types |
| 83 | `83-add-blob-uuid-and-json-types` | M3 types |
| 48 | `48-add-spill-manager-arrow-ipc` | M4 spilling |
| 49 | `49-spill-aggregate-and-distinct` | M4 spilling |
| 50 | `50-spill-order-by` | M4 spilling |
| 51 | `51-spill-hash-join-build` | M4 spilling |
| 94 | `94-add-node-and-rel-values` | M5 node and relationship values |
| 66 | `66-add-with-clause` | M6 common operators |
| 67 | `67-add-unwind` | M6 common operators |
| 68 | `68-add-optional-match` | M6 common operators |
| 69 | `69-add-union-and-cross-product` | M6 common operators |
| 70 | `70-add-exists-and-count-subqueries` | M6 common operators |
| 53 | `53-add-intersect` | M6 common operators |
| 54 | `54-add-factorized-accumulate` | M6 common operators |
| 95 | `95-add-recursive-extend-runtime` | M6 common operators |
| 73 | `73-add-variable-length-paths` | M6 common operators |
| 74 | `74-add-shortest-paths` | M6 common operators |
| 84 | `84-add-remaining-string-functions` | M7 functions |
| 96 | `96-add-temporal-functions` | M7 functions |
| 82 | `82-add-table-functions` | M7 functions |
| 56 | `56-migrate-semantic-oracle-tests` | M7 functions |
| 52 | `52-justify-simd-kernels` | M8 optimization |
| 57 | `57-publish-encoding-facts` | M8 optimization |
| 58 | `58-evaluate-dictionary-predicates` | M8 optimization |
| 59 | `59-select-kernel-flavors-per-batch` | M8 optimization |
| 80 | `80-fuse-filters-into-scans` | M8 optimization |
| 81 | `81-generate-hash-and-aggregate-stages` | M8 optimization |

Milestone gate: when change 84 is archived, all nine queries of the maintainer's `graph-benchmark` workload run through the change 90 runner. They need parameters (92), WITH (66), variable-length paths (73) and `lower()` (84).

Deferred drafts (they keep their proposals but are not in the order table; only the maintainer reschedules them): `72-add-gds-frontier-framework` (the general algorithm framework; change 95 covers what paths need), `75-add-projected-graphs`, `76-add-pagerank-and-wcc`, `77-add-scc-kcore-louvain`, `85-add-graph-layout-and-tui-view`, `86-spike-valhalla-value-objects`.

Parked (no change exists; reconsider only by maintainer decision): a JGraphT adapter over projected graphs (after the deferred changes 75–77 define CSR leasing), an Arrow Flight server, WAL replay implementation (change 71 decided against it for now; reopen only under the condition stated in the normal-open paragraph), writes, retargeting beyond `v0.22.1` (change 88), FTS and vector-index extensions, and concurrent reading of a database a native process is writing.

## Cross-cutting invariants

- No native file is mutated by the initial implementation.
- Native binary behavior comes from `v0.22.1` source plus golden fixtures; prose loses when they disagree.
- Execution data remains byte/off-heap oriented. Java `String` is an API/TUI-boundary object, not an inner-loop representation.
- Native-shaped classes are the control model, but execution data/offset/validity buffers use the Arrow-compatible physical layout directly; Arrow result publication does not trigger a format conversion.
- Internal IDs are logically presented as `(tableId, offset)`, decoded from native AoS order `(offset, tableId)`, and stored in execution as named struct-of-arrays buffers unless a fixture-tested operator requires otherwise.
- Scalar execution is the semantic oracle and complete fallback for every implemented generated operation.
- Graph-native CSR, dense internal IDs, selection vectors, multiplicity, packed expansion, factorization, indexes, and SIP remain first-class.
- Code generation occurs after bind, logical optimization, physical planning, and pipeline cutting.
- Generated classes contain no user text, raw addresses, storage state, or query-buffer ownership.
- Correctness gates performance. Any mismatched result invalidates the corresponding benchmark sample.
- Vector API kernels and generated-stage coverage exist only with a decision record in `docs/not-for-humans/kernel-decisions.md` (change 52 and later) that shows a measured win over plain Java; multi-flavor kernels select per batch from exact batch facts.
- Every engine-owned byte that scales with data (pages, operator state, exported results, rebuilt indexes, projected graphs, algorithm state) is leased from the database `MemoryManager`. Spilled state uses Arrow IPC only; there is no object serializer.
- Cross-cutting facts (types and their support level, native format constants, padding, codecs, limits) live in the human-owned contract surface. Behavioral switches over contract enums and sealed types are exhaustive with no `default`.
- Semantic behavior is pinned by self-contained unit tests; native-captured expectations are reserved for format, storage, and a small compatibility suite.
