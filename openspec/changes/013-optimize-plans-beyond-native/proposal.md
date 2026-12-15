# Proposal

Depends on: 005-add-continuous-benchmark-matrix, 011-spill-probes-and-recursive-state (C32 with ic06),
012-cut-flat-tuple-overhead-and-probe-layout (C45-C47 interact with its per-batch work).

Status: moved before the optimizer-rule SPI on 2026-12-15 (maintainer); to be split into several changes before it
starts: the parity-blocking plan items (C33 ic03 join order, C32 duplicate-insensitive expansion with 011), stage
formation and placement (C45-C47), and the optional catalog rules. Alternatives land as rules of the current
internal optimizer, each forceable on and off by a measurement-only option; 016 (optimizer-rule SPI) moves them
onto the public SPI, and the catalog rules may wait for it. Candidates are measured on the 005 matrix. Draft 159
(relation predicates across groups) is folded in as candidate C3.

## Why

Ladybug4j's planner and optimizer started as a port of native `v0.22.1`: join-order enumeration,
cost and cardinality formulas, gates and limits, SIP placement, and several serial operator shapes.
That made results and measurements comparable while the engine grew. The 2026-12-10 thesis drops
parity as a goal: native is the first storage provider and the reference oracle, and a plan copied
from native should lose wherever the engine can run a better one.

The engine's own strengths decide what "better" means. Change 151's ablation (proposed outcome,
awaiting the maintainer's acceptance) credits fused code with 16-22 % of the temporal class A win and
finds it neutral (0.97-1.02) on LDBC, LSQB and fan-out, while class C's 0.02-0.11 of native comes
entirely from change 150's algorithm. Codegen pays where a plan gives fused code enough work per
call: predicate-heavy extends (135.16: 0.82 on temporal medium), long operator chains, fewer and
wider batches. So this change looks for plan shapes that feed fusion and the graph-native
structures (CSR, factorization, multiplicity, counted operators), and for native serial shapes and
constants that were never measured on the JVM.

Most candidates were set aside as "not native", or judged on one query, one scale, one worker or
one session. The parity pins in specs and tests (native join order on recorded shapes, estimate and
plan parity tests) leave with changes 001, 002 and 016.

## What Changes

1. **Identify.** Keep this list: for each candidate, the inherited behaviour, the alternative, the
   evidence with its scope, and the change that found it.
2. **Spike.** Express each alternative as a rule or cost-profile setting on the 016 SPI, so it can
   be forced on and off, and check that it returns the same rows.
3. **Measure.** Run current plan against each alternative on the 005 matrix (scales, workers, cold
   and warm, idle profiles), interleaved, with native beside them.
4. **Decide.** Keep the alternatives that win. A rejection states its coverage and names the shapes
   it did not cover; rejected candidates stay recorded with their numbers.

## Candidates

Add each new candidate here with the change that found it.

- **C1. Cycles that native closes with hash joins (change 141).** LSQB q2, a 4-cycle
  (`person1-knows->person2`, `comment-hasCreator->person1`, `comment-replyOf->post`,
  `post-hasCreator->person2`), and q3, a `knows` triangle with city and country legs, plan hash
  joins only, in Ladybug4j as in native (`EXPLAIN` with the released CLI on LSQB SF1). For q2, an
  intersection on `comment` keyed by `person1` and `post` is a legal shape, and the
  cost model prefers the hash joins. That cause is not verified. q3's native enumeration truncates
  at `MAX_NUM_SUBGRAPH` (change 124.5, design D5), so the surviving plans depend on native's
  container order. Spike: force intersection plans for both at SF1 and compare them with the hash-join
  plans. Change 141's gate measured, at one worker: q2 2.73-2.90 s (native 1.65-1.74 s), q3
  4.29-4.39 s (native 4.03-4.31 s). Plans are equal there, so q2's gap is execution, not plan
  choice.
- **C2. q30's intersection probe start (change 141, design D6).** Ladybug4j starts the probe at
  `creator` (scan 250, extend 300: cost 550 under the native formulas); native's recorded plan
  starts at `post` (600). Measure both starts; if `post` wins, find what the cost model misses.
- **C3. Relation predicates across factorization groups (draft 159, from 145.1 D2; see also C46).** Inherited:
  both extends from the shared node, pair filter after the cross product (as native). Alternative:
  chain plan where the second extend owns the relation conjunct per run, pair kernels over a
  sibling list and the extend's window without flattening, stage ordering across groups, run-level
  loops in emitted stages. Evidence: temporal b01/b02 AML pair windows; b02 about 1.8-2.0x native
  (151 report, AWS, 1 worker).
- **C4. Dependent factorization groups and multi-parent extend ("model B").** Inherited: one output
  batch per bound group, as native. Alternative: dependent groups below the extend and multi-parent
  output batches. Evidence: after model A the degree-1 filter was still 6.6x native (129 D4,
  fan-out database, one CPU); 135.1 notes it is needed to go below native per bound node; the
  maintainer asked to put it first (2026-11-15). Source: 124.12, 129, 135.1.
- **C5. Aggregates below extends.** Inherited: aggregate after the expansion is materialized.
  Alternative: neighbour aggregates evaluated inside the extend, and a grouped reachable-count fast
  path. Evidence: not measured; deferred in 135.2 D4 and 111. Source: 111, 135.2.
- **C6. Top-k into ordered adjacency.** Inherited: top-k after a full extend with native's cap
  `max(10240, 2k)` (45). Alternative: push the window into adjacency read in key order. Evidence:
  none; the generated top-k stage was neutral (136: 1.055 eager, typed medium, 1 worker).
- **C7. Fusion across the hash-join probe (see also C45 (a)).** Inherited: the probe is an operator boundary for fused
  regions. Alternative: one fused stage through probe and downstream predicates for cache-resident
  tables. Evidence: 104 K2 measured probe codegen in one cell (0.86x); 136 found no win from
  operator stages but compared per-row generated loops with vectorized interpreted ones at one
  scale and one worker; the probe was never profiled outside LDBC (135.13). Source: 136, 145.1.
- **C8. Late materialization beyond scans.** Inherited: properties are read where native reads
  them. Alternative: read properties after joins, filters and limits. Evidence: in-scan late
  materialization took q20 SF1 from 203 to 7.8 ms (126, AWS, 4 runs); property reads dominated
  127's point lookups; `resolveStrings` was 7.1 % of q02 (133). Source: 126, 127, 133.
- **C9. Worst-case-optimal intersect chosen by the planner.** Inherited: intersections only where
  native offers them; packed and sorted-adjacency intersects off as in native (13, 17). Alternative:
  offer intersections by cost for cyclic shapes, including hash intersection. Evidence: see C1;
  q30 intersect 0.64x native (141, SF1, 1 worker); hash intersection never measured. Source: 124.5,
  141.
- **C10. Batched DISTINCT input.** Inherited: one tuple per batch into DISTINCT, as native (44).
  Alternative: batched input. Evidence: never measured.
- **C11. Accumulate and aggregate input without one-row batches.** Inherited: one row per batch
  (115 I9), multiplicity repeated as tuples (142). Alternative: batched accumulate, multiplicity
  kept, LIMIT able to cut inside a multiplicity. Evidence: LDBC q12's aggregate received 3,229
  batches of one row each after a FLATTEN before the probe (seen while profiling 136); q30 SF0.1
  eager -28 % from 142's factorized accumulate, SF1 unchanged.
- **C12. Parallel order-by scan.** Inherited: `maxParallelism = 1` "because native's is" (45 D1);
  parallel merge and MSD radix not tried. Evidence: never measured.
- **C13. Parallel join finalize.** Inherited: single-threaded finalize as native (20 D4, 36).
  Evidence: never measured; likely limits multi-worker scaling.
- **C14. Parallel and multi-source variable-length search.** Inherited: one search per source,
  serial on the coordinator (111); weighted shortest path also (152). Alternative: parallel source
  batches on workers, multi-source search. Evidence: eight workers gave 1.00-1.04 (150); parallel
  source batches were a non-goal of 150.1. Recursive state (dense per-node arrays sized by
  `maxOffset`, outboxes, parent records, output RowBuffer) is not spillable; a level split into
  sub-rounds was proposed and never numbered (110, 111).
- **C15. Direction-optimizing BFS.** Inherited: push-only frontiers; pull mode needs reverse CSR
  (110). Alternative: pull levels where the frontier is dense, with a derived reverse CSR where a
  provider lacks one. Evidence: never measured.
- **C16. Concurrent independent pipelines.** Inherited: pipeline dependencies run serially, as
  native (19). Evidence: never measured.
- **C17. EXISTENCE operator.** Inherited: existence as Aggregate, Limit(1) and MultiplicityReducer;
  a dedicated operator was rejected as non-native (17 D6). Evidence: never measured.
- **C18. Costing property reads, flatten, rebuild and blocking state.** Inherited: native cost
  terms only (17). Evidence: property reads dominated 127's lookups; rebuilt-index and temporal
  adjacency builds have measured costs (149: 17 B per edge).
- **C19. Upstream estimator fixes after the tag.** Inherited: `v0.22.1` formulas, including
  multi-table primary-key equality, LEFT/MARK/COUNT join floors and date units that upstream fixed
  later. Evidence: upstream drift audit of 2026-11-20 (135.17 follow-up).
- **C20. q29 selective-side extension.** Inherited: native's plan. Alternative: extend from the
  selective side. Evidence: q29 2.5 ms vs native 0.11 ms; rejected in 127 only as "an unrecorded
  divergence from native", never measured.
- **C21. Lookup-join limits.** Inherited: native's primary-key lookup join (1,024 outer rows, depth
  2) and its maxCost pruning, which Ladybug4j does not reproduce exactly (88 D7/D8, notes:191).
  Alternative: cost-based lookup joins without native's fixed limits. Evidence: not measured.
- **C22. Join-enumeration truncation.** Inherited: DP caps 7/17/129 (13), retention rejecting all
  plans once more than 16 are kept (14), truncation at `MAX_NUM_SUBGRAPH = 128` with survivors in
  libstdc++ container order (124.5 D5). Alternative: limits as cost-profile parameters, enumeration
  order independent of container order. Evidence: LSQB q3 (see C1); q6 SF1 divergence accepted.
- **C23. Relationship statistics in join order and filter cardinality.** Inherited: relationship
  property statistics stay physical (`storage/native-ladybug`); 135.15 P10 permits their use but
  the code passes `false`. Evidence: 135.8 used chunk min/max only for pass fractions (a01 0.76).
- **C24. Fusing structural kernels.** Inherited: list, struct, map, union and path operations and
  every string function are unfusable (`STRUCTURAL`; 109 D5, 112 D6, 113 D4, 114 D6, 156 D2) because
  the fused ABI has no child cursor or string output. Evidence: not measured; nested data dominates
  Parquet and Lance providers, and strings are a planned matrix workload. Also fused `CASE` with
  STRING, INTERNAL_ID, nested, 128-bit or INTERVAL results, which stays scalar (119 I3, 123 D6, 144).
- **C25. Zero-copy struct field extraction and struct assembly.** Inherited: copies for
  `STRUCT_EXTRACT`, struct assembly and `properties()` ("no measurement asks"; 112, 113, 114).
  Evidence: never measured.
- **C26. Runtime re-planning and worker and path choice from observed numbers.** Inherited: worker
  count is a user setting; only path tiering adapts (151.2); K7 forbids variant choice by estimate
  (one 104 session). Alternative: re-plan or re-size from observed cardinalities and pass rates
  (exact facts after a batch), including join build sizing and predicate order. Evidence: asked by
  the maintainer on 2026-11-03, 2026-11-20 and 2026-12-08; 107 deferred recompilation with observed
  statistics; 135.8 set aside runtime predicate reordering under K7, and estimates for monotone
  arithmetic predicates as "no native counterpart".
- **C27. Cost-based secondary index use.** Inherited: native's unconditional equality rewrite
  (129.3), no range or cast keys. Evidence: the rewrite won overall (LDBC SF1 0.61 at 1 worker,
  0.72 at 4) but made q12 1.12x slower; a cost-based choice was never tried.
- **C28. Native SIP heuristics and placeholder passes.** Inherited: `SIP_RATIO`, semi-mask targets,
  no probe-to-build SIP under a pushed LIMIT (14, 17), recursive cost constants (135.15 D4), and
  placeholder passes (group-key predicate pushdown parts, `AggKeyDependencyOptimizer`), and
  intersection build-to-probe SIP target lists (141 D7). Evidence: never measured as Ladybug4j
  choices.
- **C29. Smaller plan-shape items.** Neighbour-node predicates before their scan (145.1 non-goal);
  primary-key lookup for an optional leg (116 P1); offset lookup instead of a whole-table hash for
  property probes (114 D5); per-arm LIMIT push-down in UNION (154); statistics-driven join order
  inside subqueries (117 I9); parallel merge of ungrouped COUNT(DISTINCT) (43 D5); literal typing by
  context so zone maps still apply (121 D4; native literal typing also casts the column per row, for example
  `CAST(a.risk, INT64)` in the scenario `node-bool` plan, 2.8x native); native PK-lookup and property-seeded shortcuts on a
  non-empty left plan, not ported (35.1 D7); node-offset row order for unsorted bound batches
  (135.1); UNWIND range copy instead of per element (153); factorized UNION output and a cross
  product that re-reads its build side per probe batch (154). Evidence: none measured.
- **C30. Native count placeholders and rewrites never ported.** Inherited: placeholders for the
  cross-product-to-hash-join conversion (17) and `CountRelTable` variants (reachable, active-bound,
  sorted-offset, constant SUM, degree top-k; 124.6 D8); single-threaded anti-edge chain arithmetic
  (124.6 D6). Alternative: implement the ones a matrix shape needs. Evidence: none of them has a
  number. Source: 17, 124.6.

- **Candidates C31-C48 from the change 005 session (2026-12-13/14) and its review.** Scope of every number below unless stated:
  AWS c7i.4xlarge, C1E/C6 off, Temurin 25.0.4.1, tree 7e4c7998, native v0.22.1 same host; "smoke" marks a single
  short-warm-up fork (indicative only); profiles are async-profiler CPU at 1 worker after 20 s of warm-up.
- **C31. Conjunct order from observed pass rates and cost.** Inherited: conjuncts evaluated in text order.
  Alternative: per-morsel order from exact batch facts (pass rate and cost per conjunct), never per row.
  Evidence: scenario hub ladder (selective conjunct last, 4M hub edges, plan `scenario-edges`, 4 rounds): native
  20 / 47 / 200 ms at depth 1 / 4 / 16; Ladybug4j 0.21 / 0.10 / 0.02 of native at 10^-4 but 2.59 / 2.07 / 0.91 at
  10^-1, because only the extend's in-scan predicates are ordered by chunk-statistics pass fraction (legacy 135.8);
  filters above the scan and dense selectivities keep text order. Test: scenario `hub-sparse-*`.
- **C32. Duplicate-insensitive variable-length expansion.** Inherited: `knows*1..k` enumerates walks; DISTINCT or
  `count(DISTINCT)` downstream removes the duplicates. Alternative: frontier sets with per-level dedup when every
  consumer ignores multiplicity. Evidence: LDBC-shaped ic05/ic06/ic09/ic11 at SF0.1 smoke 4-52x native
  (932 vs 45 ms, 327 vs 76, 681 vs 37, 247 vs 4.7); profiles show the cost after the expansion (hash payloads,
  per-row gathers). Test: `ldbc-shapes-sf1`/`sf10`.
- **C33. Join order around recursive extends** (proposed to move to 007 as a parity blocker). Inherited: a recursive extend may sit on the probe side of a plan
  that first builds a hash table over every other node's neighbours. Evidence: LDBC-shaped ic03 (friends of
  friends' posts in two countries) builds all persons' posts and places before the 1..2-hop `knows` expansion
  from the primary-key person; no result within 2 minutes at SF0.1, native 24 ms. Test: ic03 at SF0.1 and SF1.
- **C34. Intersections without statistics, with filtered builds and beyond the exact levels.** Inherited
  (`JoinOrderStep`, `JoinOrderEnumerator`, `CardinalityEstimator`): without statistics the reference order
  closes cycles with hash joins only; intersections only at exact DP levels (<= 7), only when every relationship
  into the node is used, never with a `NodeLabelFilter` on the bound node, and costed with whole relationship
  scans as builds (so a selective side always prefers the hash join); sorted-merge kernel only. Alternative:
  builds from the already filtered subplans, the level cap and the all-relationships rule as cost-profile
  parameters, hash intersection. Evidence: LSQB q2 (4-cycle) and q3 (triangle) are intersect-eligible by shape;
  q3 is 1.07x native at 1 worker and 3.99x at 8; q2 1.51-1.66x (plan `lsqb-sf1`).
- **C35. Counting pushed into CSR.** Inherited: `count(*)` over the last extend enumerates edges. Alternative:
  degree sums from CSR offsets, factorized counting through chains. Evidence: every LSQB query is a `count(*)`
  over joins (1.36-1.68x native); bi03 (top commenters) is an in-degree ranking.
- **C36. Grouping key reduction by functional dependency.** Inherited: grouping by `t.name` carries the string
  through join payloads and hashes it (native's `AggKeyDependencyOptimizer` is a placeholder here, C28).
  Alternative: group by the node ID, fetch the property after aggregation. Evidence: bi02 and bi04 profiles
  spend 31-40 % on string payload gathers, resets and string hashing.
- **C37. Eager aggregation below joins.** Evidence: bi04 (country x tag counts), scenario `edge-group-city`.
- **C38. Multi-hop semi-join reduction (predicate transfer) with word-level masks.** Inherited: one-hop SIP with
  per-row mask tests (14-29 % of LDBC q02/q04/q12, 007 cause 3). Alternative: Yannakakis-style transfer of
  bitmaps along the join tree for acyclic shapes.
- **C39. Literal pre-processing hoisted out of row loops.** `CONTAINS` needle tables built once per execution;
  low-cardinality string comparisons in the dictionary domain. Evidence: `StringKernels.contains` 21 % of
  LDBC q05 and of scenario `str-edge-contains`; `compareBytes` 12-16 % of q06 and `node-bool`.
- **C40. Small-domain aggregation without hashing.** Inherited: hash aggregation for every key. Alternative: an
  array aggregate when the key domain is a small integer range known from statistics or type (INT8, BOOL).
  Evidence: scenario `edge-group-channel` (4 groups) spends 22 % in hash `locateAll`/`findOrAppend`; smoke 2.4x
  native.
- **C41. Fused scan-decode-filter-aggregate for single-pipeline scans.** Evidence: scenario `edge-case-sum`
  (smoke 3.0x native) spends 25 % maintaining validity bitmaps between CASE arms and 5 % in megamorphic
  interface stubs; `node-double` and `node-bool` are decode-bound (009).
- **C42. Worker count from expansion, not source rows** (proposed to move to 007; measured: `scheduler.rowsPerWorker=1`
  took LSQB at 4 workers from 1.56 to 1.27 of native). Inherited: `min(threads, ceil(source rows /
  rowsPerWorker))` workers. Evidence: LSQB q6 ran one worker at 4 threads over 11,000 source persons expanding
  to 1.67 billion rows (0.47 -> 2.54x native from 1 to 8 workers). Alternative: size from estimated or observed
  expansion, or split a small source into finer morsels after the first batch (with C26).
- **C43. Plan-level elimination of per-execution setup for point queries** (with 008): LDBC fixed-cost group
  1.41x at SF1 / 1 worker, 110-960 KB heap per execution.
- **C44. Late materialization across joins and top-k.** Evidence that it pays where it already applies: scenario
  `node-project` 0.19x and `hub-project` 1.22x native (smoke).

- **C45. Stage formation as a plan decision.** Native evaluates operator at a time, so where a predicate or
  expression sits never mattered there and was never measured. Here it decides what fused code can do. Inherited
  (all syntactic, no cost model):
  - a region is a maximal run of adjacent Filter and Projection operators in one pipeline
    (`PhysicalMapper.expressionStages`); every other operator ends it: CSR extend, flatten, limit, hash-join
    probe, node-label filter, unwind, sources and sinks;
  - an extend's owned predicates get one single-filter stage per conjunct (`ScanRelTable.predicateStages`);
    aggregates, hash work and top-k are separate operator stages, and fused aggregate arguments are the only
    fusion across an operator boundary;
  - compilation is all or nothing per region: one unsupported node (a string result, a structural kernel, a CASE
    with an INT128 or INTERVAL result) sends the whole region back to the interpreter;
  - inside a region, generated loops split at a factorization-group change and at 64 nodes; calls merge only
    within one step, never across a filter; 8,000 bytes per method;
  - the adaptive 200 ms trigger decides when a region compiles, never what it contains.

  Evidence that the definition, not code generation, caps the gain: expression regions were a median of about
  3 % of interpreted LDBC SF0.1 time (q13 66.9 %, q22 41.7 %, q02 26.6 %; legacy 100, laptop, single executions),
  which legacy 135 read as "Amdahl caps LDBC gain near 1.0-1.05"; in the 005 session adaptive is equal or worse
  where work sits outside regions (LSQB 1.62 against 1.55 interpreted at 4 workers) and 2.6-4.2x faster where a
  deep expression sits inside one (`edge-case-sum` 2.76 -> 0.65, `node-case` 1.26 -> 0.49, temporal a10 0.61 ->
  0.20).

  Alternatives, each switchable and measured on its own:
  (a) regions that run through an extend's output and a hash probe in one loop (the produce/consume pipeline of
  data-centric compilation; C7 for the probe);
  (b) partial fusion: fuse around an unsupported node with an interpreter call for it, instead of dropping the
  region;
  (c) membership by cost: fuse when estimated work per row times rows repays compilation, with caps on fields
  and nodes (Spark's whole-stage code generation also splits at operators without generated code and falls back
  over a field count and a method-size limit);
  (d) one stage for cheap owned extend conjuncts against one stage per conjunct (ordering wins at sparse
  selectivities, fusion at dense ones: hub ladder at 10 % and depth 16, 0.91 interpreted against 0.75 adaptive);
  (e) common subexpressions across filter and projection steps.
  (f) the loop shape inside a region: generated filter regions call the interpreter's build-time kernels per
  batch instead of emitting one data-centric loop (legacy 134: a single-filter region spent about 2x the samples
  of the same kernel run by the interpreter, cause unresolved without hsdis; decision status revisit). Which shapes
  want a fused per-row loop and which a chain of batch kernels (the compiled-against-vectorized trade-off) is part
  of this candidate.

  Test: region share per query in the matrix report, the placement ladder of 036, interpreted, adaptive and eager
  cells.
- **C46. Predicate placement that feeds fusion.** Inherited: placement follows native's evaluability rules.
  `FilterPushDownOptimizer` pushes a conjunct below an extend or to one side of a cross product only when that
  side's schema can evaluate it, and stops at hash joins, projections, flattens, aggregates and recursive extends.
  An extend owns only conjuncts over its own properties and flat or single-state bound-side values; a scan takes
  only conjuncts over its own properties. A conjunct over two unflat groups (two edges of a 2-hop, both sides of a
  join) stays a FILTER after the operator that brings them together. Alternative: place each conjunct where the
  largest fused stage can apply it earliest: inside the second extend as a relation predicate across groups (C3),
  through the probe (C7), or as an implied cheap pre-filter (for example a bound `t1.ts` turning
  `t2.ts > t1.ts AND t2.ts - t1.ts < w` into a range on the second extend's timestamps); and the reverse, keep a
  conjunct out of a per-conjunct scan stage when a downstream fused projection evaluates it cheaper. Evidence:
  scenario `aml-relay` 0.96-1.08 in every mode and temporal b02 2.1-2.2 in every mode (005 session), both with
  their cross-edge conjuncts in a separate filter; legacy 145.1's bound-side owned predicates gave a05 0.880
  eager. Test: the placement ladder of 036.

- **C47. Memory-level parallelism in hash probes.** Inherited: a probe looks up one key after another; fused
  probe code was dropped after one JMH shape (legacy 104 K2: CSR gather kept 1.29x in memory, the probe fell to
  0.86x; decision status revisit), and change 136's generated hash stages did not win on LSQB-like probes.
  Alternative: hash a whole batch first, then probe with independent, interleaved lookups (group prefetching or
  asynchronous memory-access chaining; Java has no prefetch instruction, but independent loads let the CPU overlap
  misses), radix-partitioned builds that fit a cache level, and fusion only of the work after the probe (relaxed
  operator fusion). Evidence: LSQB is probe-bound in both engines (25-35 % of Ladybug4j samples in the flat-key
  probe of q2, q5 and q8), and adaptive is worse than interpreted there (1.62 against 1.55 at 4 workers, 005
  session).
- **C48. Constants that the JIT can fold.** Inherited: generated stages read literals through
  `StageConstants.longAt(slot)` and friends from a final field of the hidden class, so a class serves every
  statement of one shape, and C2 never sees the values as constants (no strength reduction of `x % 7`, no folded
  range test, no needle-specific search). Alternative: literals as hidden-class data or dynamic constants (still
  typed slots, never source text), against the cache reuse it costs. Evidence: none measured.

## Non-goals

- Execution-side gaps with equal plans (such as LSQB q2 and q4 at change 141); their attribution is
  in 005's session (007's evidence section) and their fixes in execution changes (007). Fused decode is 009.
- Changing results: every alternative returns the rows of the plan it replaces.

## Capabilities

Decided per candidate in the design; expected: `optimizer/rules`, `optimizer/cost-model`,
`planner/logical-query`, `codegen/fused-stages`, `graph/recursive-runtime`, and the
`processor/*` capabilities of operators whose shape changes.

## Impact

`planner`, `optimizer`, `processor`, `codegen`, `graph`, `benchmark` (matrix cells for candidates).
