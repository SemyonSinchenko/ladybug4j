# Proposal

Depends on: 117-add-exists-and-count-subqueries.

## Why

Native plans close cycles, such as the LDBC q30 triangle, with a worst-case-optimal
INTERSECT over sorted adjacency. Closing cycles with extend-plus-ID-filter is
forbidden by stage 13. Intersect is a graph-native operator the project keeps
first-class.

## What Changes

- An INTERSECT operator matching the native plan shape: several build sides keyed by
  node internal ID, and a probe that intersects the neighbor ID lists per key.
- Intersection uses a sorted merge, with galloping for skewed sizes. Hash
  intersection follows only if measurements show it is needed.
- Build-side memory comes from `EXECUTION`. The builds spill as hash-join builds do (change 140);
  the intersect runs no probe passes and reads spilled builds back whole, failing with the stable
  memory-limit diagnostic when they do not fit (design D5).
- Parallel edges keep every pair of equal neighbour IDs, the Cypher result; native `v0.22.1` pairs
  them one to one, a defect not reproduced (design D2, maintainer decision 2026-12-09).
- **LSQB:** change 124.15 measured LSQB SF1 short queries at 6.2x native at one worker, a
  workload of cyclic patterns; the change's measurement includes them, so the gain on cycles is
  shown beyond LDBC q30.
- **Tests:** triangles, self-loops, duplicate edges with multiplicity, empty
  neighbor lists, skew, and multiple workers.
- **Planner parity for intersections** (gap found by change 88):
  - Join-order enumeration produces the intersection probe shapes native `v0.22.1`
    plans: q30 and the pipeline fixture's `hj-two-key-cycle`. Today Java never
    enumerates them, so it picks hash joins there (for `hj-two-key-cycle`, plus a
    lookup join), and q30 is excluded from the benchmark plan-match test.
  - The intersection build-to-probe SIP of `v0.22.1` masks only probe-side scans
    that no other masker targets. Java resolves mask targets from plan structure, so
    it declines such a masker rather than masking a subset. Close this divergence or
    keep it disclosed.
  - Make intersections eligible in cost-based enumeration again (follow-up of change
    124.5). `CostBasedRetention.offersIntersections()` returns false until the processor
    executes an intersection, so q30 keeps its hash-join closure. Remove that exception
    together with its sentence in the `optimizer/graph-aware` requirement "Native
    join-order transitions", and re-verify q30 against native.

## Non-goals

Unflat accumulate (change 142); intersect probe passes.

## Capabilities

### New Capabilities
- `processor/intersect`: intersect semantics and multiplicity.

### Modified Capabilities
- `processor/pipeline-runtime`: `Intersect` implemented.
- `planner/logical-query` and `optimizer/graph-aware`: native intersection plan shapes
  enumerated, and intersection build-to-probe SIP targets.

## Impact

`processor`, `planner`, `optimizer`.
