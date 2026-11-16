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

The analysis (task 1.1, design D4) compared these plans with native `PROFILE` at SF0.1 and SF1
and the `v0.22.1` source. It found that two premises above do not hold. Native reads q17's
`t.name` through the same `QUERY_PRIMARY_KEY_LOOKUP`. Native's q29 has the same semi-mask shape.
The maintainer decided on 2026-11-15:

- **One-row node lookup (q17, q03):** `QUERY_PRIMARY_KEY_LOOKUP` stays, as in native. It reads
  each resolved key's properties at that one row, as native `NodeTable::lookupMultiple` does. It
  no longer decodes the 2048-row window holding the key. q03's two lookups after the primary-key
  scan are the same cost at SF1.
- **q29:** no plan change; native plans the same semi mask and filtered Post scan.
- **Secondary ART index scans (q09, q29's start, and most moderate gaps):** native starts 12 of
  the 15 analysed queries from a secondary ART index scan. Ladybug4j has that rule only as the
  `SecondaryIndexScan` placeholder. It is left to a new change for the maintainer to number.
- **The moderate per-row gaps:** the plans of q01, q02, q04, q07, q10, q13, q16, q18, q19, q21
  and q25 equal native's apart from that index start. Their remaining per-row cost is in loops,
  which change 132 analyses.
- **Native facts:** recorded in `fixtures/native-v49/provenance/plan-and-access-path-native-facts.md`.
- **Gate (at most one hour):** LDBC SF0.1 and SF1 at 1 and 4 workers, HEAD against the 126 tree,
  two forks per one-worker cell.

## Non-goals

- Join-order enumeration beyond native's transitions; new index kinds; the secondary ART index
  scan rule (a new change).

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `storage/native-node-scan`: one-row node lookup.

## Impact

- `storage` (node scan lookup, in-memory test source), `processor` (primary-key lookup), native
  provenance notes, the gate profile of the remote kit.
