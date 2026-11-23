# Spec Delta

## MODIFIED Requirements

### Requirement: Parameter value mapping
`execute` SHALL map each parameter value by its Python type: `None` to an untyped null, `bool` to `BOOL`, `int` to `INT64`, or to `INT128` when it is outside the `INT64` range, `float` to `DOUBLE`, `decimal.Decimal` to `DECIMAL` by the Java `BigDecimal` rule, `str` to `STRING`, `datetime.date` that is not a `datetime.datetime` to `DATE`, a naive `datetime.datetime` to `TIMESTAMP`, an aware `datetime.datetime` to `TIMESTAMP_TZ` at the same instant in UTC, and `datetime.timedelta` to `INTERVAL` with zero months and its days and remaining microseconds. Other types SHALL fail with the parameter-type unsupported-feature error before anything is prepared. Keys MUST be `str`.

#### Scenario: Supported values round-trip
- **WHEN** `RETURN $b, $i, $s, $d, $n, $x` is executed with `True`, `-7`, `"Grüße"`, `date(2011, 1, 1)`, `None` and `-0.0`
- **THEN** the Arrow table has columns `$b`, `$i`, `$s`, `$d`, `$n` and `$x` holding those values as `bool`, `int64`, `large_utf8`, `date32`, a null and a `double` with the sign bit set

#### Scenario: Special floats round-trip
- **WHEN** `RETURN $a, $b` is executed with `float('nan')` and `float('inf')`
- **THEN** both columns are `double` and hold a NaN and +inf

#### Scenario: Exact numerics round-trip
- **WHEN** `RETURN $w, $d` is executed with `2**100` and `Decimal("-123.45")`
- **THEN** the columns are `decimal128(38, 0)` and `decimal128(5, 2)` and hold those exact values

#### Scenario: Timestamps round-trip
- **WHEN** `RETURN $t, $z` is executed with `datetime(1969, 12, 31, 23, 59, 59, 999999)` and `datetime(2020, 1, 1, 2, 0, tzinfo=timezone(timedelta(hours=2)))`
- **THEN** the columns are `timestamp[us]` and `timestamp[us, tz=UTC]`, holding -1 and the value of 2020-01-01 00:00:00 UTC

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
- **WHEN** a `datetime.time`, `list` or `dict` value is passed
- **THEN** `execute` raises `UnsupportedFeatureError` with the parameter-type diagnostic naming the parameter and the Python type, and nothing is prepared

#### Scenario: Non-string key
- **WHEN** a mapping with a non-`str` key is passed
- **THEN** `execute` raises `TypeError` before anything is prepared

#### Scenario: One parameter set per execute
- **WHEN** `execute` with parameters succeeds or fails at any step
- **THEN** the session holds no parameter set afterwards

#### Scenario: Timedelta round-trips
- **WHEN** `execute("RETURN $p AS p", {"p": datetime.timedelta(days=-1, microseconds=5)})` is read
- **THEN** the result is the `INTERVAL` (0, -1, 5)

## ADDED Requirements

### Requirement: Polars refuses interval results
`get_as_pl` SHALL raise `UnsupportedFeatureError` with the code `LBJ-python-polars-interval`, naming the column, when a result column holds `INTERVAL` at any depth, because polars cannot import Arrow `month_day_nano`. The result SHALL stay unread.

#### Scenario: Interval column read through polars
- **WHEN** `get_as_pl` is called on a result with a top-level `INTERVAL` column or one nested in a list, struct or map
- **THEN** it raises that error without a polars panic, and `get_as_arrow` on the same result still returns its rows

### Requirement: Interval result values
`get_as_arrow` SHALL return an `INTERVAL` column as `month_day_nano_interval`. Python value accessors SHALL return each `INTERVAL`, also inside lists, structs, maps, unions, nodes, relationships and paths, as native `v0.22.1` value text.

#### Scenario: Arrow type
- **WHEN** `RETURN interval('1 month 1 day') AS i` is read with `get_as_arrow`
- **THEN** the column type is `month_day_nano_interval`, and the value has 1 month, 1 day and 0 nanoseconds

#### Scenario: Native text in Python values
- **WHEN** a query returning an `INTERVAL`, a list and a struct of intervals, and a null is read through the value accessors
- **THEN** the values are the native texts, such as `1 month 1 day`, with the null as `None`

#### Scenario: Export range error in Python
- **WHEN** a value beyond the export range is read
- **THEN** Python raises the error with the code `LBJ-main-arrow-export-interval-range`, and the live-export count returns to its baseline

### Requirement: Interval bridge stress
The bridge stress suite SHALL cover results with top-level and nested `INTERVAL` columns: random release order, release from foreign threads, GC-driven release, exit with live arrays, and cancellation. Each SHALL end with the live-export count at its baseline, except the exit case, which checks the child's exit.

#### Scenario: Interval stress runs
- **WHEN** the stress tests run with fixed seeds and bounded timeouts over a multi-batch interval result
- **THEN** no array is released twice or read after release, and the live-export count returns to baseline
