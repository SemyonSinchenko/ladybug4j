# Proposal: Canonical join-order ties, retention and undirected estimates

Status: draft stub, from change 498 (2027-01-01); not implemented; unplaced.

## Why

After 498 fixed stale node tables, pattern order still changes some plans (laptop probe, checksums
equal, at most 2x on millisecond queries at LDBC SF0.1):

- undirected relationships: LDBC shape ic12 written from its other end gets structurally equal plans
  estimated at cardinality 4 and 1, so an undirected `knows` is priced by its written direction;
  ic01 and bi06 chain reversals differ too;
- retention past the exact-planning level (`MAX_LEVEL_TO_PLAN_EXACTLY`): ic12's two texts keep
  different candidates and pick plans costing 9,180 and 8,533; on the seeded test graph q18 (13
  against 14) and q28 (23 against 20);
- ties: q07, q19, q24, q30 on the seeded test graph pick different plans of equal cost; q24 at SF0.1
  also differs in its hash join's SIP side after join order.

`PatternOrderPlanningTest.ORDER_SENSITIVE` lists the seeded-graph cases.

## What Changes (candidate)

- Price an undirected extension by both stored directions whichever endpoint is written first.
- Break cost ties by a canonical key of the plan (node and relationship unique names sorted, not
  positions), and make retention past the exact level keep candidates by cost then that key.
- Decide whether nodes narrowed by label pruning are priced by their pruned tables, as native's
  estimator does (498 left them at every node table: the multi-table count rewrite and the cycle
  shape tests depend on it).
- Re-run the phrasing probe; shrink `ORDER_SENSITIVE` to empty.

## Capabilities

### Modified Capabilities
- `optimizer/cost-model` (join order, retention, undirected rates)

## Impact

`planner` (`JoinOrderEnumerator`, retention), `optimizer` (`CardinalityEstimator`).
