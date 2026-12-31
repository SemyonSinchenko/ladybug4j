# Proposal: Keep to-one relationships out of intersections

Status: draft stub, from change 410 item 6 (2026-12-31); not implemented; unplaced.

## Why

Change 410 measured LSQB q2 with and without worst-case optimal joins. The no-WCOJ tree was a
scratch copy whose `JoinOrderEnumerator.planWorstCaseOptimalJoin` returned at once. The q2 plan with
the intersection was slower:

| Query (LSQB SF1, warm median ms) | workers | head | head noise twin | no intersections |
|---|---|---|---|---|
| lsqb-q2 | 1 | 2,137 | 2,106 | 2,001 |
| lsqb-q2 | 8 | 335 | 329 | 269 |
| lsqb-q3 | 1 / 8 | 2,366 / 361 | 2,365 / 356 | 8,449 / 1,076 |
| LDBC q30 (SF1) | 1 / 8 | 165 / 24.2 | 161 / 24.5 | 518 / 76.5 |

Scope: AWS c7i.4xlarge (Xeon Platinum 8488C, eu-west-1), C1E and C6 disabled by the matrix
harness, JDK 25.0.4.1, interpreted mode, 4 rounds of one fork each, cpus 2,3 and 2-9. Rows and
unordered checksums are equal in every cell. Removing all intersections is not an option, because
q3 and q30 lose about 3x without them.

The q2 intersection on `person2` has two builds:

- `#10`: `Person_knows_Person` forward, keyed by `person1`. Its lists average 42.5 entries.
- `#9`: `Message_hasCreator_Person` forward, keyed by `Post`. Every one of its 3,809,607 lists holds
  exactly one entry. The degree sequence of that direction is all ones, which the planner
  statistics already know exactly from the CSR headers (rules spec, `ToOneExtensions`).

Intersecting with a one-entry list is a key lookup, so the intersection gains nothing over a hash
join. It also costs something. At 8 workers, build `#9` stores all 3,809,607 messages (299 MB,
163 ms wall). The binary plan masks its builds and stores 1,260,767 edges (94 ms wall). The
intersect builds take no semi mask (`sip=NONE`). The intersect builds of q3 and q30 average 5.2 to
260.6 entries per list.

Change 410 item 6 asked for a run-time choice only if no plan-time estimate could predict the
winner. Here a plan-time fact predicts it: a build side that reaches at most one neighbour per key.

## What changes

- An intersection candidate whose build extension reaches at most one neighbour per bound node
  (the `ToOneExtensions` test: `ONE` on the neighbour side, or a statistics maximum degree of at
  most one) is not planned as an intersect build. The join-order step keeps the binary
  alternatives for that node: a hash join, or a to-one extension where `ToOneExtensions` is on.
  An intersection over the remaining builds stays a candidate when two or more remain.
- Decide whether this is an opt-in rule or a change to the default intersection candidates by its
  gate.

## Gate

- LSQB q2, q3, q8 and LDBC q30 at SF1, plus the other LSQB and LDBC regression queries whose plans
  change, on AWS at 1 and 8 workers, with a noise cell, 4 rounds.
- The q2 target is the no-intersection time (about 269 ms at 8 workers) or better. q3 and q30 must
  keep their plans.
- Check first whether `ToOneExtensions` already changes q2's plan. Change 410 did not run it.

## Capabilities

### Modified Capabilities
- `optimizer/cost-model` (the "Intersection candidates" requirement) or `optimizer/rules` (a new
  opt-in rule).

## Impact

Planner join-order enumeration only. Rows are unchanged.
