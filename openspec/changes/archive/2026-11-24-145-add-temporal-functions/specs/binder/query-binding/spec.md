## ADDED Requirements

### Requirement: Temporal function binding
The binder SHALL resolve the temporal functions of expression/scalar-engine with the argument and result types stated there. It SHALL reject a non-constant `date_part` unit, resolve constant units, patterns and zones once at binding, and fail there on an invalid constant one. Constant arguments of zone-dependent functions SHALL fold with the statement's session zone. `current_date()` and `current_timestamp()` SHALL not fold into a cached plan.

#### Scenario: Non-constant unit
- **WHEN** `MATCH (n:T) RETURN date_part(n.s, n.ts)` is bound
- **THEN** binding fails with a clear error

#### Scenario: Invalid constant pattern
- **WHEN** `MATCH (n:T) RETURN date_format(n.ts, 'w')` is bound
- **THEN** binding fails before execution

#### Scenario: Result types
- **WHEN** `date_part('year', d)`, `date_part('second', t)`, `current_timestamp()`, `epoch_ms(1)` and `to_date('2024-01-01')` are bound
- **THEN** the results are `INT32`, `DECIMAL(8,6)`, `TIMESTAMP_TZ`, `TIMESTAMP_TZ` and `DATE`

### Requirement: Temporal operator overloads
`+` and `-` SHALL resolve native's overloads over `DATE`, `TIMESTAMP` and `INTERVAL`, `TIMESTAMP_TZ` SHALL have its own overloads returning `TIMESTAMP_TZ`, and the other timestamp units and `DATE` SHALL reach them through native's implicit casts. `DATE - DATE` SHALL return `INT64`, `TIMESTAMP - TIMESTAMP` SHALL return `INTERVAL`, and `/` SHALL accept `(INTERVAL, INT64)` only. Each SHALL select its own implementation, never integer subtraction.

#### Scenario: Result types
- **WHEN** `d + i`, `i + d`, `d - i`, `t + i`, `i + t`, `t - i`, `i + i`, `i - i`, `t - t`, `d - d` and `i / 2` are bound
- **THEN** the results are `DATE`, `DATE`, `DATE`, `TIMESTAMP`, `TIMESTAMP`, `TIMESTAMP`, `INTERVAL`, `INTERVAL`, `INTERVAL`, `INT64` and `INTERVAL`

#### Scenario: Other units cast to TIMESTAMP
- **WHEN** a `TIMESTAMP_NS`, `TIMESTAMP_MS` or `TIMESTAMP_SEC` value is added to an interval or subtracted from a value of another timestamp type or from `DATE`
- **THEN** the operand is cast to `TIMESTAMP` as native does, so `TIMESTAMP_NS` loses its sub-microsecond digits, and the result type is that of the `TIMESTAMP` overload

#### Scenario: Native rejections stay
- **WHEN** `interval('1 day') - date('2020-01-01')`, `date('2020-01-01') + date('2020-01-01')`, `interval('1 day') / 1.5`, `interval('1 day') % 2`, `-interval('1 day')` are bound
- **THEN** each fails with native's binder message

#### Scenario: DATE and INT64
- **WHEN** `date('2020-01-01') + 1`, `1 + date('2020-01-01')` and `date('2020-01-01') - 1` are bound
- **THEN** each resolves native's overload and returns `DATE`

#### Scenario: Instants keep their type
- **WHEN** a `TIMESTAMP_TZ` value is added to or has subtracted an `INTERVAL`
- **THEN** the result is `TIMESTAMP_TZ`, with no cast to `TIMESTAMP`

### Requirement: INTERVAL casts at bind and run time
`CAST(<string constant> AS INTERVAL)` and `CAST(<constant interval> AS STRING)` SHALL fold at bind time with native's parser and formatter. A cast between `INTERVAL` and any type other than STRING SHALL fail with native's `Unsupported casting function` message. A non-constant cast between STRING and `INTERVAL` SHALL evaluate at run time with the same parser and formatter.

#### Scenario: Constant casts fold
- **WHEN** `CAST('1 day' AS INTERVAL)` and `CAST(interval('1 day') AS STRING)` are bound
- **THEN** they fold to an `INTERVAL` constant and to the STRING constant `1 day`

#### Scenario: Casts native does not define
- **WHEN** `CAST(1 AS INTERVAL)`, `CAST(date('2020-01-01') AS INTERVAL)` and `CAST(interval('1 day') AS INT64)` are bound
- **THEN** each fails with `Conversion exception: Unsupported casting function from <source> to <target>.`

#### Scenario: Run-time string casts
- **WHEN** `CAST(n.s AS INTERVAL)` and `CAST(n.i AS STRING)` are bound over non-constant values
- **THEN** they bind to run-time casts, and malformed text fails on its row with native's message

## MODIFIED Requirements

### Requirement: Explicit timestamp casts
`CAST(x AS T)` and `CAST(x, 'T')` SHALL bind between any two of `DATE` and the five timestamp types, with native's result types and names. The type names `TIMESTAMP_S` and `TIMESTAMP_SEC` SHALL denote the same type. A cast between a temporal type and a numeric type SHALL fail with native's `Unsupported casting function from <a> to <b>.` message. A cast between `TIMESTAMP_TZ` and `DATE` or a wall-clock timestamp type SHALL convert through the session zone, and a constant argument of such a cast SHALL fold with the statement's zone. A constant argument SHALL fold at binding, and an overflow SHALL fail with native's message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.ts AS DATE), CAST(n.ns AS TIMESTAMP_MS), CAST(n.d, 'TIMESTAMP_S')` is bound
- **THEN** the items are typed `DATE`, `TIMESTAMP_MS` and `TIMESTAMP_SEC`, with native's column names

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(CAST('2262-04-12' AS TIMESTAMP) AS TIMESTAMP_NS)` is bound
- **THEN** binding fails with the overflow message `Value 9223372800000000 * 1000 is not within INT64 range.` and the overflow exception prefix, beyond native, which binds the wrapped value `1677-09-21 00:25:26.290449`; a binder unit test pins the failure, and the expression fixture records native's wrapped value with the `beyond-native` intent

#### Scenario: No numeric cast
- **WHEN** `MATCH (n:T) RETURN CAST(n.ts AS INT64)` is bound
- **THEN** binding fails with `Unsupported casting function from TIMESTAMP to INT64.`

#### Scenario: Cast through the session zone
- **WHEN** the zone is `Asia/Kolkata` and the `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` is cast to `TIMESTAMP`
- **THEN** the result is `2024-07-01 17:30:00`

## REMOVED Requirements

### Requirement: Interval operator overloads
**Reason**: Its scenario "DATE and INT64 stay unimplemented" no longer holds, because this change implements those overloads.
**Migration**: Replaced by the added requirement "Temporal operator overloads".

### Requirement: Explicit INTERVAL casts
**Reason**: Its scenario "Run-time string casts stay unsupported" no longer holds, because this change implements those casts.
**Migration**: Replaced by the added requirement "INTERVAL casts at bind and run time".
