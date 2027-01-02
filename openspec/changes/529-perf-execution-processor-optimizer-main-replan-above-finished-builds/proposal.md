# Proposal: Re-plan the unstarted pipelines above finished builds

Status: draft stub; postponed by the maintainer (2027-01-01) because it is large and needs a proper
benchmark gate. It replaces draft 430 (closed as preempted on 2027-01-01). The maintainer chose
re-planning within the execution (option A of 430's design) over re-planning the statement's next
execution (option B). Not placed in the order table.

## Why

Change 429 built the first block of adaptive query execution: an execution re-plans the rest of its
query once a one-row `WITH` is known. The maintainer wants the mechanism grown in the manner of
Spark's AQE. The next trigger is a misestimate: a materialization whose exact row count differs from
its estimate. Change 410 found the costly estimate errors on LSQB SF1 and LDBC SF1/SF10 to be
underestimates (lsqb-q3 11 against 753,570, lsqb-q8 18 against 6.9M, friends-of-friends shapes 1
against up to 32M). An upper bound cannot fix an underestimate, but the exact counts of finished
pipelines could correct the rest of the plan. Since 430 was drafted, change 428 fixed bi17 by pricing
(61-75 to 30-31 ms), and draft 492 targets q3's and q8's estimates at plan time by sampling.

## What Changes

1. **Observed counts and the trigger, reported (diagnosis).** Built and measured under 430, then
   reverted when 430 was closed; rebuild it as described here.
   - The physical mapper records, per physical operator producing a logical operator's output, the
     final plan's attached estimate (`EstimateAttach`, native `CardinalityUpdater`). When a logical
     operator folds into its child's physical operator, the parent's estimate replaces the child's.
     The plan exposes the estimates by physical operator ID.
   - The observed count of a materialization is the `OUTPUT_ROWS` of the operator feeding the sink
     of a pipeline other than the root one. It counts flat tuples with multiplicity, as the estimate
     does, and it is counted in every execution. Worker counters are merged before the pipeline's
     shared states are finalized, so the count is exact when the pipeline ends, at no extra cost.
     Sink state was rejected as the source: a hash table's `rows()` counts stored entries, which
     differ from flat rows for factorized and weighted builds.
   - Trigger: the larger of the estimate and the count is at least 1,000 rows and at least 8 times
     the smaller (a count of zero counts as one). Both values are unmeasured starting points.
   - The rendered profile prints `estimated_rows` per operator and `misestimate=under|over:<ratio>x`
     on a misestimated sink feeder.
   - Test shape that worked: 32,000 in-memory nodes with `a = b = i mod 16` under exact statistics.
     `WHERE p.a = 3 AND p.b = 3` gives an aggregate input of 125 estimated against 2,000 rows
     (16.0x), and `WHERE p.a = 3` alone gives 2,000 against 2,000.
2. **Re-planning within the execution (option A).** When a misestimated materialization finishes and
   the pipelines that read it have not started: re-optimize the logical plan of the unstarted work
   with the finished materializations as leaves of known row count (and key distinct counts where
   known). Then re-map it and continue in the same execution, reusing the finished state (hash
   tables, aggregate state, masks; hash tables are owned by the execution region). Work already
   started is never discarded.
   - Bounds: at most a few re-plans per execution (starting at 2), and none when the estimated
     remaining cost is below a floor, so short queries pay nothing.
   - Plan versions as in 429, each with its trigger: the stage, the estimate and the observed count.
3. **Later, in the same mechanism:** move 429's one-row prefix into the same execution once
   parameter readers can wait for a constant slot. 429 rejected that for its own block because every
   parameter reader would have to wait.
   - With observed counts, change 428's rule `MaskedClosingBuilds` can narrow its exclusion of
     probes that read an earlier query part. Their estimate is native's cap (ic14: 1 pair estimated,
     37,340 actual); decision of 428: "re-open ... when 430 corrects earlier-part estimates".

## Evidence: where a re-plan could act (430 survey)

Scope: laptop dev container, one profiled cold run per query, default workers and rules, tree of
2027-01-01. LDBC SF0.1: the 30 regression queries q01-q30 and the in-tree LDBC shapes with their
`ldbc-snb-sf0.1` parameters. LSQB SF1: q1-q9. Counts do not depend on the worker count; times are
not conclusions.

| workload | materializations checked | misestimated | with two or more joins still ahead |
|---|---|---|---|
| LDBC SF0.1 regression + shapes (51 queries) | 130 | 45 | 9 (shapes ic03, ic04, ic05, ic06, ic09 x2, ic12, bi07 x2; regression queries none) |
| LSQB SF1 (9 queries) | 30 | 8 | 2 (q3: an accumulate of 124,320 rows against 13,309, and an intersect feeding a build of 1,081,028 against 1,330) |

- Overestimates (the LDBC regression queries) are builds under default-selectivity string equality
  (q01 1,460 against 1 row, q16 135,612 against 0), as change 410 found. Each has one join after it:
  the probe of that same build, which a re-plan cannot change.
- The largest underestimates feed the final aggregate or top-k, where no join decision remains:
  ic05 393,407 against 1, ic09 418,375-461,395 against 8, q3 753,570 against 11, q8 6,907,213
  against 1.
- The survey reproduced change 410's figures for q3 and q8, which checks the observed side.

**Limit found for option A.** In the plans surveyed, every build pipeline of a query part runs
before its probe pipeline. By the time a build's count is known, the other builds the plan reads
are usually finished too. Only the order of the probes inside the one remaining pipeline is then
still open. Changing a build side, or the join order below a finished build, means discarding
finished work, which this change excludes. Option A therefore reaches at most the 9 + 2 cases above,
unless the DAG runs a cheap build, measures it, and delays the builds that depend on the decision.
That schedule change is part of this change's design.

## Open items

- **Next-execution triggers (option B, not chosen).** The statement would keep observed counts per
  join-order subgraph and plan its next execution with them. It could change any decision,
  build sides included, but a benchmark re-running one prepared statement would time the corrected
  plan after its first run. Draft 411-33 hands this change a trigger of that form: a probe-to-build
  mask that measured fully dense is planned without it in the statement's next execution
  (`custom/scan/sc4`, where the mask costs 411 ms of CPU and removes no row; 411-33's AWS audit of
  2027-01-02, 8 workers, 2 forks: planning without masks and marking ran the 99 % mask cell 0.88 and
  `sc4` 0.94, but a selective mask's cell 1.15, so the trigger must read the measured density). Option A does not
  cover it; the maintainer decides its form when this change is taken up.
- Thresholds (ratio, floor, re-plan count, remaining-cost floor) are set by measurement.

## Risks

- A pipeline that runs more than once in one execution (spilled-join passes) sums its counts.
- A pipeline completed early (a pushed-down limit) reports only the rows produced before completion.
- Rows below a top-k boundary depend on when the boundary tightened (ic09's top-k input was 461,395
  and 418,375 rows in two runs), so such a count is an upper bound, not a cardinality.

## Gate

First bound the gain: plan each actionable surveyed query with its observed counts and measure it.
Then gate on bi17 and change 428's two-key closing join, LSQB q3 and q8 under
`DegreeMomentEstimates`, the actionable LDBC shapes above at SF1, and the queries the opt-in cost
rules lose (history/decisions.md). Run with adaptive plans on and off and a HEAD-vs-HEAD noise cell,
on AWS, 4 rounds, 1 and 8 workers. A trigger that loses a query above noise is narrowed.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime` (execution profile, re-plan points), `main/client-session` (plan
  versions), `optimizer/cost-model` (observed leaf cardinalities)

## Impact

`processor` (`PhysicalMapper`, `PhysicalPlan`, `QueryProfile`, pipeline DAG scheduling), `main`
(`AdaptivePlans`, `Connection`), `optimizer`. Related: changes 410, 428, 429; drafts 411-33, 432,
492.
