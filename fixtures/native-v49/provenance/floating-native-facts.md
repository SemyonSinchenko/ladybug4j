# Native FLOAT and DOUBLE facts at v0.22.1

Read at tag `v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/`
checkout. Paths are relative to `ladybug/`; line numbers are at `v0.22.1`. The captures were made
on 2026-11-10 with the released `liblbug-linux-x86_64.tar.gz` (SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`, reporting `0.22.1`) through
its C API, so the query text reaches `Connection::prepare` unchanged.

The binder captures are the `float-*` entries of `fixtures/native-v49/binder/corpus.yaml`, over
the `float-types` schema (`tools/lbug_oracle.py` `FLOAT_TYPES_SCHEMA`), plus the re-intended
entries `unsupported-double-literal` and `int-width-cast-int64-to-double`. They are regenerated
with `python3 tools/generate-binder-fixtures.py` and recorded in `expected.json`. The catalog
fixture `fixtures/native-v49/catalog/float-types-schema-only-db` is built from the same DDL with
`python3 tools/generate-catalog-fixtures.py --float-types-only`.

The value captures are the `float-*` and `int-to-float-cast` records of
`fixtures/native-v49/expression/expression-cases.tsv`, regenerated with
`python3 tools/generate-expression-fixtures.py`. Floating values are recorded as raw IEEE bits,
read with `lbug_value_get_float`/`lbug_value_get_double`; the value text (`%f`) loses
precision and is never used for them. Both generators' `--check` modes verify the committed
files, and the expression generator's `--check` reruns the oracle.

## 1. Literals and names

- Every decimal or exponent literal is `DOUBLE` (`Transformer::transformDoubleLiteral`,
  `src/parser/transform/transform_expression.cpp:690`). There is no `FLOAT` literal.
- A literal's name and value text are `std::to_string` (`%f`,
  `src/include/common/type_utils.h:57`): `1.5` → `1.500000`, `1e3` → `1000.000000`, `1e400`
  → `inf`, `-0.0` → `-0.000000` (`float-double-literals`, `float-literal-specials`).
- A constant cast folds, and an integer literal cast to a floating type keeps the integer's
  text in the name: `2 ^ 3` is named `^(CAST(2, DOUBLE),CAST(3, DOUBLE))` and evaluates to
  `8.000000` (`float-power-constants`).
- Type names: `REAL` and `FLOAT4` resolve to `FLOAT`, `float8` to `DOUBLE`
  (`float-cast-type-names`).

## 2. Implicit casts and common types

`getTargetTypeCost` (`src/function/built_in_function_utils.cpp:179-207`) gives `DOUBLE` cost
105 and `FLOAT` cost 110. Every integer type casts to both; `FLOAT` casts to `DOUBLE`; no
implicit cast leaves `DOUBLE` or goes from a floating type to an integer type.

| Operands (entry) | Bound expression |
|---|---|
| `INT64` column, `DOUBLE` literal (`float-implicit-cast-names`) | `GREATER_THAN(CAST(n.i64, DOUBLE),1.500000)` |
| `FLOAT`, `INT64` literal (`float-implicit-cast-names`) | `EQUALS(n.f,CAST(1, FLOAT))` |
| `INT64`, `FLOAT` (`float-integer-meets-float`) | `+(CAST(n.i64, FLOAT),n.f)`, typed `FLOAT` |
| `UINT64`, `FLOAT` (`float-integer-meets-float`) | `EQUALS(CAST(n.u64, FLOAT),n.f)` |
| `FLOAT`, `DOUBLE` (`float-float-meets-double`) | `*(CAST(n.f, DOUBLE),n.d)`, typed `DOUBLE` |
| `UINT64`, `DOUBLE` (`float-implicit-cast-names`) | `+(CAST(n.u64, DOUBLE),n.d)` |
| `DOUBLE` passed to `RANGE` (`float-no-implicit-narrowing`) | binder error, no overload |

A `DOUBLE` parameter compared with an `INT64` property binds the `DOUBLE` overload
(`float-param-integer-context`); a `FLOAT` parameter added to a `DOUBLE` one is cast:
`+($x,CAST($y, DOUBLE))` (`float-param-typed`).

## 3. Arithmetic and power

- Each floating type has same-typed `+ - * / %` and `NEGATE` overloads (`float-arith-same-type`).
  None checks anything: division by zero gives IEEE ±inf or NaN.
- `%` is C `fmod` (`src/include/function/arithmetic/modulo.h:14`).
- `^` exists only over `DOUBLE` and is C `pow` (`src/include/function/arithmetic/arithmetic_functions.h:18`).
  `FLOAT` and integer operands are cast to `DOUBLE` (`float-power`, `float-power-mixed`).
- On x86-64 a NaN produced by arithmetic (`0.0 / 0.0`) is the default NaN with the sign bit set:
  DOUBLE bits `fff8000000000000`, FLOAT bits `ffc00000`, text `-nan`. Its negation is the
  positive quiet NaN `7ff8000000000000` (`nan`).
- glibc `pow` propagates a NaN operand's bits except where C defines the result:
  `pow(NaN, ±0)` is 1 (`float-power` records).

## 4. Comparisons

`LessThan` is `!(left >= right)` and `LessThanEquals` is `!(left > right)`
(`src/include/function/comparison/comparison_functions.h:88`, `:106`). So a NaN operand makes
`<`, `<=` and `<>` true and `=`, `>`, `>=` false. -0.0 equals 0.0. The `float-compare` records
pin every operator over every pair of the operand tables.

Ladybug4j diverges here (change 135.17, D1, `beyond-native`): its comparisons are IEEE, so a NaN
operand makes `<` and `<=` false as well. The generator renders each native capture where
native's result differs from IEEE as a `float-compare-beyond-native` record carrying native's
result and the IEEE result Ladybug4j returns, and checks that every such difference is `<` or
`<=` with a NaN operand. Nested `LIST`/`STRUCT` comparisons keep native's composition from
`GreaterThan` and `Equals`, under which a NaN leaf orders before every value.

## 5. Casts

- Floating → integer (`tryCastWithOverflowCheckFloat`,
  `src/include/function/cast/functions/numeric_cast.h:56-63`): fails unless `min <= v < max`
  (checked in the source type, with `min`/`max` the target's bounds as powers of two), then
  rounds with `std::nearbyint` (half to even). So `-0.4` → `UINT8` fails, and `-128.5` →
  `INT8` fails.
- The failure message is `Value <%f> is not within <T> range` with the `Overflow exception: `
  prefix (`src/include/function/cast/functions/cast_functions.h:205` and its siblings); NaN
  renders `nan`/`-nan`, infinity `inf`/`-inf`. A `SERIAL` target uses the `INT64` message.
- **Beyond native (design P3).** A value just below `max` passes the check but rounds to `max`,
  which the C++ conversion turns into an undefined result. On x86-64 the captures show a wrap:
  `127.6` and `127.5` → `INT8` give `-128`, `255.5` → `UINT8` gives `0`, and likewise for
  the other widths where the source type can hold such a value (the twelve
  `float-cast-beyond-native` records: `INT8`, `UINT8`, `INT16`, `UINT16` from both types, and
  `INT32`, `UINT32` from `DOUBLE`). Ladybug4j fails these
  with native's overflow message for the value and target instead. The binder corpus has no
  entry for them, because native binds them.
- **Beyond native (change 135.17, D11).** Ladybug4j rounds first and checks the rounded value
  (`min <= rounded < max`, NaN failing), so a value rounding up to the lower bound is an answer:
  `CAST(-128.4 AS INT8)` and `CAST(-128.5 AS INT8)` are -128, `CAST(-0.4 AS UINT8)` and
  `CAST(-0.5 AS UINT32)` are 0, and `CAST(-128.6 AS INT8)` still fails. The same rule holds for
  every integer width and for `UINT128`. The expression fixture records these inputs as
  `float-cast-error-beyond-native` with native's message and Ladybug4j's value, and the binder
  corpus entry `float-cast-fold-overflow-uint32` is `beyond-native` with `native-failure:
  overflow-error` (its companion `float-cast-fold-overflow-uint32-rounded`, `-0.6`, still fails
  in both).
- `FLOAT` → `DOUBLE` and `DOUBLE` → `FLOAT` are unchecked (`numeric_cast.h:153`, `:159`), so
  `CAST(1e300 AS FLOAT)` is `inf` (`float-cast-fold-narrow-to-inf`).
- Integer → floating rounds to nearest even, unsigned values included:
  `UINT64` 18446744073709551615 → `5f800000` (FLOAT) and `43f0000000000000` (DOUBLE)
  (`int-to-float-cast` records).
- An `INT128` constant folds to `DOUBLE`:
  `CAST(170141183460469231731687303715884105727 AS DOUBLE)` →
  `170141183460469231731687303715884105728.000000` (`float-cast-fold-int128-to-double`).
- Casts between floating types and `STRING`, `DECIMAL` or `INT128` bind natively; Ladybug4j
  rejects them as unsupported casts (`float-cast-string-*`, `float-to-double-string`,
  `float-cast-int128-target`).

## 6. Hashing

`Hash::operation(const double&)` and `(const float&)`
(`src/include/function/hash/hash_functions.h:121-139`): a key equal to 0 (either sign) hashes
as `murmurhash64(0)`; any other key, NaN included, as `murmurhash64` of its raw bits
zero-extended to 64 bits. The `float-hash` records are derived from this formula.

`Equals` on floating keys is IEEE `==` (section 4), so native's `GROUP BY`, `DISTINCT` and
`COUNT(DISTINCT)` make one group or value per NaN row. Ladybug4j diverges here (change 135.17,
D2, `beyond-native`): grouping equality makes every NaN equal, a NaN key hashes as the canonical
NaN (`7fc00000`, `7ff8000000000000`) and is emitted as it; hash-join equality stays IEEE. The
generator renders the derived hash of each non-canonical NaN as a `float-hash-beyond-native`
record carrying native's raw-bits hash and the canonical NaN's hash Ladybug4j computes.

## 7. Aggregates and parameters

- `SUM` and `AVG` over `FLOAT` and `DOUBLE` return `DOUBLE`; `MIN` and `MAX` return the
  argument type (`float-aggregates`, `float-aggregates-distinct`).
- `lbug_prepared_statement_bind_double`/`_float` (`src/c_api/prepared_statement.cpp:247`,
  `:264`) bind exact `DOUBLE` and `FLOAT` parameters; a parameter keeps its type and its column
  is named `$<name>` (`float-param-typed`).

## 8. Storage

Verified by the node-scan fixture `floats-db`
(`python3 tools/generate-node-scan-fixtures.py --database floats-db`). Its manifest entry records
every floating segment's codec and ALP parameters read from the native metadata, and the
generator's ALP reference decoder (`decode_floating_segment`) reproduces every value bit for bit.

- **Codec choice** (`GetFloatCompressionMetadata`, `src/storage/table/column_chunk_metadata.cpp:246-283`):
  `CONSTANT` when min = max and the buffer is bitwise constant (so `0.0` with `-0.0`, column
  `d_zero`, is ALP); `UNCOMPRESSED` for an empty chunk, when sampling picks ALP_RD, or when
  `exceptionCount * 4 >= numValues` (columns `d_unc`, `f_unc`); otherwise `ALP`.
- **Constant.** The statistic minimum is stored as a `double`; a `FLOAT` column narrows it
  (`f_const`: minimum `1.25` as a double, value bits `3fa00000`).
- **ALP metadata.** `exp u8, fac u8, exceptionCount u32, exceptionCapacity u32`, then one child:
  `CONSTANT` when the encoded min equals the encoded max (`d_zero`, `d_constchild`), otherwise
  `INTEGER_BITPACKING` over `INT32` (`FLOAT`) or `INT64` (`DOUBLE`)
  (`src/storage/compression/compression.cpp:130-215`). The capacity is
  `bit_ceil(exceptionCount * valueSize) / valueSize`.
- **Pages.** Data pages come first; the last `ceil(capacity / floor(4096 / record))` pages of the
  segment hold exception records (`InMemoryExceptionChunk::getExceptionPageCursor`,
  `src/storage/table/in_memory_exception_chunk.cpp:175-190`). A record is the value then a
  `u32` position: 8 bytes for `FLOAT` (512 per page), 12 for `DOUBLE` (341 per page), never
  straddling a page. Records are sorted by position. An exception slot in the data pages holds
  encoded 0. A constant child still occupies one data page.
- **Decode** (`AlpDecode<T>::decode_value`, `third_party/alp/include/alp/decode.hpp:104-115`):
  `product = (int64)((uint64)encoded * (uint64)FACT_ARR[fac])`, then
  `value = product * FRAC_ARR<T>[exp]` in `T` arithmetic (an `int64` → `T` conversion, then one
  multiplication). The tables are in `third_party/alp/include/alp/constants.hpp`.
- **Statistics.** Float zone-map min/max skip NaN (`src/storage/compression/compression.cpp:33-63`).
  Every segment, `UNCOMPRESSED`, `CONSTANT` or `ALP`, stores the real minimum and maximum of its
  non-null, non-NaN values as doubles (a `FLOAT` bound widened) in the low eight bytes, the upper
  eight zero; a segment of only NaN stores a NaN; one of only nulls stores zeros
  (`GetFloatCompressionMetadata`, `src/storage/table/column_chunk_metadata.cpp:241-274`). Verified
  on every `F` and `S` column by `FloatsScanFixtureTest.everyFloatingSegmentsStatisticsAreItsNonNaNBounds`.
- **ORDER BY** (`src/processor/operator/order_by/order_by_key_encoder.cpp:355-424`): the key is
  the big-endian bits, all inverted when `value < 0`, else with the top bit flipped. So -0.0
  sorts first, a NaN with the sign bit clear sorts after +inf, and a NaN with the sign bit set
  (not `< 0`) sorts among the negative values: the `DOUBLE` capture `order-by-S-d` is -0.0,
  -inf, -max, -1.5, -nan, -subnormal, 0.0, subnormal, 1.5, max, +inf, nan, null. Nulls sort
  last ascending and first descending. The generator checks the liblbug captures
  `order-by-S-*` against this model. Ladybug4j diverges here (change 135.17, D3,
  `beyond-native`): its key is the total order of `Double.compare`/`Float.compare` (every NaN
  canonical, then all bits inverted when the sign bit is set), so -0.0 sorts after every
  negative value and before 0.0, and every NaN after +inf, tied. The captures stay native
  evidence; Ladybug4j's tests compute their expectation from the total order.
- **Relationship properties.** CSR property columns use the same codecs; `floats-db`'s `R`
  stores its `DOUBLE` and `FLOAT` properties as ALP with exceptions in both directions.
- **Build.** `COPY` places its 2,048-row batches in a nondeterministic order unless the session
  runs on one thread, even with `parallel=false`; `floats-db` is built with `CALL threads=1`.

## 9. Commands and captured output

```
python3 tools/generate-catalog-fixtures.py --float-types-only
python3 tools/generate-node-scan-fixtures.py --database floats-db
python3 tools/generate-binder-fixtures.py
python3 tools/generate-expression-fixtures.py
python3 tools/generate-expression-fixtures.py --check
```

Excerpt of the binder captures (`expected.json`):

```
RETURN 1.5, .5, 1e3, -2.5E-3, 1e400
  columns 1.500000 0.500000 1000.000000 -0.002500 inf (DOUBLE)
RETURN CAST(300.5 AS INT8)
  Overflow exception: Value 300.500000 is not within INT8 range
RETURN CAST(-0.5 AS UINT32)
  Overflow exception: Value -0.500000 is not within UINT32 range
RETURN CAST(9223372036854775807.0 AS INT64)
  Overflow exception: Value 9223372036854775808.000000 is not within INT64 range
```

Excerpt of the value captures (`expression-cases.tsv`):

```
float-cast-beyond-native  DOUBLE  INT8   405fe66666666666  -128
float-cast-error          DOUBLE  INT8   fff8000000000000  Overflow exception: Value -nan is not within INT8 range
float-power               DOUBLE  fff8000000000000  0000000000000000  3ff0000000000000
float-hash                DOUBLE  8000000000000000  0000000000000000
```
