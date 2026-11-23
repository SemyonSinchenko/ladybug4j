# Native DATE and timestamp facts at v0.22.1

Read at tag `v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/`
checkout. Paths are relative to `ladybug/`; line numbers are at `v0.22.1`. The captures were made
on 2026-11-11 with the released `liblbug-linux-x86_64.tar.gz` (SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`, reporting `0.22.1`) through
its C API, so the query text reaches `Connection::prepare` unchanged.

The binder captures are the `temporal-*` entries of `fixtures/native-v49/binder/corpus.yaml`,
over the `temporal-types` schema (`tools/lbug_oracle.py` `TEMPORAL_TYPES_SCHEMA`), plus 8
entries re-intended to `bound` by change 124 (their notes say so). They are regenerated with
`python3 tools/generate-binder-fixtures.py`. The catalog fixture
`fixtures/native-v49/catalog/temporal-types-schema-only-db` is built from the same DDL with
`python3 tools/generate-catalog-fixtures.py --temporal-types-only`.

The value captures are the `temporal-*` records of
`fixtures/native-v49/expression/expression-cases.tsv`, regenerated with
`python3 tools/generate-expression-fixtures.py`. Values are written through the typed C API
parameter binds (`lbug_prepared_statement_bind_date`, `_bind_timestamp[_sec|_ms|_ns|_tz]`) and
read back raw through `lbug_value_get_date` and `lbug_value_get_timestamp*`, next to native's
`lbug_value_to_string` text. The generator checks every value, cast and text against reference
rules of the semantics below, cites the native lines in its `nativeFacts`, and records each
result that native wraps as `beyond-native`, with the message Ladybug4j fails with instead
(change 124 design I2, I3 and I4).

## 1. Types and storage

- Codes: DATE 34, TIMESTAMP 35, TIMESTAMP_SEC 36, TIMESTAMP_MS 37, TIMESTAMP_NS 38,
  TIMESTAMP_TZ 39 (`src/include/common/types/types.h:212-217`). DATE is physical `INT32` days;
  the five timestamp types are physical `INT64` counts since 1970-01-01 00:00:00 UTC in µs
  (TIMESTAMP, TIMESTAMP_TZ), s, ms or ns (`src/common/types/types.cpp:824-835`). Every `int64`
  is a valid value; there are no infinities.
- `TIMESTAMP_S` is an alias of `TIMESTAMP_SEC` (`src/common/types/types.cpp:967`), which always
  prints as `TIMESTAMP_SEC` (`:1028-1029`; binder entry `temporal-type-name-alias`, catalog
  fixture column `s`). `TIMESTAMPTZ` is not a type name (catalog error).

## 2. Unit conversions

- A cast between units goes through µs (`src/include/function/cast/functions/cast_functions.h`:
  `CastDateToTimestamp` `:51`, `CastToDate` `:77`, `CastBetweenTimestamp` `:327`).
  TIMESTAMP_TZ converts exactly like TIMESTAMP (same bits; `src/function/vector_cast_functions.cpp:811-813`).
- Divisions truncate toward zero: µs → ms and s (`src/common/types/timestamp_t.cpp:405-411`), ns
  → µs (`:348-350`). µs → DATE floors by day (`:305-308`). So ns -1 → DATE is 1970-01-01, µs -1
  → DATE is 1969-12-31, and µs -1 → ms is 0.
- Multiplications wrap silently. `fromEpochMilliSeconds`, `fromEpochSeconds` and
  `getEpochNanoSeconds` (`src/common/types/timestamp_t.cpp:333-345, 399-403`) call
  `function::Multiply::operation` with a `constexpr` operand, which deduces the generic
  `result = left * right` (`src/include/function/arithmetic/multiply.h:8-13`), never the checked
  `int64_t&` specialization and its message `Value {} * {} is not within INT64 range.`
  (`src/function/arithmetic/multiply.cpp:213-219`). DATE → µs is `date.days *
  Interval::MICROS_PER_DAY + time.micros` (`src/common/types/timestamp_t.cpp:320`), and DATE →
  ns multiplies that by 1000 (`cast_functions.h:59-62`). Captured: TIMESTAMP_SEC 10000000000000
  → TIMESTAMP is `265698-05-04 (BC) 09:44:50.448384`; DATE 200000000 → TIMESTAMP wraps; the
  `temporal-cast-beyond-native` records hold every wrapped pair.

## 3. String parsing

- `TIMESTAMP` casts and `timestamp(<string>)` use `Timestamp::fromCStringLocal`
  (`src/include/function/cast/functions/cast_from_string_functions.h:123-126`;
  `src/common/types/timestamp_t.cpp:172-207`), which ignores the UTC offset. TIMESTAMP_SEC,
  TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ use `Timestamp::tryConvertTimestamp`
  (`src/function/cast_string_non_nested_functions.cpp:65-93`; `timestamp_t.cpp:117-159`), which
  subtracts it, then divide (ms, s) or multiply (ns) the µs value.
- Grammar, both parsers: a date by `Date::tryConvertDate` with trailing text allowed
  (`src/common/types/date_t.cpp:267`): years 0 to 294247, one- or two-digit month and day,
  separator `-`, `/`, `\` or space, surrounding spaces. Then an optional single `T` or space,
  and `H:MM:SS[.f*]` by `Time::tryConvertTime` (`src/common/types/dtime_t.cpp:156`): one or two
  hour digits, more spaces before the time allowed, seconds required, digits after the sixth
  fraction digit dropped, a bare trailing `.` accepted. Then an optional `Z`, an optional offset
  by `tryParseUTCOffset` (`timestamp_t.cpp:209-254`: `+HH`, `+HHMM` or `+HH:MM`, minutes taking
  the hour's sign; a `:` or digit that does not complete it is left unparsed), and trailing
  spaces. Anything left fails.
- The parsers differ in one case: `fromCStringLocal` accepts a date followed by a lone `T` or
  space at the end (`'2020-01-02T'` is midnight), `tryConvertTimestamp` rejects `'2020-01-02T'`.
- Error: `Conversion exception: Error occurred during parsing {TYPE}. Given: "{s}". Expected
  format: (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])`
  (`src/include/common/types/timestamp_t.h:119-126`), where `{TYPE}` is `TIMESTAMP` for both the
  call and the cast.
- Parsing wraps too: `'294247-01-10 04:00:54.775808'` and `'294247-12-31'` give negative µs
  values, `'294247-01-10 04:00:54.775807-01'` wraps only where the offset applies, and the ns
  scaling wraps for dates outside 1677-09-21 to 2262-04-11.
- Explicit `TIMESTAMP(<string>)` and `CAST(<string> AS T)` fold at binding; a STRING constant
  compared with a timestamp stays a runtime cast named `CAST(<text>, <type>)` (binder entries
  `temporal-common-string-folded`, `temporal-common-string`).

Ladybug4j diverges here (change 135.17, D14, `beyond-native`): it applies the UTC offset for
every timestamp type, `TIMESTAMP` included, so `timestamp('1970-01-01 00:00:00-10')` is
36000000000 where native gives 0. The other difference between the two native parsers stays:
only `TIMESTAMP` accepts a date followed by a lone `T` or space. An offset that moves a
`TIMESTAMP` value out of the `INT64` range fails with the parse message, as for the other types
(`'294247-01-10 04:00:54.775807-01'`). The captures stay native evidence: the expression fixture
records a `TIMESTAMP` constant whose offset changes its value as
`temporal-parse-offset-beyond-native` (native's value next to Ladybug4j's, the `TIMESTAMP_TZ`
value of the same text) and the overflowing one as `temporal-parse-beyond-native`, and the
binder entries `temporal-literal-offsets` and `temporal-literal-offset-forms` are
`beyond-native` with `native-failure: defect`.

## 4. Common types and comparisons

- Implicit casts: DATE and SEC/MS/NS/TZ → TIMESTAMP at cost 120; no implicit cast out of
  TIMESTAMP. Common types: TIMESTAMP with any other temporal type; otherwise the higher of DATE <
  SEC < MS < TIMESTAMP < TZ < NS. Captured (`temporal-common-columns`): `n.ns = n.ts` is
  `EQUALS(CAST(n.ns, TIMESTAMP),n.ts)`, `n.ns > n.ms` casts the ms side to TIMESTAMP_NS, DATE
  against TIMESTAMP_TZ or TIMESTAMP_SEC casts the date.
- Comparisons are same-type overloads over the raw `int64`. NS 1500 equals TIMESTAMP 1 after
  truncation (`temporal-common-truncation`, `temporal-mixed`).
- A temporal type against a number: `Binder exception: Type Mismatch: Cannot compare types
  TIMESTAMP and INT64`. Casts to or from a number: `Conversion exception: Unsupported casting
  function from TIMESTAMP to INT64.`

## 5. Aggregates and parameters

- `MIN`/`MAX` return the input type, `COUNT` returns INT64, with and without `DISTINCT`; `SUM`
  and `AVG` fail with the argument-mismatch message (`temporal-aggregate-*`).
- Each timestamp type is a distinct parameter type (`temporal-param-typed`); a TIMESTAMP_TZ
  parameter compared with a TIMESTAMP column binds over `CAST($t, TIMESTAMP)`.

## 6. Value text

- `TypeUtils::toString` (`src/common/type_utils.cpp:139-162`): ns converts to µs by truncation,
  ms and s by the wrapping multiplication; TIMESTAMP_TZ appends `+00`. `Timestamp::toString`
  (`timestamp_t.cpp:257-261`) is `Date::toString` of the floored day
  (`src/common/types/date_t.cpp:355`), a space, and `Time::toString`
  (`src/common/types/dtime_t.cpp:174`): `HH:MM:SS`, then `.` and the µs digits with trailing
  zeros removed when non-zero. The year has at least 4 digits; a year ≤ 0 prints as `1 - year`
  followed by ` (BC)`, so `0000-01-01` prints `0001-01-01 (BC) 00:00:00`.
- Extreme values print wrapped text and never fail: TIMESTAMP_MS `Long.MAX_VALUE` prints
  `1969-12-31 23:59:59.999` (`temporal-value` records).

## 7. Hashes

- A timestamp key hashes as `murmurhash64` of its stored `int64`, like INT64 (`temporal-hash`
  records, derived from the cited hash formula).
