# Native INTERVAL facts at v0.22.1

Read at tag `v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/`
checkout. Paths are relative to `ladybug/`; line numbers are at `v0.22.1`. Behavior was probed on
2026-11-23 with the released `lbug_cli-linux-x86_64.tar.gz` (SHA-256
`554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`) and
`liblbug-linux-x86_64.tar.gz` (SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`), both reporting `0.22.1`.

The value captures are the `interval-*` records of
`fixtures/native-v49/expression/expression-cases.tsv`, regenerated with
`python3 tools/generate-expression-fixtures.py`. Operands are bound through
`lbug_prepared_statement_bind_interval` and read through `lbug_value_get_interval`. The stored
values are in `fixtures/native-v49/node-scan/interval-db`, regenerated with
`python3 tools/generate-node-scan-fixtures.py --database interval-db`.

Inputs on which native crashes never reach the in-process oracle: a zero divisor, `micros`
overflow in `+` or `-`, and the text of a value whose `micros` is `INT64_MIN`.

## 1. Type and storage

- Codes: logical `INTERVAL = 40` (`src/include/common/types/types.h:218`), physical
  `INTERVAL = 13` (`:254`). A value is `int32 months`, `int32 days`, `int64 micros`, 16 bytes.
- The compression dispatch has no INTERVAL arm, so its default stores it uncompressed
  (`src/storage/table/column_chunk_metadata.cpp:60`, `:92`). `interval-db` records every
  value-bearing segment as `UNCOMPRESSED` with width 16.
- Column statistics are not computed for `interval_t`
  (`src/storage/compression/compression.cpp:1323`): a stored minimum and maximum are the
  placeholders 0 and `UINT64_MAX` (`:1331-1332`).
- A primary key cannot be INTERVAL: `Invalid primary key column type INTERVAL`
  (`src/common/exception/message.cpp:19`).
- Native's Arrow format is `tDu` (`src/common/arrow/arrow_converter.cpp:212`), which cannot hold
  months and days.

## 2. Equality and order

- `=` compares the three fields (`src/common/types/interval_t.cpp:23-24`), so `1 month = 30 days`
  is false.
- `>` normalizes through `Interval::greaterThan` (`:32`, `:355`), and `<` is `!(a >= b)` where
  `>=` is `a > b || a == b` (`:40`, `:44`). For `1 month` and `30 days`, `>` is false both ways
  and `=` is false, so `<` is true in both directions.
- `normalizeIntervalEntries` carries days and micros into months, and micros into days, but never
  days into months after that carry (`:340-342`), so `29 days 24 hours < 1 month`.
- DISTINCT and GROUP BY are field-wise: `1 month`, `30 days` and `720 hours` are 3 groups.

## 3. Arithmetic

- `+` and `-` work field by field and wrap (`src/common/types/interval_t.cpp:49`, `:67`).
  `2147483647 days + 1 day` prints `-2147483648 days`. `micros` overflow crashes the process
  (rc 139) when the result is formatted, because the formatter negates `INT64_MIN`
  (`src/include/common/types/cast_helpers.h:264`).
- `/` takes an unsigned divisor (`src/common/types/interval_t.cpp:71`), so a negative divisor or
  dividend gives a wrong result (`3 days / -1` prints `00:00:00`). Its day and micros intermediates
  wrap (`:77`). Division by zero crashes the process (SIGFPE, rc 136).
- `*` has no INTERVAL overload; `SUM`, `AVG` and unary negation are binder errors.
- `+` and `-` overloads are registered at `src/function/vector_arithmetic_functions.cpp:118`, `:181`.

## 4. DATE and TIMESTAMP

- `DATE + INTERVAL` applies months with a month-end clamp, then days, then micros truncated to
  whole days (`src/common/types/date_t.cpp:42-72`, clamp `:60`, micros `:69`). Subtraction negates
  the interval (`:74`), which wraps on a field minimum.
- The month step rejects years outside -290307..294247 with `Date out of range`
  (`src/common/types/date_t.cpp:235`, `:375`; `src/include/common/types/date_t.h:68-69`). The day
  step has no such check: `date('294247-12-31') + interval('1 day')` is `294248-01-01`, and a day
  count beyond `INT32` wraps to a BC date.
- `DATE - DATE` subtracts two `int32` values in `int32` (`src/common/types/date_t.cpp:82-83`), so
  it wraps for day counts more than `INT32_MAX` apart.
- `TIMESTAMP + INTERVAL` applies the date rule to the floored day, then adds the signed sub-day
  remainder with one carry (`src/common/types/timestamp_t.cpp:74-91`, remainder `:82`).
  The result is not range-checked (`:320`). Subtraction negates the interval (`:94`).
- `TIMESTAMP - TIMESTAMP` takes the absolute `int64` difference (`:102-104`), which wraps when the
  operands are more than `INT64_MAX` apart.

## 5. Text

- The parser is `Interval::fromCString` (`src/common/types/interval_t.cpp:156`), with its unit
  names in `tryGetDatePartSpecifier` (`:373`). It rejects negative text.
- The formatter is `IntervalToStringCast` (`src/include/common/types/cast_helpers.h:199`). It
  negates `micros` (`:264`) and so has no defined result for `INT64_MIN`.
