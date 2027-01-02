# Ladybug4j OpenSpec roadmap

Ladybug4j is a pure-JVM, read-only graph query engine for Cypher with pluggable storage. Native Ladybug databases written by tag `v0.22.1` (storage version 49) are its first storage provider, and native Ladybug is its reference oracle: for the format, and for semantics that native gets right. One kernel definition feeds both a build-time generated interpreter and query-specific fused stages compiled at run time, and execution tiers between them adaptively, the way the JVM itself tiers code. Where measurements justify it, the same machinery reaches into operators that native keeps closed: kernels inside CSR extend, and state-carrying recursive expansion for temporal graphs. A companion Python package embeds the JVM, provides a TUI, and receives results as Arrow.

Product requirements that shape every change: no native code in the engine and a small dependency footprint (the engine's own classes are about 8 MB; the native Ladybug Java binding is a 31-32 MB jar of native libraries for four platforms); a narrow public API; extension through a public SPI that the built-in implementations use themselves.

Capabilities are claimed in `support-matrix.json`, never as an unqualified statement. Features not yet implemented remain explicit placeholders that fail with a stable unsupported-feature diagnostic; they never silently emulate different semantics.

History: 182 changes were implemented between 2026-10-12 and 2026-12-10, first as a port aiming at native read-path parity, then with code generation as the research thesis. On 2026-12-10 the maintainer reset the direction (change 001): pluggable storage (icebug-disk and Apache GraphAr after the native provider, Lance to be decided), a public SPI for storage, functions and optimizer rules, several native storage versions through pinned format profiles, a smaller public API, Arrow and Parquet type breadth including spatial graphs, and plans beyond native that play to fusion and code generation. Graph algorithms (former drafts 200-204) and the LDBC parity gate (former 155) were dropped. The archived change documents were compacted into `openspec/history/`: `changes.md` indexes every change, `decisions.md` keeps the decisions that still explain the code, `measurements.md` keeps the measurement tables worth having.

## Research thesis

Ladybug4j tests whether a JVM engine whose execution is generated from one kernel definition can match a native graph engine where engines are already tuned, and beat it where they are not, while staying portable and small. Native Ladybug `v0.22.1` on the same machine and data is the reference. Three goals, in this order (maintainer direction 2026-12-13):

1. **Parity on popular benchmarks, warm JVM:** geomean Ladybug4j/native <= 1.0 on LDBC and LSQB at the scales and worker counts of change 005 (change 007).
2. **Wins outside them:** find and prove the areas where code generation, fusion and more aggressive optimization win: hub extends with sparse filters, deep expressions, DECIMAL and INT128 math, temporal, boolean, strings (scenario workloads of change 006, mechanisms of changes 009 and 013-1..013-5). Join-heavy suites are where every engine is already overfitted; little outside them has been measured, by native or by us.
3. **A plugin shop:** storage providers, optimizer rules, functions and execution flags are all plugins behind public SPIs, and the built-ins (the native Ladybug provider, the in-memory sources, the built-in rules and functions) are the first plugins, dog-fooding those SPIs. Every rule or flag that pays on some scenarios and not on others is an opt-in catalog entry with its evidence, bundled into presets (changes 016, 017, 018, 019, 333, 325); further storage formats, types and plan alternatives arrive as shop entries.

Code generation never receives credit for an algorithmic or data-structure win; ablations attribute every gain.

Where the evidence stands (all from AWS `c7i.4xlarge` sessions with deep CPU idle states disabled, mostly one host type; ratios are Ladybug4j time over native time, below 1 is faster; tables in `openspec/history/measurements.md`):
- **Join-heavy after change 007 (2026-12-15, 4 rounds, data group = native >= 2 ms):** LDBC data group 0.99 / 0.60 / 0.73 at 1 / 4 / 8 workers at SF1, 0.83 / 0.70 at 4 / 8 at SF10 (all queries 1.16 / 0.81 / 0.66 and 0.86 / 0.75); LSQB 1.33 / 1.26 / 1.23. Left above 2x: LSQB q4 and q8 at every worker count (012 closed neutral; draft 043), LDBC q17 and q19 at SF10, which grow with scale with q07 and q27 (strings, 009).
- **Join-heavy (LDBC SF1, change 150.0, before changes 136-142):** 1.55 at 1 worker, 1.00 at 4, 0.86 at 8, 0.67 at 16; SF10 1.34 at 1 worker. Queries q03 and q09 (point lookups growing with data), q17 and q19 stay 3-6x slower at every scale. LSQB q2/q4 are 1.6-2.6x slower; LSQB q5-q9 were never measured against native on AWS. Throughput under load is 0.55-0.72 of native with 2x native p99.
- **Predicate- and time-heavy (temporal class A, change 151 ablation):** 0.32-0.48 of native warm; code generation earns 16-22 % of it, the time-ordered adjacency about 20 % on narrow windows. Time-respecting paths (class C) run at 0.02-0.11 of native, entirely from the change-150 algorithm. Fused CASE-score extends run at 0.29 of the interpreter.
- **Neutral or behind:** code generation is neutral on LDBC, LSQB, fan-out and typed filters; cold start is 6.8x native (4.7x with a JDK AOT cache that is not shipped yet).
- **Caveats:** most gates used one or two forks per cell, one CPU type, tuned idle states and LDBC parameters that return empty results for 21 of 30 queries at SF0.1. Change 005 re-measures on a broader matrix before any of these numbers backs a new rule.

Accepted outcomes:
- **Change 104** (2026-11-02): fused plain Java beats the tuned interpreter by 1.4-2.2x at expression depth >= 4 in steady state; per-query compilation repays only after long runs, so the build-time generated kernels are the hot path for short queries (now tiered by 200 ms of measured interpreted time, change 151.2); Vector API code only in kernels with a decision record; execution chooses kernel loops per batch from exact batch facts, not from estimates.

To revisit (maintainer decision 2026-12-13):
- **Legacy change 151** (proposed 2026-11-28, a truncated gate built from earlier sessions): the class A, class C and not-claimed results above. It is re-measured on the change 005 matrix: classes A and B in 005's first session (interpreted 0.63, adaptive 0.48 of native at 1 worker), class C and the mechanism ablation in draft 324. Whatever the verdict, its mechanisms stay available: the time-respecting rewrite stays on by default (an algorithmic win); the time-ordered adjacency (its gain is on narrow, sparse time windows; it already switches on only below a selectivity threshold) and generated temporal regions become opt-in optimizer rules (change 016) if they lose as defaults, as the generated top-k stage did.

## Document authority

OpenSpec is the single source of rules. The main specs under `openspec/specs/` (requirements with BDD scenarios) are the normative constraints of the project; this roadmap fixes target, order and cross-cutting invariants; active change proposals under `openspec/changes/` define the next work. `openspec/history/` and human documentation under `docs/` are explanatory and never normative. `docs/not-for-humans/` holds the few maintainer-approved documents that cannot be requirements with scenarios; its `INDEX.md` lists each one. Native behaviour (enum values, metadata, codecs, indexes, file layouts) is validated against tag `v0.22.1` and golden fixtures; native defects are recorded in `fixtures/native-v49/provenance/upstream-defects.md` and not copied.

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
├── codegen         # StageIR, ClassFile bytecode emitter, generated SIMD helpers (Java divergence)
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
                                                               └─ StageIR → scalar fallback or fused ClassFile/Vector API stage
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
- Apache Arrow Java: 19.0.0, only in the optional `arrow` adapter module, the benchmark tool and tests (the engine produces Arrow C Data and Arrow IPC itself)
- FlatBuffers Java: 25.2.10 (spill-file IPC messages)
- ANTLR: 4.13.2
- Initial platform: little-endian x86-64 Linux/POSIX
- Python package: CPython 3.11+, JPype (in-process JVM), pyarrow, Textual; versions pinned in `python/` lockfiles
- Valhalla (JEP 401) is not adopted: change 010 found no data-sized use (public value arrays do not flatten entries above 32 bits; flat arrays would be ungoverned heap) and one candidate, small records returned across calls, once JEP 401 is final in an LTS
- First storage provider and reference oracle: Ladybug tag `v0.22.1`, storage version 49 (further storage versions through format profiles, change 319)
- Original Ladybug4j code license: Apache-2.0 OR WTFPL version 2, at the user's option (maintainer decision of 2026-12-26)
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

These levels describe the native provider. Change 017 replaces them, for providers in general, with capability descriptors (scans, adjacency, native indexes, statistics, visibility, pruning).

## Placeholder policy

A placeholder consists of the correctly located public contract, semantic documentation, support-status metadata, and a deterministic `UnsupportedFeatureException`. A placeholder must not allocate durable IDs, mutate files, return empty data, or guess a binary layout. `EXPLAIN`, CLI errors, and compatibility reports identify the exact unsupported contract.

## Rules: source of truth and contradictions

- The main specs (`openspec/specs/**/spec.md`) are the binding constraints. A requirement with its scenarios is enough to define a constraint; rules that cannot be checked by a scenario belong in `AGENTS.md` (working process) or in this roadmap (target and order), not in `docs/`.
- When an agent finds a contradiction between a request, a proposal, a main-spec requirement, `AGENTS.md`, code, or pinned native behavior, it stops before implementing, and escalates to the maintainer with the conflicting texts quoted and a recommended resolution. It never picks the convenient interpretation silently.
- A change that alters a constraint does so through a spec delta (`ADDED`/`MODIFIED`/`REMOVED` requirements) and is synced into the main specs at archive time. Main specs are not edited outside a change except for maintainer-directed corrections.

## Change order

Changes run strictly one at a time, in the order of this table. The table is the execution order; ids are stable identifiers. A change may rely only on the implemented baseline (`openspec/history/changes.md`) and on changes earlier in this table. New changes receive the next free number (553 or higher), are named as `AGENTS.md` defines (`<number>-<type>-<label>-<subsystems>-<description>`), and are inserted by the maintainer. Implemented changes are not listed here: archiving writes their row to `openspec/history/changes.md` and their decisions to `openspec/history/decisions.md`, then deletes the change directory.
Ordered on 2026-12-26 (maintainer) around this sequence: A finish the modular core (public SPIs that the built-ins use); B remote storage (byte sources for S3, HDFS and Ozone, with the local source on the same SPI); C a Bolt result sink beside the Arrow one; D a small Bolt server (core plus the Bolt plugin) and multi-client performance and memory budgeting; E the benchmark as a separate project with standard and own workloads, a newer native release, and the gaps they find; F a competitor matrix at SF 0.1, 1 and 10; G further formats (Parquet, GraphAr, icebug-disk, Lance) and types.

Ids: the open changes were renumbered from 301 on 2026-12-26, so that they cannot be confused with the three-digit ids of implemented changes (001-140, 200, 201, indexed in `openspec/history/changes.md`). Earlier draft ids map as: 150 -> 301, 143 -> 302, 033 -> 303, 146 -> 304, 145 -> 305, 142 -> 306, 157 -> 307, 202 -> 308, 203 -> 309, 156 -> 310, 152 -> 311, 205 -> 312, 204 -> 313, 206 -> 314, 163 -> 315, 148 -> 316, 025 -> 319, 026 -> 320, 027 -> 321, 141 -> 322, 029 -> 323, 021 -> 325, 022 -> 326, 024 -> 327, 023 -> 328, 162 -> 329, 153 -> 330, 155 -> 331, 154 -> 332, 020 -> 333, 028 -> 334, and the unplaced 031 -> 335, 147 -> 336, 149 -> 337, 151 -> 338, 159 -> 339, 160 -> 340, 161 -> 341. Drafts 035 and 036 were folded into 324 and 318; draft 032 (query test harnesses) was dropped. Ids without a leading zero (01-161 and dotted forms such as 104.5) remain the legacy ids of the first 182 changes, cited as `legacy 104.5`. Every follow-up a change hands on becomes a draft stub in the same change and is listed here.

| # | Change | Milestone |
|---|---|---|
| 317 | `317-move-benchmark-to-separate-project` | E benchmarks |
| 318 | `318-add-benchmark-workloads` | E benchmarks |
| 319 | `319-add-native-format-profiles` | E benchmarks |
| 406 | `406-perf-runtime-main-parser-python-ship-an-aot-cache-and-a-prepare-phase-table` | E benchmarks: performance |
| 324 | `324-run-competitor-matrix` | F matrix |
| 325 | `325-add-optimization-catalog-and-presets` | F matrix |
| 326 | `326-add-parquet-reader` | G formats |
| 327 | `327-add-graphar-provider` | G formats |
| 328 | `328-add-icebug-disk-provider` | G formats |
| 329 | `329-prototype-pure-java-lance-reader` | G formats |
| 330 | `330-add-arrow-in-memory-provider` | G formats |
| 331 | `331-let-providers-choose-node-group-geometry` | G formats |
| 332 | `332-measure-provider-read-paths` | G formats |
| 333 | `333-add-extension-types-and-arrow-breadth` | G formats: types |
| 334 | `334-add-spatial-types-and-functions` | G formats: types |

Each draft lists the revisit candidates the 2026-12 audit found for its area: decisions rejected on parity grounds or on narrow measurements, and follow-ups that earlier changes left as free text.

Unplaced drafts (the maintainer places them in the order table): `335-slim-native-fixtures`, `336-assess-android-and-native-image`, `337-accept-little-endian-64-bit-platforms`, `338-feat-execution-optimizer-function-add-cost-profiles-and-expression-rules`, `339-generate-and-fuse-plugin-function-kernels`, `340-add-run-time-table-functions`, `341-add-plugin-rewrite-functions`.

- From change 302 (2026-12-26): `344-remove-class-mirror-support-entries`.
- From change 303 (2026-12-26): `345-split-hot-classes-under-measurement`.
- From change 307 (2026-12-26): `346-add-remote-read-ahead-and-async-waits`.
- From change 309 (2026-12-26): `347-add-kerberos-and-failover-to-hadoop-sources`, `348-add-neo4j-cypher-compatibility`.
- From change 305 (2026-12-26): `349-drop-power-of-two-allocation-rounding`.
- From change 310 (2026-12-26): `350-gate-index-rebuild-retries-on-whole-rebuild-bytes`.
- From change 311 (2026-12-26): `351-measure-result-format-encoding`.
- From change 313 (2026-12-26): `352-add-map-query-parameters`, `353-add-bolt-4-4-and-gql-status`.
- From change 314 (2026-12-26): `354-add-server-auth-backends-and-authorization`, `355-add-server-websocket-databases-and-image`.
- From change 315 (2026-12-26): `356-add-fair-and-io-scheduling-modes`.
- From the server measurement after change 315 (2026-12-26): `357-batch-bolt-record-writes`.
- From the Arrow Flight request (2026-12-26): `358-encode-results-as-arrow-ipc`, `359-add-arrow-flight-sql-endpoint`, `360-add-http-cypher-endpoints`, `361-add-python-remote-connection`.
- From change 320 (2026-12-27): `368-add-interval-aggregates-and-negation`, `370-add-non-deterministic-functions`, `371-type-literals-and-floating-extrema-without-native-rules`, `374-add-unicode-profiles`.
- From change 321 (2026-12-27): `376-add-field-wise-and-nested-join-keys`, `379-add-subqueries-in-optional-where-lambdas-and-order-by`, `380-narrow-hash-key-encodings`.
- From change 372 (2026-12-27): `393-add-array-values-and-array-math`.
- From change 373 (2026-12-27): `394-unify-the-date-upper-bound`.
- From change 387 (2026-12-27): `395-reuse-recursive-runtimes-and-build-degrees-lazily`.
- From the maintainer's fuzzing request (2026-12-28): `404-fuzz-through-bolt-with-graphfuzz`.

Codegen block, in the order of work (maintainer's InkFuse, Dynamic Blocks and shadow-execution requests, change 420, the SystemML paper review and the reviews of 411-6/411-7, 2026-12-28/29; order set 2026-12-29; drafts consolidated on 2027-01-01 at the maintainer's request: 411-15 and 510 merged into 411-14, 511 into 411-12, 476 into 446): `411-33-perf-execution-processor-storage-skip-work-that-does-not-reduce-rows` (audited 2027-01-02: steps 1-4 closed; builds one mechanism, a top-k's first boundary set early).

Exception for the codegen block (maintainer, 2026-12-30): to keep AWS use small, consecutive 411-N changes and the related drafts 446 and 478 may be implemented in order on top of each other and gated together in one AWS session (stacked trees, shared base and interpreted cells); each change still reports its own head/base result and is archived in order.

Small-fix batch for a parallel worktree (maintainer's request, 2026-12-30): small, independent correctness fixes and trivial planner gaps that need no AWS gate, done in a separate worktree beside the codegen block (as 438-441 are), one change at a time in this order, each archived on its own: `454`, `456` (items 1, 2 and 5; items 3 and 4 moved to 423 in the consolidation of 2027-01-01); then `448` once 441 is merged.

The batch does not change `codegen` stage selection, the `benchmark` module or the `benchmark/perf-harness` spec, which the codegen block changes.

- From change 411-14 (2027-01-01): `520-chore-codegen-processor-verify-generated-stages-on-sampled-batches` (the shadow thread as a differential check).
- From change 423 (2027-01-02): `548-perf-execution-planner-seed-key-lookups-from-collected-lists` (ic12's `tag.id IN tags`, after draft 456 item 1), `549-perf-execution-optimizer-planner-join-on-computed-keys-and-orient-one-row-sides` (#1625 equi-joins on keys that cannot raise; one-row cross-product build side).
- From change 424 (2027-01-02): `550-perf-execution-processor-planner-collect-flat-tuples-in-batches` (ic5's collect runs on 51,204 single-row flat tuples; the join key `[otherPersons, forum._ID]` that `forum._ID` determines).
- From change 425 (2027-01-02): `551-perf-execution-main-binder-parser-share-plans-across-equivalent-texts` (normalized keys and literal lifting; a planned form's column names and error sources belong to its text).
- From change 429 (2026-12-28), draft 430 closed as preempted on 2027-01-01: `529-perf-execution-processor-optimizer-main-replan-above-finished-builds` (adaptive query execution beyond one-row results: re-planning within the execution above finished builds; postponed by the maintainer until a proper benchmark gate).
- From the maintainer's benchmark run of 2026-12-29: `432-perf-execution-optimizer-planner-price-intersections-against-closing-joins` (custom/cycles under change 428's credit; masked intersection builds credited on 2027-01-02, awaiting the benchmark-project gate).
- From change 432 (2027-01-02): `552-perf-execution-optimizer-planner-count-probe-keys-and-drop-to-one-intersect-builds` (sc4's SIP probe counted as join keys; LSQB q2's to-one intersection build; the intersection cost audit).
- From change 436 (2027-01-01): `525-perf-execution-processor-memory-sort-runs-without-per-buffer-arenas` (with a spill directory, sort runs in spillable scopes pay per-buffer arena checks in the radix sort: a large top-k ran 2.6x its in-memory time with room to spare).
- From change 399 (2027-01-01): `526-perf-execution-processor-optimizer-skip-path-masks-by-run-time-facts` (wide paths pay about 6% for a path mask that filters nothing; a short path through a hub still decodes the hub's relationships for its build).
- From the spill-suite analysis against DuckDB (2026-12-29): `434-keep-vectors-into-cross-group-aggregates-and-sorts`, `435-partition-hash-aggregates-by-key-hash`.
- From change 438 (2026-12-30): `474-perf-execution-processor-optimizer-scatter-variable-width-to-one-properties` (variable-width properties, pushed predicates and OPTIONAL in to-one extensions).
- From change 439 (2026-12-30): `475-perf-execution-optimizer-planner-unroll-short-ranged-walks` (custom/temporal c04-c09 ctl).
- From the maintainer's question about flat edge scans (2026-12-30): `443-filter-relationship-columns-before-decoding-neighbours` (late materialization and zone maps in relationship scans; custom/temporal a11-a13).
- From change 450 (2026-12-31): `485-correlate-subqueries-on-null-outer-values` (a null outer value never correlates: `COUNT { ... coalesce(x, 11) }` is 0 for `x` NULL), `484-cast-properties-per-table-in-multi-table-scans` (a property stored as INT32 and INT64 in two scanned tables is unsupported; native casts per table).
- From change 449 (2026-12-31): `481-add-list-search-kernels-for-every-element-type` (IN and list_position over DOUBLE, FLOAT, INT128, UUID, small and unsigned integers), `482-cast-struct-values-by-field-name` (run-time struct casts by field name; UNION type combination).
- From change 451 (2026-12-30): `480-perf-execution-optimizer-planner-skip-joins-over-empty-results` (a later part joined over a folded empty result still runs its build side).
- From change 459 (2026-12-31): `483-run-several-statements-in-one-query` (native runs several statements in one query text; Ladybug4j rejects them with `LBJ-main-multi-statement`).
- From the merge of main into the codegen block (2026-12-31): `491-chore-repo-expression-empty-generated-kernel-sources` (the kernel generator leaves sources of removed kernels in its output directory; an incremental build then fails to compile).
- From the audit of 411-8 (2027-01-01): `509-perf-execution-storage-hoist-segment-checks-out-of-decode-loops` (segment bounds and alignment checks hold about a fifth of bit-packed predicate decode samples).
- From change 396 (2026-12-31): `507-feat-cypher-binder-function-cast-list-elements-at-run-time` (a list whose elements need a run-time cast, `CAST([p.ID] AS STRING[])` or `list_to_string(',', [p.ID])`, still fails with `LBJ-binder-unsupported-casts`); native's STRING typing of a property that differs across labels is added to `484-cast-properties-per-table-in-multi-table-scans`.
- From change 410 (2026-12-31): `432-perf-execution-optimizer-planner-price-intersections-against-closing-joins`, which absorbed draft 487 (LSQB q2's intersect build over `Message_hasCreator_Person` forward holds one entry per list; without intersections q2 ran 0.80x at 8 workers), `488-fix-dataset-downloads-and-the-canonical-tree-sync` (LDBC downloads answer 403 to Python's default user agent; `remote.sh sync` of the canonical tree makes `.build-cache` a self-symlink).
- From change 486 (2027-01-02): `539-perf-execution-optimizer-planner-correct-correlated-domain-cap-choices` (uncapped domains win ic10 0.03x, ic14 0.17x, ic1 0.39x and lose is2 14x, bi07 6.6x, bi5 2.5x against the masked cap), `540-chore-benchmark-benchmark-checksum-list-columns` (the runner's result checksum rejects list columns).
- From change 415 (2026-12-31): `492-perf-execution-planner-optimizer-sample-correlations-under-degree-moments` (lsqb-q8 under `DegreeMomentEstimates` and `NegatedEdgeDensity` is still 1.11x the default; its negated edge keeps 0.83, not independence's 0.9999).
- From the degree-moments rerun gate (2026-12-31, maintainer request to turn the moment rules on) and change 494 (2027-01-01): `492-perf-execution-planner-optimizer-sample-correlations-under-degree-moments`, which absorbed draft 505 (q3 1.5x under moments, 0.42x with `ClosureSampleEstimates`; ship them together or fix moments alone).
- From the phrasing probe (2026-12-31, maintainer request for a planner stress test by equivalent rewrites of the corpus queries): `500-chore-benchmark-benchmark-main-stress-planner-with-phrasings-and-shapes` (catalog, plan-stability test with a shrinking allowlist, phrasing workload).
- From change 506 (2027-01-01): `531-bug-runtime-memory-storage-page-cache-starved-by-retained-results` (closed result bytes retained by concurrent streams leave the page cache no block under a small budget; needs a decision on "Evictable pools are capped and never wait").
- From the benchmark analysis of 2027-01-02 (ladybug4j 53a9826, maintainer request): `542-bug-runtime-processor-memory-bound-join-passes-without-room` (spill-suite j1/j2 heap OOM: 2.7M pass records when the room is 0), `543-bug-api-main-bolt-read-adaptive-prefix-over-bolt` (bi1, bi4, ic12 fail over Bolt; ts6 DateTime struct to attribute), `544-perf-execution-planner-binder-prune-relationship-pairs-by-endpoint-labels` (LSQB q1 145x on multi-pair tables: label filters stop the chain count), `545-perf-runtime-processor-spread-fan-out-from-tiny-sources` (one-row sources that expand stay on one worker), `546-perf-execution-planner-processor-cut-point-lookup-fixed-cost` (FinBench and short reads 4x relate), `547-chore-benchmark-processor-function-attribute-sf1-analytic-gaps` (s3, d3, decimal and temporal aggregates 6-37x duckpgq).
- From change 530 (2027-01-02): `532-chore-runtime-graph-storage-stabilize-two-allocation-tests` (`BidirectionalShortestSearchTest.runsAllocateNoHeapPerEdge`, 795 bytes per run on the large graph and 0 on the small one, and `NodeDegreeMomentsTest.aPassAllocatesNothingPerNode`, a 43 KB pass constant varying by more than the tolerance, fail in `slowCheck`).
- From 503 (2027-01-01): `508-perf-execution-planner-canonical-join-order-ties` (equal-cost ties, equal-cost gating and retention still follow pattern order; a variable-name tie order changed 16 tests; ic12 reversed estimates).
- From change 446 (2027-01-01): `528-perf-codegen-codegen-trim-the-adaptive-cost-per-execution` (LDBC q28: about 30 µs of adaptive cost on a 160 µs query at 1 and 2 workers).
- From change 521 (2027-01-01): `533-perf-codegen-function-carry-infallible-two-word-results` (128-bit `FLOOR`, `CEIL` and decimal-to-`INT128` casts still divide once per result word).
- From change 518 (2027-01-02): `535-perf-codegen-codegen-write-computed-string-results` (string results from columns or functions, such as `COALESCE`, `LOWER`, `CONCAT`, still keep a region scalar).
- From change 411-33 (2027-01-02): `534-perf-execution-storage-processor-narrow-instead-of-compacting-owned-predicates` (an owned extend predicate that drops a few rows of a wide window compacts every decoded slot; released it ran 0.68x).
- From the audit of upstream LadybugDB issues against ladybug4j (2026-12-30): `448-bug-cypher-planner-binder-processor-fix-optional-match-over-bound-nodes`, `452-perf-execution-binder-planner-skip-subqueries-for-decided-rows`, `454-fix-temporal-parsing-casts-and-date-parts`, `455-perf-execution-function-processor-hash-wide-keys-and-probe-lists`, `456-perf-execution-optimizer-binder-plan-key-lookups-and-literal-casts`, `457-perf-execution-optimizer-fix-range-and-left-join-estimates`.
- From the maintainer's request against committed binaries (2026-12-30): `489-generate-native-fixtures-instead-of-committing-binaries` (one decision for every committed binary; absorbs the open items of 335).
- From change 460 (2026-12-30): `477-reuse-write-views-of-nested-child-domains` (string leaves of nested columns allocate a write view per run at scattered rows).
- From the maintainer's research on a Neo4j Community analytical plugin (2026-12-30; the plugin is a separate GPLv3 project, these are the generic core changes it needs): `461-fetch-properties-by-id-in-the-storage-spi`, `462-fetch-properties-late-by-measured-cost`, `463-describe-provider-access-costs-to-the-optimizer`, `464-bind-nodes-with-several-labels`, `465-add-a-neo4j-cypher-semantics-profile` (after 348), `466-run-the-engine-inside-a-foreign-jvm-host`, `467-refresh-provider-snapshots-and-overlay-topology-changes`, `468-add-zoned-and-nanosecond-temporal-values-and-points`.
- From the review of lance-csr issues and pull requests #324-#358 (2026-12-30): `469-perf-execution-optimizer-processor-count-optional-neighbours-by-degree`, `470-perf-execution-optimizer-graph-planner-push-path-conditions-into-recursive-search`, `472-perf-execution-processor-graph-optimizer-share-relationship-predicate-results` (measure first); the robustness shape workload (former draft 473) is part of `500-chore-benchmark-benchmark-main-stress-planner-with-phrasings-and-shapes`.
- From change 402 (2026-12-28), in 402's place in the order table: `406-perf-runtime-main-parser-python-ship-an-aot-cache-and-a-prepare-phase-table` (the cold-start part of 402).

Removed on 2026-12-11: `143-add-planning-time-budget` (its measured problem, cold prepare, moved to 323), `155-measure-ldbc-parity-gate` (parity gate retired; per-query attribution moved to 005), `159-plan-relation-predicates-across-groups` (candidate C3 of 013-4), `200`-`204` (graph-algorithm framework, projected graphs, PageRank/WCC, SCC/k-core/Louvain, layout view).

Parked (no change exists; reconsider only by maintainer decision): writes; WAL replay (change 71 decided to require a checkpointed database); an Arrow Flight server; FTS and vector-index extensions; concurrent reading of a database a native process is writing; a JGraphT adapter; Android (needs a buffer layer without `java.lang.foreign` and no run-time class definition).

## Cross-cutting invariants

- No native file is mutated by the initial implementation.
- Native binary behavior comes from `v0.22.1` source plus golden fixtures; prose loses when they disagree. Native semantic defects are recorded, not copied.
- Execution data remains byte/off-heap oriented. Java `String` is an API/TUI-boundary object, not an inner-loop representation.
- Native-shaped classes are the control model, but execution data/offset/validity buffers use the Arrow-compatible physical layout directly; Arrow result publication does not trigger a format conversion.
- Internal IDs are logically presented as `(tableId, offset)`, decoded from native AoS order `(offset, tableId)`, and stored in execution as named struct-of-arrays buffers unless a fixture-tested operator requires otherwise.
- Every operation has one definition. Until change 105, scalar execution is the semantic oracle and complete fallback for every implemented generated operation. From change 105 on, the row reference evaluator is the semantic oracle, the build-time generated kernels are the complete fallback, and fused stages come from the same emitter.
- Graph-native CSR, dense internal IDs, selection vectors, multiplicity, packed expansion, factorization, indexes, and SIP remain first-class.
- Code generation occurs after bind, logical optimization, physical planning, and pipeline cutting. A CSR extend MAY run one borrowed generated kernel on its own neighbor batch once a change with its own requirement, tests and gate introduces it (change 135.2's kernel was reverted; changes 135.16 and 135.21 measure it again); it still ends a generated block and stays a visible operator. From change 107 on, a region may switch from interpreted to compiled at a worker's morsel boundary, never inside a morsel.
- Generated classes contain no user text, raw addresses, storage state, or query-buffer ownership.
- Correctness gates performance. Any mismatched result invalidates the corresponding benchmark sample.
- Performance claims are relative to native Ladybug `v0.22.1` and to the same tree in the same session, on the same machine and data, measured through the change 102 runner (Ladybug4j) and the change 103 runner (native), with the exact scope recorded (host and CPU type, idle states, scale, workers, forks, warm or cold).
- Vector API kernels and generated-stage coverage exist only with a decision record in `docs/not-for-humans/kernel-decisions.md` (change 124.9 and later) that shows a measured win over plain Java; multi-flavor kernels and multi-variant stages select per batch or per morsel from exact batch facts and from known facts (measured on earlier batches, morsels or executions of the same stage), never per row.
- Every engine-owned byte that scales with data (pages, operator state, exported results, rebuilt indexes, projected graphs, algorithm state) is leased from the database `MemoryManager`. Spilled state uses Arrow IPC only; there is no object serializer.
- Cross-cutting facts (types and their support level, native format constants, padding, codecs, limits) live in the human-owned contract surface. Behavioral switches over contract enums and sealed types are exhaustive with no `default`.
- Semantic behavior is pinned by self-contained unit tests; native-captured expectations are reserved for format, storage, and a small compatibility suite.
