# Proposal

Depends on: 119-add-boolean-and-arithmetic-expressions.

## Why

Query parameters (`$name`) are a placeholder: `ClientParameters` fails, and the binder
rejects parameter expressions. Almost every application query and every external
benchmark passes values as parameters. No other change schedules them.

## What Changes

- Bind `$name` parameters with native semantics:
  - type inference from context;
  - explicit types from supplied values;
  - the native error text for missing, unused or ill-typed parameters.
- Prepared statements take parameter values at execution, so one prepared plan runs
  with different values.
- The plan, and any generated-stage cache key, depend on parameter types, never on
  values, except SKIP/LIMIT, which plan per execution as native does. Values travel
  in typed constant slots.
- **Client surfaces:** `Connection`/`PreparedStatement`, `ClientSession` (primitive
  typed setters per supported type), the Python API (a dict of Python values mapped to
  the supported types), and the benchmark runner (change 102).
- Parameter types grow with the type tranche. Each later type change extends the
  setters and mappings for its types.
- **Tests:** unit tests for binding and errors; plan reuse across values; Python
  round-trips; native error text as compatibility captures.

## Non-goals

Parameter lists for `UNWIND` (change 145); parameters inside DDL.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `parser/cypher`, `binder/query-binding`, `planner/logical-query`,
  `codegen/query-specific-simd`, `main/client-session`, `python/embedding`,
  `benchmark/perf-harness`.

## Impact

`parser`, `binder`, `planner`, `processor`, `codegen`, `main`, `python`, `benchmark`.
Support-matrix: `ClientParameters` moves
from PLACEHOLDER to IMPLEMENTED, and the binder scope text lists parameters.
