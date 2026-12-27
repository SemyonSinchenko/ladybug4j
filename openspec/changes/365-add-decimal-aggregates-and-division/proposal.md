# Proposal: Decimal aggregates and division

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

`SUM`, `AVG`, `MIN` and `MAX` over `DECIMAL` are not implemented, and decimal division returns
`DOUBLE` as in native (legacy changes 123 I2-I5, P7). Native's decimal result rules and its
`INT128_MIN` failures were ported; the project's later rule (do not copy questionable native
behaviour) asks whether division should return a decimal.

## What Changes

- `SUM`, `AVG`, `MIN`, `MAX` over `DECIMAL` with stated result precision and scale.
- Decimal division with a decimal result, with the reference (SQL standard or Spark ANSI) named in
  the design, and the divergence from native recorded.

## Capabilities

### Modified Capabilities
- `function/numeric`, `processor/hash-aggregate`

## Impact

`function`, `processor` aggregates, binder oracle corpus.
