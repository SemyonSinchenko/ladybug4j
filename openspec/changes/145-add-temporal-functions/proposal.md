# Proposal

Depends on: 144-add-interval-type.

## Why

Timestamps and intervals are queryable types after changes 124–144, which bring their
comparisons, casts and date/timestamp ± interval arithmetic. The remaining temporal
function set is library breadth and belongs to the functions phase.

## What Changes

- The native temporal function set at `v0.22.1`:
  - extraction: `date_part`, the `year()`-style accessors and epoch conversions;
  - truncation: `date_trunc`;
  - formatting and parsing: `strftime`, `strptime` and casts from strings with native
    formats, including the run-time string casts to and from INTERVAL, which change 144
    leaves failing with a diagnostic (it folds only constants);
  - `DATE ± INT64`, which change 144 also leaves unimplemented;
  - `current_date`/`current_timestamp`, with native per-query stability;
  - the remaining interval and timestamp helpers.
- Native time-zone and rounding semantics, pinned by compatibility captures where
  native defines the edge cases.
- Kernels follow the change 105 contract, so fused stages cover them.
  `date_trunc`, `date_part` and the accessors on constant units are specialized at
  compile time: the unit is a constant slot, not a per-row branch.
- **Tests:** unit tests over in-memory sources and compatibility captures for
  formatting, time zones, overflow and invalid input.

## Non-goals

New temporal types; explicit Vector API kernels.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `expression/scalar-engine`, `binder/query-binding`.

## Impact

`function`, `expression`, `binder`. Support-matrix: the listed functions move from
PLACEHOLDER to IMPLEMENTED.
