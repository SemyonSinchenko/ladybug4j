# Proposal: List function gaps

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

`LIST_REDUCE`, quantifier and list-comprehension syntax beyond native's grammar, a run-time
`ARRAY` to `LIST` cast, `LIST_POSITION(NULL)`, `list_distinct` and `collect(DISTINCT)` coverage are
missing or untested (legacy 109, 135.17).

## What Changes

- The missing list functions and casts, each with binder oracle entries where native has them.

## Capabilities

### Modified Capabilities
- `function/nested`

## Impact

`function`, `binder`.
