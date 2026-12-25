# Ladybug4j OpenSpec roadmap

Ladybug4j is a pure-JVM, read-only graph query engine for Cypher with pluggable storage. Native Ladybug databases written by tag `v0.22.1` (storage version 49) are its first storage provider, and native Ladybug is its reference oracle: for the format, and for semantics that native gets right. One kernel definition feeds both a build-time generated interpreter and query-specific fused stages compiled at run time, and execution tiers between them adaptively, the way the JVM itself tiers code. Where measurements justify it, the same machinery reaches into operators that native keeps closed: kernels inside CSR extend, and state-carrying recursive expansion for temporal graphs. A companion Python package embeds the JVM, provides a TUI, and receives results as Arrow.

Product requirements that shape every change: no native code in the engine and a small dependency footprint (the engine's own classes are about 8 MB; the native Ladybug Java binding is a 31-32 MB jar of native libraries for four platforms); a narrow public API; extension through a public SPI that the built-in implementations use themselves.

Capabilities are claimed in `support-matrix.json`, never as an unqualified statement. Features not yet implemented remain explicit placeholders that fail with a stable unsupported-feature diagnostic; they never silently emulate different semantics.

History: 182 changes were implemented between 2026-10-12 and 2026-12-10, first as a port aiming at native read-path parity, then with code generation as the research thesis. On 2026-12-10 the maintainer reset the direction (change 001): pluggable storage (icebug-disk and Apache GraphAr after the native provider, Lance to be decided), a public SPI for storage, functions and optimizer rules, several native storage versions through pinned format profiles, a smaller public API, Arrow and Parquet type breadth including spatial graphs, and plans beyond native that play to fusion and code generation. Graph algorithms (former drafts 200-204) and the LDBC parity gate (former 155) were dropped. The archived change documents were compacted into `openspec/history/`: `changes.md` indexes every change, `decisions.md` keeps the decisions that still explain the code, `measurements.md` keeps the measurement tables worth having.

## Research thesis

Ladybug4j tests whether a JVM engine whose execution is generated from one kernel definition can match a native graph engine where engines are already tuned, and beat it where they are not, while staying portable and small. Native Ladybug `v0.22.1` on the same machine and data is the reference. Three goals, in this order (maintainer direction 2026-12-13):

1. **Parity on popular benchmarks, warm JVM:** geomean Ladybug4j/native <= 1.0 on LDBC and LSQB at the scales and worker counts of change 005 (change 007).
2. **Wins outside them:** find and prove the areas where code generation, fusion and more aggressive optimization win: hub extends with sparse filters, deep expressions, DECIMAL and INT128 math, temporal, boolean, strings (scenario workloads of change 006, mechanisms of changes 009 and 013-1..013-5). Join-heavy suites are where every engine is already overfitted; little outside them has been measured, by native or by us.
3. **A plugin shop:** storage providers, optimizer rules, functions and execution flags are all plugins behind public SPIs, and the built-ins (the native Ladybug provider, the in-memory sources, the built-in rules and functions) are the first plugins, dog-fooding those SPIs. Every rule or flag that pays on some scenarios and not on others is an opt-in catalog entry with its evidence, bundled into presets (changes 016, 017, 018, 019, 020, 021); further storage formats, types and plan alternatives arrive as shop entries.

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
- **Legacy change 151** (proposed 2026-11-28, a truncated gate built from earlier sessions): the class A, class C and not-claimed results above. It is re-measured on the change 005 matrix: classes A and B in 005's first session (interpreted 0.63, adaptive 0.48 of native at 1 worker), class C and the mechanism ablation in draft 035. Whatever the verdict, its mechanisms stay available: the time-respecting rewrite stays on by default (an algorithmic win); the time-ordered adjacency (its gain is on narrow, sparse time windows; it already switches on only below a selectivity threshold) and generated temporal regions become opt-in optimizer rules (change 016) if they lose as defaults, as the generated top-k stage did.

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
- Apache Arrow Java: 19.0.0
- ANTLR: 4.13.2
- Initial platform: little-endian x86-64 Linux/POSIX
- Python package: CPython 3.11+, JPype (in-process JVM), pyarrow, Textual; versions pinned in `python/` lockfiles
- Valhalla (JEP 401) is not adopted: change 010 found no data-sized use (public value arrays do not flatten entries above 32 bits; flat arrays would be ungoverned heap) and one candidate, small records returned across calls, once JEP 401 is final in an LTS
- First storage provider and reference oracle: Ladybug tag `v0.22.1`, storage version 49 (further storage versions through format profiles, change 025)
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

These levels describe the native provider. Change 017 replaces them, for providers in general, with capability descriptors (scans, adjacency, native indexes, statistics, visibility, pruning).

## Placeholder policy

A placeholder consists of the correctly located public contract, semantic documentation, support-status metadata, and a deterministic `UnsupportedFeatureException`. A placeholder must not allocate durable IDs, mutate files, return empty data, or guess a binary layout. `EXPLAIN`, CLI errors, and compatibility reports identify the exact unsupported contract.

## Rules: source of truth and contradictions

- The main specs (`openspec/specs/**/spec.md`) are the binding constraints. A requirement with its scenarios is enough to define a constraint; rules that cannot be checked by a scenario belong in `AGENTS.md` (working process) or in this roadmap (target and order), not in `docs/`.
- When an agent finds a contradiction between a request, a proposal, a main-spec requirement, `AGENTS.md`, code, or pinned native behavior, it stops before implementing, and escalates to the maintainer with the conflicting texts quoted and a recommended resolution. It never picks the convenient interpretation silently.
- A change that alters a constraint does so through a spec delta (`ADDED`/`MODIFIED`/`REMOVED` requirements) and is synced into the main specs at archive time. Main specs are not edited outside a change except for maintainer-directed corrections.

## Change order

Changes run strictly one at a time, in the order of this table (ordered on 2026-12-13 around the three goals of the thesis; ids follow that order). Numbers are stable identifiers; the table is the execution order. A change may rely only on the implemented baseline (`openspec/history/changes.md`) and on changes earlier in this table. New changes receive the next free number (043 or higher) and are inserted by the maintainer. Change ids are three digits from 001, renumbered on 2026-12-12 after the archive was purged; ids without a leading zero (01-161 and their dotted forms such as 104.5) are legacy ids of the changes indexed in `openspec/history/changes.md`, and new text cites them as `legacy 104.5`. Ids follow the execution order (renumbered on 2026-12-13). Renumbered and reordered on 2026-12-15 (maintainer: the memory-model changes, whose outcome may redesign the memory model, run before the public API and SPIs, which would freeze the surfaces they change): 029 -> 010, 027 -> 011, 036 -> 012, 018 -> 013, 010-017 -> 014-021, 019-025 -> 022-028, 026 -> 029, 028 -> 030, unplaced drafts 030-035 -> 031-036; history and proposals cite the new ids, except "order 001-028" in the 001 history row. The draft numbers of 2026-12-10/11 map as: 162-165 -> 001-004, 180 -> 005, 181 -> 009, 182 -> 029, 183 -> 030, 184 -> 011, 205 -> 010, 206 -> 008, 207 -> 013 (split on 2026-12-16 into 013-1..013-5; candidate ids C1-C49 kept), 166 -> 014, 167 -> 015, 168 -> 017, 169-172 -> 022-025, 173 -> 018, 174 -> 019, 175 -> 016, 176 -> 020, 177-179 -> 026-028. Every follow-up a change hands on becomes a draft stub in the same change and is listed here.

| # | Change | Milestone |
|---|---|---|
| 001 | `001-reset-roadmap-and-compact-specs` (archived 2026-12-13) | R reset |
| 002 | `002-split-test-tiers-and-fix-flaky-tests` (archived 2026-12-13) | R reset |
| 003 | `003-strip-narration-and-restructure-packages` (archived 2026-12-13) | R reset |
| 004 | `004-generate-per-type-kernel-families` (archived 2026-12-13) | R reset |
| 005 | `005-add-continuous-benchmark-matrix` (archived 2026-12-14) | M measure |
| 006 | `006-add-scenario-workloads-beyond-joins` (archived 2026-12-14) | M measure |
| 007 | `007-close-popular-benchmark-gaps` (archived 2026-12-15) | G1 parity |
| 008 | `008-retain-operator-state-across-executions` (archived 2026-12-15) | G1 parity |
| 009 | `009-fuse-decode-word-at-a-time` (archived 2026-12-16) | G2 wins beyond joins |
| 010 | `010-spike-valhalla-value-objects` (archived 2026-12-16) | X memory model (may redesign it) |
| 011 | `011-spill-probes-and-recursive-state` (archived 2026-12-16) | X memory model (may redesign it) |
| 012 | `012-cut-flat-tuple-overhead-and-probe-layout` (archived 2026-12-16) | X memory model (may redesign it) |
| 013-1 | `013-1-place-recursive-extends-and-dedup-expansion` (archived 2026-12-16) | G1 plans (parity-blocking: ic03/ic05/ic06/ic09) |
| 013-2 | `013-2-revisit-join-order-and-join-methods` (archived 2026-12-16) | G1/G2 plans |
| 013-3 | `013-3-rewrite-aggregation-and-counting` (archived 2026-12-17) | G1/G2 plans |
| 013-4 | `013-4-form-stages-and-probe-shapes` (archived 2026-12-17) | G2 plans |
| 013-5 | `013-5-add-optional-catalog-rules` (archived 2026-12-17) | G3 catalog |
| 034 | `034-fix-recursive-pk-scan-invariant` (archived 2026-12-17) | G1 parity (placed 2026-12-17) |
| 037 | `037-fuse-filter-then-lazy-decode` (archived 2026-12-17) | G2 wins beyond joins (placed 2026-12-17) |
| 038 | `038-revisit-string-layout-and-zone-maps` (archived 2026-12-17) | G2 wins beyond joins (placed 2026-12-17) |
| 039 | `039-speed-up-time-respecting-step` (archived 2026-12-17) | G2 wins beyond joins (placed 2026-12-17) |
| 040 | `040-spill-accumulated-tables-and-recursive-state` (archived 2026-12-17) | X memory model: spilling (placed 2026-12-17) |
| 041 | `041-retire-execution-region-memory-under-pressure` (archived 2026-12-17) | X memory model: spilling (placed 2026-12-17) |
| 042 | `042-group-spillable-state-arenas` (archived 2026-12-17) | X memory model: spilling (placed 2026-12-17) |
| 043 | `043-cut-one-row-batch-decode-and-view-costs` (archived 2026-12-18) | G1 parity (placed 2026-12-17) |
| 044 | `044-deduplicate-and-parallelize-recursive-expansion` (archived 2026-12-18) | G1 parity (placed 2026-12-17) |
| 045 | `045-scale-intersection-plans-across-workers` (archived 2026-12-18) | G1/G2 plans (placed 2026-12-17) |
| 046 | `046-cost-lookup-joins-with-index-access` (archived 2026-12-18) | G1/G2 plans (placed 2026-12-18) |
| 047 | `047-group-by-node-id-before-join-order` (archived 2026-12-19) | G1/G2 plans (placed 2026-12-18) |
| 048 | `048-implement-count-rel-table` (archived 2026-12-19) | G1/G2 plans (placed 2026-12-18) |
| 049 | `049-aggregate-small-key-domains-without-hashing` (archived 2026-12-19) | G1/G2 plans (placed 2026-12-18) |
| 050 | `050-batch-aggregate-and-distinct-input` (archived 2026-12-19) | G1/G2 plans (placed 2026-12-18) |
| 051 | `051-split-hub-adjacency-lists-across-workers` (archived 2026-12-20) | G2 plans (placed 2026-12-18) |
| 052 | `052-evaluate-relation-predicates-inside-the-second-extend` (archived 2026-12-20) | G2 plans (placed 2026-12-18) |
| 053 | `053-batch-hash-probes-for-memory-parallelism` (archived 2026-12-20) | G2 plans (placed 2026-12-18) |
| 054 | `054-form-fused-stages-across-operators` (archived 2026-12-20) | G2 plans (placed 2026-12-18) |
| 055 | `055-reshape-plans-beyond-native-operators` (archived 2026-12-20) | G2 plans (placed 2026-12-18) |
| 056 | `056-adapt-execution-to-observed-work` (archived 2026-12-20) | G2 plans (placed 2026-12-18) |
| 057 | `057-strength-reduce-constant-operands-and-vector-arithmetic` (archived 2026-12-20) | G2 wins beyond joins (placed 2026-12-18) |
| 058 | `058-choose-the-dense-span-gap-per-density` (archived 2026-12-20) | G2 wins beyond joins (placed 2026-12-18) |
| 059 | `059-share-decoded-runs-across-predicate-stages` (archived 2026-12-20) | G2 wins beyond joins (placed 2026-12-18) |
| 060 | `060-own-node-scan-predicates-by-estimated-pass-fraction` (archived 2026-12-20) | G2 wins beyond joins (placed 2026-12-18) |
| 061 | `061-prune-chunks-on-floating-and-int128-statistics` (archived 2026-12-22) | G2 wins beyond joins (placed 2026-12-18) |
| 062 | `062-cut-string-payload-copies` (archived 2026-12-22) | G2 wins beyond joins (placed 2026-12-18) |
| 063 | `063-cut-random-csr-reads-in-time-respecting-steps` (archived 2026-12-22) | G2 wins beyond joins (placed 2026-12-18) |
| 064 | `064-dominate-across-time-respecting-levels` (archived 2026-12-22) | G2 wins beyond joins (placed 2026-12-18) |
| 065 | `065-stop-aggregate-seal-thrash-under-small-shares` (archived 2026-12-22) | X memory model: spilling (placed 2026-12-18) |
| 066 | `066-spill-recursive-output` (archived 2026-12-22) | X memory model: spilling (placed 2026-12-18) |
| 067 | `067-attribute-the-cost-of-spilling-on` (archived 2026-12-22) | X memory model: spilling (placed 2026-12-18) |
| 068 | `068-sort-an-unflat-key-group-with-flat-broadcast` (archived 2026-12-22) | G1 parity (placed 2026-12-18) |
| 069 | `069-batch-bound-nodes-through-chained-flat-extends` (archived 2026-12-22) | G1 parity (placed 2026-12-18) |
| 070 | `070-overlap-flat-probe-directory-reads-and-skip-grown-prefix-zeroing` (archived 2026-12-22) | G1 parity (placed 2026-12-18) |
| 071 | `071-carry-walk-counts-instead-of-repeated-rows` (archived 2026-12-22) | G1 parity (placed 2026-12-18) |
| 072 | `072-look-up-a-small-build-side-instead-of-hashing` (archived 2026-12-22) | G1 parity (placed 2026-12-22) |
| 073 | `073-group-statistics-bounded-key-domains-without-hashing` (archived 2026-12-22) | G2 wins beyond joins (placed 2026-12-22) |
| 074 | `074-count-a-whole-relationship-table-from-metadata` (archived 2026-12-22) | G1 parity (placed 2026-12-22) |
| 075 | `075-count-neighbours-per-group-from-list-lengths` (archived 2026-12-22) | G1/G2 plans (placed 2026-12-22) |
| 076 | `076-aggregate-eagerly-below-a-reducing-join` (archived 2026-12-22) | G1/G2 plans (placed 2026-12-22) |
| 077 | `077-evaluate-filters-over-probe-output-inside-the-probe` (archived 2026-12-22) | G2 wins beyond joins (placed 2026-12-22) |
| 078 | `078-bound-string-structural-and-partial-fusion-on-a-workload` (archived 2026-12-22) | G2 wins beyond joins (placed 2026-12-22) |
| 079 | `079-filter-top-k-rows-before-a-row-multiplying-join` (archived 2026-12-22) | G1/G2 plans (placed 2026-12-22) |
| 080 | `080-calibrate-cost-constants-from-measured-operator-costs` (archived 2026-12-22) | G1/G2 plans (placed 2026-12-22) |
| 101 | `101-switch-on-weighted-walks-and-top-k-boundaries-by-default` (archived 2026-12-22) | G1/G2 plans (placed 2026-12-22) |
| 081 | `081-add-vector-arithmetic-flavors` (archived 2026-12-23) | G2 wins beyond joins (placed 2026-12-23) |
| 082 | `082-publish-owned-dense-node-scan-batches-as-a-selection` (archived 2026-12-23) | G2 wins beyond joins (placed 2026-12-23) |
| 083 | `083-divide-int128-by-a-constant-through-its-reciprocal` (archived 2026-12-23) | G2 wins beyond joins (placed 2026-12-23) |
| 084 | `084-spread-fanned-out-rows-across-idle-workers` (archived 2026-12-23) | G1 parity (placed 2026-12-23) |
| 085 | `085-choose-the-bfs-direction-per-level` (archived 2026-12-23) | G1 parity (placed 2026-12-23) |
| 086 | `086-count-anti-edge-chains-across-workers` (archived 2026-12-23) | G1 parity (placed 2026-12-23) |
| 087 | `087-split-every-node-table-by-default` (archived 2026-12-23) | G1 parity (placed 2026-12-23) |
| 088 | `088-push-comparisons-through-order-preserving-property-casts` (archived 2026-12-23) | G2 wins beyond joins (placed 2026-12-23) |
| 089 | `089-keep-strings-as-dictionary-or-view-vectors` (archived 2026-12-23) | G2 wins beyond joins (placed 2026-12-23) |
| 090 | `090-overlap-csr-reads-of-a-level` (archived 2026-12-23) | G2 wins beyond joins (placed 2026-12-23) |
| 091 | `091-batch-bound-nodes-and-narrow-the-first-header-window` (archived 2026-12-23) | G1 parity (placed 2026-12-23) |
| 092 | `092-keep-a-flat-probes-key-group-unflat-below-a-sort` (archived 2026-12-23) | G1 parity (placed 2026-12-23) |
| 093 | `093-make-grant-checks-and-copy-counters-cheap-when-nothing-spills` (archived 2026-12-23) | X memory model: spilling (placed 2026-12-23) |
| 094 | `094-keep-batch-weights-in-hash-join-builds` (archived 2026-12-23) | G1/G2 plans (placed 2026-12-23) |
| 095 | `095-trim-the-fixed-costs-of-a-small-hash-join-build` (archived 2026-12-23) | G1 parity (placed 2026-12-23) |
| 096 | `096-count-neighbours-as-a-degree-column` (archived 2026-12-23) | G1/G2 plans (placed 2026-12-23) |
| 097 | `097-count-chains-with-unequal-ends-without-rows` (archived 2026-12-23) | G1/G2 plans (placed 2026-12-23) |
| 098 | `098-make-fused-arithmetic-and-sum-updates-as-cheap-as-kernel-loops` (archived 2026-12-23) | G2 wins beyond joins (placed 2026-12-23) |
| 099 | `099-match-literal-prefix-regex-patterns-without-the-regex-machine` (archived 2026-12-23) | G2 wins beyond joins (placed 2026-12-23) |
| 100 | `100-cost-joins-by-batches-and-bytes` (archived 2026-12-23) | G1/G2 plans (placed 2026-12-23) |
| 102 | `102-spread-skewed-fan-out-of-many-source-rows` (archived 2026-12-24) | G1 parity (placed 2026-12-24) |
| 103 | `103-stop-a-shortest-path-search-at-its-destinations` (archived 2026-12-24) | G1 parity (placed 2026-12-24) |
| 104 | `104-keep-scanned-strings-as-view-or-dictionary-vectors` (archived 2026-12-24) | G2 wins beyond joins (placed 2026-12-24) |
| 105 | `105-decode-short-csr-runs-cheaply` (archived 2026-12-24) | G2 wins beyond joins (placed 2026-12-24) |
| 106 | `106-expand-several-bound-nodes-per-chained-extend-batch` (archived 2026-12-24) | G1 parity (placed 2026-12-24) |
| 107 | `107-keep-spillable-state-in-the-execution-region-until-it-spills` (archived 2026-12-24) | X memory model: spilling (placed 2026-12-24) |
| 108 | `108-store-each-walk-tuple-once-in-a-hash-join-build` (archived 2026-12-24) | G1/G2 plans (placed 2026-12-24) |
| 110 | `110-scale-unequal-end-count-chains-across-workers` (archived 2026-12-24) | G1/G2 plans (placed 2026-12-24) |
| 111 | `111-cost-joins-by-estimated-batches-and-bytes` (archived 2026-12-24) | G1/G2 plans (placed 2026-12-24) |
| 115 | `115-keep-semi-masked-node-scans-in-whole-groups` (archived 2026-12-24) | G1 parity (placed 2026-12-24) |
| 116 | `116-vectorize-double-arithmetic-of-interpreter-dense-loops` (archived 2026-12-24) | G2 wins beyond joins (placed 2026-12-24) |
| 117 | `117-search-a-single-pair-shortest-path-from-both-ends` (archived 2026-12-24) | G1 parity (placed 2026-12-24) |
| 118 | `118-publish-string-views-over-pinned-pages` (archived 2026-12-24) | G2 wins beyond joins (placed 2026-12-24) |
| 119 | `119-address-pinned-pages-through-block-segments` (archived 2026-12-25) | G2 wins beyond joins (placed 2026-12-24) |
| 120 | `120-serve-chained-extends-as-dependent-groups` (archived 2026-12-24) | G1 parity (placed 2026-12-24) |
| 125 | `125-weighted-builds-for-unflat-probe-keys` (archived 2026-12-24) | G1/G2 plans (placed 2026-12-24) |
| 126 | `126-rewrite-count-chains-only-over-stored-directions` (archived 2026-12-24) | G1/G2 plans (placed 2026-12-24) |
| 128 | `128-cost-semi-masked-probes-in-join-order` (archived 2026-12-24) | G1/G2 plans (placed 2026-12-24; before 127: it fixes 111's masked-probe cost that 127 measures against) |
| 127 | `127-estimate-correlated-and-skewed-join-outputs` (archived 2026-12-24) | G1/G2 plans (placed 2026-12-24) |
| 129 | `129-hand-off-fanned-out-batches-to-idle-workers` (archived 2026-12-24) | G1 parity (placed 2026-12-24) |
| 130 | `130-size-spillable-state-like-resident-state` (archived 2026-12-24) | X memory model: spilling (placed 2026-12-24) |
| 131 | `131-start-large-semi-masks-as-bitmaps` (archived 2026-12-24) | G1 parity (placed 2026-12-24) |
| 132 | `132-slice-small-expanding-node-scans-whose-pushed-predicate-is-exact` (archived 2026-12-25) | G1 parity (placed 2026-12-24, maintainer: start the next batch) |
| 133 | `133-persist-statistics-for-correlated-closing-joins-and-recursive-expansions` (archived 2026-12-25) | G1/G2 plans (placed 2026-12-24, maintainer: start the next batch) |
| 134 | `134-decode-the-csr-headers-of-an-ascending-bound-run-in-one-pass` (archived 2026-12-25) | G1 parity (placed 2026-12-24, maintainer: start the next batch) |
| 135 | `135-find-the-column-segment-of-a-random-position-without-a-linear-scan` (archived 2026-12-25) | G2 wins beyond joins (placed 2026-12-24, maintainer: start the next batch) |
| 136 | `136-attribute-inlined-frames-in-matrix-profiles` (archived 2026-12-25) | M measure (placed 2026-12-24, maintainer: start the next batch) |
| 139 | `139-keep-the-bidirectional-shortest-path-under-batch-and-byte-costs` (archived 2026-12-25) | G1/G2 plans (placed 2026-12-24, maintainer: start the next batch) |
| 137 | `137-return-spilled-region-members-before-the-execution-ends` (archived 2026-12-25) | X memory model: spilling (placed 2026-12-25, maintainer: perf consolidation; memory-rule change subject to its gate) |
| 138 | `138-sample-closing-joins-for-closure-fractions` (archived 2026-12-25) | G1/G2 plans (placed 2026-12-25, maintainer: perf consolidation) |
| 140 | `140-publish-projected-strings-as-views-over-pinned-pages` (archived 2026-12-25) | G2 wins beyond joins (placed 2026-12-25, maintainer: perf consolidation; re-open condition first) |
| 014 | `014-add-public-api-and-jpms-modules` (archived 2026-12-25) | B public boundary |
| 015 | `015-relax-platform-and-optional-modules` (archived 2026-12-25) | B public boundary |
| 016 | `016-add-optimizer-rule-spi-v2` (archived 2026-12-25) | G3 plugin shop |
| 200 | `200-add-result-sink-spi` (archived 2026-12-25) | G3 plugin shop (placed 2026-12-25, maintainer: SPI refactoring run in the order 016, 200, 017, 201, 018, 019, 030) |
| 017 | `017-add-storage-provider-spi` (archived 2026-12-25) | G3 plugin shop |
| 201 | `201-add-byte-source-spi-for-remote-storage` (archived 2026-12-25) | G3 plugin shop (placed 2026-12-25, maintainer: SPI refactoring run in the order 016, 200, 017, 201, 018, 019, 030) |
| 018 | `018-add-function-spi` (archived 2026-12-25) | G3 plugin shop |
| 019 | `019-add-aggregate-and-table-function-spi` (archived 2026-12-25) | G3 plugin shop |
| 030 | `030-decide-lance-and-remote-io` (archived 2026-12-25) | G3 shop entries: storage (placed 2026-12-25, maintainer: SPI refactoring run in the order 016, 200, 017, 201, 018, 019, 030) |
| 020 | `020-add-extension-types-and-arrow-breadth` | G3 plugin shop |
| 021 | `021-add-optimization-catalog-and-presets` | G3 plugin shop |
| 022 | `022-add-parquet-reader` | G3 shop entries: storage |
| 023 | `023-add-icebug-disk-provider` | G3 shop entries: storage |
| 024 | `024-add-graphar-provider` | G3 shop entries: storage |
| 025 | `025-add-native-format-profiles` | G3 shop entries: storage |
| 026 | `026-add-numeric-function-library` | F functional gaps |
| 027 | `027-add-value-keyed-hash-joins` | F functional gaps |
| 028 | `028-add-spatial-types-and-functions` | G3 shop entries: types |
| 029 | `029-cut-cold-start-and-prepare-time` | E runtime |

Each draft lists the revisit candidates the 2026-12 audit found for its area: decisions rejected on parity grounds or on narrow measurements, and follow-ups that earlier changes left as free text.

Unplaced drafts (split from changes 002 and 003 on 2026-12-13; the maintainer places them in the order table): `031-slim-native-fixtures`, `032-consolidate-query-test-harnesses`, `033-split-large-classes-and-hot-method-rules`; from changes 005 and 006 (2026-12-14): `035-complete-benchmark-matrix-coverage`, `036-extend-scenario-workloads`. Drafts 046-071 were placed after 045 and before 014 on 2026-12-18 (maintainer: execution and memory-model work runs before the public-API refactoring). Drafts 072-080 were placed after 071 on 2026-12-22 (maintainer: work on 071-080). Change 101 was placed after 080 on 2026-12-22 (maintainer: turn `TopKBoundaryFlatten` and `WeightedRecursiveWalks` on by default). Drafts 081-100 were placed after 101 on 2026-12-23 (maintainer: work on 081-100). Drafts 102-108, 110, 111, 115 and 116 (from changes 081-100) were placed after 100 on 2026-12-24 (maintainer: work on 102-116). Drafts 117-120 and 125-131 (from changes 102-115) were placed after 116 on 2026-12-24 (maintainer: work on 117-131). From changes 117-131 (2026-12-24): all placed in the order table (132-136 and 139 on 2026-12-24, 137, 138 and 140 on 2026-12-25). From change 138 (2026-12-25): `141-estimate-skewed-single-key-join-sizes`. From change 014 (2026-12-25): `142-publish-module-jars-and-bom`, `143-compact-support-registry-to-exported-surface`. Server track (maintainer request, 2026-12-24; the core, the byte-source plugins and the Bolt plugin stand alone, the server only wires them; 200 and 201 were placed in the order table on 2026-12-25): `202-add-s3-byte-source-plugin`, `203-add-hdfs-byte-source-plugin`, `204-add-bolt-protocol-plugin`, `205-admit-concurrent-sessions-under-one-memory-budget`, `206-add-server-distribution`. From change 015 (2026-12-25): `145-produce-arrow-c-data-through-ffm`, `146-make-jfr-and-regex-optional`, `147-assess-android-and-native-image`, `148-share-one-memory-budget-across-databases`, `149-accept-little-endian-64-bit-platforms`. From change 016 (2026-12-25): `150-carve-spi-model-packages`, `151-add-optimizer-cost-profile-and-expression-rules`. From change 200 (2026-12-25): `152-extend-result-format-spi`. From change 017 (2026-12-25): `153-add-arrow-in-memory-provider`, `154-measure-provider-read-paths`, `155-let-providers-choose-node-group-geometry`, `156-retry-denied-index-rebuilds`. From change 201 (2026-12-25): `157-add-remote-byte-source-behaviour`. From change 018 (2026-12-25): `159-generate-and-fuse-plugin-function-kernels`. From change 019 (2026-12-25): `160-add-run-time-table-functions`, `161-add-plugin-rewrite-functions`. From change 030 (2026-12-25): `162-prototype-pure-java-lance-reader`, `163-let-hosts-supply-the-worker-pool`.

Removed on 2026-12-11: `143-add-planning-time-budget` (its measured problem, cold prepare, moved to 029), `155-measure-ldbc-parity-gate` (parity gate retired; per-query attribution moved to 005), `159-plan-relation-predicates-across-groups` (candidate C3 of 013-4), `200`-`204` (graph-algorithm framework, projected graphs, PageRank/WCC, SCC/k-core/Louvain, layout view).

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
- Vector API kernels and generated-stage coverage exist only with a decision record in `docs/not-for-humans/kernel-decisions.md` (change 124.9 and later) that shows a measured win over plain Java; multi-flavor kernels select per batch from exact batch facts.
- Every engine-owned byte that scales with data (pages, operator state, exported results, rebuilt indexes, projected graphs, algorithm state) is leased from the database `MemoryManager`. Spilled state uses Arrow IPC only; there is no object serializer.
- Cross-cutting facts (types and their support level, native format constants, padding, codecs, limits) live in the human-owned contract surface. Behavioral switches over contract enums and sealed types are exhaustive with no `default`.
- Semantic behavior is pinned by self-contained unit tests; native-captured expectations are reserved for format, storage, and a small compatibility suite.
