# Proposal: prune relationship-table pairs by the bound endpoints' labels

Status: draft stub, from the benchmark analysis of 2027-01-02 (ladybug4j 53a9826); not implemented; unplaced.

## Why

LSQB q1 in the benchmark run (`aws-all10-lsqb`, SF1) takes 8,130 ms in ladybug4j against 56 ms in
the best engine (145x). On the in-repo `hf-lsqb-sf1` fixture, which has one `Message` table, q1
runs as `COUNT_EXTEND_CHAIN` in 184 ms. The benchmark project's LSQB schema splits the node kinds
and uses multi-pair relationship tables (`IS_PART_OF` City→Country and Country→Continent,
`HAS_TAG`, `REPLY_OF`, `IS_LOCATED_IN`, `HAS_CREATOR`, `LIKES`).

`PlanBuilder.extend()` (around lines 406–438) adds a `NodeLabelFilter` on the bound side when
`bound.entries().size() > endpointTables(rel, direction, true).size()` and on the neighbour side when
`endpointTables(rel, direction, false).size() > nbr.entries().size()`. The endpoint tables come from
every pair of the relationship table, not only the pairs whose source matches the labels bound so
far. After `(:City)-[:IS_PART_OF]->(:Country)` the neighbour side still lists City, Country and
Continent, so the plan carries `FILTER nodeLabels` between extends. `COUNT_EXTEND_CHAIN` requires a
"filter-free linear chain of single-label extensions" (`openspec/specs/optimizer/rules/spec.md:369`)
and declines; q1 then runs hash joins and a full aggregate (at SF0.1 on the benchmark schema:
683 ms, an 8.77M-row probe into the aggregate).

The same over-wide endpoint set also feeds estimates: SNB bi7 (41.8 ms against native 12.6) scans
all 163K comments forward instead of extending backward from the 153 tagged messages. Hypothesis:
the multi-pair `REPLY_OF`/`HAS_TAG` estimates count pairs the bound labels exclude.

## What Changes (candidate)

1. In the binder or planner, restrict a multi-pair relationship's pairs to those compatible with
   the bound endpoint's labels (and the pattern's neighbour labels), so the extension's endpoint
   tables, the label filters and the estimates use only those pairs.
2. Drop `NodeLabelFilter` where the pruned pairs already imply the labels; `COUNT_EXTEND_CHAIN` then
   applies to single-pair chains of multi-pair tables.
3. Check bi7's plan and estimates after the pruning; if the hypothesis fails, hand bi7 to a draft.
4. Plan golden tests on a small multi-pair fixture shaped like the benchmark LSQB schema; a
   measurement of q1–q9 at SF1 on that schema against a noise cell.

## Capabilities

### Modified Capabilities
- `planner` extension planning; `optimizer/rules` (`COUNT_EXTEND_CHAIN` applicability)

## Impact

`planner`, `binder`; LSQB on the benchmark schema, SNB queries over multi-pair tables (bi7).
