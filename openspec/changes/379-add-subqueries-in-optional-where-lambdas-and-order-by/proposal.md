# Proposal: Subqueries in optional WHERE, lambda bodies and ORDER BY

Status: draft stub from change 321 (2026-12-27), split from the original value-keyed-join stub;
scope to be designed.

## Why

Subqueries in an OPTIONAL MATCH WHERE, in lambda or quantifier bodies, and in unprojected ORDER BY
keys are rejected (117 P4).

## What Changes

- Plan these subqueries; decide per position whether a mark or count join or a per-row evaluation
  fits.

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `binder/query-binding`

## Impact

`binder`, `planner`.
