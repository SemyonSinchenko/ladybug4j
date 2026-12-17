# Native INT128, UINT128 and DECIMAL facts at v0.22.1

Read at tag `v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/`
checkout. Paths are relative to `ladybug/`; line numbers are at `v0.22.1`. The captures were made
on 2026-11-11 with the released `liblbug-linux-x86_64.tar.gz` (SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`, reporting `0.22.1`) through
its C API, so the query text reaches `Connection::prepare` unchanged.

The binder captures are the `exact-*` entries of `fixtures/native-v49/binder/corpus.yaml`, over
the `exact-types` schema (`tools/lbug_oracle.py` `EXACT_TYPES_SCHEMA`) unless an entry names no
schema, plus 21 entries re-intended to `bound` by change 123 (their notes say so). They are
regenerated with `python3 tools/generate-binder-fixtures.py` and recorded in `expected.json`. A
decimal column's precision and scale come from the result's Arrow schema (`d:p,s`), because its
LogicalTypeID carries neither; native cannot build an Arrow schema with a `UINT128` column, so no
entry returns `DECIMAL` and `UINT128` columns together. The catalog fixture
`fixtures/native-v49/catalog/exact-types-schema-only-db` is built from the same DDL with
`python3 tools/generate-catalog-fixtures.py --exact-types-only`.

The value captures are the `exact-*` records of
`fixtures/native-v49/expression/expression-cases.tsv` and the manifest's `arrowDecimalExport`,
regenerated with `python3 tools/generate-expression-fixtures.py`. 128-bit values are recorded as
integer text, decimals as native's decimal text, floating values as raw IEEE bits. The generator
checks every result against reference rules of native's semantics, cites the native lines below
in its `nativeFacts`, and records each native result that differs as `beyond-native`, with the
result Ladybug4j returns instead (design P5). Both generators' `--check` modes verify the
committed files, and the expression generator's `--check` reruns the oracle.

## 1. Types, names and literals

- A decimal's physical type follows its precision: ≤ 4 `INT16`, ≤ 9 `INT32`, ≤ 18 `INT64`, ≤ 38
  `INT128` (`src/common/types/types.cpp:865-881`).
- `DECIMAL(p, s)` and `NUMERIC(p, s)` name the same type; bare `DECIMAL` and `NUMERIC` are
  `DECIMAL(18, 3)` (`exact-type-name-parameterized`). Errors, all binder exceptions
  (`exact-type-name-*`):
  - precision 0 or above 38: `Precision of DECIMAL/NUMERIC must be a positive integer no greater
    than 38`;
  - scale above precision: `Scale of DECIMAL/NUMERIC must be a nonnegative integer no greater than
    the precision`;
  - one parameter: `Only found 1 parameter for NUMERIC/DECIMAL type, expected 2`.
- Integer literals are `INT64`, then `INT128`, then `UINT128` (`exact-literal-uint128`). A
  literal above `2^128 − 1`, and one below `-2^127`, fail with `Conversion exception: Cast
  failed. Could not convert "<text>" to UINT128.` (`exact-literal-beyond-uint128`,
  `exact-literal-below-int128`).
- Value text: 128-bit values are plain integers. A decimal is its scaled integer with a point
  inserted `s` digits from the end (`DecimalType::insertDecimalPoint`, `types.cpp:60-79`):
  scale 0 gives the integer, and leading zeros are padded, so `0.05`, `-0.005` and
  `-1.0000000000000000000000000000000000000` (`exact-fold-decimal-text`).

## 2. Implicit casts and common types

| Operands (entry) | Bound expression |
|---|---|
| `DECIMAL(10, 2)`, `DECIMAL(12, 4)` (`exact-common-decimal-compare`) | `EQUALS(CAST(n.a, DECIMAL(12, 4)),n.c)` |
| `DECIMAL(10, 2)`, `INT32` | `EQUALS(CAST(n.a, DECIMAL(12, 2)),CAST(n.i32, DECIMAL(12, 2)))` |
| `DECIMAL(18, 3)`, `INT64` literal | `EQUALS(CAST(n.d, DECIMAL(22, 3)),CAST(1, DECIMAL(22, 3)))` |
| `DECIMAL(38, 20)`, `INT64` (`exact-common-double`) | `EQUALS(CAST(n.g, DOUBLE),CAST(n.i64, DOUBLE))` |
| `DECIMAL(18, 2)`, `DOUBLE` | `EQUALS(CAST(n.s2, DOUBLE),n.dbl)` |
| `DECIMAL(18, 2)`, `INT128` | `EQUALS(CAST(n.s2, DOUBLE),CAST(n.h, DOUBLE))` |
| `INT64`, `INT128` (`exact-common-128`) | `EQUALS(CAST(n.i64, INT128),n.h)` |
| `INT128`, `UINT128` | `EQUALS(CAST(n.h, DOUBLE),CAST(n.u, DOUBLE))` |
| `UINT128`, `INT64` literal | `EQUALS(CAST(n.u, DOUBLE),CAST(1, DOUBLE))` |
| `UINT128`, `UINT64` (`exact-common-uint128-uint64`) | `Type Mismatch: Cannot compare types UINT128 and UINT64` |
| list of `DECIMAL(18, 3)` and `DECIMAL(4, 1)` (`exact-common-list`) | `LIST_CREATION(n.d,CAST(n.d4, DECIMAL(18, 3)))` |

Ladybug4j diverges for comparisons (change 135.17, D5, `beyond-native`): where both operands are
exact (an integer of any width, `SERIAL`, `INT128`, `UINT128` or a decimal) and the common type
above is `DOUBLE`, the comparison is exact. A narrower integer operand is cast to `INT128` and a
decimal of precision at most 18 to `DECIMAL(38, s)`, and the comparison compares the signs, then
the magnitudes with the operand of the smaller scale multiplied by `10^(scale difference)` (a
product reaching `2^128` exceeds the other operand). The bound expressions, and so the column
names, are those exact forms: `EQUALS(n.g,CAST(n.i64, INT128))`, `EQUALS(CAST(n.s2, DECIMAL(38,
2)),n.h)`, `EQUALS(n.h,n.u)` and `EQUALS(n.u,CAST(1, INT128))`; the corpus entries
`exact-common-double`, `exact-common-128` and `exact-literal-uint128-compare` are `beyond-native`
with native's captures. `UINT128` with an unsigned integer stays native's binder error, and
arithmetic common types are unchanged.

## 3. Arithmetic binding

- Result types are `resultingParams` (`src/function/vector_arithmetic_functions.cpp:507-607`).
  `+` and `-` take precision `min(38, max(s1, s2) + max(p1 − s1, p2 − s2) + 1)`, then the scale
  adjustment at `:511` sets the scale to `precision − max(p1 − s1, p2 − s2)`. Below precision 38
  the scale is therefore `max(s1, s2) + 1` and the integer digits do not grow:
  `DECIMAL(4, 2) + DECIMAL(4, 2)` is `DECIMAL(5, 3)`, and `99.99 + 0.01` overflows.
- `+`, `-` and `%` cast both operands to the result type. `*` keeps the operand types and gives
  `DECIMAL(p1 + p2 + 1, s1 + s2)`, or fails at binding with `Overflow exception: Resulting
  precision of decimal multiplication greater than 38`. A non-decimal operand takes the other
  operand's decimal type, including `INT128` (`exact-arith-decimal-integer`:
  `+(CAST(n.d, DECIMAL(19, 4)),CAST(n.h, DECIMAL(19, 4)))`). `/` binds the `DOUBLE` overload.

Ladybug4j diverges (change 135.17, D13, decided by the maintainer on 2026-11-20, `beyond-native`):
- `+` and `-` give `DECIMAL(min(cap, i + s + 1), min(that, s))` with `i = max(p1 − s1, p2 − s2)`
  and `s = max(s1, s2)`: the added digit is an integer digit, and native's scale adjustment is
  dropped. `cap` is 18 when both operands have precision at most 18, so the result stays
  `INT64`-backed and overflow at the cap is the checked addition or subtraction error; otherwise
  it is 38. `DECIMAL(2, 1) + DECIMAL(2, 1)` is `DECIMAL(3, 1)` (9.5 + 0.5 = 10.0),
  `DECIMAL(18, 4) + DECIMAL(18, 4)` is `DECIMAL(18, 4)` (native `DECIMAL(19, 5)`, `INT128`-backed),
  `DECIMAL(20, 2) + DECIMAL(20, 2)` is `DECIMAL(21, 2)`.
- An integer column or expression operand is `DECIMAL(d, 0)` with `d` native's
  `NumericLimits::maxNumDigits` for its type
  (`src/include/function/cast/functions/numeric_limits.h:56-93`: 3, 5, 10, 19 for `INT8`, `INT16`,
  `INT32`, `INT64` and `SERIAL`; 3, 5, 10, 20 for the unsigned widths), and 38 for `INT128` and
  `UINT128` (39 digits, above the precision limit; values beyond 38 digits fail the cast). An
  integer constant (a literal or a folded constant; a parameter is typed by its type) takes the
  digit count of its value, at least 1, so `n.dec + 1` stays as narrow as the decimal:
  `DECIMAL(10, 2) + 1` is `DECIMAL(11, 2)`, `INT64`-backed. The operand is cast to the result type
  for `+`, `-` and `%`, and to `DECIMAL(d, 0)` for `*`: `CAST(1.5 AS DECIMAL(4, 2)) * 100` is 150.00
  as `DECIMAL(8, 2)`, which native fails (100 does not fit `DECIMAL(4, 2)`). `%` keeps native's
  result type.
- A product with an integer operand whose `p1 + p2 + 1` exceeds 38 is capped at precision 38 with
  scale `s1 + s2` when native binds it (twice the decimal's precision plus one at most 38), and a
  product reaching `10^38` fails at run time with native's `Decimal Multiplication Result is out of
  range` (the `DECIMAL_MULTIPLY_CAPPED` kernels): `DECIMAL(4, 1) * INT128` is `DECIMAL(38, 1)`
  where native binds `DECIMAL(9, 2)`. Where native fails to bind, Ladybug4j fails with native's
  message. Reasons: constants keep the `INT64` speed, and Ladybug4j never fails at binding where
  native binds.
- Ladybug4j's bindings of the table below: `+(CAST(n.a, DECIMAL(13, 4)),CAST(n.b, DECIMAL(13,
  4)))` and `-(CAST(n.a, DECIMAL(11, 2)),CAST(1, DECIMAL(11, 2)))`; the others are unchanged. The
  corpus entries `exact-arith-decimal-result-types`, `exact-arith-decimal-integer`,
  `exact-arith-fold-decimal`, `exact-param-typed` and `exact-arith-fold-decimal-add-overflow`
  are `beyond-native` with native's captures; `exact-arith-fold-decimal-add-overflow-cap`
  overflows in both. The expression fixture's decimal records keep native's result types, which
  the kernel tests pass explicitly.

| Expression, `a` `DECIMAL(10, 2)`, `b` `DECIMAL(6, 4)` (`exact-arith-decimal-result-types`) | Type |
|---|---|
| `+(CAST(n.a, DECIMAL(13, 5)),CAST(n.b, DECIMAL(13, 5)))` | `DECIMAL(13, 5)` |
| `-(CAST(n.a, DECIMAL(11, 3)),CAST(1, DECIMAL(11, 3)))` | `DECIMAL(11, 3)` |
| `*(n.a,n.b)` | `DECIMAL(17, 6)` |
| `%(CAST(n.a, DECIMAL(6, 4)),n.b)` | `DECIMAL(6, 4)` |
| `NEGATE(n.a)` | `DECIMAL(10, 2)` |
| `/(CAST(n.a, DOUBLE),CAST(n.b, DOUBLE))` | `DOUBLE` |

- `UINT128` arithmetic binds only with `UINT128` operands. `UINT128 + INT64` and `INT128 +
  UINT128` fail with `Cannot match a built-in function for given function +(...)`
  (`exact-arith-uint128-int64`, `exact-arith-int128-uint128`). `^` over a 128-bit or decimal
  operand casts to `DOUBLE`.

## 4. 128-bit arithmetic evaluation

- `INT128` `+` fails only on true overflow: `INT128 is out of range: cannot add.`
  (`int128_t.cpp:201`).
- `INT128` `-` fails on true overflow and also whenever the exact result is `INT128_MIN`
  (`int128_t.cpp:193`): `INT128_MIN - 0` and `-1 - INT128_MAX` fail with `INT128 is out of
  range: cannot subtract.`
- `INT128` `*`, `/` and `%` negate negative operands first (`int128_t.cpp:214`, `:318`), so any of
  them with an `INT128_MIN` operand fails with `INT128 is out of range: cannot negate INT128_MIN`
  (`int128_t.h:117`), even `INT128_MIN * 1`, `* 0`, `/ 1`, `/ -1` and `% 3`
  (`exact-arith-fold-divide-min`, `exact-arith-fold-modulo-min`). Negating `INT128_MIN` fails the
  same way.
- **Beyond native (change 135.17, D11):** Ladybug4j returns every exact `INT128` result that is
  representable: `INT128_MIN - 0`, `-1 - INT128_MAX`, `INT128_MIN * 1`, `* 0`, `/ 1`, `% 3` and
  `% -1` (0) are answers; `INT128_MIN * -1`, `/ -1` and `- 1` still fail with native's message for
  the operation (`cannot negate INT128_MIN` for `*` and `/` with an `INT128_MIN` operand). The
  expression fixture records these as `exact-arith-error-beyond-native` with native's message and
  Ladybug4j's value; the binder corpus entries `exact-arith-fold-modulo-min`,
  `exact-arith-fold-minimum-product` and `exact-arith-fold-minimum-difference` are
  `beyond-native` with `native-failure: overflow-error`.
- Division and modulo truncate toward zero: `-7 / 2` is -3 and `-7 % 2` is -1. A zero divisor
  fails with `Runtime exception: Divide by zero.` or `Modulo by zero.`.
- `UINT128` `+`, `-` and `*` fail with `UINT128 is out of range: cannot add.`, `subtract.` and
  `multiply.`. `UINT128` negation wraps: `-(1)` is `2^128 − 1`. Ladybug4j fails it for every
  non-zero value with `UINT128 is out of range: cannot subtract.`, the message of `0 - x` (change
  135.17, D10; `exact-negate-beyond-native` records).
- `UINT128` `+` misses one overflow (`uint128_t.cpp:76-81`): when both high words are
  `UINT64_MAX` and the low words carry, the sum wraps, so `(2^128 − 1) + (2^128 − 1)` returns
  `2^128 − 2`. The fixture records it as `exact-arith-beyond-native`; Ladybug4j fails with the
  add message.

## 5. Decimal arithmetic evaluation

- `+` and `-` fail with `Decimal Addition result is out of range` or `Decimal Subtraction result
  is out of range` when the result's magnitude reaches `10^p`. `*` cannot overflow its result
  type. `%` is the truncating remainder; a zero divisor fails with `Modulo by zero.`. Negation
  cannot fail.
- Captured values: over `DECIMAL(4, 2)`, `-1.10 + 2.25` is `1.150`, `-1.10 * 2.25` is `-2.4750`,
  and `-1.10 % 2.25` is `-1.10`; over `DECIMAL(4, 1)`, `99.9 + 0.1` is `100.00`.

## 6. Casts

Messages (`src/include/function/cast/functions/cast_decimal.h`, all overflow exceptions):
- to a decimal: `To Decimal Cast Failed: <value> is not in DECIMAL(p, s) range` (`:63`);
- between decimals: `Decimal Cast Failed: input <decimal text> is not in range of DECIMAL(p, s)`;
- from a decimal to an integer: `Cast Failed: <decimal text> is not in <type> range`;
- 128-bit narrowing: `Value <value> is not within <type> range`, with a final period for
  `INT128` (`uint128_t.cpp:661`); negative to `UINT128`: `Cannot cast negative INT128 value <value>
  to UINT128` (`int128_t.cpp:828`) or, from narrower integers, `Cannot cast negative value to
  UINT128.` (`uint128_t.cpp:373`).

Rounding: decimal → integer and decimal → decimal with a smaller scale round half away from zero
(`exact-fold-decimal-rounding`: -3.25 → -3, 2.5 → 3, -2.5 → -3, 1.25 → 1.3, -1.25 → -1.3).
Floating → 128-bit rounds half to even (`exact-fold-128`: 1.5 → 2, -2.5 → -2, 2.5 → 2). Decimal
→ floating divides in the target type.

Native results that differ from these rules, recorded as `exact-cast-beyond-native`:
- Integer → decimal multiplies in the target's physical type before the range check
  (`cast_decimal.h:60`), so a narrow target wraps: `CAST(65541 AS DECIMAL(4, 0))` is 5.
  Decimal → decimal narrows the same way.
- Floating → decimal converts `10^s · v ± 0.5` to the physical type (`cast_decimal.h:58`). For an
  `INT128` target the conversion rounds to nearest even instead of truncating, so `1.0` → 2 and
  `0.1` → 1 under `DECIMAL(38, 0)`; for a narrow target, NaN, infinities and out-of-range values
  give unspecified values.
- Decimal → unsigned integer computes in the unsigned type when it is as wide as the decimal's
  physical type (`cast_decimal.h:31`), so a negative decimal wraps: `DECIMAL(9, 3)` `-0.001` →
  `UINT64` is 18446744073709551.
- Floating → `INT128`/`UINT128` ignores `tryCastTo`'s result (`cast_functions.h:144`, `:151`): NaN,
  infinities and out-of-range values give 0 or another unspecified value. Ladybug4j rounds half to
  even first and fails when the rounded value is outside the range (change 135.17, D11), so
  `-0.4` → `UINT128` is 0.

Native failures that the rules reproduce:
- Any decimal with precision above 18 cast to `UINT128` fails with `Value
  340282366920938463463374607431768211455 is not within INT128 range.`, whatever its value.
  **Beyond native (change 135.17, D11):** Ladybug4j casts a non-negative one, rounding half away
  from zero as the other decimal → integer casts do (every such value fits, since `|v| < 10^38`);
  the fixture records them as `exact-cast-error-beyond-native`.
- A negative decimal cast to `UINT128` fails with `Cannot cast negative value to UINT128.`, even
  when it would round to 0.

## 7. Functions, aggregates and parameters

- `TO_INT128` and `TO_UINT128` exist; `TO_DECIMAL` does not (`Catalog exception: function
  TO_DECIMAL does not exist.`). `TO_*` over a decimal binds through `DOUBLE`:
  `TO_INT64(CAST(n.d, DOUBLE))` (`exact-cast-to-functions-over-decimal`). `UINT128` casts
  explicitly to every integer, floating and decimal type.
- `SUM` over signed integers and `INT128` is `INT128`; over unsigned integers and `UINT128`,
  `UINT128`; `AVG` is `DOUBLE`; `MIN`/`MAX` keep the type (`exact-aggregate-128`,
  `exact-aggregate-unsigned-sum`). `SUM`, `AVG`, `MIN`, `MAX` and `COUNT` over a decimal fail with
  `Function <name> did not receive correct arguments` (`exact-aggregate-decimal-*`); Ladybug4j
  binds `COUNT` over a decimal on purpose (change 123, I3). `COUNT` over 128-bit values binds.
- The C API binds `INT128` through `lbug_value_create_int128` and decimals through
  `lbug_value_create_decimal(text, precision, scale)`; there is no `UINT128` bind. Parameters are
  not folded: an overflow over a parameter fails at execution (`exact-param-overflow`).

## 8. Hashes and Arrow export

- A 128-bit key hashes as `murmurhash64(low) ^ murmurhash64(high)`
  (`src/include/function/hash/hash_functions.h:112`, `:117`); a decimal hashes as its physical
  integer type. The `exact-hash` records are derived from this formula, not captured.
- Arrow: `DECIMAL(p, s)` exports as `d:p,s` in 16-byte slots. A narrow decimal is copied without
  sign extension (`arrowDecimalExport`): `-1.5` as `DECIMAL(4, 1)` exports the bytes
  `f1ff0000000000000000000000000000`, which Arrow reads as 6552.1, and likewise for
  `DECIMAL(9, 1)` and `DECIMAL(18, 1)`. `DECIMAL(38, 1)` exports
  `f0ffffffffffffffffffffffffffffff`, which is -1.6, because the floating → `INT128` conversion of
  section 6 turns `-15.5` into -16. Ladybug4j exports the correct value (design P4).

## 9. Storage

The storage captures are `fixtures/native-v49/node-scan/exact-db`, built with the released
`lbug_cli` (`CALL threads=1`, serial `COPY`) by
`python3 tools/generate-node-scan-fixtures.py --database exact-db`. Its manifest entry records
every segment's codec, width, sign flag and offset, its reference decoder reproduces every
recipe value, and `api-captures.json` holds native's value text and `ORDER BY` results read
through `liblbug`.

- `INT128`, and a decimal through its physical type, use integer bit-packing
  (`src/storage/table/column_chunk_metadata.cpp:150-162`). `getPackingInfo<int128_t>`
  (`src/storage/compression/compression.cpp:600-655`) returns a full-width layout when the
  minimum is `INT128_MIN` or the width reaches 128, and the metadata layer then stores the
  segment `UNCOMPRESSED`.
- The frame of reference is used only over positive values, with the minimum as offset. The
  all-negative branch is unreachable, because `(U)(min − max)` is never small when
  `min < max`, so all-negative values pack like mixed signs: width `bitWidth(max |v|) + 1`, a
  sign flag and no offset.
- The 128-bit packer (`src/storage/compression/bitpacking_int128.cpp`) writes each page's
  values in 32-value chunks of `4·w` bytes. Value `i` of a chunk occupies bits `[i·w, (i+1)·w)`
  of the chunk's little-endian bit stream; widths 32, 64, 96 and 128 use the same layout. A page
  holds `floor(32768 / w)` values, so its last chunk may be partial. Decoding sign-extends from
  `w` when the sign flag is set, then adds the offset modulo 2^128 (`compression.cpp:881-906`).
- A constant segment takes its value from all 16 bytes of the segment minimum
  (`compression.cpp:530-551`).
- `UINT128` segments are always `UNCOMPRESSED`, even for a repeated value.
- An `INT128` primary key filter returns the row (`key-filter-K`).

- **Statistics.** Each `INT128` segment's statistics hold the real minimum and maximum of its
  non-null values in all 16 bytes, for every codec; a segment of only nulls stores zeros
  (`StorageValue`, `src/include/storage/compression/compression.h:31-36`; `getMetadataToFlush`,
  `src/storage/table/column_chunk_data.cpp:357-372`). `UINT128` statistics are placeholders
  (minimum 0, maximum `UINT64_MAX`, `compression.cpp:1274-1284`). Verified on `exact-db` tables
  `N` and `X` by `ExactScanFixtureTest.everyInt128SegmentsStatisticsAreItsBounds`.
