# Design

## Context

Change 135.2 made the conjuncts directly above an extend that read only its relationship properties,
literals and parameters part of the extend: the storage scan evaluates them in stages over each
decoded window (up to the batch capacity of relationships, many served parents), drops the failing
rows with their neighbour IDs, and decodes the other columns only at the survivors. Change 135.16
added conjuncts that may raise behind owned guards and the generated kernel of each stage. A
conjunct that also reads a value of the extend's bound side (`t.ts - a.createdAt < INTERVAL('7
days')`, temporal a05) stays a `FILTER` above the extend today: `PhysicalMapper.readsOnly` rejects
any property outside the extend's projection, and the filter then runs once per served parent over
every decoded relationship.

The mechanism this change needs did not exist: the predicate pass runs inside the storage scan,
before the extend publishes a parent; one window covers many parents, so a value of the bound side
is not one value per call; and a generated predicate stage accepted only columns of the scan's own
rows.

## Decisions taken with the maintainer (2026-11-24)

1. **Guards.** A conjunct that may raise follows the main-spec rule of change 135.16 ("Extend
   predicates that may raise stay behind their guards"), not the proposal's "error-free only", which
   predates it. `x / y > 0.5` alone may be owned: the query fails either way, only the reported row
   differs. `y = 0 OR x / y > 0.5` is one conjunct and is never split.
2. **Scope: bound-side values only.** A value an owned conjunct reads outside the extend's own
   relationship properties must be one value per served parent: a property of a group that is flat
   when the extend runs. That covers the bound node's properties (a05) and properties of an earlier
   relationship or node flattened on the bound side (`t1` when `t2` extends a chain `a -> t1 -> b`).
   It does not cover b01 and b02 as planned today: their pair conjuncts (`t2.ts - t1.ts < ...`)
   relate two sibling extends of one bound node, an unflat list against the extend's own list. Those
   shapes, with the planner decisions they open (choosing chain or sibling plans by the predicate,
   stage splitting and re-ordering across groups, kernels over two lists), are change 159's
   (`159-plan-relation-predicates-across-groups`). Native `v0.22.1` cannot evaluate a filter inside
   an extend at all, so the shape is Ladybug4j's own.
3. **Per-parent runs, no copy per row.** The extend's stage evaluation is grouped by served parent
   (D2).

## D1. Eligibility (mapper)

For an extend, `readsOnly` accepts a property expression when either:

- it is one of the extend's projected relationship properties (unchanged: a scan slot the storage
  decodes); or
- it is in scope of the extend's schema in a group other than the extend's own, and that group is
  flat or single-state there (`FactorizationGroup.flat() || singleState()`, the same test as
  `PipelineLayout.flatChunks`), and its type is scalar (not `INTERNAL_ID`, `LIST`, `ARRAY`,
  `STRUCT`, `MAP`, `UNION`, mirroring `ScanPredicates.scalar` for scan slots).

The candidate records the chunk positions of those bound-side inputs next to its scan slots. A
conjunct that reads only bound-side values and literals (no relationship property) is not taken:
it does not depend on the relationship and belongs below the extend, where the optimizer already
puts it. Node scans are unchanged: they have no bound side.

The guard rule, the cost order (`ScanPredicates.ordered`) and `EXPLAIN`'s `predicates=[...]` are
unchanged. A stage that reads bound-side values is evaluated per run (D2); ordering such stages by
that cost is change 159's (re-ordering and stage splitting across groups), recorded here so the
order key stays one place to extend.

## D2. Served-parent runs

`storage.ServedParentRuns` describes rows `[0, count)` of a stage as runs: run `i` covers rows
`[end(i-1), end(i))`, all children of one served parent whose bound-domain position is
`position(i)`. It is worker-local scratch of the scan (two `int[]` of the bound capacity, grown with
the bound scratch), refilled per stage, never allocated per batch.

- `ScanRowFilter.readsParents(int stage)` (default false) tells the scan that a stage reads
  bound-side values; for such a stage the scan calls `filter(stage, output, count, kept, runs)`
  (default: unsupported) instead of the four-argument form.
- The native rel scan compacts parents only after the last stage, so it fills the runs from the
  ascending `stageOrigins` of the survivors against the window's prefix offsets: `O(count +
  served)` per stage that reads parents, nothing otherwise. The in-memory source compacts its
  parents per stage and fills the runs from them directly.

The run description is not tied to "the bound chunk": it maps rows to positions of one other
domain. Change 159 can add other row-to-position maps (a sibling list's) without changing the
filter contract's shape.

## D3. Evaluation per run

`ScanPredicateFilter` gets, at open, the chunk the extend flattens in place (`flattensBound`), or
none. For a stage that reads it, each run exposes its parent as the flat position of that chunk
(`setFlatSingleValue(position(i))`), the same state `serveParent` publishes afterwards, and then:

- **interpreted:** the stage's evaluator selects over `ALL(start, length)` of the scan chunk; its
  kept positions are window rows and are appended to `kept`;
- **generated:** the kernel runs over the run with the scan chunk's column bases shifted by the
  run's start (`filter(chunk, start, length, kept, keptOffset)`), reads every flat input at its
  chunk's selected position, and reports kept rows and an error row in window coordinates.

Bound-side inputs that are not the flattened chunk (groups flat across the whole bound batch) and a
bound chunk that the child already delivers flat need no runs: they are flat for the whole call,
and the stage runs once over the window as before. The storage scan has copied the bound IDs when it
captured the bound batch, so moving the flat position during the predicate pass changes nothing it
reads; `serveParent` sets the served position before publishing, and `pullBoundBatch` restores the
saved selection.

Errors keep the order of the unfused plan: runs are evaluated in ascending row order, which is the
order in which the filter above saw the served parents, and within a run rows ascend.

The per-run call costs one evaluator or kernel invocation per served parent that still has rows.
The filter above the extend this replaces paid one evaluation per served parent too, over every
decoded relationship, so the per-run cost is never more calls than today; what the extend saves is
the decode of the other columns at the dropped rows and the parents that are no longer served.
A row-level run loop inside the emitted stage (one call per window) is the option if a measurement
shows the per-run call matters at low degree; it is not built here.

## D4. Generated stages

`ScanRelTable.predicateStages()` adds each candidate's bound-side positions to the region's inputs;
they are in the region's `flatChunks`, so `StageIRBuilder` marks them `FLAT`, and flat
subexpressions such as `a.createdAt + INTERVAL(...)` are computed once per run. The
`GeneratedScanPredicate` constructor accepts `FLAT` columns (reading `flatRow` from the column's
chunk at each call) next to the scan chunk's `PLAIN` columns; any other column still fails at
binding.

## D5. Measurement

Gate: temporal medium `a05_velocity_7d` and its control, with `b01_relay_pair`, `b02_fan_in_window`
and their controls as no-change controls, interpreted and eager, against native in one AWS session
(one worker pinned, C1E/C6 disabled, the runner rules of change 135.25). Kept only with a measured
win on a05 and no regression beyond noise on the controls.

Results (2026-11-24, two c7i.4xlarge hosts, temporal medium, committed HEAD `9229e160` against this
change in rounds HEAD, change, change, HEAD with two forks each, native `v0.22.1` once; the means of
the rounds' medians, change / HEAD):

| Query | Interpreted | Eager | Eager / native (HEAD -> change) |
|---|---|---|---|
| a05_velocity_7d | 0.973 | **0.880** | 0.85 -> 0.74 |
| a05_velocity_7d_ctl | 0.974 | 1.003 | 1.17 -> 1.18 |
| b01_relay_pair | 1.041 | 1.053 | 0.84 -> 0.88 |
| b01_relay_pair_ctl | 1.050 | 1.073 | 0.84 -> 0.91 |
| b02_fan_in_window | 1.036 | 1.015 | 1.79 -> 1.82 |
| b02_fan_in_window_ctl | 1.011 | 1.024 | 1.05 -> 1.07 |

- a05 eager: 303 -> 267 ms, the round medians of each tree within 1 %; kept. a05 interpreted moves
  like its control (0.973 against 0.974): no win beyond drift there. The interpreted per-run
  evaluator call costs about what the decode it saves is worth on this graph's degrees; the
  generated stage's per-run call is cheaper. A run loop inside one evaluator call is change 159's.
- b01 and b02: their plans own no predicate in either tree, so their code path is unchanged. The
  host drifted upward through the session: the same HEAD jar ran 3.7-5.9 % slower in its second
  round than in its first on b01 and b02, and the adjacent rounds change 2 / HEAD 2 are
  0.98-1.05. No regression is attributable to this change; the controls move the same way.
