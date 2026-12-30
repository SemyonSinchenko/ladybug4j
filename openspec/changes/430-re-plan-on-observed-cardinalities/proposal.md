# Proposal: Re-plan on observed cardinalities

Status: draft stub from change 429 (2026-12-28); scope to be designed.

## Why

Change 429 built the first block of adaptive query execution: an execution re-plans the rest of its
query once a one-row `WITH` is known, and the result keeps every plan version. The maintainer wants
the general mechanism kept and grown in the manner of Spark's AQE, even where one trigger does not
pay alone. The next trigger is a misestimate: in bi17 (change 428) the build the planner priced at
about 2,000 rows holds about 232,000, because the people on one side of the cycle belong to the
largest forums, a correlation independence estimates cannot see. Exact counts of finished stages
are known at run time (as change 427 uses mask counts) and could correct the rest of the plan.

## What Changes

- Re-plan points inside one plan: when a pipeline that ends in a materialized result (a hash-join
  build, an aggregate, an order-by) finishes with a row count far from its estimate, re-optimize
  the logical plan of the pipelines not yet started with that count as a fact, reusing the
  finished results as leaves, and continue in the same execution. The trigger ratio, the reuse of
  finished state (hash tables are owned by the execution region) and what may change (join order
  above the finished build, build side choice, SIP) are to be designed.
- Plan versions as in 429, each with the stage and the observed count that triggered it.
- Possibly run the one-row prefix of 429 inside the same execution, feeding a constant slot,
  once readers of parameter values can wait for it.
- Measure bi17, lsqb q8/q9 (`DegreeMomentEstimates` misestimates) and every corpus query whose plan
  changes, with adaptive plans on and off.

## Plan: one adaptive-execution option for every trigger (maintainer request, 2026-12-28)

The maintainer asked for an overall option to re-plan when an observed cardinality differs from
its estimate, as part of adaptive execution, next to change 429's one-row trigger.

- One switch, `adaptive_plans` (from change 429), covers every trigger; per-trigger settings only
  where a measurement needs them (for example the ratio below), not per-query flags.
- Re-plan points are the materialization points the pipeline DAG already has: a finished hash-join
  build, aggregate, distinct, order-by or top-k, and a finished semi mask. Each has an exact row
  count when its pipeline ends and an estimate from the plan it belongs to.
- Trigger: the observed count differs from the estimate by more than a ratio in either direction
  (starting point 8x, set by measurement, with an absolute floor so tiny estimates do not trigger),
  and pipelines that read it have not started.
- Action: re-optimize the logical plan of the work not yet started with the finished results as
  leaves whose cardinality is the observed count (and their key distinct counts where known),
  re-map it, and continue in the same execution, reusing the finished state (hash tables, aggregate
  state, masks) instead of recomputing it. Work already started is never discarded.
- Bounds: a small number of re-plans per execution (starting at 2), and no re-plan when the
  estimated remaining cost is below a floor, so short queries pay nothing.
- Plan versions as in 429, each with its trigger: the stage, the estimate and the observed count.
- A mask is paid before it is measured: within one execution its accumulation and marking are
  already done when its density is known. A probe-to-build mask that measured fully dense is
  therefore a trigger for the statement's next execution, which plans without it (from 411-33's
  measured density; `custom/scan/sc4`, where the mask costs 411 ms of CPU and removes no row,
  added 2026-12-29). The plan-time estimate behind such masks is fixed in 432.
- Order of work: (1) observed-count capture and the trigger with versions recorded but no re-plan
  (diagnosis); (2) re-planning above finished builds; (3) moving 429's one-row prefix into the same
  execution once parameter readers can wait for a constant slot.
- Change 428's rule `MaskedClosingBuilds` skips probes that read an earlier query part, whose
  estimate is native's cap (ic14: 1 pair estimated, 37,340 actual); with observed counts that
  exclusion can be narrowed.
- Gates: bi17 and change 428's two-key closing join, lsqb q8/q9 and the queries the opt-in cost
  rules lose (history/decisions.md), with adaptive plans on and off, and a HEAD-vs-HEAD noise
  cell; a trigger that loses a query above noise is narrowed.

## Capabilities

### Modified Capabilities
- `main/client-session`, `processor/pipeline-runtime`, `optimizer/cost-model`

## Impact

`main`, `processor` (pipeline DAG), `optimizer`. Related: changes 428 and 429.
