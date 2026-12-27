# Proposal: Literal typing and floating extrema without native's rules

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

Literal typing copies native's order-dependent `SERIAL`/`INT64` common type (legacy 121 I1), and
floating `MIN`/`MAX` keep a per-row NaN rule that blocks batch reductions (legacy 135.11, 135.14).

## What Changes

- A common type of `SERIAL` and `INT64` that does not depend on argument order.
- Floating `MIN`/`MAX` with a NaN rule that batch reductions can apply.

## Capabilities

### Modified Capabilities
- `function/numeric`, `processor/hash-aggregate`

## Impact

`function`, `binder`, `processor`.
