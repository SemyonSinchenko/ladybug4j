# Proposal: Wide and decimal numeric function overloads

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

Change 320 implemented native's numeric scalar functions over the integer types up to 64 bits,
`FLOAT` and `DOUBLE`. Native also has `ABS`, `FLOOR`, `CEIL` over `INT128`, `UINT128` and
`DECIMAL`, `ROUND` and `SIGN` over more types, and `GAMMA`/`LGAMMA`; 320 registers the 128-bit and
decimal overloads unimplemented (they fail with the unsupported-builtin diagnostic) and leaves
`GAMMA`/`LGAMMA` out. Native's decimal `ROUND`, `FLOOR` and `CEIL` keep the operand's precision and
scale; their result rules need the oracle corpus.

## What Changes

- The 128-bit and `DECIMAL` overloads of `ABS`, `FLOOR`, `CEIL`, `ROUND`, `SIGN` with native's
  result types, checked like the existing 128-bit and decimal arithmetic.
- `GAMMA` and `LGAMMA` over `DOUBLE`, with glibc's values for the corpus pairs.
- Binder oracle entries for each overload and fold.

## Capabilities

### Modified Capabilities
- `function/numeric`

## Impact

`function`, `binder` folding, binder oracle corpus.
