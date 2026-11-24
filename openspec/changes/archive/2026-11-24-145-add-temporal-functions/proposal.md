# Proposal

Depends on: 144-add-interval-type.

## Why

Timestamps and intervals are queryable types after changes 124–144, which bring their
comparisons, casts and date/timestamp ± interval arithmetic. The remaining temporal
function set is library breadth and belongs to the functions phase. Native `v0.22.1`
has no time-zone model, no format functions and several wrapping or self-contradictory
temporal results, so this change takes Apache Spark 4.0.1 (ANSI mode) as the semantic
reference for temporal behavior and uses native only as the source of function names
that Spark lacks.

## What Changes

- A per-connection session time zone, UTC by default. `TIMESTAMP_TZ` is an instant shown
  and extracted in that zone (Spark `TIMESTAMP`); `TIMESTAMP` and its unit variants are
  wall-clock values (Spark `TIMESTAMP_NTZ`). New: `current_timezone`,
  `from_utc_timestamp`, `to_utc_timestamp`, `convert_timezone`.
- Extraction: `date_part`/`datepart` and the accessors `year`, `quarter`, `month`, `day`,
  `dayofmonth`, `dayofweek`, `weekday`, `dayofyear`, `weekofyear`, `hour`, `minute`,
  `second`, `century`, `dayname`, `monthname`.
- Truncation and calendar: `date_trunc`/`datetrunc`, `last_day`, `make_date`, n-ary
  `greatest`/`least`, `time_bucket`.
- Formatting and parsing with Spark datetime patterns only: `date_format`, `to_date` and
  `to_timestamp`. `strftime` and `strptime` are not added.
- Epoch conversions: `epoch_ms`, `to_epoch_ms`, `to_timestamp(DOUBLE)`, `unix_seconds`,
  `unix_millis`, `unix_micros`, `unix_date`, `timestamp_seconds`, `timestamp_millis`,
  `timestamp_micros`, `date_from_unix_date`.
- Interval constructors `to_years` through `to_microseconds`, checked.
- The run-time string casts to and from INTERVAL and `DATE ± INT64`, which change 144
  leaves failing with a diagnostic.
- `current_date`/`current_timestamp`, stable within one query.
- Kernels follow the change 105 contract, so fused stages cover the fixed-width ones. The
  functions with a computed string result run interpreted (design D9). Constant units,
  patterns and zones are resolved once at binding.
- **Tests:** unit tests over in-memory sources, a seeded differential across tiers, and
  Spark-derived expected values for zones, patterns, overflow and invalid input.

## Non-goals

New temporal types; explicit Vector API kernels; `strftime`/`strptime`; Spark functions
with no native counterpart beyond those listed.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `expression/scalar-engine`, `binder/query-binding`, `main/client-session`,
  `python/embedding`.

## Impact

`function`, `expression`, `binder`, `codegen`, `main`, `python`. Support-matrix: the
listed functions move from PLACEHOLDER to IMPLEMENTED. Results differ from native where
design D2 records it.
