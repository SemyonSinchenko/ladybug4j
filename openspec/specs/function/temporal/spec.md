# temporal Specification

## Purpose

Defines `DATE`, timestamp and `INTERVAL` typing and evaluation: bind-time literal folding, implicit and explicit casts, operator overloads, checked calendar arithmetic, value text, session-zone semantics and the Spark-compatible temporal function library.

## Requirements

### Requirement: Bind-time temporal literal folding
`DATE`, `TIMESTAMP`, `interval`, `duration` and `CAST` of a STRING constant to `DATE`, a timestamp type or `INTERVAL` SHALL fold at binding with the native parsers, keeping the call's column name (`TO_INTERVAL(<text>)` for intervals); null gives a typed null. A STRING constant a comparison casts to a timestamp or `INTERVAL` SHALL fold alike, named `CAST(<text>, <type>)`. Rejected text SHALL fail with a conversion error naming text and target; a non-constant `DATE` argument is unsupported.

#### Scenario: Date literal
- **WHEN** `DATE("1990-01-01")` and `DATE("1990-13-01")` are bound
- **THEN** the first is a `DATE` constant of 7305 days, and the second fails with a conversion error naming the text

#### Scenario: Non-constant date argument
- **WHEN** `DATE` receives a non-literal argument
- **THEN** binding fails with the stable unsupported-feature diagnostic for casts

#### Scenario: Timestamp literal
- **WHEN** `RETURN timestamp('2024-06-01 00:00:00.000001')` is bound
- **THEN** the item is a `TIMESTAMP` constant holding 1717200000000001

#### Scenario: Invalid temporal text
- **WHEN** `RETURN timestamp('2020-01-01 24:00:00')`, `RETURN CAST('x' AS TIMESTAMP_NS)`, `interval('-1 day')` and `interval('1 day ago')` are bound
- **THEN** each fails with a conversion error naming the given text and the target type (`TIMESTAMP`, `TIMESTAMP_NS`, interval)

#### Scenario: Interval spellings
- **WHEN** `interval('1 year 2 mons 3 days 04:05:06.5')`, `duration('1 day 2 hours')` and `interval(NULL)` are bound
- **THEN** they fold to (14, 3, 14706500000) and (0, 1, 7200000000), printed `1 year 2 months 3 days 04:05:06.5` and `1 day 02:00:00`, and a null `INTERVAL` constant

#### Scenario: String constant compared with a temporal value
- **WHEN** `MATCH (p:Person) WHERE p.creationDate >= '2012-01-01' RETURN p.ID`, `... WHERE p.creationDate > 'x' ...`, `interval('1 day') = 'x'` and `interval('1 day') = '24 hours'` are bound and evaluated
- **THEN** the first folds to a `TIMESTAMP` constant and binds the `TIMESTAMP` overload with no remaining cast, the next two fail at binding with conversion errors naming `x`, and the last is true

### Requirement: Timestamp literal grammar
The timestamp parser SHALL apply the text's UTC offset for every timestamp type, `TIMESTAMP` included, accept a date followed by a lone `T` or space for `TIMESTAMP`, drop fraction digits beyond the unit, and truncate toward zero to the unit. An offset that moves the value out of range SHALL fail with a `TIMESTAMP` conversion error naming the text.

#### Scenario: Offsets
- **WHEN** `RETURN timestamp('1970-01-01 00:00:00-10'), CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_TZ)` is bound
- **THEN** both items hold 36000000000

#### Scenario: Grammar branches
- **WHEN** `RETURN timestamp('2020/01/02T03:04:05.1234567Z'), CAST('2020-01-02' AS TIMESTAMP_SEC), CAST('1970-01-01 00:00:00.0046' AS TIMESTAMP_MS)` is bound
- **THEN** the items hold the values the binder corpus records, extra fraction digits dropped and the MS value truncated toward zero

#### Scenario: Offset overflow
- **WHEN** `RETURN timestamp('294247-01-10 04:00:54.775807-01')` is bound
- **THEN** binding fails with a `TIMESTAMP` conversion error naming that text

### Requirement: Temporal implicit casts and common types
`DATE`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` SHALL cast implicitly to `TIMESTAMP` at cost 120, and `TIMESTAMP` to no temporal type. The common type of two temporal types SHALL be the target of a defined implicit cast, otherwise the later of `DATE`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP`, `TIMESTAMP_TZ`, `TIMESTAMP_NS`. A temporal type and a number have no common type.

#### Scenario: Mixed comparisons
- **WHEN** a `DATE` is compared with a `TIMESTAMP`, a `TIMESTAMP_NS` with a `TIMESTAMP`, a `TIMESTAMP_SEC` with a `TIMESTAMP_MS`, and a `DATE` with a `TIMESTAMP_TZ` property
- **THEN** they bind over the common types `TIMESTAMP`, `TIMESTAMP`, `TIMESTAMP_MS` and `TIMESTAMP_TZ`, with casts on the operands of the other type

#### Scenario: Timestamp against a number
- **WHEN** a `TIMESTAMP` property is compared with an `INT64` property
- **THEN** binding fails with a binder error naming `TIMESTAMP` and `INT64`

### Requirement: Explicit temporal casts
`CAST` SHALL bind between any two of `DATE` and the five timestamp types (`TIMESTAMP_S` names `TIMESTAMP_SEC`), between STRING and `INTERVAL` both ways, from STRING to `DATE` and the timestamp types, and from `DATE` and the timestamp types to STRING, folding constants and evaluating other casts at run time with the same parser and formatter. The text of a `DATE` SHALL be `YYYY-MM-DD`, the year at least four digits and a year up to 0 written as `1 - y` followed by ` (BC)`; the text of a timestamp SHALL be its date, `HH:MM:SS` and a fraction of microseconds without trailing zeros, a `TIMESTAMP_NS` value truncated to microseconds and a `TIMESTAMP_TZ` value followed by `+00`; the kernels write it without allocating per value. A cast between `TIMESTAMP_TZ` and `DATE` or a wall-clock type SHALL convert through the session zone. A cast between a temporal type and a number, or `INTERVAL` and a non-STRING type, SHALL fail with a binder error naming the source and target types.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.ts AS DATE), CAST(n.ns AS TIMESTAMP_MS), CAST(n.d, 'TIMESTAMP_S')` is bound
- **THEN** the items are typed `DATE`, `TIMESTAMP_MS` and `TIMESTAMP_SEC`, with native's column names

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(CAST('2262-04-12' AS TIMESTAMP) AS TIMESTAMP_NS)` is bound
- **THEN** binding fails with an overflow error naming `9223372800000000 * 1000` and `INT64`

#### Scenario: Casts without a definition
- **WHEN** `CAST(n.ts AS INT64)`, `CAST(1 AS INTERVAL)`, `CAST(date('2020-01-01') AS INTERVAL)` and `CAST(interval('1 day') AS INT64)` are bound
- **THEN** each fails with a binder error naming its source and target types

#### Scenario: Cast through the session zone
- **WHEN** the zone is `Asia/Kolkata` and the `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` is cast to `TIMESTAMP`
- **THEN** the result is `2024-07-01 17:30:00`

#### Scenario: Interval string casts
- **WHEN** `CAST('1 day' AS INTERVAL)`, `CAST(interval('1 day') AS STRING)`, `CAST(n.s AS INTERVAL)` and `CAST(n.i AS STRING)` are bound
- **THEN** the first two fold to an `INTERVAL` constant and the STRING `1 day`, the others bind to run-time casts, and malformed text fails on its row with a conversion error naming the text

#### Scenario: String casts of dates and timestamps
- **WHEN** `CAST(n.str AS TIMESTAMP)`, `timestamp(n.str)`, `CAST(n.str AS DATE)` and `CAST(x AS STRING)` over a column of `DATE` and of each timestamp type are bound
- **THEN** they bind to run-time casts typed `TIMESTAMP`, `TIMESTAMP`, `DATE` and `STRING`, with native's column names

#### Scenario: Date and timestamp text in every tier
- **WHEN** `CAST(x AS STRING)` runs, in every tier with 1 and 4 workers, over the `DATE` values 2024-01-05, 0001-01-01 and the day before it, the `TIMESTAMP` values 2024-01-05 10:11:12.5 and 1969-12-31 23:59:59.5, the `TIMESTAMP_TZ` value 2024-01-05 10:11:12.5, the `TIMESTAMP_NS` value 1704449472123456789 and -1500, and the `TIMESTAMP_MS` and `TIMESTAMP_SEC` value -1
- **THEN** it returns `2024-01-05`, `0001-01-01`, `0001-12-31 (BC)`, `2024-01-05 10:11:12.5`, `1969-12-31 23:59:59.5`, `2024-01-05 10:11:12.5+00`, `2024-01-05 10:11:12.123456`, `1969-12-31 23:59:59.999999`, `1969-12-31 23:59:59.999` and `1969-12-31 23:59:59`

### Requirement: Temporal operator overloads
`+` and `-` SHALL resolve the native overloads over `DATE`, `TIMESTAMP`, `INTERVAL` and `DATE` with `INT64`; `TIMESTAMP_TZ` SHALL have its own overloads returning `TIMESTAMP_TZ`; other timestamp units and `DATE` reach the `TIMESTAMP` overloads through implicit casts. `DATE - DATE` SHALL return `INT64`, `TIMESTAMP - TIMESTAMP` `INTERVAL`, `/` accepts `(INTERVAL, INT64)` only, `*` `(INTERVAL, INT64)` and `(INT64, INTERVAL)`, registered after the native ones. Each selects its own implementation.

#### Scenario: Result types
- **WHEN** `d + i`, `i + d`, `d - i`, `t + i`, `i + t`, `t - i`, `i + i`, `i - i`, `t - t`, `d - d`, `i / 2`, `i * 2` and `2 * i` are bound
- **THEN** the results are `DATE`, `DATE`, `DATE`, `TIMESTAMP`, `TIMESTAMP`, `TIMESTAMP`, `INTERVAL`, `INTERVAL`, `INTERVAL`, `INT64`, `INTERVAL`, `INTERVAL` and `INTERVAL`

#### Scenario: Other units cast to TIMESTAMP
- **WHEN** a `TIMESTAMP_NS`, `TIMESTAMP_MS` or `TIMESTAMP_SEC` value is added to an interval or subtracted from a value of another timestamp type or from `DATE`
- **THEN** the operand is cast to `TIMESTAMP`, so `TIMESTAMP_NS` loses its sub-microsecond digits, and the result type is that of the `TIMESTAMP` overload

#### Scenario: Rejected operator forms
- **WHEN** `interval('1 day') - date('2020-01-01')`, `date('2020-01-01') + date('2020-01-01')`, `interval('1 day') / 1.5`, `interval('1 day') * 1.5`, `interval('1 day') % 2` and `-interval('1 day')` are bound
- **THEN** each fails with a binder error

#### Scenario: DATE and INT64
- **WHEN** `date('2020-01-01') + 1`, `1 + date('2020-01-01')` and `date('2020-01-01') - 1` are bound, and `p.birthday - p.birthday`
- **THEN** the first three return `DATE`, and the last resolves `(DATE, DATE) -> INT64` and is executable

#### Scenario: Null factor and instants
- **WHEN** `NULL * 2` is bound, and a `TIMESTAMP_TZ` value is added to or has subtracted an `INTERVAL`
- **THEN** the first resolves the `INT64` overload, and the result of the second is `TIMESTAMP_TZ` with no cast to `TIMESTAMP`

### Requirement: Temporal function binding
The binder SHALL resolve this capability's temporal functions with their argument and result types, reject a non-constant `date_part` unit, resolve constant units, patterns and zones once at binding, failing there on an invalid one, resolve a zone given as a STRING value per row without allocating, failing on that row with an error naming an invalid one, and fold constant arguments of zone-dependent functions in the statement's session zone. `current_date()` and `current_timestamp()` SHALL NOT fold into a cached plan and SHALL return one value per query on every row and tier, `current_date` in the session zone.

#### Scenario: Non-constant unit and invalid pattern
- **WHEN** `MATCH (n:T) RETURN date_part(n.s, n.ts)` and `MATCH (n:T) RETURN date_format(n.ts, 'w')` are bound
- **THEN** each fails at binding, before execution, with an error naming the unit or pattern problem

#### Scenario: Result types
- **WHEN** `date_part('year', d)`, `date_part('second', t)`, `current_timestamp()`, `epoch_ms(1)` and `to_date('2024-01-01')` are bound
- **THEN** the results are `INT32`, `DECIMAL(8,6)`, `TIMESTAMP_TZ`, `TIMESTAMP_TZ` and `DATE`

#### Scenario: One current time per query
- **WHEN** a query returns `current_timestamp()` over many rows and batches
- **THEN** every row holds the same value

### Requirement: Timestamp unit conversions
A conversion between timestamp units SHALL go through microseconds; a division (to milliseconds or seconds, nanoseconds to microseconds) SHALL truncate toward zero, and a conversion to `DATE` SHALL floor by day. Every unit multiplication, also scaling a parsed `TIMESTAMP_NS`, SHALL fail outside `INT64` with an overflow error naming both factors. The value text of a `TIMESTAMP_SEC` or `TIMESTAMP_MS` beyond the microsecond range SHALL be that of the wrapped microsecond value.

#### Scenario: Values before the epoch
- **WHEN** the `TIMESTAMP` value -1 is cast to `TIMESTAMP_MS` and to `DATE`, and the `TIMESTAMP_NS` value -1 to `DATE`
- **THEN** the results are 0, 1969-12-31 and 1970-01-01

#### Scenario: Overflow
- **WHEN** the `TIMESTAMP_SEC` value 10000000000000 and a stored `DATE` of 200000000 days are cast to `TIMESTAMP`
- **THEN** they fail with overflow errors naming `10000000000000 * 1000000` and `200000000 * 86400000000`

#### Scenario: Wrapped value text
- **WHEN** the value text of the `TIMESTAMP_MS` and the `TIMESTAMP_SEC` value `Long.MAX_VALUE` is produced
- **THEN** it is `1969-12-31 23:59:59.999` and `1969-12-31 23:59:59`, and nothing fails

### Requirement: Interval arithmetic
`INTERVAL ± INTERVAL` SHALL operate field by field and `INTERVAL * INT64` (either order) multiply each field, without normalization. `INTERVAL / INT64` SHALL divide each field truncating toward zero, carrying the month remainder times 30 into days and the day remainder times 86400000000 into micros, with exact intermediates, for every sign combination. A result field leaving its type's range SHALL fail with the interval overflow error, a zero divisor with the divide-by-zero runtime error.

#### Scenario: Field-wise result
- **WHEN** `interval('1 month') - interval('1 day')` is evaluated
- **THEN** the result is (1, -1, 0), printed `1 month -1 days`

#### Scenario: Field overflow
- **WHEN** `interval('2147483647 days') + interval('1 day')`, `interval('9223372036854775807 us') + interval('1 us')`, (-2^31, 0, 0) minus (1, 0, 0), a value with `months`, `days` or `micros` at its maximum times 2, and (1, 0, 2^62) times 2 are evaluated
- **THEN** each fails with the interval overflow error, even when the other fields fit

#### Scenario: Multiplication signs
- **WHEN** (1, 2, 10800000000) is multiplied by 2, by -1 and by 0, in both operand orders
- **THEN** the results are (2, 4, 21600000000), (-1, -2, -10800000000) and (0, 0, 0)

#### Scenario: Division
- **WHEN** `1 month 1 day / 2`, `5 months / 2`, (-1, 0, 0) / 3, (0, 0, -3600000000) / 2, (0, 3, 0) / -1, (1, 0, 0) / -2, (-1, 0, 0) / -2, (1, -1, 0) / 2 and (0, 200000000, 0) / 300000000 are evaluated
- **THEN** the results are `15 days 12:00:00`, `2 months 15 days`, (0, -10, 0), (0, 0, -1800000000), (0, -3, 0), (0, -15, 0), (0, 15, 0), (0, 14, 43200000000) and (0, 0, 57600000000)

#### Scenario: Division failures
- **WHEN** any interval is divided by 0, and a value with a field at its minimum is divided by -1
- **THEN** the first fails with the divide-by-zero runtime error and the second with the interval overflow error

### Requirement: Date and timestamp plus or minus an interval
`DATE ± INTERVAL` (either order for `+`) SHALL apply months first, clamping the day to the month end, then days, then the micros truncated toward zero to whole days; `DATE ± INT64` adds whole days. `TIMESTAMP ± INTERVAL` SHALL apply the date rule to the timestamp's floored day, then add the remaining signed micros to the time of day with one carry. Subtraction SHALL be the exact negation, also for a field at its minimum.

#### Scenario: Month-end clamp
- **WHEN** `date('2020-01-31') + interval('1 month')`, `interval('1 month') + date('2020-01-31')` and `date('2020-03-31') - interval('1 month')` are evaluated
- **THEN** all three are `2020-02-29`

#### Scenario: Micros truncate to days
- **WHEN** `date('2020-01-15') + interval('25 hours')` and `date('2020-01-15') - interval('25 hours')` are evaluated
- **THEN** the results are `2020-01-16` and `2020-01-14`

#### Scenario: Day arithmetic
- **WHEN** `date('2024-03-15') + 1`, `1 + date('2024-03-15')` and `date('2024-03-15') - 1` are evaluated
- **THEN** the results are `2024-03-16`, `2024-03-16` and `2024-03-14`

#### Scenario: Timestamp month, time and borrow
- **WHEN** `timestamp('2020-01-31 23:00:00') + interval('1 month 2 hours')`, `timestamp('2020-01-01 00:00:00') - interval('1 us')`, `timestamp('1969-12-31 23:59:59') + interval('2 seconds')` and `timestamp('1960-03-31 12:00:00') - interval('1 month')` are evaluated
- **THEN** the results are `2020-03-01 01:00:00`, `2019-12-31 23:59:59.999999`, `1970-01-01 00:00:01` and `1960-02-29 12:00:00`

#### Scenario: Negating a minimum field
- **WHEN** a `DATE` minus an interval whose `days` is -2^31, and a timestamp minus an interval whose `micros` is -2^63, have results inside their ranges
- **THEN** each result is exact, with no error

### Requirement: Date and timestamp differences
`DATE - DATE` SHALL return the `INT64` difference in days. `TIMESTAMP - TIMESTAMP` SHALL return an `INTERVAL` with zero months and with days and micros of one sign, computed exactly from the two `INT64` values, and SHALL never fail.

#### Scenario: Date difference
- **WHEN** `date('2020-03-01') - date('2020-01-01')` is evaluated
- **THEN** the result is the `INT64` 60

#### Scenario: Both signs
- **WHEN** `timestamp('2020-03-01 00:00:00') - timestamp('2020-01-01 12:00:00')` and its reverse are evaluated
- **THEN** the results are `59 days 12:00:00` and `-59 days -12:00:00`

#### Scenario: Extreme timestamps
- **WHEN** `Long.MAX_VALUE` minus `Long.MIN_VALUE` and its reverse are evaluated as `TIMESTAMP` values
- **THEN** the results are (0, 213503982, 28909551615) and (0, -213503982, -28909551615), with no error

### Requirement: Temporal results stay in range
A `DATE` result SHALL fail when its day count leaves the signed 32-bit range, or a month step leaves the calendar's years (a conversion error naming the date); a `TIMESTAMP` result when it leaves `INT64`. No result SHALL wrap. Interval field overflows and other `DATE`/`TIMESTAMP` range failures SHALL be overflow errors naming the operands as value text in written order, the operator and the type, built only on the failure path, ordered by expression/scalar-engine "Deferred first-error order".

#### Scenario: Month step out of range
- **WHEN** `date('294247-12-31') + interval('1 month')` is evaluated
- **THEN** it fails with a conversion error naming the date `294248-1-31`

#### Scenario: Range errors
- **WHEN** `date('2020-01-01') + interval('2147483647 days')`, `date('2024-03-15') + 3000000000` and `timestamp('294247-01-10 04:00:54.775807') + interval('1 us')` are evaluated
- **THEN** the first two fail with the `DATE` range error and the last with the `TIMESTAMP` range error

#### Scenario: Day step past the last year
- **WHEN** `date('294247-12-31') + interval('1 day')` is evaluated
- **THEN** the result is `294248-01-01`

#### Scenario: Deterministic errors
- **WHEN** `interval('2147483647 days') + interval('1 day')` fails on every tier, and a batch holds an overflow in row 3 and a zero divisor in row 5
- **THEN** each tier raises an equal overflow error naming `2147483647 days`, `+`, `1 day` and `INTERVAL`, and every tier reports the error of row 3 for the batch

### Requirement: Interval value text
`INTERVAL` text SHALL equal the native `IntervalToStringCast` text for every value the native formatter handles without undefined behavior, and SHALL be defined for `micros` of `Long.MIN_VALUE`.

#### Scenario: Native text
- **WHEN** the interval fixture values are formatted
- **THEN** each text equals the native capture

#### Scenario: Minimum micros
- **WHEN** (0, 0, -2^63) is formatted
- **THEN** the text is the exact negative duration, and no error is raised

### Requirement: Session zones and zone functions
`TIMESTAMP_TZ` SHALL be an instant, shown and extracted in the session zone; the other timestamp types are wall-clock values independent of it. A wall-clock value in a daylight-saving gap SHALL use the offset before the transition, one in an overlap the earlier offset. `current_timezone()` SHALL return the session zone; `from_utc_timestamp`, `to_utc_timestamp` and `convert_timezone([source,] target, x)` SHALL follow Spark. An invalid zone MUST fail with an error naming it.

#### Scenario: Extraction follows the zone
- **WHEN** the zone is `America/New_York` and `hour` is taken of the `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` and of the `TIMESTAMP` value `2024-07-01 12:00:00`
- **THEN** the results are 8 and 12

#### Scenario: Gap and overlap
- **WHEN** the zone is `America/New_York` and the `TIMESTAMP` values `2024-03-10 02:30:00` and `2024-11-03 01:30:00` are cast to `TIMESTAMP_TZ`
- **THEN** the instants are `2024-03-10 07:30:00Z` and `2024-11-03 05:30:00Z`

#### Scenario: Instant plus interval
- **WHEN** the zone is `America/New_York` and `TIMESTAMP_TZ` `2024-03-09 17:00:00Z` is added to one day and, separately, to 24 hours held as micros
- **THEN** the results are `2024-03-10 16:00:00Z` and `2024-03-10 17:00:00Z`

#### Scenario: Conversions
- **WHEN** at UTC `from_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Europe/Amsterdam')`, `to_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Europe/Amsterdam')` and `convert_timezone('UTC', 'Asia/Tokyo', timestamp('2024-07-01 12:00:00'))` are evaluated
- **THEN** the results are `2024-07-01 14:00:00`, `2024-07-01 10:00:00` and `2024-07-01 21:00:00`

#### Scenario: Invalid zone
- **WHEN** `from_utc_timestamp(x, 'Nope/Zone')` is evaluated
- **THEN** it fails with an error naming `Nope/Zone`

#### Scenario: Zone from a row
- **WHEN** at UTC `from_utc_timestamp(timestamp('2024-07-01 12:00:00'), z)` is evaluated over rows whose `z` holds `Asia/Tokyo`, `+05:30`, `UTC-8`, `PST`, NULL and `Nope/Zone`, in every execution tier and with one and four workers
- **THEN** the first five give `2024-07-01 21:00:00`, `2024-07-01 17:30:00`, `2024-07-01 04:00:00`, `2024-07-01 05:00:00` and NULL, and the last row fails with `Runtime exception: Invalid time zone: Nope/Zone.`

### Requirement: Date part extraction
`date_part(unit, x)`/`datepart` SHALL take a constant, case-insensitive unit over `DATE`, timestamps and `INTERVAL`, returning `INT32` (`DECIMAL(8,6)` for seconds). Over dates and timestamps the units SHALL be Spark's `YEAR`, `YEAROFWEEK`, `QUARTER`, `MONTH`, `WEEK`, `DAY`, `DOW` (Sunday 1), `DOW_ISO` (Monday 1), `DOY`, `HOUR`, `MINUTE`, `SECOND` with Spark's aliases, plus `DECADE`, `CENTURY`, `MILLENNIUM`; over intervals `YEAR` to `SECOND`, carried as in Spark. Other units MUST fail.

#### Scenario: Date and timestamp parts
- **WHEN** `date_part` is evaluated on `2024-03-17 11:22:33.456789` for `YEAR`, `QUARTER`, `WEEK`, `DOW`, `DOW_ISO`, `DOY` and `SECOND`
- **THEN** the results are 2024, 1, 11, 1, 7, 77 and 33.456789

#### Scenario: Interval parts carry
- **WHEN** `date_part` is evaluated on 26 months, 40 days and 30:06:30.5 for `YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE` and `SECOND`
- **THEN** the results are 2, 2, 41, 6, 6 and 30.5

#### Scenario: Aliases and calendar-correct century
- **WHEN** `date_part` is evaluated on `2024-03-17 11:22:33` with `YRS`, `MONS`, `HR` and `SECS`, and on `2024-03-15` with `DECADE`, `CENTURY` and `MILLENNIUM`
- **THEN** the results are 2024, 3, 11 and 33.000000, then 202, 21 and 3, and `DAYOFWEEK` and `DAYOFWEEK_ISO` equal `DOW` and `DOW_ISO`

#### Scenario: Rejected units
- **WHEN** `date_part` is bound with `nonsense`, `MILLISECOND` or `EPOCH`, or over an interval with `QUARTER`, `WEEK` or `DOW`
- **THEN** binding fails with an error naming the unit, and no internal assertion is reached

### Requirement: Temporal accessors and calendar helpers
Accessors `year`, `quarter`, `month`, `day`, `dayofmonth`, `dayofweek`, `weekday` (Monday 0), `dayofyear`, `weekofyear`, `hour`, `minute`, `second` (whole) and `century` SHALL return `INT32`, `dayname`/`monthname` Spark's 3-letter names. `last_day` SHALL return the month's last `DATE`; `make_date` fails on invalid dates or years below 1; `greatest`/`least` skip NULLs over 2+ ordered arguments; `time_bucket` uses epoch-anchored buckets, failing on a non-positive interval or out-of-range bucket.

#### Scenario: Accessors
- **WHEN** they are evaluated on `2024-03-17 11:22:33.456789`
- **THEN** `dayofweek` is 1, `weekday` is 6, `second` is 33, `century` is 21, `dayname` is `Sun` and `monthname` is `Mar`

#### Scenario: Greatest skips NULL
- **WHEN** `greatest(date('2024-01-01'), NULL, date('2025-01-01'))`, `least(NULL, 2)` and `greatest(NULL, NULL)` are evaluated
- **THEN** the results are `2025-01-01`, 2 and NULL

#### Scenario: Invalid make_date
- **WHEN** `make_date(2023, 2, 29)`, `make_date(2024, 13, 1)` or `make_date(0, 1, 1)` is evaluated
- **THEN** it fails with an error naming the invalid date

### Requirement: Timestamp truncation
`date_trunc(unit, x)` and `datetrunc` over `DATE` and each timestamp type SHALL return the input type, truncating in the session zone for `TIMESTAMP_TZ`; over `DATE` a unit finer than a day returns the date unchanged. Units SHALL be Spark's `YEAR`/`YYYY`/`YY`, `QUARTER`, `MONTH`/`MON`/`MM`, `WEEK` (Monday), `DAY`/`DD`, `HOUR`, `MINUTE`, `SECOND`, `MILLISECOND`, `MICROSECOND`, plus `DECADE`, `CENTURY`, `MILLENNIUM`. An unknown unit MUST fail; a NULL unit or value gives NULL.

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
- **THEN** it fails with an error naming the unit instead of returning NULL

### Requirement: Epoch conversions and interval constructors
`epoch_ms`, `timestamp_millis`, `timestamp_seconds`, `timestamp_micros` and `to_timestamp(DOUBLE)` SHALL return `TIMESTAMP_TZ`; `to_epoch_ms`, `unix_millis`, `unix_seconds`, `unix_micros` `INT64`, flooring; `unix_date`/`date_from_unix_date` convert `DATE` and days. `to_years` … `to_microseconds` (years, months, days, hours, minutes, seconds, milliseconds, microseconds) SHALL build an `INTERVAL` from `INT64`. Out-of-range results MUST fail with a range error, never wrap; NaN seconds give NULL.

#### Scenario: Floor before the epoch
- **WHEN** `unix_millis` and `to_epoch_ms` of `1969-12-31 23:59:59.9995` and `unix_seconds` of `1969-12-31 23:59:59.5` are evaluated
- **THEN** the results are -1, -1 and -1

#### Scenario: Overflow
- **WHEN** `epoch_ms(9223372036854775807)`, `timestamp_seconds(1e300)`, `to_years(1000000000)`, `to_days(3000000000)` or `to_hours(9223372036854775807)` is evaluated
- **THEN** it fails with a range error and does not wrap

### Requirement: Spark date functions without a native name
The binder SHALL accept Spark 4.0's `date_add`/`dateadd`, `date_sub`, `datediff`/`date_diff`, `add_months`, `months_between`, `next_day`, `trunc`, `make_timestamp`, `unix_timestamp`/`to_unix_timestamp` and `from_unixtime` with Spark's results, binding them onto this capability's operators and kernels. A STRING argument where Spark takes a date or timestamp SHALL be cast to it. `datediff` SHALL return `INT32`; `add_months` SHALL clamp to the month's last day; `months_between` SHALL return `DOUBLE`, rounded to 8 digits unless the third argument is false, and count whole months when both days are equal or both are the last of their month. `next_day` SHALL accept Spark's two-letter, three-letter and full English day names in any case, returning the first later date, and fail with `Illegal input for day of week: <name>.` otherwise. `trunc` SHALL accept the units `YEAR`/`YYYY`/`YY`, `QUARTER`, `MONTH`/`MM`/`MON` and `WEEK`, failing at binding on another constant unit. `make_timestamp(y, mo, d, h, mi, s[, zone])` SHALL return `TIMESTAMP_TZ`, read the fields in the given zone or the session zone, round the seconds to microseconds, roll 60 seconds over to the next minute, and fail with a range error on any other invalid field. `unix_timestamp` without arguments SHALL return the query's current second; over text it SHALL parse with the pattern (default `yyyy-MM-dd HH:mm:ss`), and over a wall-clock value it SHALL read it in the session zone, like `unix_seconds`. `from_unixtime(seconds[, pattern])` SHALL format in the session zone with the same default pattern. `strftime` and `strptime` SHALL stay unbound: neither Spark nor native v0.22.1 has them, and `date_format`/`to_timestamp` cover them.

#### Scenario: Spark documentation examples
- **WHEN** at UTC `datediff(date('2024-03-01'), date('2024-02-01'))`, `add_months('2016-08-31', 1)`, `months_between(timestamp('1997-02-28 10:30:00'), timestamp('1996-10-30 00:00:00'))`, `next_day(date('2015-01-14'), 'TU')`, `trunc(date('2019-08-04'), 'week')`, `make_timestamp(2014, 12, 28, 6, 30, 45.887, 'CET')`, `unix_timestamp('2016-04-08', 'yyyy-MM-dd')` and `from_unixtime(0)` are evaluated
- **THEN** the results are 29, `2016-09-30`, 3.94959677, `2015-01-20`, `2019-07-29`, `2014-12-28 05:30:45.887Z`, 1460073600 and `1970-01-01 00:00:00`

#### Scenario: Session zone
- **WHEN** the session zone is `America/New_York` and `unix_timestamp('2016-04-08', 'yyyy-MM-dd')` and `from_unixtime(0)` are evaluated
- **THEN** the results are 1460088000 and `1969-12-31 19:00:00`

#### Scenario: Invalid arguments
- **WHEN** `next_day(date('2015-01-14'), 'xx')`, `trunc(date('2019-08-04'), 'DD')` and `make_timestamp(2019, 13, 1, 10, 11, 12)` are evaluated
- **THEN** the first fails with `Illegal input for day of week: xx.`, the second at binding with `Cannot use unit DD with DATE.`, and the third with a range error naming `2019-13-1`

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
- **THEN** it fails with a parse error naming the text
