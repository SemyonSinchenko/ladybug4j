# Design

## Context

Native `v0.22.1` registers a small temporal set, has no session zone, and wraps or asserts on
several inputs. The maintainer decided on 2026-11-23 that Spark 4.0.1 in ANSI mode is the
reference for temporal semantics, as change 144 did for intervals. Every value below was observed
on Spark 4.0.1 or on the released native binaries `v0.22.1` and `v0.22.3`.

## Goals / Non-Goals

Goals: the function set of the proposal, correct in every session zone, on every tier, with no
per-row allocation on the fixed-width paths. Non-goals: those of the proposal.

## Decisions

### D1. Two timestamp families and a session zone
`TIMESTAMP_TZ` is an instant. `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS` and `TIMESTAMP_NS` are
wall-clock values. The zone belongs to the connection, defaults to UTC rather than the JVM zone so
that results do not depend on the machine, and is fixed into a statement when it is bound, as
Spark's analyzer does. A prepared statement re-binds when the connection's zone changed. At UTC
every existing cast and comparison keeps its value.

### D2. Spark over native
Recorded divergences from native, each `beyond-native` in the corpus:
- `dayname`/`monthname` return `Fri`/`Mar`.
- `greatest`/`least` take two or more arguments of any ordered type and skip NULLs.
- `date_part` returns `INT32`, and `DECIMAL(8,6)` for seconds. It rejects `MILLISECOND`,
  `MICROSECOND` and `EPOCH`, as Spark does, and interval `QUARTER`, `WEEK` and `DOW`.
- Interval parts carry as Spark's do: `(1 year 14 months, 40 days, 30:05:90.5)` has year 2, month
  2, day 41, hour 6, minute 6, second 30.5.
- Epoch conversions floor: `unix_millis` of `1969-12-31 23:59:59.9995` is -1.
- `to_timestamp(NaN)` is NULL. Out-of-range values fail instead of wrapping.
- `current_timestamp` and the epoch constructors return `TIMESTAMP_TZ`.

### D3. Where Spark gives no usable answer
- `DECADE`, `CENTURY` and `MILLENNIUM` stay, calendar-correct: `date_trunc('century', 2024-03-15)`
  is `2001-01-01`, inside the century `date_part` reports.
- An unknown unit is an error for `date_part` and `date_trunc`; Spark's `date_trunc` returns NULL.
- `make_date` with a year below 1 is a clear error; Spark leaks `ordinal must be >= 1`.

### D4. Zone offsets without per-row allocation
`ZoneRules.getOffset` allocates an `Instant`, so a kernel cannot call it per row. A bounded,
immutable table per zone holds the transition instants and offsets through one 400-year Gregorian
cycle after the last explicit transition. Later instants map into that cycle, which is exact
because recurring rules repeat every 146,097 days. The zone is a `long` kernel constant indexing
this table, so generated code holds a number and no object.

### D5. Gaps and overlaps
A wall-clock value in a DST gap uses the offset before the transition, and in an overlap the
earlier offset, as Spark does: in `America/New_York`, `2024-03-10 02:30` is `07:30Z` and
`2024-11-03 01:30` is `05:30Z`. `TIMESTAMP_TZ ± INTERVAL` applies months and days to the local
date with this rule, then adds micros to the instant.

### D6. Patterns
One compiled pattern type implements Spark's letters and rejects the letters Spark rejects. A
constant pattern compiles at binding and fails there. A non-constant pattern, which Spark allows
for `date_format`, `to_date` and `to_timestamp`, uses a one-entry per-worker cache.
`date_part` requires a constant unit, as Spark does; `date_trunc` accepts a non-constant one.

### D7. N-ary greatest and least
The binder casts the arguments to their common type and builds one flat `CASE` over the existing
null tests and comparisons: the first non-null argument that wins against every other non-null
argument. No new kernel is needed, every tier shares it, and the expression grows with the square
of the argument count instead of exponentially, as nesting would.

### D8. Truncating a DATE stays a DATE
`date_trunc` over `DATE` returns `DATE`, a recorded divergence from Spark, which returns
`TIMESTAMP`. A date has no time and no zone, so the result cannot shift with the session zone.
Units finer than a day return the date unchanged.

### D9. Functions with a computed string result run interpreted
No kernel computes a new string on any tier, and the fused stage ABI has no string output. The
maintainer chose on 2026-11-23 to keep this inside change 145: `dayname`, `monthname`,
`date_format` and the run-time `INTERVAL` to `STRING` cast are structural kernels with a small
writer for computed text, and they are not fused. The kernels that hold a compiled pattern or
reusable parse scratch (`to_date` and `to_timestamp` with a pattern, and the run-time `STRING` to
`INTERVAL` cast) are interpreted for the same reason. Each names its reason, so explain shows the
boundary. Every fixed-width temporal kernel is fused. Change 156 may add fused string output.

### D10. Zone arguments are constants
`from_utc_timestamp`, `to_utc_timestamp` and `convert_timezone` take a constant zone, resolved at
binding into a kernel constant. Spark also accepts a zone column; that form fails here with a
clear error, because it would need a per-row zone lookup. A later change can add it.

### D11. Units and zones are bound literals
A unit or zone handle is a typed literal argument of an internal `_...` kernel function, so it
reaches every tier through the existing constant slots and needs no new kernel-constant kind. The
kernel still branches on the unit per row; a fused stage reads it from a slot. Internal names are
not in the native name list, so a query cannot call them. `TIMESTAMP_TZ` arithmetic is selected
before native's overload matching, so native's mismatch messages keep their overload lists.

## Risks / Trade-offs

- The zone table adds memory per used zone. It is bounded by the JDK's zone list and built lazily.
- Binding the zone into a statement costs a re-bind when the zone changes, which is rare.
- Results differ from native by design; D2 and the corpus record each case.

## Open Questions

None. The maintainer decided on 2026-11-23 that `date_trunc` over `DATE` returns `DATE` (D8).
