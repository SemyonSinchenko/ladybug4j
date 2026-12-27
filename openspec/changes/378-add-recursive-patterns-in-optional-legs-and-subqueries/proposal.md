# Proposal: Recursive patterns and named paths in optional legs and subqueries

Status: draft stub from change 321 (2026-12-27), split from the original value-keyed-join stub;
scope to be designed.

## Why

Recursive relationships and named paths inside OPTIONAL MATCH and subqueries, and carried through
WITH, are rejected (115 P3, 116 P4, 117). Change 321 kept its scope to the join keys.

## What Changes

- Plan recursive extends and named paths inside optional legs and subqueries, and carry them
  through WITH.

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `graph/recursive-runtime`

## Impact

`planner`, `processor`.

## Benchmark evidence (2026-12-27)

On the current tree and on run `aws-all-main` of the ladybug4j-benchmark project: FinBench tcr1,
tcr2, tcr5 and tcr8 fail with `named path p carried through WITH`, tcr3 with `named path p in
OPTIONAL MATCH`, and SNB BI bi12 with `recursive relationship in OPTIONAL MATCH`. With `ROUND`
implemented (change 320) these are the largest group of failing FinBench queries.
