# Proposal: ARRAY values in queries and the array math functions

Status: draft stub from change 372 (2026-12-27); scope to be designed.

## Why

Change 372 filled the native list-function gaps over `LIST` values. Fixed-size `ARRAY` operands
are still not query-admitted: `CAST([1.0,2.0] AS DOUBLE[2])` and `CAST(CAST([1,2] AS INT64[2]) AS
INT64[])` fail with the unsupported-cast diagnostic, so the native array functions that need them
stay unsupported. Native `v0.22.1` (`src/function/array`) has `ARRAY_COSINE_SIMILARITY`,
`ARRAY_DISTANCE`, `ARRAY_SQUARED_DISTANCE`, `ARRAY_DOT_PRODUCT`, `ARRAY_INNER_PRODUCT` and
`ARRAY_CROSS_PRODUCT` over `FLOAT[n]`/`DOUBLE[n]` (cross product also over integer `[3]` arrays),
and the run-time `ARRAY` to `LIST` cast. The `function/nested` scenario "Unsupported list
functions" keeps them unsupported.

## What Changes

- `ARRAY` casts from list literals and the `ARRAY` to `LIST` cast, with native size checks.
- The array math functions, as kernels over the fixed-size child buffer (candidates for fused
  stages: the inner loop is a plain dense reduction).

## Capabilities

### Modified Capabilities
- `function/nested`
- `binder/query-binding` (cast admission)

## Impact

`function`, `binder`, `expression`.
