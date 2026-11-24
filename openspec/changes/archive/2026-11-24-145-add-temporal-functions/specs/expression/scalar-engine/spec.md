## ADDED Requirements

### Requirement: Session zone semantics
`TIMESTAMP_TZ` SHALL be an instant, shown and extracted in the session zone. `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS` and `TIMESTAMP_NS` SHALL be wall-clock values independent of the zone. A wall-clock value in a daylight-saving gap SHALL use the offset before the transition, and one in an overlap the earlier offset.

#### Scenario: Extraction follows the zone
- **WHEN** the zone is `America/New_York` and `hour` is taken of the `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` and of the `TIMESTAMP` value `2024-07-01 12:00:00`
- **THEN** the results are 8 and 12

#### Scenario: Gap and overlap
- **WHEN** the zone is `America/New_York` and the `TIMESTAMP` values `2024-03-10 02:30:00` and `2024-11-03 01:30:00` are cast to `TIMESTAMP_TZ`
- **THEN** the instants are `2024-03-10 07:30:00Z` and `2024-11-03 05:30:00Z`

#### Scenario: Instant plus interval
- **WHEN** the zone is `America/New_York` and `TIMESTAMP_TZ` `2024-03-09 17:00:00Z` is added to one day and, separately, to 24 hours held as micros
- **THEN** the results are `2024-03-10 16:00:00Z` and `2024-03-10 17:00:00Z`

### Requirement: Date part extraction
`date_part(unit, x)` and `datepart` SHALL accept a constant, case-insensitive unit over `DATE`, each timestamp type and `INTERVAL`, and return `INT32`, or `DECIMAL(8,6)` for seconds. A unit outside the lists of "Date part units" MUST fail.

#### Scenario: Date and timestamp parts
- **WHEN** `date_part` is evaluated on `2024-03-17 11:22:33.456789` for `YEAR`, `QUARTER`, `WEEK`, `DOW`, `DOW_ISO`, `DOY` and `SECOND`
- **THEN** the results are 2024, 1, 11, 1, 7, 77 and 33.456789

#### Scenario: Interval parts carry
- **WHEN** `date_part` is evaluated on 26 months, 40 days and 30:06:30.5 for `YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE` and `SECOND`
- **THEN** the results are 2, 2, 41, 6, 6 and 30.5

#### Scenario: Rejected units
- **WHEN** `date_part` is bound with `nonsense`, `MILLISECOND` or `EPOCH`, or over an interval with `QUARTER`, `WEEK` or `DOW`
- **THEN** binding fails with a clear error, and no internal assertion is reached

### Requirement: Date part units
Over dates and timestamps the units SHALL be Spark's `YEAR`, `YEAROFWEEK`, `QUARTER`, `MONTH`, `WEEK`, `DAY`, `DAYOFWEEK`/`DOW` (Sunday 1), `DAYOFWEEK_ISO`/`DOW_ISO` (Monday 1), `DOY`, `HOUR`, `MINUTE` and `SECOND` with Spark's aliases, plus `DECADE`, `CENTURY` and `MILLENNIUM`. Over intervals they SHALL be `YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE` and `SECOND`, carried as Spark carries them.

#### Scenario: Aliases
- **WHEN** `date_part` is evaluated on `2024-03-17 11:22:33` with `YRS`, `MONS`, `HR` and `SECS`
- **THEN** the results are 2024, 3, 11 and 33.000000

#### Scenario: Calendar-correct century
- **WHEN** `date_part` is evaluated on `2024-03-15` with `DECADE`, `CENTURY` and `MILLENNIUM`
- **THEN** the results are 202, 21 and 3

### Requirement: Temporal accessors
`year`, `quarter`, `month`, `day`, `dayofmonth`, `dayofweek`, `weekday` (Monday 0), `dayofyear`, `weekofyear`, `hour`, `minute`, `second` and `century` SHALL return `INT32`, with `second` the whole seconds. `dayname` and `monthname` SHALL return Spark's three-letter English names.

#### Scenario: Accessors
- **WHEN** they are evaluated on `2024-03-17 11:22:33.456789`
- **THEN** `dayofweek` is 1, `weekday` is 6, `second` is 33, `century` is 21, `dayname` is `Sun` and `monthname` is `Mar`

### Requirement: Timestamp truncation
`date_trunc(unit, x)` and `datetrunc` over `DATE` and each timestamp type SHALL return the input type, truncating in the session zone for `TIMESTAMP_TZ`. Over `DATE`, a unit finer than a day SHALL return the date unchanged. Units SHALL be Spark's `YEAR`/`YYYY`/`YY`, `QUARTER`, `MONTH`/`MON`/`MM`, `WEEK` (Monday), `DAY`/`DD`, `HOUR`, `MINUTE`, `SECOND`, `MILLISECOND`, `MICROSECOND`, plus `DECADE`, `CENTURY` and `MILLENNIUM`. An unknown unit MUST fail, and a NULL unit or value SHALL give NULL.

#### Scenario: Century agrees with its part
- **WHEN** `date_trunc('century', timestamp('2024-03-15 00:00:00'))` and `date_trunc('millennium', timestamp('2024-03-15 00:00:00'))` are evaluated
- **THEN** both are `2001-01-01 00:00:00`

#### Scenario: Truncation in the session zone
- **WHEN** the zone is `America/New_York` and the `TIMESTAMP_TZ` value `2024-07-01 02:00:00Z` is truncated to `DAY`
- **THEN** the result is `2024-06-30 04:00:00Z`

#### Scenario: A truncated date stays a date
- **WHEN** `date_trunc('month', date('2024-03-15'))` and `date_trunc('hour', date('2024-03-15'))` are evaluated in any session zone
- **THEN** the results are the `DATE` values `2024-03-01` and `2024-03-15`

#### Scenario: Unknown unit
- **WHEN** `date_trunc('nonsense', x)` is evaluated
- **THEN** it fails with a clear error instead of returning NULL

### Requirement: Calendar helpers
`last_day` SHALL return the month's last `DATE`. `make_date(y, m, d)` SHALL fail on an invalid date or a year below 1. `greatest` and `least` SHALL take two or more arguments of any ordered common type, skip NULLs, and return NULL only when all arguments are NULL. `time_bucket(interval, x)` SHALL keep native's epoch-anchored buckets and fail on a non-positive interval or an out-of-range bucket.

#### Scenario: Greatest skips NULL
- **WHEN** `greatest(date('2024-01-01'), NULL, date('2025-01-01'))` and `least(NULL, 2)` are evaluated
- **THEN** the results are `2025-01-01` and 2

#### Scenario: Invalid make_date
- **WHEN** `make_date(2023, 2, 29)`, `make_date(2024, 13, 1)` or `make_date(0, 1, 1)` is evaluated
- **THEN** it fails with a clear error

### Requirement: Epoch conversions
`epoch_ms`, `timestamp_millis`, `timestamp_seconds`, `timestamp_micros` and `to_timestamp(DOUBLE)` SHALL return `TIMESTAMP_TZ`. `to_epoch_ms`, `unix_millis`, `unix_seconds` and `unix_micros` SHALL return `INT64`, flooring. `unix_date` and `date_from_unix_date` SHALL convert between `DATE` and days. A result outside its range MUST fail, and a NaN seconds value SHALL give NULL.

#### Scenario: Floor before the epoch
- **WHEN** `unix_millis` and `to_epoch_ms` of `1969-12-31 23:59:59.9995` and `unix_seconds` of `1969-12-31 23:59:59.5` are evaluated
- **THEN** the results are -1, -1 and -1

#### Scenario: Overflow
- **WHEN** `epoch_ms(9223372036854775807)` or `timestamp_seconds(1e300)` is evaluated
- **THEN** it fails with a range error and does not wrap

### Requirement: Spark datetime patterns
`date_format(x, pattern)`, `to_date(text[, pattern])` and `to_timestamp(text[, pattern])` SHALL implement Spark 4.0.1's datetime patterns and reject what Spark rejects, including week-based letters. A constant invalid pattern SHALL fail at binding. Parsing MUST consume the whole text and reject impossible dates. A NULL argument SHALL give NULL. `to_timestamp` over text SHALL return `TIMESTAMP_TZ`.

#### Scenario: Formatting
- **WHEN** `date_format(timestamp('2024-03-17 11:22:33.456789'), 'yyyy-MM-dd HH:mm:ss.SSSSSS EEE MMMM')` is evaluated
- **THEN** the result is `2024-03-17 11:22:33.456789 Sun March`

#### Scenario: Parsing
- **WHEN** `to_date('05 Mar 2024', 'dd MMM yyyy')` and `to_timestamp('2024-03-05 01 PM', 'yyyy-MM-dd hh a')` are evaluated at UTC
- **THEN** the results are `2024-03-05` and `2024-03-05 13:00:00`

#### Scenario: Invalid input
- **WHEN** `to_date('31/02/2024', 'dd/MM/yyyy')` or `to_date('2024-03-05 tail', 'yyyy-MM-dd')` is evaluated
- **THEN** it fails with a clear parse error

#### Scenario: Rejected pattern
- **WHEN** `date_format(x, 'w')` is bound
- **THEN** binding fails with a clear pattern error

### Requirement: Time zone functions
`current_timezone()` SHALL return the session zone. `from_utc_timestamp(x, zone)`, `to_utc_timestamp(x, zone)` and `convert_timezone([source,] target, x)` SHALL follow Spark. An invalid zone MUST fail.

#### Scenario: Conversions
- **WHEN** at UTC `from_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Europe/Amsterdam')`, `to_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Europe/Amsterdam')` and `convert_timezone('UTC', 'Asia/Tokyo', timestamp('2024-07-01 12:00:00'))` are evaluated
- **THEN** the results are `2024-07-01 14:00:00`, `2024-07-01 10:00:00` and `2024-07-01 21:00:00`

#### Scenario: Invalid zone
- **WHEN** `from_utc_timestamp(x, 'Nope/Zone')` is evaluated
- **THEN** it fails with a clear error

### Requirement: Checked interval constructors
`to_years`, `to_months`, `to_days`, `to_hours`, `to_minutes`, `to_seconds`, `to_milliseconds` and `to_microseconds` SHALL build an `INTERVAL` from `INT64` and MUST fail when the value leaves its field's range.

#### Scenario: Constructor overflow
- **WHEN** `to_years(1000000000)`, `to_days(3000000000)` or `to_hours(9223372036854775807)` is evaluated
- **THEN** it fails with the interval range error and does not wrap

### Requirement: DATE plus or minus INT64
`DATE + INT64`, `INT64 + DATE` and `DATE - INT64` SHALL add whole days and MUST fail when the result leaves the `DATE` range.

#### Scenario: Day arithmetic
- **WHEN** `date('2024-03-15') + 1`, `1 + date('2024-03-15')` and `date('2024-03-15') - 1` are evaluated
- **THEN** the results are `2024-03-16`, `2024-03-16` and `2024-03-14`

#### Scenario: Overflow
- **WHEN** `date('2024-03-15') + 3000000000` is evaluated
- **THEN** it fails with the DATE range error and does not wrap

### Requirement: Computed temporal strings run interpreted
`dayname`, `monthname`, `date_format` and the run-time cast from `INTERVAL` to `STRING` SHALL evaluate on the interpreted tier with the same values and errors as the row oracle. A fused stage SHALL not contain them and SHALL report the boundary with its reason. Every fixed-width temporal function SHALL be fusable.

#### Scenario: Visible boundary
- **WHEN** a query computing `dayname(n.d)` and `year(n.d)` is explained with code generation
- **THEN** `dayname` is reported as not fused with a reason, and `year` is fused

### Requirement: Current time is stable per query
`current_date()` and `current_timestamp()` SHALL return one value for the whole query, on every row and tier, with `current_date` taken in the session zone.

#### Scenario: One value per query
- **WHEN** a query returns `current_timestamp()` over many rows and batches
- **THEN** every row holds the same value
