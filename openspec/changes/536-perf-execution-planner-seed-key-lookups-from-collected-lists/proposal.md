# Proposal: Seed key lookups from collected lists

Status: draft stub from change 423 (2027-01-02); scope to be designed after draft 456 item 1.

## Why

ic12 (~310 ms at SF0.1 on the laptop on 2026-12-28; native 39.2 ms on AWS) filters `tag.id IN
tags`, with `tags` collected earlier, over 73K rows after a one-row cross product. Native
`tryPlanPropertySeededChain` (`src/planner/plan/plan_subquery.cpp` line 884 at `v0.22.1`) unwinds
the collected list into primary-key lookups and walks the leg backwards from them. Change 429's
adaptive plans already run the `collect` prefix first and re-plan the rest with `tags` as a
parameter (ic12 205 to 67 ms, laptop SF0.1); the IN-over-parameter key lookup that would complete
that path is item 1 of draft 456.

Change 423 ported native's scalar-seeded chain (`SeededChains`: a key value of the plan before, a
distinct, a value-keyed `QUERY_PRIMARY_KEY_LOOKUP`, extends, and an inner join back on the
correlated node IDs and the key) and the single-node lookup, and left this path out.

## What Changes

- Re-measure ic12 after draft 456 item 1. If a gap to native remains, port
  `tryPlanPropertySeededChain` with its native conditions on top of `SeededChains` (the build side
  unwinds the distinct list elements instead of scanning the key values), or record why the
  adaptive re-plan makes it unnecessary.

## Capabilities

### Modified Capabilities
- `planner/logical-query`

## Impact

`planner` (`Planner.planRegularMatch`, `SeededChains`).
