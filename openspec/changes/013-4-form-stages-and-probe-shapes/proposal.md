# Proposal: Form stages and probe shapes

Depends on: 005-add-continuous-benchmark-matrix, 012-cut-flat-tuple-overhead-and-probe-layout (C45-C47 interact
with its per-batch work). Draft 159 (relation predicates across groups) is candidate C3.

Stage formation and placement: which operators share a fused stage, where predicates and probes sit, and serial
operator shapes inherited from native.

Split from 013-optimize-plans-beyond-native on 2026-12-16 (maintainer assigned 013-1..013-5). Candidate ids C1-C49 stay as in 013, each in exactly one of the five changes; the shared Why and method are repeated in each. Alternatives land as rules of the current internal optimizer, each forceable on and off by a measurement-only option (step 2 below predates that decision of 2026-12-15); 016 (optimizer-rule SPI) moves them onto the public SPI. Candidates C31-C48 carry the 005-session scope below.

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

- **Candidates C31-C48 from the change 005 session (2026-12-13/14) and its review.** Scope of every number below unless stated:
  AWS c7i.4xlarge, C1E/C6 off, Temurin 25.0.4.1, tree 7e4c7998, native v0.22.1 same host; "smoke" marks a single
  short-warm-up fork (indicative only); profiles are async-profiler CPU at 1 worker after 20 s of warm-up.

- **C3. Relation predicates across factorization groups (draft 159, from 145.1 D2; see also C46).** Inherited:
  both extends from the shared node, pair filter after the cross product (as native). Alternative:
  chain plan where the second extend owns the relation conjunct per run, pair kernels over a
  sibling list and the extend's window without flattening, stage ordering across groups, run-level
  loops in emitted stages. Evidence: temporal b01/b02 AML pair windows; b02 about 1.8-2.0x native
  (151 report, AWS, 1 worker).

- **C7. Fusion across the hash-join probe (see also C45 (a)).** Inherited: the probe is an operator boundary for fused
  regions. Alternative: one fused stage through probe and downstream predicates for cache-resident
  tables. Evidence: 104 K2 measured probe codegen in one cell (0.86x); 136 found no win from
  operator stages but compared per-row generated loops with vectorized interpreted ones at one
  scale and one worker; the probe was never profiled outside LDBC (135.13). Source: 136, 145.1.

- **C24. Fusing structural kernels.** Inherited: list, struct, map, union and path operations and
  every string function are unfusable (`STRUCTURAL`; 109 D5, 112 D6, 113 D4, 114 D6, 156 D2) because
  the fused ABI has no child cursor or string output. Evidence: not measured; nested data dominates
  Parquet and Lance providers, and strings are a planned matrix workload. Also fused `CASE` with
  STRING, INTERNAL_ID, nested, 128-bit or INTERVAL results, which stays scalar (119 I3, 123 D6, 144).

- **C25. Zero-copy struct field extraction and struct assembly.** Inherited: copies for
  `STRUCT_EXTRACT`, struct assembly and `properties()` ("no measurement asks"; 112, 113, 114).
  Evidence: never measured.

- **C31. Conjunct order from observed pass rates and cost.** Inherited: conjuncts evaluated in text order.
  Alternative: per-morsel order from exact batch facts (pass rate and cost per conjunct), never per row.
  Evidence: scenario hub ladder (selective conjunct last, 4M hub edges, plan `scenario-edges`, 4 rounds): native
  20 / 47 / 200 ms at depth 1 / 4 / 16; Ladybug4j 0.21 / 0.10 / 0.02 of native at 10^-4 but 2.59 / 2.07 / 0.91 at
  10^-1, because only the extend's in-scan predicates are ordered by chunk-statistics pass fraction (legacy 135.8);
  filters above the scan and dense selectivities keep text order. Test: scenario `hub-sparse-*`.

- **C41. Fused scan-decode-filter-aggregate for single-pipeline scans.** Evidence: scenario `edge-case-sum`
  (smoke 3.0x native) spends 25 % maintaining validity bitmaps between CASE arms and 5 % in megamorphic
  interface stubs; `node-double` and `node-bool` are decode-bound (009).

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

- Execution-side gaps with equal plans; they belong to execution changes (draft 043 and later).
- Changing results: every alternative returns the rows of the plan it replaces.

## Capabilities

Decided per candidate in the design; expected: `codegen/fused-stages`, `optimizer/rules`, `processor/*` operators whose shape changes.

## Impact

`planner`, `optimizer`, `processor`, `codegen`, `benchmark`.
