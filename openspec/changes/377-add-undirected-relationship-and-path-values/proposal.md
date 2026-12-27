# Proposal: Undirected relationship values and path values

Status: draft stub from change 321 (2026-12-27), split from the original value-keyed-join stub;
scope to be designed.

## Why

Undirected relationship values and path values have no owner (changes 113-114,
`binder/query-binding`); they were listed in the value-keyed join stub but share no code with it.

## What Changes

- Bind and execute relationship values of undirected patterns and path values where the binder
  rejects them today.

## Capabilities

### Modified Capabilities
- `binder/query-binding`, `function/graph-values`

## Impact

`binder`, `function`, `processor`.

## Benchmark evidence (2026-12-27)

SNB Interactive is7 (`undirected relationship value r used as IS_NULL operand`) and ic13 (`path
value path over the undirected pattern path used as IS_NULL operand`) fail this way on the current
tree and on run `aws-all-main` of the ladybug4j-benchmark project.
