# Design

## Context

Change 135 session report, item 8, and the maintainer's confirmation (2026-11-17). Temporal
`large` per-query outcomes survive in the cut cells' `workers/` directories; native `PROFILE`,
`perf record` and Ladybug4j recordings exist for temporal `medium` only.

## Decisions

### D1. Native at both scales

One AWS instance: native `PROFILE` and `perf record` of the temporal queries both engines finished
(`a01`-`a06`, `b01`, `c03` families), at `medium` and `large`; per operator, time, rows and the
plan shape; the operators whose time does not grow with the data identified.

### D2. Decimal arithmetic in isolation

Single-expression queries over `Transfer.amount` at both scales, native and Ladybug4j (interpreted
and eager): `t.amount * 1.08 > 10000`, `CAST(t.amount * 100 AS INT64)`, `sum` of it; native's
flat profile names the arithmetic routine; the value distributions of `amount` at both scales
are recorded.

### D3. Report

Per query: the native and Ladybug4j operator split at both scales, the explanation of each engine's
growth, and the ratio with the decimal-arithmetic effect separated.
