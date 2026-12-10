# Ladybug4j OpenSpec roadmap

Ladybug4j is a read-only Java library for databases written by Ladybug tag `v0.22.1` (storage version 49). It aims at feature parity with the native **read path**: types, codecs, Cypher read clauses, operators, functions, and graph algorithms. Its package boundaries, names, state ownership, logical planning, physical mapping, and storage concepts intentionally follow native Ladybug. The deliberate Java divergence is in execution: one kernel definition feeds both a build-time generated interpreter and query-specific fused stages compiled at run time, and execution switches between them adaptively, the way the JVM itself tiers code. Where measurements justify it, the same machinery reaches into operators that native keeps closed: kernels inside CSR extend, and state-carrying recursive expansion for temporal graphs. Each mechanism earns its place through recorded measurements (see “Research thesis”). A companion Python package embeds the JVM, provides a TUI, and receives results as zero-copy Arrow.

Parity is claimed in versioned tranches through `support-matrix.json`, never as an unqualified statement. Features not yet implemented remain explicit placeholders that fail with a stable unsupported-feature diagnostic; they must never silently emulate different semantics.

History: stages 01–21 (archived) built the baseline under an earlier plan whose acceptance target was the 30-query LDBC workload from `prrao87/graph-benchmark-ldbc`. That workload remains a useful regression and profiling set (`benchmark/harness/workload/`), but it is no longer the acceptance target or a go/no-go gate. The former stages 22–24 (benchmark operators, Java shell with seeded fuzzing, go/no-go benchmark) were withdrawn on 2026-10-28; their content is redistributed over the changes below, and their text remains in git history only.

The order was replanned on 2026-10-31, after change 45 (breadth before tuning), and again on 2026-11-01, after change 47.1. The second replan makes code generation the project's research thesis instead of a late optimization phase. It also renumbers every active draft into the range 100–151 in execution order, and the deferred drafts into 200–205. Archived documents still cite the former numbers; the order table lists them in its “Former” column. On 2026-11-03, after change 104.7 mapped data scale and concurrency (its `design.md`), the maintainer moved the analytic query features forward, right after the code-generation foundation, and renumbered every later draft in execution order into 108–152 (option C of that decision). Documents written before then cite those numbers; the order table lists them in its “Until 2026-11-03” column. On 2026-11-15, after the third performance checkpoint (change 124.15), the maintainer put the runtime model first (milestone M6a): first the fixes of that checkpoint's findings (the kit, scans and plans, workers, extend, allocation and fixed costs, memory checks and JIT, strings, generated stages, generated hash, aggregate and top-k stages) and the fourth checkpoint that measures them, then the rest of the runtime model (spilling, intersect, factorized accumulate, the planning-time budget), and only then further data types, functions, paths and algorithms; every active draft was renumbered from 125 in execution order. The order table lists the numbers before that in its “Until 2026-11-15” column. On 2026-11-16, after change 134, the maintainer moved the generated hash, aggregate and top-k stages after the fourth checkpoint, folded the measurement questions of the scan-predicate gate, the SIMD-kernel justification, the encoding facts and the dictionary predicates (former 146, 148, 149 and 150) into that checkpoint (change 135, design D4), removed those four drafts, and renumbered the later drafts in execution order; the order table lists the numbers before that in its “Until 2026-11-16” column. On 2026-11-17, from the fourth checkpoint's findings, the maintainer put the extend work first: change 135.1 (decoded row windows over bound nodes), then the generated extend-step kernels, formerly change 148, as change 135.2, then grouping (135.3), point-lookup growth (135.4), per-execution overhead (135.5) and JIT steady states (135.6), all before change 136; number 148 is no longer used. On 2026-11-18, from change 135.2's findings, the maintainer added change 135.2.1 (the decode cost of relationship property columns) right after change 135.2, and change 145.1 (relation predicates over bound-side values in extends) right after change 145, which supplies their temporal arithmetic. On the same day, from change 135.2.1's question D5, the maintainer added change 135.8 (scan predicate stages ordered by estimated selectivity) after change 135.7. Later that day, from change 135.6's finding that the slow 1-worker forks are the JIT compile tail sharing the measured CPU, the maintainer added change 135.5.1 (compile quiescence and a spare CPU in the benchmark harness) before change 135.6, and, from change 135.5's attribution of per-execution worker setup, change 135.9 (worker state retained by prepared statements) after change 135.8. On 2026-11-19, from change 135.6's gate, which found intermittent slow streaks inside one JVM that a 30-run measured window cannot average out, the agent added change 135.6.1 (a measured window by time and the attribution of those streaks) right after change 135.6, under the maintainer's away authorization to propose changes. From change 135.6.1's results, the agent also added change 135.6.2 (whole-fork steady states of q10 and q12) right after it. From change 135.9's first gate, the maintainer approved change 135.8.1 (a three-second quiet span for warm-up, which overlapping compilations on one CPU no longer fool) before change 135.9's second gate. After change 135.9, the maintainer added change 135.10 (a short same-session native re-baseline under the current runner rules, with profiles of grouping, aggregation, distinct and top-k) before change 136, so that 136's scope rests on current native ratios; the next full checkpoint follows change 136. From change 135.10's results, the maintainer added change 135.11 (aggregate updates and string payload gather validated once per batch), change 135.12 (the string kernel policy's measured table re-measured), and change 135.13 (the interpreted hash, aggregate and top-k loops analysed and cut, split from change 136), all before change 136, which now generates every hash, aggregate and top-k operation, for the large-data case where constant overhead and warm-up matter little. On 2026-11-20, from change 135.13's profiles, the agent added change 135.14 (integer `MIN`/`MAX` of one-entry batches as a branch-free reduction) before change 136, under the maintainer's authorization of that night to continue with new changes. Later on 2026-11-20, the maintainer moved the temporal chain to the front of the remaining order, so that the thesis gate comes first: changes 144, 145, 145.1, 146, 147, 149, 150 and 151 now run before change 136, and changes 136–143 (generated hash, aggregate and top-k stages, spilling, intersect, factorized accumulate, the planning-time budget) follow change 151 in their previous relative order. No number changed; none of the moved drafts depends on changes 136–143. On the same day, from a re-check of change 135.2's reverted generated extend predicate kernel (its per-window binding cost was inferred, not profiled, and only depth 1-2 error-free predicates were measured), the maintainer added change 135.16 (attribute and cut that cost, a predicate-depth ladder, and raising predicates such as `DECIMAL` and `CASE` scores in extends) before change 144, and before it change 135.15, which relaxes main-spec requirements that copy native internals or native defects (evaluation order without short-circuit, first-error order, plan shapes, estimates, pass order, hash values) where Ladybug4j's execution model needs different trade-offs. After a second audit the same day (pinned native edge cases, the upstream commits after the tag, early architecture rules against later measurements, spec and test health), the maintainer set the order to fix what is clear first, then spike and measure, then decide: change 135.24 (spec contradictions, stale scenarios, change narration in main specs, and tests that are flaky by their wording), change 135.17 (native defects that Ladybug4j copied: NaN comparison, grouping and ordering, `CONTAINS ''`, exact comparisons, `ACYCLIC`, timestamp offsets and others), 135.18 (per-value definitions on primitive operands, before change 136), 135.19 (a size budget for handwritten hot methods) and 135.20 (buffer lifetimes grouped into regions instead of one shared arena per buffer); then change 135.16 and the spikes 135.21 (decode fused into extend predicates), 135.22 (compile cost and tiering) and 135.23 (execution vector capacity); then change 144. After change 135.24, the maintainer added change 135.24.1 (the two tests that failed on a clean HEAD `check`, the two testable perf-harness requirements that change 135.24 removed, and the exported-batch half of the string-eviction scenario) to run next, before change 135.17. On the same day, the maintainer added change 135.25 after change 135.23: changes 135.16 and 135.21-135.23 are archived with their measurements, their spike prototypes reverted and no default changed, and the decisions they raise (the kernels kept, change 145.1's generated-kernel non-goal, backend, trigger policy, change 136's scope, the vector capacity) are taken together in change 135.25, before change 144. On 2026-11-23, the maintainer decided change 135.25 (its `design.md`) and added changes 151.1-151.5 (the ClassFile stage backend, regions tiered by measured time, Vector API flavors in compiled stages, the vector capacity per pipeline, and a decode-share spike for fused decode) after change 151 and before change 136; changes 151.1 and 151.5 are for discussion. On 2026-11-25, after change 146, the maintainer dropped change 147 (per-batch flavor selection by measured thresholds; option B of its escalation): change 151.3 already plans the flavors of compiled stages with their per-batch choice and forced-flavor test mode and takes over 147's rows-per-flavor counters and its two-flavors-per-call-site rule; the K7 invariant below was aligned with the main-spec rule that change 135.15 relaxed; and change 160 (the measured string kernel policy, which no query path calls, wired into the interpreted string predicates or removed) follows change 151.3. Number 147 is no longer used. On 2026-11-26, before change 150, the maintainer asked for change 150.0: one planned AWS measurement campaign on the current code (startup and cold start, an interpreter-only ahead-of-time build, warm interpreted and compiled against native at SF1 and SF10, and the baselines of changes 150, 151, 151.1-151.5, 155, 159, 160 and 206), drafted for discussion; change 150 waits for that discussion. On the same day, the maintainer moved change 151.1 (the ClassFile stage backend) before change 150.0, so that the campaign measures the backend that stays. Also on 2026-11-26, the maintainer asked for change 149.1 (a `WITH` whose projection body has `ORDER BY`, `SKIP` or `LIMIT` followed by `WHERE` fails plan validation; found in change 149) before change 150.0. On 2026-11-27, change 150 deferred dominance pruning, the ordered-adjacency step, the generated step kernel and wider forms (its design D7) to change 150.1, a draft for discussion placed after change 151.5. On 2026-12-02, from change 150.1's gates, the maintainer added change 161 (a public optimizer rule interface for opt-in and user rules, dogfooded by ordered steps as the only built-in opt-in rule) right after change 150.1. On 2026-12-10 the maintainer approved RE2/J for native's regex functions, which change 156 had left unsupported, and added change 156.1 (the regex functions over a vendored, patched RE2/J) after change 158. The same day the maintainer added, after change 156.1, change 156.2 (the remaining string functions `CONCAT`, `CONCAT_WS`, `STRING_SPLIT` and `LEVENSHTEIN`), change 156.3 (list query parameters, change 153's missing dependency) and change 156.4 (a measured word-at-a-time ASCII path for the string functions). The flow is now:
1. measure and decide: a temporal workload with a native baseline, the execution-model spike, and the scale and concurrency map;
2. the code-generation foundation: one kernel definition for both backends, adaptive compilation;
3. analytic query coverage: nested values, lists, variable-length paths, STRUCT, MAP, UNION, node, relationship and path values, `WITH`, `OPTIONAL MATCH`, `EXISTS` and `COUNT` subqueries with pattern expressions, and `id()`;
4. expressions and the numeric and temporal types, generated from day one, then the first end-to-end gate;
5. code generation where it pays: SIMD decisions, encoded-value predicates, kernels inside extend, time-ordered adjacency;
6. time-respecting paths, then the temporal thesis gate;
7. spilling and generated hash/aggregate stages;
8. the remaining Cypher operators for LDBC parity, then the LDBC parity gate;
9. the remaining function library and types.

Generated-stage coverage is frozen from change 100 until change 105 lands; from then on every new kernel serves both backends. The general graph-algorithm layer is deferred.

## Research thesis

Ladybug4j tests one claim, in two halves, against native Ladybug `v0.22.1` on the same machine and data:
1. **Parity:** the same performance class on join-heavy graph workloads (the change 47 LDBC regression set). Change 155 fixes the numeric target before it measures.
2. **Advantage:** faster on predicate-heavy and temporal graphs (the change 103 workload). Three mechanisms are candidates:
   - fused generated kernels for arithmetic, decimal and temporal predicates;
   - kernels inside CSR extend, plus a time-ordered rebuilt adjacency;
   - state-carrying, time-respecting recursive expansion instead of enumerate-then-filter.

The advantage half rests on hypotheses H1–H3 about native Ladybug, stated in change 103:
- **H1:** window predicates scan every edge, because adjacency is in insertion order with no edge statistics.
- **H2:** predicates relating two edges run only after both extends, over the flattened product.
- **H3:** pairwise path conditions run only after all paths up to the bound are enumerated.

Change 103 verifies them at the tag and measures native first. A rejected hypothesis removes its mechanism from the claim.

Gates decide what is kept:
- change 104: micro crossover map and kill criteria;
- change 135: the fourth performance checkpoint, which absorbed the end-to-end scan-predicate gate (interpreted, eager and adaptive on real queries, the Amdahl ceiling and the kill criteria);
- change 151: temporal thesis, with an ablation that attributes each gain to code generation, the data structure or the algorithm;
- change 155: LDBC parity.

Each gate records its numbers and exact scope in its own `design.md`. The maintainer accepts its outcome, and this section is updated with it. Code generation never receives credit for an algorithmic or data-structure win.

Accepted outcomes:
- **Change 104** (accepted 2026-11-02; one AWS session on `c7i.4xlarge`, numbers in its `design.md`):
  - Fused plain Java beats the tuned interpreter by 1.4–2.2× at depth ≥ 4 in steady state (K1 holds). The gain shrinks on memory-bound shapes and reverses for a hash probe in main memory (K2 fails).
  - A per-query compiled region repays its compile cost only after 20 000–48 000 batches of 2 048 rows (K4 fails). Change 107 compiles a region only after it has processed at least 10 000 batches; the build-time generated kernels are the hot path for every shorter query. Change 151.2 replaced the batch count by 200 ms of measured interpreted time per region.
  - No Vector API code in query-specific generated stages (K3 fails); the Vector API only in kernels with a decision record. Since change 151.3, compiled filter stages call the hand-written compare-to-bitmask kernel `VectorFlavors` on whole words of `ALL` batches (its decision record); the stage classes themselves stay plain Java.
  - Janino stays the backend of change 105 (K5 fails as measured); the ClassFile API is re-measured once change 105's emitter exists. Change 151.1 replaced Janino with a ClassFile API emitter whose stages call the definition methods.
  - Change 105 emits kernel bodies inline (K6 speed criterion, accepted as written); since change 151.1, fused stages call the definition methods and C2 inlines them.
  - Execution does not choose a variant by density, statistics, or any estimate: change 107 tiers by run length only (K7 fails). Narrowed by change 124.9 (maintainer decision 2026-11-13): a kernel or fused region may dispatch once per batch on exact batch facts - operand flatness, operand may-have-nulls, and selection form - to loops generated from the same definition. Change 135.15 added the selection's exact count or density over the batch to those facts (`codegen/kernel-emitter`, "Plain Java generated stages"); a choice from an estimate, such as a statistic or a predicted selectivity, needs a decision record that shows its measured win over the exact-fact choice.
  - The warm gap to native on LDBC SF0.1 (about 19× at 1 worker, 6× at 4) lies outside expression evaluation; changes 104.1–104.3 take up the per-execution costs it was traced to.
  - H3 holds at `small`: native class C cost follows enumerated paths, not valid ones.

Proposed outcomes, awaiting the maintainer's acceptance:
- **Change 151** (truncated gate, proposed 2026-11-28 from the AWS sessions of changes 149, 150.0 and 150, numbers in its `design.md`):
  - Faster than native on temporal class A: 0.32–0.48 of native time warm. Code generation earns 16–22 % of it, and the temporal adjacency about 20 % on narrow windows. Very sparse filters are at parity.
  - Faster on class C time-respecting paths: 0.02–0.11 of native, and orders of magnitude where native exceeds 600 s. The gain is entirely change 150's algorithm.
  - Not claimed: class B (eager 0.91–1.13; b02 about 2× slower, change 159) and cold start (8.7× native).
  - Kept: code generation for predicate-heavy temporal regions (neutral elsewhere), the temporal adjacency, the time-respecting rewrite. Change 150.1 carries the deferred path mechanisms.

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
- Valhalla (JEP 401) is not adopted; it is a JDK 28 preview feature, and its spike (change 205) is deferred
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

Changes run strictly one at a time, in the order of this table. Numbers are stable identifiers; the table is the execution order. A change may rely only on the archived stage 01–21 baseline and on changes earlier in this table (its proposal names the direct dependencies). New changes — for example refactorings accepted from change 25's report, or a storage defect found by change 47 — receive the next free number (161 or higher; 206 or higher for deferred drafts) and are inserted into this table by the maintainer. Analysis, inventory, decision, and smoke-measurement outputs are written into the change's own directory and archived with it; they never go to `docs/`.

| # | Until 2026-11-16 | Until 2026-11-15 | Until 2026-11-03 | Former | Change | Milestone |
|---|---|---|---|---|---|---|
| 25 | — | — | — | — | `25-analyze-refactoring-opportunities` | M0 reset |
| 25.1 | — | — | — | — | `25-1-mid-run-code-polishing` | M0 reset |
| 26 | — | — | — | — | `26-inventory-tests-and-gate-native-processes` | M0 reset |
| 27 | — | — | — | — | `27-add-jmh-jfr-harness` | M0 reset |
| 28 | — | — | — | — | `28-add-contract-type-table` | M1 contract and memory foundation |
| 29 | — | — | — | — | `29-add-contract-native-format-and-limits` | M1 contract and memory foundation |
| 30 | — | — | — | — | `30-enforce-exhaustive-switches` | M1 contract and memory foundation |
| 31 | — | — | — | — | `31-add-database-memory-manager` | M1 contract and memory foundation |
| 32 | — | — | — | — | `32-share-page-cache-under-memory-manager` | M1 contract and memory foundation |
| 33 | — | — | — | — | `33-account-derived-structures-and-client-results` | M1 contract and memory foundation |
| 34 | — | — | — | — | `34-add-client-session` | M1 client session, Python, TUI |
| 35 | — | — | — | — | `35-export-results-via-arrow-c-data` | M1 client session, Python, TUI |
| 35.1 | — | — | — | — | `35-1-mid-run-follow-ups` | M1 mid-run follow-ups |
| 35.2 | — | — | — | — | `35-2-slim-dependencies-and-fat-jar` | M1 mid-run follow-ups |
| 36 | — | — | — | — | `36-generalize-hash-table` | M1 mid-run follow-ups |
| 37 | — | — | — | — | `37-stream-results-via-arrow-stream` | M1 mid-run follow-ups |
| 38 | — | — | — | — | `38-detect-concurrent-checkpoints` | M1 mid-run follow-ups |
| 39 | — | — | — | — | `39-add-python-package-and-bridge` | M1 client session, Python, TUI |
| 40 | — | — | — | — | `40-add-python-cli-and-config` | M1 client session, Python, TUI |
| 41 | — | — | — | — | `41-add-tui-editor-and-results` | M1 client session, Python, TUI |
| 42 | — | — | — | — | `42-add-tui-completion-explain-and-schema` | M1 client session, Python, TUI |
| 42.1 | — | — | — | — | `42-1-add-int128-result-type` | M1 blocking operators and dataset |
| 43 | — | — | — | — | `43-add-hash-aggregate` | M1 blocking operators and dataset |
| 44 | — | — | — | — | `44-add-distinct` | M1 blocking operators and dataset |
| 45 | — | — | — | — | `45-add-order-by-and-top-k` | M1 blocking operators and dataset |
| 87 | — | — | — | — | `87-stabilize-cancellation-and-allocation-tests` | M2 hygiene and retarget |
| 46 | — | — | — | — | `46-add-existence-early-stop` | M2 hygiene and retarget |
| 88 | — | — | — | — | `88-retarget-native-v0-22-1` | M2 hygiene and retarget |
| 71 | — | — | — | — | `71-decide-wal-replay` | M2 hygiene and retarget |
| 47 | — | — | — | — | `47-add-ldbc-sf01-dataset-and-profiles` | M2 hygiene and retarget |
| 47.1 | — | — | — | — | `47-1-decode-multi-segment-string-chunks` | M2 hygiene and retarget |
| 100 | — | — | — | 89 | `100-default-to-interpreted-execution` | M3 measure and decide |
| 101 | — | — | — | 55 | `101-add-in-memory-test-sources` | M3 measure and decide |
| 102 | — | — | — | 90 | `102-add-java-benchmark-runner` | M3 measure and decide |
| 103 | — | — | — | new | `103-add-temporal-workload-and-native-baseline` | M3 measure and decide |
| 104 | — | — | — | new | `104-spike-execution-model` | M3 measure and decide |
| 104.1 | — | — | — | new | `104-1-batch-string-column-copies` | M3 measure and decide |
| 104.2 | — | — | — | new | `104-2-reuse-execution-state` | M3 measure and decide |
| 104.3 | — | — | — | new | `104-3-pool-per-execution-native-buffers` | M3 measure and decide |
| 104.5 | — | — | — | new | `104-5-consolidate-native-owners` | M3 measure and decide |
| 104.6 | — | — | — | new | `104-6-attribute-short-query-wall-time` | M3 measure and decide |
| 104.7 | — | — | — | new | `104-7-map-scale-and-concurrency` | M3 measure and decide |
| 105 | — | — | — | new | `105-add-single-source-kernel-emitter` | M4 code-generation foundation |
| 106 | — | — | — | 91 | `106-consolidate-per-type-value-operations` | M4 code-generation foundation |
| 107 | — | — | — | new | `107-add-adaptive-tiered-compilation` | M4 code-generation foundation |
| 108 | — | — | 125 | 93 | `108-add-nested-value-vectors` | M5 analytic query coverage |
| 109 | — | — | 126 | 78 | `109-add-list-and-array-types` | M5 analytic query coverage |
| 110 | — | — | 127 | 95 | `110-add-recursive-extend-runtime` | M5 analytic query coverage |
| 111 | — | — | 128 | 73 | `111-add-variable-length-paths` | M5 analytic query coverage |
| 112 | — | — | 137 | 79 | `112-add-struct-map-union-types` | M5 analytic query coverage |
| 113 | — | — | 138 | 94 | `113-add-node-and-rel-values` | M5 analytic query coverage |
| 114 | — | — | 139 | new | `114-add-path-values` | M5 analytic query coverage |
| 115 | — | — | 141 | 66 | `115-add-with-clause` | M5 analytic query coverage |
| 116 | — | — | 143 | 68 | `116-add-optional-match` | M5 analytic query coverage |
| 117 | — | — | 145 | 70 | `117-add-exists-and-count-subqueries` | M5 analytic query coverage |
| 118.1 | — | — | new | new | `118-1-restore-filter-selection` | M5 analytic query coverage |
| 118 | — | — | new | new | `118-add-id-function` | M5 analytic query coverage |
| 119 | — | — | 108 | 60 | `119-add-boolean-and-arithmetic-expressions` | M6 expressions and temporal types |
| 120 | — | — | 109 | 92 | `120-add-query-parameters` | M6 expressions and temporal types |
| 121 | — | — | 110 | 63 | `121-add-integer-widths-and-unsigned` | M6 expressions and temporal types |
| 122 | — | — | 111 | 64 | `122-add-float-double-and-alp` | M6 expressions and temporal types |
| 123 | — | — | 112 | 65 | `123-add-decimal-and-int128` | M6 expressions and temporal types |
| 124 | — | — | 113 | 61 | `124-add-timestamp-types` | M6 expressions and temporal types |
| 124.1 | — | — | new | new | `124-1-run-night-performance-checkpoint` | M6 expressions and temporal types |
| 124.2 | — | — | new | new | `124-2-fix-allocation-rounding-above-chunk-size` | M6 expressions and temporal types |
| 124.3 | — | — | new | new | `124-3-resolve-carried-aggregates-in-later-clauses` | M6 expressions and temporal types |
| 124.4 | — | — | new | new | `124-4-harden-benchmark-harness-limits-and-typed-data` | M6 expressions and temporal types |
| 124.5 | — | — | new | new | `124-5-restore-native-join-order-parity` | M6 expressions and temporal types |
| 124.6 | — | — | new | new | `124-6-add-count-chain-rewrites` | M6 expressions and temporal types |
| 124.7 | — | — | new | new | `124-7-compact-distinct-aggregate-state` | M6 expressions and temporal types |
| 124.8 | — | — | new | new | `124-8-scope-execution-memory-to-one-arena` | M6 expressions and temporal types |
| 124.9 | — | — | new | new | `124-9-reshape-kernel-loops` | M6 expressions and temporal types |
| 124.10 | — | — | new | new | `124-10-run-second-performance-checkpoint` | M6 expressions and temporal types |
| 124.11 | — | — | new | new | `124-11-stabilize-kernel-compilation` | M6 expressions and temporal types |
| 124.12 | — | — | new | new | `124-12-batch-extend-per-bound-node-costs` | M6 expressions and temporal types |
| 124.13 | — | — | new | new | `124-13-cut-scheduler-hand-offs` | M6 expressions and temporal types |
| 124.14 | — | — | new | new | `124-14-evaluate-fork-join-scheduler` | M6 expressions and temporal types |
| 124.15 | — | — | new | new | `124-15-run-third-performance-checkpoint` | M6 expressions and temporal types |
| 125 | — | new | new | new | `125-harden-checkpoint-kit` | M6a runtime model |
| 126 | — | 133 | 122 | 80 | `126-fuse-filters-into-scans` | M6a runtime model |
| 127 | — | new | new | new | `127-fix-plan-and-access-paths` | M6a runtime model |
| 128 | — | new | new | new | `128-count-workers-from-source-work` | M6a runtime model |
| 129 | — | new | new | new | `129-cut-per-bound-node-extend-cost` | M6a runtime model |
| 129.1 | — | — | new | new | `129-1-fan-out-stream-release-tests` | M6a runtime model |
| 129.2 | — | — | new | new | `129-2-keep-extend-pins-across-bound-batches` | M6a runtime model |
| 129.3 | — | — | new | new | `129-3-add-secondary-index-scans` | M6a runtime model |
| 130 | — | new | new | new | `130-investigate-per-execution-heap-allocation` | M6a runtime model |
| 130.1 | — | — | new | new | `130-1-share-column-chunk-metadata-across-scans` | M6a runtime model |
| 131 | — | new | new | new | `131-cut-fixed-execution-setup-and-teardown` | M6a runtime model |
| 131.1 | — | — | new | new | `131-1-reuse-execution-state-across-runs` | M6a runtime model |
| 132 | — | new | new | new | `132-analyze-memory-checks-and-jit-in-hot-paths` | M6a runtime model |
| 132.1 | — | — | new | new | `132-1-fill-utf8-offset-tails-lazily` | M6a runtime model |
| 132.2 | — | — | new | new | `132-2-name-per-fork-slow-modes` | M6a runtime model |
| 133 | — | new | new | new | `133-investigate-zero-copy-strings` | M6a runtime model |
| 134 | — | new | new | new | `134-analyze-generated-stage-gains` | M6a runtime model |
| 135 | 136 | new | new | new | `135-run-fourth-performance-checkpoint` | M6a runtime model |
| 135.1 | — | — | new | new | `135-1-batch-extend-over-bound-nodes` | M6a runtime model |
| 135.2 | 152 | 134 | 123 | new | `135-2-add-extend-step-kernels` | M6a runtime model |
| 135.2.1 | — | — | new | new | `135-2-1-cut-relationship-column-decode-cost` | M6a runtime model |
| 135.3 | — | — | new | new | `135-3-cut-group-instructions` | M6a runtime model |
| 135.4 | — | — | new | new | `135-4-investigate-point-lookup-growth` | M6a runtime model |
| 135.5 | — | — | new | new | `135-5-cut-per-execution-overhead` | M6a runtime model |
| 135.5.1 | — | — | new | new | `135-5-1-measure-jit-compile-tail` | M6a runtime model |
| 135.6 | — | — | new | new | `135-6-stabilize-jit-steady-states` | M6a runtime model |
| 135.6.1 | — | — | new | new | `135-6-1-measure-steady-state-over-time` | M6a runtime model |
| 135.6.2 | — | — | new | new | `135-6-2-attribute-whole-fork-steady-states` | M6a runtime model |
| 135.7 | — | — | new | new | `135-7-investigate-temporal-large-scaling` | M6a runtime model |
| 135.8 | — | — | new | new | `135-8-order-scan-predicates-by-selectivity` | M6a runtime model |
| 135.8.1 | — | — | new | new | `135-8-1-warm-up-past-overlapping-compilations` | M6a runtime model |
| 135.9 | — | — | new | new | `135-9-retain-worker-state-across-executions` | M6a runtime model |
| 135.10 | — | — | new | new | `135-10-rebaseline-native-gap` | M6a runtime model |
| 135.11 | — | — | new | new | `135-11-validate-aggregate-and-gather-loops-per-batch` | M6a runtime model |
| 135.12 | — | — | new | new | `135-12-remeasure-string-kernel-policy` | M6a runtime model |
| 135.13 | — | — | new | new | `135-13-cut-hash-aggregate-and-top-k-loop-instructions` | M6a runtime model |
| 135.14 | — | — | new | new | `135-14-reduce-integer-min-max-over-contiguous-batches` | M6a runtime model |
| 135.15 | — | — | new | new | `135-15-relax-native-mimicking-requirements` | M6a runtime model |
| 135.24 | — | — | new | new | `135-24-spec-and-test-hygiene` | M6a runtime model |
| 135.24.1 | — | — | new | new | `135-24-1-close-test-hygiene-follow-ups` | M6a runtime model |
| 135.17 | — | — | new | new | `135-17-diverge-from-native-defects` | M6a runtime model |
| 135.18 | — | — | new | new | `135-18-read-kernel-operands-outside-definitions` | M6a runtime model |
| 135.19 | — | — | new | new | `135-19-budget-hot-method-size` | M6a runtime model |
| 135.20 | — | — | new | new | `135-20-group-buffer-lifetimes-into-regions` | M6a runtime model |
| 135.16 | — | — | new | new | `135-16-investigate-extend-kernel-binding-cost` | M6a runtime model |
| 135.21 | — | — | new | new | `135-21-spike-fused-decode-in-extend` | M6a runtime model |
| 135.22 | — | — | new | new | `135-22-spike-compile-cost-and-tiering` | M6a runtime model |
| 135.23 | — | — | new | new | `135-23-spike-execution-vector-capacity` | M6a runtime model |
| 135.25 | — | — | new | new | `135-25-decide-night-spike-findings` | M6a runtime model |
| 144 | 144 | 125 | 114 | 62 | `144-add-interval-type` | M6 expressions and temporal types |
| 145 | 145 | 126 | 115 | 96 | `145-add-temporal-functions` | M6 expressions and temporal types |
| 145.1 | — | — | new | new | `145-1-add-relation-predicates-to-extends` | M6 expressions and temporal types |
| 146 | 147 | 128 | 117 | 56 | `146-migrate-semantic-oracle-tests` | M7 code generation where it pays |
| 149 | 153 | 135 | 124 | new | `149-add-rebuilt-temporal-adjacency` | M7 code generation where it pays |
| 151.1 | — | — | new | new | `151-1-switch-stages-to-classfile-backend` | M6a runtime model |
| 149.1 | — | — | new | new | `149-1-fix-with-predicate-after-limit` | M7 code generation where it pays |
| 150.0 | — | — | new | new | `150-0-plan-measurement-campaign` | M8 time-respecting paths |
| 150 | 154 | 136 | 129 | new | `150-add-time-respecting-paths` | M8 time-respecting paths |
| 151 | 155 | 137 | 130 | new | `151-measure-temporal-thesis-gate` | M8 time-respecting paths |
| 151.2 | — | — | new | new | `151-2-tier-regions-by-measured-time` | M6a runtime model |
| 151.3 | — | — | new | new | `151-3-add-vector-flavors-to-compiled-stages` | M6a runtime model |
| 160 | — | — | new | new | `160-wire-or-remove-string-kernel-policy` | M6a runtime model |
| 151.4 | — | — | new | new | `151-4-choose-vector-capacity-per-pipeline` | M6a runtime model |
| 151.5 | — | — | new | new | `151-5-spike-decode-share-for-fused-decode` | M6a runtime model |
| 150.1 | — | — | new | new | `150-1-time-respecting-dominance-and-step-kernel` | M8 time-respecting paths |
| 161 | — | — | new | new | `161-add-optimizer-rule-plugins` | M8 time-respecting paths |
| 136 | 135 | 142 | 135 | 81 | `136-generate-hash-and-aggregate-stages` | M6a runtime model |
| 137 | 137 | 138 | 131 | 48 | `137-add-spill-manager-arrow-ipc` | M6a runtime model |
| 138 | 138 | 139 | 132 | 49 | `138-spill-aggregate-and-distinct` | M6a runtime model |
| 139 | 139 | 140 | 133 | 50 | `139-spill-order-by` | M6a runtime model |
| 140 | 140 | 141 | 134 | 51 | `140-spill-hash-join-build` | M6a runtime model |
| 141 | 141 | 147 | 146 | 53 | `141-add-intersect` | M6a runtime model |
| 142 | 142 | 148 | 147 | 54 | `142-add-factorized-accumulate` | M6a runtime model |
| 143 | 143 | 143 | 136 | new | `143-add-planning-time-budget` | M6a runtime model |
| 152 | 156 | 144 | 140 | 74 | `152-add-shortest-paths` | M10 operators for LDBC parity |
| 153 | 157 | 145 | 142 | 67 | `153-add-unwind` | M10 operators for LDBC parity |
| 154 | 158 | 146 | 144 | 69 | `154-add-union-and-cross-product` | M10 operators for LDBC parity |
| 155 | 159 | 149 | 148 | new | `155-measure-ldbc-parity-gate` | M10 operators for LDBC parity |
| 156 | 160 | 150 | 149 | 84 | `156-add-remaining-string-functions` | M11 functions and remaining types |
| 157 | 161 | 151 | 150 | 82 | `157-add-table-functions` | M11 functions and remaining types |
| 158 | 162 | 152 | 151 | 83 | `158-add-blob-uuid-and-json-types` | M11 functions and remaining types |
| 156.1 | — | — | new | new | `156-1-add-regex-functions` | M11 functions and remaining types |
| 156.2 | — | — | new | new | `156-2-complete-string-functions` | M11 functions and remaining types |
| 156.3 | — | — | new | new | `156-3-add-list-parameters` | M11 functions and remaining types |
| 156.4 | — | — | new | new | `156-4-measure-ascii-word-fast-path` | M11 functions and remaining types |

Archived rows keep their numbers; “—” means the number did not change.

Milestone gate: when change 156 is archived, all nine queries of the maintainer's `graph-benchmark` workload run through the change 102 runner. They need parameters (120), variable-length paths (111), WITH (115) and `lower()` (156).

Deferred drafts (they keep their proposals but are not in the order table; only the maintainer reschedules them): `200-add-gds-frontier-framework` (former 72; the general algorithm framework; change 110 covers what paths need), `201-add-projected-graphs` (75), `202-add-pagerank-and-wcc` (76), `203-add-scc-kcore-louvain` (77), `204-add-graph-layout-and-tui-view` (85), `205-spike-valhalla-value-objects` (86), `206-retain-operator-state-across-executions` (option S of change 135.9, deferred by the maintainer on 2026-11-19), `207-optimize-plans-beyond-native` (plan choices inherited from native that may lose to alternatives; candidates collected during changes 142-158, measured in one session after them; added by the maintainer on 2026-12-09, number provisional).

Parked (no change exists; reconsider only by maintainer decision): a JGraphT adapter over projected graphs (after the deferred changes 201–203 define CSR leasing), an Arrow Flight server, WAL replay implementation (change 71 decided against it for now; reopen only under the condition stated in the normal-open paragraph), writes, retargeting beyond `v0.22.1` (change 88), FTS and vector-index extensions, and concurrent reading of a database a native process is writing.

## Cross-cutting invariants

- No native file is mutated by the initial implementation.
- Native binary behavior comes from `v0.22.1` source plus golden fixtures; prose loses when they disagree.
- Execution data remains byte/off-heap oriented. Java `String` is an API/TUI-boundary object, not an inner-loop representation.
- Native-shaped classes are the control model, but execution data/offset/validity buffers use the Arrow-compatible physical layout directly; Arrow result publication does not trigger a format conversion.
- Internal IDs are logically presented as `(tableId, offset)`, decoded from native AoS order `(offset, tableId)`, and stored in execution as named struct-of-arrays buffers unless a fixture-tested operator requires otherwise.
- Every operation has one definition. Until change 105, scalar execution is the semantic oracle and complete fallback for every implemented generated operation. From change 105 on, the row reference evaluator is the semantic oracle, the build-time generated kernels are the complete fallback, and fused stages come from the same emitter.
- Graph-native CSR, dense internal IDs, selection vectors, multiplicity, packed expansion, factorization, indexes, and SIP remain first-class.
- Code generation occurs after bind, logical optimization, physical planning, and pipeline cutting. A CSR extend MAY run one borrowed generated kernel on its own neighbor batch once a change with its own requirement, tests and gate introduces it (change 135.2's kernel was reverted; changes 135.16 and 135.21 measure it again); it still ends a generated block and stays a visible operator. From change 107 on, a region may switch from interpreted to compiled at a worker's morsel boundary, never inside a morsel.
- Generated classes contain no user text, raw addresses, storage state, or query-buffer ownership.
- Correctness gates performance. Any mismatched result invalidates the corresponding benchmark sample.
- Performance claims are relative to native Ladybug `v0.22.1` on the same machine and data, measured through the change 102 runner (Ladybug4j) and the change 103 runner (native) with the exact scope recorded.
- Vector API kernels and generated-stage coverage exist only with a decision record in `docs/not-for-humans/kernel-decisions.md` (change 124.9 and later) that shows a measured win over plain Java; multi-flavor kernels select per batch from exact batch facts.
- Every engine-owned byte that scales with data (pages, operator state, exported results, rebuilt indexes, projected graphs, algorithm state) is leased from the database `MemoryManager`. Spilled state uses Arrow IPC only; there is no object serializer.
- Cross-cutting facts (types and their support level, native format constants, padding, codecs, limits) live in the human-owned contract surface. Behavioral switches over contract enums and sealed types are exhaustive with no `default`.
- Semantic behavior is pinned by self-contained unit tests; native-captured expectations are reserved for format, storage, and a small compatibility suite.
