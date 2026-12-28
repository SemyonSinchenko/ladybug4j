# Proposal: Cap correlated domains only where the outer plan masks them

Status: draft stub from change 405 (2026-12-28); scope to be designed.

## Why

Join order caps the domain of each node a match clause shares with the plan before it at that
plan's cardinality (native `rectifyCardinality`). That is right only when the join of the clause
with the plan before takes probe-to-build SIP, so that the plan before masks the clause's scan. A
clause whose own side filters takes build-to-probe SIP, and its scan then reads the whole table.
Change 405 added the opt-in rule `UncappedCorrelatedDomains`, which never caps. Laptop SF0.1,
changed queries only: SNB geomean 0.82, with ic6 0.46 and bi14 0.52, but ic5 2.21, ic3 1.43 and
LSQB q7 1.14. The losers are clauses whose scan the plan before does mask. See
`openspec/history/measurements.md`, "405".

## What Changes

- Predict, per correlated clause, whether its join with the plan before will take probe-to-build
  SIP (the SIP pass's rules over the clause's candidate plans: does the clause's side hold a filter
  or an index scan, and how do the side estimates compare). Cap the domains only for those clauses.
  Alternatively, enumerate the clause both ways and keep the plan whose cost is consistent with the
  SIP direction it will get.
- Measure on the 23 queries 405 changed, with a HEAD-vs-HEAD noise cell, then on AWS at SF1.
- If it wins without losers, propose it as a default, since native's cap is a plan choice and not
  a semantic.

## Capabilities

### Modified Capabilities
- `optimizer/rules`, `optimizer/cost-model` (correlated domains)

## Impact

`optimizer` (`JoinOrderStep`, `HashJoinSipOptimizer` rules shared with it).
