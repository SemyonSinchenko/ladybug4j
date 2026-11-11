# Spec Delta

## MODIFIED Requirements

### Requirement: Parameter value mapping
`execute` SHALL map each parameter value by its Python type: `None` to an untyped null, `bool` to `BOOL`, `int` to `INT64`, or to `INT128` when it is outside the `INT64` range, `float` to `DOUBLE`, `decimal.Decimal` to `DECIMAL` by the Java `BigDecimal` rule, `str` to `STRING`, and `datetime.date` that is not a `datetime.datetime` to `DATE`. Other types SHALL fail with the parameter-type unsupported-feature error before anything is prepared. Keys MUST be `str`.

#### Scenario: Supported values round-trip
- **WHEN** `RETURN $b, $i, $s, $d, $n, $x` is executed with `True`, `-7`, `"Grüße"`, `date(2011, 1, 1)`, `None` and `-0.0`
- **THEN** the Arrow table has columns `$b`, `$i`, `$s`, `$d`, `$n` and `$x` holding those values as `bool`, `int64`, `large_utf8`, `date32`, a null and a `double` with the sign bit set

#### Scenario: Special floats round-trip
- **WHEN** `RETURN $a, $b` is executed with `float('nan')` and `float('inf')`
- **THEN** both columns are `double` and hold a NaN and +inf

#### Scenario: Exact numerics round-trip
- **WHEN** `RETURN $w, $d` is executed with `2**100` and `Decimal("-123.45")`
- **THEN** the columns are `decimal128(38, 0)` and `decimal128(5, 2)` and hold those exact values

#### Scenario: Boolean is not an integer
- **WHEN** `True` is passed where an `INT64` comparison is needed
- **THEN** it is sent as `BOOL`, and binding fails with native's message for that comparison

#### Scenario: Integer out of range
- **WHEN** an `int` outside the `INT128` range is passed
- **THEN** `execute` raises a query error naming the parameter before anything is prepared

#### Scenario: Decimal out of range
- **WHEN** `Decimal("NaN")`, `Decimal("Infinity")` or a `Decimal` with 39 significant digits is passed
- **THEN** `execute` raises a query error naming the parameter before anything is prepared

#### Scenario: Unsupported value type
- **WHEN** a `datetime.datetime`, `list` or `dict` value is passed
- **THEN** `execute` raises `UnsupportedFeatureError` with the parameter-type diagnostic naming the parameter and the Python type, and nothing is prepared

#### Scenario: Non-string key
- **WHEN** a mapping with a non-`str` key is passed
- **THEN** `execute` raises `TypeError` before anything is prepared

#### Scenario: One parameter set per execute
- **WHEN** `execute` with parameters succeeds or fails at any step
- **THEN** the session holds no parameter set afterwards
