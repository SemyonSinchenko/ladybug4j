# Spec Delta

## MODIFIED Requirements

### Requirement: Parameter sets
A session SHALL create parameter sets as handles validated like result handles. Typed setters SHALL store a value under a non-empty name: untyped null, `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `INT128` as its two 64-bit words, `DECIMAL(p, s)` as the two words of its scaled integer with its precision and scale, `DOUBLE`, `FLOAT`, `DATE` as days since the epoch, each timestamp type as its type name and its count since the epoch in the type's unit, `INTERVAL` as its months, days and microseconds, or `STRING`. A narrow or unsigned setter SHALL reject a value outside its type's range with the invalid-argument client error; the `UINT64` setter SHALL take the value's 64 bits. The decimal setter SHALL reject an invalid precision or scale, or a scaled integer whose magnitude reaches `10^p`. The timestamp setter SHALL reject a name that is not a timestamp type. The `DOUBLE` and `FLOAT` setters SHALL take a Java `double` and `float` and keep every value, NaN and infinities included, bit for bit. Setting a name again replaces its value. Prepare SHALL take a parameter set handle, or zero for none, and SHALL consume a non-zero set whether preparation succeeds or fails.

#### Scenario: Prepare with a parameter set
- **WHEN** a set holds `id` as an `INT64`, and `MATCH (p:Person) WHERE p.ID = $id RETURN p.ID` is prepared with it and run
- **THEN** the result holds the rows for the supplied value, and the set handle is stale afterwards

#### Scenario: Integer-width setters
- **WHEN** a set holds `a` as `INT8` -5, `b` as `UINT16` 65535 and `c` as `UINT64` with all bits set, and `RETURN $a, $b, $c` is prepared with it and run
- **THEN** the columns are typed `INT8`, `UINT16` and `UINT64` and hold -5, 65535 and 18446744073709551615

#### Scenario: Floating setters
- **WHEN** a set holds `d` as `DOUBLE` -0.0, `n` as `DOUBLE` NaN and `f` as `FLOAT` 0.1, and `RETURN $d, $n, $f` is prepared with it and run
- **THEN** the columns are typed `DOUBLE`, `DOUBLE` and `FLOAT` and hold those exact bit patterns

#### Scenario: Exact numeric setters
- **WHEN** a set holds `b` as `INT128` `-2^127` and `d` as `DECIMAL(5, 2)` -123.45, and `RETURN $b, $d` is prepared with it and run
- **THEN** the columns are typed `INT128` and `DECIMAL(5, 2)` and hold those exact values

#### Scenario: Timestamp setters
- **WHEN** a set holds `t` as `TIMESTAMP` -1, `n` as `TIMESTAMP_NS` `Long.MAX_VALUE` and `z` as `TIMESTAMP_TZ` 0, and `RETURN $t, $n, $z` is prepared with it and run
- **THEN** the columns are typed `TIMESTAMP`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` and hold those exact values

#### Scenario: Failed prepare consumes the set
- **WHEN** a query with a syntax error is prepared with a parameter set
- **THEN** preparation fails with the native parser error, no result handle is created, and the set handle is stale

#### Scenario: Zero means no parameters
- **WHEN** a query without parameters is prepared with zero
- **THEN** preparation succeeds as before, and a query with a parameter fails with the missing-parameter binder error

#### Scenario: Invalid setter arguments
- **WHEN** a setter is called with an empty or null name, a string value that is not valid UTF-16, a narrow or unsigned value outside its type's range, a decimal with precision 39, scale above its precision, or scaled integer 10^5 at precision 5, or a timestamp whose type name is `DATE` or `TIMESTAMPTZ`
- **THEN** the call fails with the invalid-argument client error and the set is unchanged

#### Scenario: Wrong handle kind
- **WHEN** a result handle is passed where a parameter set is expected, or a parameter set where a result handle is expected
- **THEN** the call fails with the invalid-handle client error and neither handle changes

#### Scenario: Interval setter
- **WHEN** an interval parameter (1, -2, 3) is set, including values with each field at an extreme, and a statement returning it is prepared
- **THEN** the result holds exactly those fields

### Requirement: Java connection parameters
`Connection` SHALL prepare, execute and query with an immutable typed parameter-value object that maps names to untyped null, `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `INT128` from a `BigInteger`, `DECIMAL` from a `BigDecimal`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS` and `TIMESTAMP_NS` from a `LocalDateTime`, `TIMESTAMP_TZ` from an `Instant`, `INTERVAL` from its months, days and microseconds, or `STRING` values. A `BigDecimal` SHALL take scale `max(scale, 0)` and precision `max(digits, scale, 1)`, where `digits` counts the digits of its scaled integer at that scale, and SHALL be rejected above precision 38; a `BigInteger` outside the `INT128` range SHALL be rejected. A timestamp value SHALL be rejected when it has non-zero digits below its type's unit or its count since the epoch leaves the `INT64` range. Values given at prepare SHALL bind the statement and be its defaults. Values given at execute SHALL override the defaults for that execution only.

#### Scenario: One statement, many values
- **WHEN** `MATCH (p:Person) WHERE p.ID = $id RETURN p.ID` is prepared with `id` = 1 and executed with `id` = 1, 2 and 3
- **THEN** each execution returns the row for its own value, and all executions use the plan built at prepare

#### Scenario: Prepare-time values are defaults
- **WHEN** a statement prepared with `id` = 1 is executed without values after an execution with `id` = 2
- **THEN** it returns the row for `id` = 1

#### Scenario: Prepare without values
- **WHEN** a statement with a parameter is prepared without a value for it and executed with one
- **THEN** preparation succeeds without a plan, the execution binds and plans for the supplied value, and explaining the statement before then fails with the missing-parameter binder error

#### Scenario: Width change plans again
- **WHEN** a statement is executed with `id` as an `INT64` and then as an `INT8`
- **THEN** the second execution plans again, because the parameter signature differs, and both return native's rows

#### Scenario: Floating type change plans again
- **WHEN** `MATCH (a:Person) WHERE a.ID = $x RETURN a.ID` is executed with `x` as an `INT64` and then as a `DOUBLE`
- **THEN** the second execution plans again over the `DOUBLE` comparison, and both return native's rows

#### Scenario: Decimal parameter types
- **WHEN** `RETURN $d` is executed with `d` as `new BigDecimal("12.340")`, `new BigDecimal("1E+3")` and `new BigDecimal("0.05")`
- **THEN** the column types are `DECIMAL(5, 3)`, `DECIMAL(4, 0)` and `DECIMAL(2, 2)`, each holding the exact value, and a change of precision or scale plans again

#### Scenario: Timestamp parameter types
- **WHEN** `RETURN $t` is executed with `t` as a `TIMESTAMP` `LocalDateTime` of 1969-12-31T23:59:59.999999, as a `TIMESTAMP_MS` `LocalDateTime` of 2020-01-01T00:00:00.123, and as an `Instant` of 1970-01-01T00:00:00Z
- **THEN** the column types are `TIMESTAMP`, `TIMESTAMP_MS` and `TIMESTAMP_TZ`, holding -1, 1577836800123 and 0, and each change of type plans again

#### Scenario: Timestamp precision is not rounded
- **WHEN** a `TIMESTAMP` value with 1 nanosecond, or a `TIMESTAMP_SEC` value with 1 millisecond, is given
- **THEN** it is rejected with the invalid-parameter error naming the parameter, before anything is prepared

#### Scenario: Interval parameter type
- **WHEN** a statement prepared with an `INTERVAL` value is executed with another `INTERVAL` value
- **THEN** the second execution uses the new value, with no change of the bound type
