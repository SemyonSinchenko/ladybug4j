# Proposal: STRING and the remaining run-time casts

Status: draft stub from change 367 (2026-12-27), which implemented only the 8- to 64-bit integer to
`STRING` casts (SNB ic1); the rest of the original 367 scope stays here;
scope to be designed.

## Why

`STRING` to numeric and boolean casts, run-time `STRING` to `DECIMAL`, and run-time `STRING` to
and from `TIMESTAMP`/`DATE` are missing (legacy 121 P4, 124 P3). The binder rejects some casts
native inserts itself (legacy 12 D6), and a property of differing types across the labels of a
multi-label pattern has no per-table cast (legacy 113). These are the `LBJ-binder-unsupported-casts`
cases of the "Unsupported binder categories" requirement.

## What Changes

- `CAST(<string> AS <numeric or BOOL>)`, and `CAST(<floating, DECIMAL, BOOL, INT128 or UINT128> AS
  STRING)` with native's rendering (the integer types up to 64 bits are done), with native's parsing
  and error rules.
- Run-time `STRING` <-> `DECIMAL`, `DATE`, timestamp casts.
- Binder-inserted casts where native casts instead of rejecting; per-table casts for multi-label
  properties of differing types.

## Capabilities

### Modified Capabilities
- `function/numeric`, `function/temporal`, `binder/query-binding`

## Impact

`function`, `binder`, binder oracle corpus.
