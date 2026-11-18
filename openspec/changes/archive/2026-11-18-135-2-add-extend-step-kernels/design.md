# Design

## Context

The proposal was written as change 148, before change 135.1. Change 135.1 made the extend decode
one batch of up to 2,048 children per window of bound nodes and serve each node as a range of it,
and change 126's scan predicates already run inside that batch. This design starts from that tree.

## Decisions

### D1. What exists (code study, 2026-11-17)

**Predicates inside the extend.** Change 126's scan predicates are the only real push-down:
`PhysicalMapper.collectScanPredicates` (`PhysicalMapper.java:2654-2691`) walks the chain of filters
directly above an extend, nearest first, and takes conjuncts until the first one that may raise
(`errorFree`, `:2694-2718`: every function `ErrorBehavior.NEVER`; CASE, node, rel, path, variable,
lambda and subquery expressions rejected). A conjunct is taken only when it reads the extend's
relationship properties, literals and parameters (`readsOnly`, `:2724-2755`); neighbour IDs,
bound-side properties (`a.createdAt`) and neighbour-node properties are not eligible, and
`ScanPredicates.of` drops conjuncts over ID, LIST and STRUCT slots (`ScanPredicates.java:44-53`).
Every rel scan of the extend gets them, so both directions and several tables work.

They run in `RelTableScanState.applyRowFilter` (`RelTableScanState.java:934-1003`) once per
storage batch: per stage, decode the stage's slots at the surviving rows, evaluate one interpreted
`ExpressionEvaluator` (`ScanPredicateFilter`, interpreted in every mode, change 126 D6), compact
rows, neighbour IDs and prefix offsets in place, drop parents left without rows; the other slots
then decode at the survivors. In the windowed path of change 135.1 (single table, single
direction) one storage batch covers a window of bound nodes; otherwise one bound node.

The predicates are hints: `ScanPredicateFilter` declines once more than half of the sampled rows
pass and re-samples every 16th batch (`native-node-scan` "Scan predicates that keep most rows are
sampled"), and every filter stays in the plan ("Scan predicates never change errors"). So the
filter above the extend re-evaluates every conjunct on every served bound node's range
(`Filter.java:86-115`; the generated region the same, `GeneratedRegionState.java:425-450`).

**Logical pushed predicates** (`FilterPushDownOptimizer.java:120-143,377-388`) are zone-map hints
on `Extend.pushedPredicates`; the physical mapper reads them only for node scans
(`PhysicalMapper.java:1007`), so on the extend they are unused.

**Neighbour aggregates.** None per bound node. `CountRelTable` is a stub; `CountExtendChain` and
`CountAntiEdgeChain` count whole keyless chains; `AggregateWorker` already consumes the unflat
neighbour group without flattening (multiplicity times selected count) but receives one batch per
served bound node. `RelTableScanState.degree` exists and has no processor caller.

**Code generation.** Only filter and projection operators form expression-stage regions
(`PhysicalMapper.java:2421-2442`); the extend always ends one (`pipeline-runtime` "Distinct
boundary kinds"); scan predicates are never generated. `PredicateEdgeStep` (recursive extend) is a
borrowed interpreted predicate over a neighbour batch, the same shape, out of scope (change 150).

**Temporal queries.** `TIMESTAMP - TIMESTAMP` and `TIMESTAMP ± INTERVAL` are registered
unimplemented (`FunctionRegistry.java:516-525`), change 145. So the relation predicates of the
proposal's motivation (`t.ts - a.createdAt < INTERVAL('7 days')` in a05, the pair windows of b01
and b02) do not run in Ladybug4j yet; a01-a03 and a06 (time windows and amount thresholds on the
edge) do.

On the 135 checkpoint (AWS, one worker, before change 135.1), `a01` (1 % window and an amount
threshold) took 1,193 ms against native's 279 ms (4.3x) and its unfiltered control 1,319 ms:
the filter saved almost no time. Its profile: `RelTableScanState.applyRowFilter` 72 % inclusive,
of which `ScanPredicateFilter.filter` 31 % (interpreted `FunctionExpressionEvaluator`), the rest
decoding the predicate columns of every edge. On temporal-small the plan drops 998,368 of
1,003,650 edges inside the extend.

### D2. Attribution on the change 135.1 tree (AWS, 2026-11-18)

AWS c7i, one worker, shallow idle, long warm-up, one fork per cell; async-profiler CPU samples
over each profiled fork's measured window (20,000-run cap, 30 s); native `lbug` v0.22.1 in the same
session. Times are the profiled forks' medians, because three of the timing forks settled into a
slow steady state (`a01` interpreted 989 ms against 527 ms in the profiled fork, `a01_ctl`
2,160 ms against 1,096 ms; change 135.6's subject).

| Query | Interpreted | Eager | Native | Interpreted / native |
|---|---|---|---|---|
| `a01` 1 % window, amount threshold | 527 ms | 465 ms | 262 ms | 2.0 |
| `a02` 10 % window, count | 483 ms | 469 ms | 308 ms | 1.6 |
| `a03` 50 % window, sum by currency | 1,293 ms | 1,142 ms | 3,010 ms | 0.43 |
| `a06` window, CASE score | 1,474 ms | 970 ms | 2,367 ms | 0.62 |
| fan-out `d0016-filter-10` | 31.8 ms | 32.8 ms | 10.6 ms | 3.0 |
| fan-out `d1024-filter-10` | 12.8 ms | 13.8 ms | 3.1 ms | 4.1 |
| typed `ets-extend` | 1,114 ms | 1,108 ms | 734 ms | 1.5 |

Inclusive shares of the query thread's samples (interpreted; stage decode is `applyRowFilter`
minus the evaluation, so it includes the stage loop itself):

| Query | Predicate evaluation (`ScanPredicateFilter.filter`) | Re-decode at survivors (`decodeBatch`) | Predicate-column decode (stage decode) | Of which validity writes | Aggregate self |
|---|---|---|---|---|---|
| `a01` | 13.0 % | - | 54.6 % | 13.8 % | 0.6 % |
| `a02` | 8.6 % | 10.4 % | 39.5 % | 10.5 % | 1.5 % |
| `d0016-filter-10` | 12.9 % | 14.9 % | 3.1 % | 4.1 % | 2.5 % |
| `d1024-filter-10` | 20.3 % | 31.4 % | 10.5 % | 7.4 % | 0.2 % |
| `ets-extend` | 3.5 % | 8.8 % | 10.5 % | 2.4 % | 2.7 % |

Findings:

1. **Re-decoding the predicate column at the survivors** is the largest single avoidable cost on the
   hub filters (31 % of `d1024-filter-10`). When some rows fail, `decodeBatch` decodes every
   projected slot again at the survivors, including the predicate's own slots
   (`RelTableScanState.java:1006`), and those slots are projected only because the filter above
   re-applies the predicate. On `d1024-filter-10` the re-decode of 10 % of the rows costs three
   times the stage decode of all rows (scattered survivor runs).
2. **The predicate evaluation itself** is 4-20 %: the share a fused, generated predicate kernel can
   attack. `a01`'s two timestamp comparisons and its DECIMAL product run as three interpreted
   stages.
3. **The decode of the predicate columns** dominates the temporal windows (55 % of `a01`), and
   validity writes for columns without nulls are a quarter of it. This is decode work, not a
   kernel's. Native skips nothing here: in its `PROFILE` of `a01` (change 135 session, temporal
   medium) `SCAN_REL_TABLE` emits all 10,036,794 edges with their properties in 46 ms, and its
   filters take 252 ms; our stage decode alone is about 55 % of 527 ms, about 290 ms, six times
   native's scan. Window-bounded decode over time-ordered adjacency remains change 149.
4. **Neighbour aggregates** would save the per-served-node hand-off to the aggregate: the aggregate
   self time is 0.2-2.7 % and serving a parent (`ScanRelTable.serveParent`) 4.8 % on
   `ets-extend`. Change 135.1 already removed the per-bound-node decode this part of the proposal
   was aiming at.
5. The residual `Filter` above the extend costs little now (it sees only survivors), except that it
   forces the projection of finding 1.

### D3. Plan

Steps, each measured on AWS against the tree before it in the same session (the fan-out filter
cells, typed `extend`, temporal-medium a01-a03 and a06, LDBC SF0.1 and SF1 as regression
controls), kept only with a win beyond the noise rule:

1. **Survivor values kept, not decoded again** (finding 1). When a predicate stage drops rows,
   every fixed-width slot an earlier or the current stage decoded is compacted in place to the
   survivors, with the rows the compaction already moves (row scratch, neighbour IDs, prefix
   offsets), and stays current; only UTF-8 and other variable slots decode again. The copied
   bytes are counted as `COMPACT`. No plan, counter or result changes otherwise; a storage-only
   step.
2. **Owned extend predicates** (finding 5). The error-free conjuncts change 126 takes for an extend
   become the extend's own predicates: the mapper removes them from the filters above (a filter
   left without conjuncts disappears), the extend always applies them (no sampling decline, which
   would leave no one to apply them), and `EXPLAIN` lists them as the extend's predicates. Node
   scans keep change 126's hint semantics. Errors cannot change: owned predicates are error-free,
   and the filters keep every conjunct from the first one that may raise. The gain is the
   residual filter's per-served-node save, evaluate and restore.
3. **Generated predicate kernel** (finding 2; the code-generation part of the proposal; reverted
   after its gate, D5): in the
   eager, tiered and adaptive modes the owned predicates of one extend lower to one fused stage
   from the change 105 emitter over the extend's predicate slots, which evaluates the conjunction
   in one pass and writes the kept positions; the interpreted mode keeps the build-time kernels.
   Same values, validity, kept rows and counters as the interpreted predicates (differential
   tests); the extend stays a visible operator and lists its kernel. Mechanism: the mapper
   describes each owned predicate stage as a one-step filter region over the extend's own chunk
   (`ExpressionStageRegion` with one `FilterStep`, row domain the extend's chunk), which
   `CodegenBackend.prepare` lowers and compiles like any region; `StageBindings` carries the
   compiled stages keyed by the extend's operator ID, outside `byFirstOperatorId`, so no operator
   chain is replaced; `ScanPredicateFilter.filter` binds a `StageFrame` from the extend's chunk the
   way `GeneratedRegionState` does, calls `CompiledStage.run`, and reads the kept positions from
   the step's mask. A stage that is not generated keeps its interpreted evaluator.

Not in this change, pending the maintainer (D4): relation predicates over bound-side values,
predicates that may raise, neighbour aggregates, and validity-free decode of columns without nulls.

### D4. Questions for the maintainer (2026-11-18)

1. **Relation predicates need change 145.** The AML predicates that relate the edge to the bound
   node or to another edge (`t.ts - a.createdAt < INTERVAL('7 days')` in a05, the pair windows of
   b01 and b02) need `TIMESTAMP - TIMESTAMP` and `TIMESTAMP ± INTERVAL`, registered unimplemented
   (`FunctionRegistry.java:516-525`) and owned by change 145, which comes later in the order.
   Recommendation: keep bound-side broadcast values out of this change and add them, with those
   queries as their gate, to a follow-up right after change 145; alternatively move the timestamp
   and interval arithmetic of change 145 into a small change before this one.
2. **Neighbour aggregates** (finding 4): at most about 5 % on the measured shapes after change
   135.1. Recommendation: drop them from this change and record the measurement.
3. **Predicates that may raise** (integer arithmetic, `/`, `%`): none of the measured queries has
   one in an extend's filter. Recommendation: leave them to the filter above, as today.
4. **Decode cost of predicate columns** (finding 3, the largest share on the temporal windows and
   six times native's scan of the same column): not a kernel. Recommendation: a separate change after this one (validity-free decode of
   columns without nulls, decode plumbing per run), or fold it into change 135.3's scope review.

### D5. Results

- Step 1: `RelScanRowFilterTest` (two stages over a nullable INT64 property across long and short
  lists, a null-keeping stage after a drop) agrees with an unfiltered scan and reports `COMPACT`
  bytes; all storage, processor and main tests pass.
- Step 2: `ExtendWindowDifferentialTest` (14 cases: both directions, undirected, two hops with a
  predicate on each, two relationship tables, an unselective predicate, `IS NULL`, nullable
  weights, hubs at and around the batch capacity) agrees with a Java reference;
  `PhysicalMappingTest` pins that the owned filter disappears and that conjuncts above one that
  may raise stay in their filters; `ExecutionAllocationBudgetTest` pins the per-batch heap budget
  and no native allocation per batch with owned predicates. The in-memory relationship source
  now applies the row filter as the native scan does (it ignored it before, which owned predicates
  no longer allow).
- Gate of steps 1 and 2 on AWS (2026-11-18, c7i, one worker, shallow idle, long warm-up; base =
  the change 135.1 tree, s1 = base with step 1, head = steps 1 and 2; interleaved in one session;
  medians; checksums equal in every cell):

  | Cell | s1 / base | head / base |
  |---|---|---|
  | fan-out (12 queries), round 1 / round 2 | 0.950 / 0.919 | 0.907 / 0.936 |
  | fan-out `filter-10`, `d0016` / `d0256` / `d1024` (two rounds) | 0.88-0.90 / 0.68-0.79 / 0.72-0.81 | 0.76-0.78 / 0.77-0.79 / 0.75-0.79 |
  | typed `extend` (4 queries) | 0.969 | 0.851 |
  | temporal medium (6 queries, 2 forks) | 0.886 | 0.798 |
  | temporal `a02` 10 % window | 0.64 | 0.52 |
  | LDBC SF0.1 / SF1 (30 queries) | - | 0.965 / 0.981 |

  LDBC single-fork medians above 1.2 (SF0.1 q08, q09, q12, q17 2.52, q24; SF1 q17, q24, q26) are
  on plans without owned predicates (q17, q24 checked: no relationship predicate), and q17's
  minimums are equal (2.37 against 2.44 ms, 5.71 against 5.83 ms; the bimodal q17 of change 135).
  Both steps kept.

- Step 3 (generated extend predicate kernel): implemented (`ScanPredicateKernel`, a per-worker
  binder of the compiled one-filter region over the extend's chunk, `StageBindings` keyed by the
  extend, compiled with the statement's regions) with differential tests over interpreted, eager
  and adaptive modes and an eager allocation budget, all green. Gate on AWS (2026-11-18, eager
  mode, one worker, same session; s12 = steps 1 and 2, head = steps 1 to 3; checksums equal):

  | Cell | s12 / base (eager) | head / s12 (eager) |
  |---|---|---|
  | fan-out (12 queries) | 0.898 | 0.999 |
  | typed `extend` (4 queries) | 0.803 | 0.958 |
  | temporal medium (6 queries, 2 forks) | 0.823 | 1.048 |
  | temporal `a01` / `a02`, minimums | - | 1.09 / 1.12 (446 against 485 ms, 257 against 289 ms) |
  | LDBC SF0.1 | - | 0.981 |

  The kernels were bound (the extend listed as a generated region in every run), and the
  interpreted controls were unchanged (temporal 1.005). A generated single comparison is no faster
  than the build-time kernel the interpreter already runs per batch, as change 135's typed
  `filter-10` cells showed for node scans (eager / interpreted 1.036), and the frame binding per
  window costs the rest. **Step 3 reverted** (proposal: kept only with a measured win); its patch
  is not kept in the tree. The eager column also answers step 2's risk: owning the predicates did
  not cost the eager mode its generated filter (a01_ctl, a DECIMAL product on every edge, 0.88).
  The code-generation part of the proposal therefore has no measured case on today's extend
  predicates; arithmetic-heavy predicates on every edge would be the case to revisit (D4).

### D6. Maintainer's answers (task 1.2, 2026-11-18)

1. Relation predicates over bound-side values: a follow-up right after change 145, which supplies
   the temporal arithmetic: change 145.1 (`145-1-add-relation-predicates-to-extends`).
2. Neighbour aggregates: dropped from this change (at most about 5 % after change 135.1, D2).
3. Predicates that may raise: stay in the filter above the extend, as today.
4. Decode cost of relationship property columns: a new change right after this one, change
   135.2.1 (`135-2-1-cut-relationship-column-decode-cost`).

The maintainer accepted the change for archiving with steps 1 and 2 kept and step 3 reverted.
