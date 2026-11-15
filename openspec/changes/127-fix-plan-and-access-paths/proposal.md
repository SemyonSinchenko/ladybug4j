# Proposal

Depends on: 126-fuse-filters-into-scans (predicates inside the scan);
124-15-run-third-performance-checkpoint (the per-query evidence).

## Why

Change 124.15 fitted each LDBC query's one-worker time as a fixed part plus a part proportional
to scale (SF0.1 and SF1) and compared the per-row part with native's. Four queries grow 40-67x
faster than native per row, and three of them have plan or access-path differences that the
in-scan predicates of change 126 do not remove (plans compared with native `PROFILE` and
Ladybug4j `EXPLAIN` at SF0.1; all results equal native's):

- **q17** (`(p)-[:studyAt]->(o {name})`, `(p)-[:hasInterest]->(t)`, `RETURN t.name, count(*)`):
  Ladybug4j reads `t.name` through `QUERY_PRIMARY_KEY_LOOKUP` once per `hasInterest` edge, an
  index probe per row, where the property is a column read by the node's offset. 12 ms at SF0.1
  (native 0.9 ms), 50 ms at SF1 (1.9 ms).
- **q29** (one person by first and last name, their posts with `browserUsed CONTAINS "Safari"`):
  Ladybug4j builds a semi mask from the person's posts and scans the whole Post table under it
  with `CONTAINS` outside the scan, where extending from the person's few posts and reading
  `browserUsed` per post touches only those rows. 2.5 ms at SF1 (native 0.11 ms).
- **q03** (`(:Post {ID: c})-[:postHasCreator]->(person)-[:studyAt]->(org)`): starts from a
  primary-key lookup but grows 10x from SF0.1 to SF1 (0.08 -> 0.78 ms) while native stays at
  0.02 ms; something after the lookup scales with the data.
- **q09**: native's plan starts from operators labelled `PRIMARY_KEY_SCAN_NODE_TABLE` on
  `Place.name = "Tallinn"` (index ART) and `Person.lastName = "Johansson"`, although both tables'
  primary key is `ID`; its time is flat across scales, Ladybug4j's grows. What native does there
  is an open fact to verify in the `v0.22.1` source before anything copies it.

## What Changes

- **Per query, the cause first:** profile and `EXPLAIN` against native `PROFILE` at SF0.1 and SF1,
  and the operator that scales; native facts verified in the pinned source and recorded under
  `fixtures/native-v49/provenance/`.
- **Property reads by offset:** a property of a node reached by extend is read from its column at
  the node's offset, not through a primary-key lookup, wherever native does the same (q17).
- **Extend from the selective side:** the plan for a selective node pattern followed by a
  relationship to a large table extends from the selective side and evaluates the target's
  predicates on the extended rows, where native's join order does (q29); choice through the
  existing cost model, kept native-shaped.
- **q03 and q09:** fixes as the analysis finds them, each against native's plan.
- **The moderate per-row gaps:** a dozen LDBC queries cost 3-11x native per row (q01, q02, q04,
  q07, q10, q13, q16, q18, q19, q21, q25 in the 124.15 fit); each gets its scaling operator from
  the same comparison, and a plan cause is fixed here, a loop cause is handed to change 132.
- **Gate (at most one hour):** LDBC SF0.1 and SF1 at 1 and 4 workers, HEAD against the 126 tree,
  two forks per one-worker cell; the plan golden tests updated with each plan change.

## Non-goals

- Join-order enumeration beyond native's transitions; new index kinds (secondary indexes are
  native-format facts this read-only engine does not create).

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `optimizer/graph-aware`: neighbour properties read by offset; selective-side extension.

## Impact

- `planner`, `optimizer`, `processor` (property gather, primary-key lookup), plan golden tests,
  native provenance notes for the verified facts.
