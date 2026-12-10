# Proposal

Depends on: the engine-completion changes 142, 152, 153, 154, 156, 157 and 158.

Status: draft, created by the maintainer's decision of 2026-12-09 (after change 141); the number
is provisional until the maintainer reorders and renumbers. It starts only after the engine
changes above are archived. Until then this proposal only collects candidates.

## Why

Ladybug4j's planner and optimizer started as a port of native `v0.22.1`: its join-order
enumeration, its cost and cardinality formulas, its gates and limits, and its SIP placement.
Matching native plans made results and measurements comparable while the engine grew. Now that the
engine is complete, matching native is no longer the goal for plan choice: where a plan copied from
native is slower than an alternative the engine can run, Ladybug4j should choose the better one.

The candidates are collected during changes 142-158 instead of measured one by one, so the work
needs one AWS session instead of one session per candidate.

## What Changes

1. **Identify.** Collect every place where a plan choice inherited from native may lose to an
   alternative: native gates and restrictions the port copied, enumeration truncated by native
   limits, cost or cardinality formulas that misjudge a shape, and SIP decisions. Each candidate
   lists the queries it affects, the inherited behaviour, the alternative, and where it was found.
2. **Spike.** For each candidate, force the alternative plan (forced join order as in
   `InMemoryQueries.mapJoinOrder`, or an optimizer rule switched off or on) and check that it
   returns the same rows.
3. **Measure.** Run one AWS session over the LDBC, LSQB, temporal and AML workloads that exist when
   the change starts: the current plan against each alternative, interleaved, with native beside
   them.
4. **Decide.** Keep the alternatives that win. The `optimizer/graph-aware` requirements already let
   a change offer further transitions or relax a native gate when its design records why, with
   measurements, and the recorded workload shapes still pass "Native join order on recorded
   workload shapes". Rejected candidates stay recorded with their numbers.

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

## Non-goals

- Execution-side gaps with equal plans (such as LSQB q2 and q4 at change 141); they belong to
  execution changes.
- Changing results: every alternative returns the rows of the plan it replaces.

## Capabilities

Decided per candidate in the design; expected: `optimizer/graph-aware` and `planner/logical-query`.

## Impact

`planner`, `optimizer`, `benchmark/harness` (the session script).
