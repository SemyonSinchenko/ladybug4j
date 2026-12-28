# Design: Cap planning estimates at limits

## Context

is2 (SNB SF0.1): `MATCH (:Person {id: $personId})<-[:HAS_CREATOR]-(message) WITH message ...
ORDER BY message.creationDate DESC LIMIT 10 MATCH (message)-[:REPLY_OF*0..]->(post:Post)
-[:HAS_CREATOR]->(person) ...`. The top-10 side is the probe of the joins above it. Native
`appendLimit` copies the child's cardinality and `CardinalityUpdater` (which sets a literal
limit's count) runs only for `EXPLAIN LOGICAL`, after `HashJoinSIPOptimizer`. So native and HEAD
both see the probe at the estimate of every message of the person, and probe-to-build SIP
declines against builds of 262K and 161K.

## Decisions

### Cap at the limit in planning mode only

The planning estimate of a `Limit` with a constant count is `max(1, min(child, k))`. A `SKIP`
does not lower it further (an upper bound is what SIP and join ordering need). Final-plan
estimates keep the literal `k`, so the fixture's recorded native estimates (the `limit` case is
final-mode) are unchanged. Native is not copied here: the uncapped estimate is a native planning
limit, not a semantic choice.

### A constant limit qualifies the probe side

Native's probe qualification accepts a filter, an index scan, an extension or a node-scan root.
A bare top-k over a node scan (`MATCH (a) WITH a ORDER BY ... LIMIT 2 MATCH (a)-[*]->...`) holds
none, yet keeps `k` rows. Accepting a constant limit anywhere under the probe side lets the size
test decide. On the SF0.1 corpus this changes no plan beyond is2 (whose probe side also holds an
extension); `RecursiveSourceMaskQueryTest.aTopKProbeMasksTheSourcesOfARecursiveBuild` covers the
bare form and fails without the cap.

## Measurements

Laptop, warm, 16 workers, `time.py` (4 rounds of 5 passes over 5 bindings, minimum), HEAD
(73fa78d2) against this tree in the same session.

- Plan changes: of all SNB Interactive and BI, FinBench, LSQB and custom queries (SF0.1), only
  is2's plan changes against change 416's tree. The top-k side is accumulated, a
  `RECURSIVE_EXTEND_INPUT_NODE` masker feeds `REPLY_OF*0..30`, and the post and person scans get
  build-to-probe masks.
- is2: 504 ms (HEAD) against 19.2 ms, identical rows. Native on AWS: 12.8 ms.

Scope: one laptop, SF0.1, one query; not an AWS gate. Re-open if the AWS matrix shows a query
whose join order or SIP choice worsens because a limit's estimate was capped (a limit whose `k`
is far above the rows its child really yields keeps the child's estimate, so only small limits
move plans).
