# Proposal

Depends on: 81-generate-hash-and-aggregate-stages.

## Why

Native read-only table functions (`CALL show_tables()`, `table_info`, and similar) are part of read parity, and the `CALL` path exists minimally since change 75.

## What Changes

- A general `CALL` table-function path and the standalone-call operator.
- The native read-only table functions of `v0.21.1`, with captured output schemas.
- Functions that mutate or depend on unsupported features fail with stable
  diagnostics.
- **Tests:** each function's output, plus errors for unsupported functions.

## Non-goals

Write or DDL functions.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding` (the table-function placeholder is lifted), `processor/pipeline-runtime`.

## Impact

`binder`, `function`, `processor`.
