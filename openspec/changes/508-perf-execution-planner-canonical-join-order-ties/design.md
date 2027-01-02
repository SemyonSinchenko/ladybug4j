# Design: Canonical join-order ties

## Decision: an opt-in rule, not a new default

The proposal leaves the tie criterion to the maintainer. Change 503's prototype made the tie
criterion the default and re-pinned 16 Java tests and one Python test whose properties the
first-enumerated plan satisfied on ties. This change ships the criterion as the opt-in rule
`CanonicalJoinOrderTies` instead: default plans and every existing test stay as they are, and the
rule's gate decides whether a later change makes it the default (and then re-examines those tests).

## Tie order

`CanonicalTieOrder`: fewer estimated rows summed over every operator of the plan (the join-order
cost model's cardinalities, saturating), then the lexicographically smaller join encoding. Rows
first follows the proposal's "fewer estimated rows through the plan's operators": it prefers the plan
that moves less data where native's cost, which counts only some operators, cannot tell. Build
sizes are part of that sum, so no separate build-size key is kept. The encoding is a total order
over distinct join shapes and is independent of text order, because variable names and operator
order come from the plan, not from the pattern list.

Where it applies:

- `CostBasedRetention`: an offered plan of the same factorization key and equal cost replaces the
  retained one when the order puts it first.
- `JoinOrderEnumerator.keepCheapest` (the greedy pass of `GreedyJoinOrderBound`): equal-cost
  subgraphs are compared by their plans, not by subgraph order, which follows pattern positions.
- `JoinOrderEnumerator.belowMaxCost`: a hash join whose candidate cost equals the subgraph's
  maximum cost is offered, so which of two equal candidates is kept no longer depends on which was
  offered first (q18).
- `JoinOrderStep.choose`: the final choice among complete plans of the lowest cost.

Left as native: truncation of a full subgraph (more than `MAX_NUM_PLANS` keys) or level, and the
lookup-join gate (the proposal names hash joins only; no benchmark query needed it).

## Evidence

- Seeded test graph (`PatternOrderPlanningTest`): with the rule every benchmark query with two or
  more comma-separated patterns plans alike reversed, q07, q18, q19, q24 and q28 included.
- Plan diffs (laptop, 2027-01-02, default against the rule): LSQB SF1 changes q4, q7, q8; LDBC
  regression SF0.1 changes none of 30; shapes SF0.1 change ic08, ic12, ic13, bi06, bi07; the
  benchmark-project SNB SF0.1 changes 19 of 38 queries.

GATE_RESULTS
