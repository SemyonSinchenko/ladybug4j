# Proposal: STRING and run-time casts

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

`STRING` to numeric and boolean casts, run-time `STRING` to `DECIMAL`, and run-time `STRING` to
and from `TIMESTAMP`/`DATE` are missing (legacy 121 P4, 124 P3). The binder rejects some casts
native inserts itself (legacy 12 D6), and a property of differing types across the labels of a
multi-label pattern has no per-table cast (legacy 113). These are the `LBJ-binder-unsupported-casts`
cases of the "Unsupported binder categories" requirement.

## What Changes

- `CAST(<string> AS <numeric or BOOL>)` and the reverse, with native's parsing and error rules.
- Run-time `STRING` <-> `DECIMAL`, `DATE`, timestamp casts.
- Binder-inserted casts where native casts instead of rejecting; per-table casts for multi-label
  properties of differing types.

## Capabilities

### Modified Capabilities
- `function/numeric`, `function/temporal`, `binder/query-binding`

## Impact

`function`, `binder`, binder oracle corpus.
