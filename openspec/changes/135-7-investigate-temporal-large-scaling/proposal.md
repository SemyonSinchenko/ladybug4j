# Proposal

Depends on: 135-run-fourth-performance-checkpoint (temporal `large` finding, session report item 8).
Confirmed by the maintainer on 2026-11-17 ("100% check").

## Why

Change 135 measured Ladybug4j at 0.64x native on temporal `medium` and 5.37x on temporal `large`
(one worker; `large` is ten times `medium`: 100 million transfers, 10 million accounts; both
engines return identical results on every query both finished). From `medium` to `large`
native's time grows 1.4-2.6x per query and Ladybug4j's 8.6-9.9x.

A predicate-pushdown explanation does not fit: the control queries without a time predicate show
the same pattern (`a01_window_sum_1pct_ctl`: native 1.7x, Ladybug4j 9.4x). Native's own profile at
`medium` points elsewhere: in `a01_window_sum_1pct_ctl` its `PROJECTION` evaluating
`CAST(t.amount * 100 AS INT64)` over 5.4 million rows takes 2,442 ms of about 3,200 ms (about
450 ns per row), while the relationship scan takes 16 ms. `amount` is `DECIMAL(18, 2)`, and change
135's typed experiment already showed native's `DECIMAL`, `INT128` and `u64` arithmetic to be very
slow. At `large`, native processes the same query at about 54 ns per transfer, against 317 ns at
`medium`. So the temporal `medium` win was mostly native's slow decimal arithmetic at `medium`,
and the open question is why native avoids that cost at `large`: a data-dependent fast path in its
decimal arithmetic (value magnitudes, overflow checks), a different plan at the larger scale, or
something else. Until that is known, neither temporal ratio says what the thesis needs.

## What Changes

- **Native at both scales:** native `PROFILE` and `perf record` of the temporal queries both
  engines finished, at `medium` and `large`, on one AWS instance; per operator, time and rows;
  the plans compared between the scales (design D1).
- **Decimal arithmetic in isolation:** native and Ladybug4j on `DECIMAL(18, 2)` expressions
  (`t.amount * 1.08`, `CAST(t.amount * 100 AS INT64)`) over the `medium` and `large` value
  distributions, to see whether native's cost per row depends on the values (design D2).
- **Attribution of Ladybug4j at `large`:** per-operator profile and CPU profile of the same
  queries, so the `large` ratio splits into scan, extend, expression and aggregation parts.
- **Report and follow-up:** which engine behaviour explains each ratio, and, where Ladybug4j is
  the slow side, a follow-up change for the maintainer.
- **Measurement:** temporal `large` cells that end inside the session keep the queries they
  finished (spec delta).

## Non-goals

- The fixes themselves (follow-up changes after the report).

## Capabilities

### Modified Capabilities

- `benchmark/perf-harness`: long cells keep the results of the queries they finished.

## Impact

- Analysis on AWS; the remote kit (partial results of cut cells).
