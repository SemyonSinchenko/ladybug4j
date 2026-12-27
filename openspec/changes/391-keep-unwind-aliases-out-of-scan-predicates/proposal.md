# Proposal: Scan predicates over UNWIND aliases

Status: draft stub from change 377 (2026-12-27); repro found, cause not located.

## Why

`UNWIND [[933, 1], [1, 933]] AS pair WITH pair[1] AS x MATCH (r:Person) WHERE r.id = x RETURN x`
fails at run time over the benchmark's SNB SF0.1 database with `LBJ-processor-execution-failed:
operator 1 of pipeline 0 failed: java.lang.IllegalArgumentException: pair reads a variable outside
its lambda` (`ExpressionEvaluators.build`, a `LambdaVariable` without its lambda). Native v0.22.1
returns `[[933]]`. The same alias read in `RETURN`, or `UNWIND` of a list without the later `MATCH`
predicate, runs. The `WITH` alias seems to be replaced by its defining expression `pair[1]` and
evaluated where the `UNWIND` variable is not an input (an operator below the cross product or join
with the `UNWIND` side), and the expression mapper then reads the `UNWIND` variable as a lambda
variable. SNB Interactive ic14 fails this way since change 377 let it past its undirected path value.

## What Changes

- Locate where the conjunct reading the `UNWIND` variable is placed or mapped; keep it above the
  join with the `UNWIND` side, or map an `UNWIND` variable as an input column, as native does.
- A query test with native's rows; ic14 compared with native.

## Capabilities

### Modified Capabilities
- `planner/logical-query` or `processor/pipeline-runtime` (to be decided)

## Impact

`planner` or `processor`.
