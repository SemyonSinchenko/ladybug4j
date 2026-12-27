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
