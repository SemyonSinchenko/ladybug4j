# Proposal

Depends on: 84-add-remaining-string-functions.

## Why

Timestamps and intervals are queryable types after changes 61–62, which bring their
comparisons, casts and date/timestamp ± interval arithmetic. The remaining temporal
function set is library breadth and belongs to the functions phase.

## What Changes

- The native temporal function set at `v0.22.1`:
  - extraction: `date_part`, the `year()`-style accessors and epoch conversions;
  - truncation: `date_trunc`;
  - formatting and parsing: `strftime`, `strptime` and casts from strings with native
    formats;
  - `current_date`/`current_timestamp`, with native per-query stability;
  - the remaining interval and timestamp helpers.
- Native time-zone and rounding semantics, pinned by compatibility captures where
  native defines the edge cases.
- Scalar kernels only (change 89).
- **Tests:** unit tests over in-memory sources and compatibility captures for
  formatting, time zones, overflow and invalid input.

## Non-goals

New temporal types; generated coverage.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `expression/scalar-engine`, `binder/query-binding`.

## Impact

`function`, `expression`, `binder`. Support-matrix: the listed functions move from
PLACEHOLDER to IMPLEMENTED.
