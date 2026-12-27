# Proposal: Wide integers over Bolt

Status: draft stub from the benchmark analysis of 2026-12-27; scope to be designed.

## Why

Native `sum` over `INT64` returns `INT128`, and the `bolt` result format rejects every `INT128`,
`UINT128` and `UINT64` column before the statement runs (`bolt/protocol`, `LBJ-bolt-column-type`).
On run `aws-all-main` the `ladybug4j-bolt` engine fails six queries that the embedded engine answers
(SNB Interactive ic4 and ic10, custom d4, f1, m1 and s5), although every value fits a Bolt Integer.
Neo4j clients expect `sum` of integers to be an Integer.

## What Changes

- Encode `UINT64`, `INT128` and `UINT128` columns value by value as Bolt Integers; a value outside
  the signed 64-bit range fails the stream with a deterministic error naming the column and value.
  Decide whether that error is acceptable mid-stream or whether the statement should keep a
  pre-run rejection for columns whose values are provably wide.
- Keep `DECIMAL`, `ANY` and `POINTER` rejected; a `DECIMAL` encoding is a separate decision.

## Capabilities

### Modified Capabilities
- `bolt/protocol`

## Impact

`bolt`; 6 benchmark queries on the Bolt engine.
