# Ladybug4j OpenSpec roadmap

Ladybug4j is a contract-first Java reimplementation of Ladybug. Its package boundaries, names, state ownership, logical planning, physical mapping, and storage concepts intentionally follow native Ladybug. The main architectural divergence is at the execution tail: native Ladybug dispatches vector-at-a-time evaluators and operators, while Ladybug4j may lower straight-line regions of an already optimized physical pipeline into query-specific compiled Java with explicit Vector API SIMD.

The first concrete acceptance target is the complete 30-query workload derived from `prrao87/graph-benchmark-ldbc`, reading a database produced by Ladybug tag `v0.21.1`. The contracts are intentionally broader than that workload. Features not needed by the benchmark remain explicit placeholders that preserve the intended architecture and fail with a stable unsupported-feature diagnostic; they must never silently emulate different semantics.

## Document authority

This roadmap and its ordered change proposals are normative for the initial implementation. The documents under `specifications/jvm/` describe the architectural concept; where their proposed module names, delivery order, or initial slice differ, this roadmap supersedes them. `specifications/LADYBUG_WAL_SPECIFICATION.md` and `specifications/LADYBUG_KNOWN_OPTIMIZATIONS.md` were derived from a newer Ladybug commit and are research inputs only for this target. Native behavior—including architecture details, enum values, metadata, codecs, indexes, optimizer behavior, and file layouts—must be revalidated against tag `v0.21.1` and golden fixtures.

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
└── benchmark       # Python protocol/resources and benchmark integration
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

The JVM concept vocabulary maps to the native-shaped runtime as follows; implementations must not create a second parallel hierarchy:

- `ColumnView` is the buffer-view role implemented or contained by `ValueVector`.
- `DataChunk` is the batch for one row/factorization domain: vectors, row count, shared selection, and state.
- `ResultSet` groups `DataChunk`s, multiplicities, and factorization domains for one operator pipeline.
- `CompiledStage` borrows `DataChunk`/`ResultSet` views directly and never adapts them through a second owning `Batch` type.

A generated-block boundary, a physical-operator boundary, and a pipeline/task boundary are distinct. CSR expansion always ends a straight-line generated block, remains a visible physical operator, and cuts a pipeline only when its variable-cardinality/state contract requires a separate source or sink.

The roadmap deliberately follows a native-storage-first sequence rather than the in-memory-first experimental slice in the concept documents. The native plan shape joins neighbour properties and closes cycles with hash joins on node internal IDs, so an ID-keyed hash join with semi-mask SIP is part of the benchmark path (stage 20). Hash join on non-ID keys, left/mark/count joins, and read-only shadow parsing are not; they remain explicit placeholders. Any shadow artifact causes normal database open to refuse without mutation.

## Fixed decisions

- Group: `io.github.semyonsinchenko`
- Root artifact: `ladybug4j`
- JDK: 25
- Build: Gradle 9.8.1
- Apache Arrow Java: 19.0.0
- Janino: 3.1.12
- ANTLR: 4.13.2
- Initial platform: little-endian x86-64 Linux/POSIX
- Native compatibility target and oracle: Ladybug tag `v0.21.1`, storage version 47
- Original Ladybug4j code license: WTFPL version 2
- Copied/adapted third-party material retains its upstream notices and license obligations

Dependencies are pinned and locked. “Latest stable” is resolved only through a reviewed dependency-update change, never dynamically during a build.

## Compatibility claims

Compatibility is advertised by explicit level:

- **F0 format inspect:** validate version-47 database headers, primitive serialization, page references, and geometry. WAL is not part of F0.
- **W0 WAL read:** parse and validate a `v0.21.1` WAL without mutating durable files. This does not imply replay/recovery or shadow support.
- **F1 benchmark read:** read the catalog, node columns, CSR, visibility, and types required by the benchmark.
- **I0 functional indexes:** provide correct read-only primary/equality/range indexes, including explicitly disclosed in-memory rebuilds.
- **F2-HASH native hash read:** consume the supported native primary-hash index layout directly.
- **F2-ART native ART read:** consume the supported native ART index layout directly.
- **Q1 query read:** execute the declared read-only Cypher subset against a clean database.

The project must never claim unqualified “binary compatible.” Pending WAL/shadow recovery, checkpoints, and writes are placeholders until separately implemented.

## Placeholder policy

A placeholder consists of the correctly located public contract, semantic documentation, support-status metadata, and a deterministic `UnsupportedFeatureException`. A placeholder must not allocate durable IDs, mutate files, return empty data, or guess a binary layout. `EXPLAIN`, CLI errors, and compatibility reports identify the exact unsupported contract.

## Ordered changes

| Stage | Change | Benchmark deliverable |
|---:|---|---|
| 1 | `01-establish-project-baseline` | Reproducible build, pinned workload/schema, feasibility spike, native tag fixture/oracle tooling |
| 2 | `02-mirror-ladybug-contracts` | Native-shaped Java package/contracts and explicit placeholders |
| 3 | `03-read-native-format` | Version-47 primitive/header/page inspection |
| 4 | `04-read-native-wal` | Read-only WAL framing/checksum/transaction inspection |
| 5 | `05-build-vector-memory-model` | `ValueVector`/`DataChunk`/selection/off-heap ownership |
| 6 | `06-read-catalog-and-metadata` | Benchmark catalog/table/storage metadata |
| 7 | `07-read-node-columns` | Required node types, visibility, compression, projected scans |
| 8 | `08-add-byte-string-kernels` | UTF-8 byte views and mandatory ASCII SIMD fast paths |
| 9 | `09-read-csr-relationships` | Directional packed relationship expansion |
| 10 | `10-add-index-subsystem` | Functional indexes, with native index loading when supported |
| 11 | `11-add-cypher-parser` | Copied/attributed grammar and benchmark syntax AST |
| 12 | `12-add-binder-and-functions` | Catalog binding, types, nullability, benchmark functions |
| 13 | `13-add-logical-planner` | Native-shaped query graph/logical plans |
| 14 | `14-prepare-logical-plans-for-optimization` | Checkpoint plan validation, copy-on-write rewrites, cost/cardinality side tables, public plan assembly, SIP/top-k/index-lookup/semi-mask plan shape |
| 15 | `15-tighten-vector-memory-hot-paths` | Owner-level arenas, writable selections, validated batch views, no per-row objects, allocation budgets |
| 16 | `16-optimize-native-read-paths` | Bounded page reuse, batched CSR headers, direct decode into vectors, snapshot-boundary WAL checks |
| 17 | `17-add-graph-optimizer` | Pushdown, join/expand order, factorization, SIP, specialized rewrites |
| 18 | `18-add-scalar-expression-engine` | Independent scalar semantic oracle |
| 19 | `19-add-physical-pipeline-runtime` | Native-shaped physical operators and X100 pipelines |
| 20 | `20-add-id-hash-join-and-semi-masks` | ID-keyed hash join build/probe and semi-mask SIP |
| 21 | `21-add-generated-simd-stages` | Query-specific Janino fusion and manual SIMD |
| 22 | `22-add-benchmark-query-operators` | Distinct/group/top-k/existence behavior needed by all 30 queries |
| 23 | `23-add-shell-and-differential-validation` | Java shell and Python native-oracle fuzzing |
| 24 | `24-run-ldbc-benchmark` | Warm/cold wall-time and peak-RSS comparison |

Stages are ordered for a weaker implementation model. A later change may rely only on accepted behavior from earlier changes.

Stages 14–16 and 20 were inserted after stage 13 was archived, following a review of plan representation, hot-path allocation, and storage read costs. The earlier stages 14–20 were renumbered; archived documents keep their original numbers:

| Archived reference | Current stage |
|---|---|
| stage 14 (optimizer) | 17 |
| stage 15 (scalar expression engine) | 18 |
| stage 16 (physical pipeline runtime) | 19 |
| stage 17 (generated SIMD stages) | 21 |
| stage 18 (benchmark query operators) | 22 |
| stage 19 (shell and differential validation) | 23 |
| stage 20 (LDBC benchmark) | 24 |

## Cross-cutting invariants

- No native file is mutated by the initial implementation.
- Native binary behavior comes from `v0.21.1` source plus golden fixtures; prose loses when they disagree.
- Execution data remains byte/off-heap oriented. Java `String` is an API/TUI-boundary object, not an inner-loop representation.
- Native-shaped classes are the control model, but execution data/offset/validity buffers use the Arrow-compatible physical layout directly; Arrow result publication does not trigger a format conversion.
- Internal IDs are logically presented as `(tableId, offset)`, decoded from native AoS order `(offset, tableId)`, and stored in execution as named struct-of-arrays buffers unless a fixture-tested operator requires otherwise.
- Scalar execution is the semantic oracle and complete fallback for every implemented generated operation.
- Graph-native CSR, dense internal IDs, selection vectors, multiplicity, packed expansion, factorization, indexes, and SIP remain first-class.
- Code generation occurs after bind, logical optimization, physical planning, and pipeline cutting.
- Generated classes contain no user text, raw addresses, storage state, or query-buffer ownership.
- Correctness gates performance. Any mismatched result invalidates the corresponding benchmark sample.
