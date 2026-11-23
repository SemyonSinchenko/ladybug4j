# Native integer-width and SERIAL facts at v0.22.1

Read at tag `v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/`
checkout. Paths are relative to `ladybug/`; line numbers are at `v0.22.1`. The captures were made
on 2026-11-10 with the released `liblbug-linux-x86_64.tar.gz` (SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`, reporting `0.22.1`) through
its C API, so the query text reaches `Connection::prepare` unchanged.

The binder captures are the `int-width-*` entries of `fixtures/native-v49/binder/corpus.yaml`.
They are regenerated with `python3 tools/generate-binder-fixtures.py` and recorded in
`expected.json`. The value captures are the `int-*` records of
`fixtures/native-v49/expression/expression-cases.tsv`, regenerated with
`python3 tools/generate-expression-fixtures.py`. Both generators' `--check` modes verify the
committed files.

## 1. Implicit cast cost table

`BuiltInFunctionsUtils::getCastCost` (`src/function/built_in_function_utils.cpp:114-177`)
returns 0 for the same type and dispatches on the source type to `castInt64` … `castUInt8` and
`castSerial`. Each of these returns `getTargetTypeCost(target)` for a widening target and
`UNDEFINED_CAST_COST` otherwise, so an implicit cast never narrows. Exceptions:

- `castSerial` (`:423-430`) allows only `INT64`, at cost 0.
- `castInt64` gives `SERIAL` cost 0.

`getTargetTypeCost` (`:179-207`):

| Target | Cost |
|---|---|
| `SERIAL`, `INT16` | 100 |
| `INT64` | 101 |
| `INT32` | 102 |
| `INT128` | 103 |
| `DECIMAL` | 104 |
| `DOUBLE` | 105 |
| `STRING` | 149 |
| every other target, including `INT8` and the unsigned widths | 110 |

Overload choice:
- `matchFunction` (`:39-65`) keeps the overloads with the minimal summed cost.
- `getBestMatch` (`:476-498`) breaks a tie by the smallest parameter-type count. On an equal
  count it keeps the first registered overload, because it compares with a strict `<`.

## 2. Common type of two integer types

`LogicalTypeUtils::tryGetMaxLogicalTypeID` (`src/common/types/types.cpp:1693-1745`):
- When either implicit cast exists, it picks the side that is cheaper to cast to. On equal
  costs it keeps the left type.
- Otherwise, for one signed and one unsigned integer type, `joinDifferentSignIntegrals`
  (`:1643-1651`) widens the unsigned type to a signed one, then joins the two.

The binder captures confirm this:

| Operands (entry) | Bound comparison |
|---|---|
| `INT8`, `INT64` literal (`int-width-compare-literal-names`) | `EQUALS(CAST(n.i8, INT64),1)` |
| `INT8`, `UINT8` (`int-width-compare-mixed-sign`) | both cast to `INT16` |
| `INT16`, `UINT16` (`int-width-compare-mixed-sign`) | both cast to `INT32` |
| `INT32`, `UINT32` (`int-width-compare-mixed-sign`) | both cast to `INT64` |
| `UINT32`, `INT64` (`int-width-compare-mixed-sign`) | `EQUALS(CAST(n.u32, INT64),n.id)` |
| `UINT64`, `INT64` literal (`int-width-compare-uint64-int64`) | both cast to `INT128` |
| `INT8`, `UINT64` (`int-width-compare-int8-uint64`) | both cast to `INT128` |
| `SERIAL`, `INT64` literal (`int-width-compare-serial`) | `EQUALS(n.s,CAST(5, SERIAL))` |
| `INT64` literal, `SERIAL` (`int-width-compare-serial`) | `EQUALS(5,CAST(n.s, INT64))` |

The last two rows show that the `SERIAL`/`INT64` common type depends on argument order: both
casts cost 0, and the left type wins the tie.

## 3. Arithmetic overload selection and SERIAL

`src/function/vector_arithmetic_functions.cpp` (`:93-218`) registers one `T × T → T` overload per numeric type,
`SERIAL` included. The costs in section 1 make the `SERIAL` overload win when a narrower
integer meets an `INT64`: `INT8 → SERIAL` costs 100 and `INT64 → SERIAL` costs 0, while
`INT8 → INT64` costs 101. Two `SERIAL` operands, or `SERIAL` with `INT64`, tie at cost 0, and
the tie keeps the `INT64` overload, which `LogicalTypeUtils::getIntegerTypeIDs` (`src/common/types/types.cpp:1256-1261`) registers before `SERIAL`. Captures:

- `n.i8 + 1` → `+(CAST(n.i8, SERIAL),CAST(1, SERIAL))`, type `SERIAL`
  (`int-width-arith-mixed`). `n.i8 + 0` is not simplified (`int-width-arith-identity`).
- `n.id + n.i8` → `+(CAST(n.id, SERIAL),CAST(n.i8, SERIAL))`, type `SERIAL`. The expression
  fixture's `SERIAL` pairs (table `SR`) evaluate this overload.
- `n.s + n.s` → `+(CAST(n.s, INT64),CAST(n.s, INT64))`, and `n.s - 1` → `-(CAST(n.s, INT64),1)`,
  both of type `INT64` (`int-width-arith-serial`). `n.s * n.i8` binds `SERIAL`.
- `n.i16 + n.i8` → `+(n.i16,CAST(n.i8, INT16))`, type `INT16`.
- `n.i32 * n.u16` binds `INT32`, and `n.u32 + n.u8` binds `UINT32`.
- RANGE follows the same rule. `range(n.i8, n.id)` →
  `RANGE(CAST(n.i8, SERIAL),CAST(n.id, SERIAL))` with `SERIAL` elements, and `range(n.s, n.s)`
  has `INT64` elements (`int-width-range-no-narrowing`, `int-width-range-element-types`).

The `SERIAL` overload reports overflow as `INT64`:
`Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.`
(`int-width-arith-overflow-serial`, and the `int-arith-error SERIAL` records).

## 4. Arithmetic results and messages

- **Messages:**
  - Overflow: `Value {} <op> {} is not within <T> range.`, one message per type
    (`src/function/arithmetic/add.cpp:84-146`; the same shape in `subtract.cpp`,
    `multiply.cpp`, `divide.cpp` and `modulo.cpp`).
  - Negation: `Value {} cannot be negated within <T> range.` for the signed types
    (`src/function/arithmetic/negate.cpp:46-76`).
- **Unsigned negation** has no check and wraps: `result = -input`
  (`src/include/function/arithmetic/negate.h:11`). `-CAST(5 AS UINT8)` is 251, and `-CAST(24 AS
  UINT8)` is 232 (`int-width-arith-folded`). **Beyond native (change 135.17, D10):** Ladybug4j
  fails the negation of a non-zero unsigned value with the message of `0 - x` for its type
  (`Overflow exception: Value 0 - 5 is not within UINT8 range.`; `UINT128 is out of range:
  cannot subtract.` for `UINT128`), and negating 0 gives 0. The expression fixture records native's
  wrapped value as `int-negate-beyond-native` and `exact-negate-beyond-native`, and the binder
  corpus entry `int-width-arith-folded` is `beyond-native` with `native-failure: wraps`
  (`int-width-arith-folded-checked` keeps the other items and negates 0).
- **Division and modulo** truncate toward zero: `INT8` -7 / 2 = -3, and -7 % 2 = -1.
  - The type minimum divided by -1 overflows: `Value -128 / -1 is not within INT8 range.`
  - A zero divisor raises `Runtime exception: Divide by zero.` or `Modulo by zero.`
- **Values:** every pair of each width's minimum, maximum, 0, ±1, ±2 and null is captured per
  operator in the `int-arith`, `int-arith-error`, `int-negate` and `int-negate-error` records.

## 5. Casts

- **Parsing:** `CAST(x AS T)` becomes function `CAST` with a type-name literal. A string type
  name is case-insensitive: `CAST(1, 'uint16')` names `CAST(1, UINT16)`. An unknown name fails
  with `Catalog exception: TINYINT is neither an internal type nor a user defined type.`
  (`int-width-cast-unknown-type`).
- **Overflow messages** have no trailing period, for example `Value {} is not within INT8 range`
  (`src/include/function/cast/functions/cast_functions.h:165-326`). A `SERIAL` target names
  `INT64`: `Overflow exception: Value 18446744073709551615 is not within INT64 range`
  (`int-width-cast-overflow-uint64-to-serial`).
- **Constant folding:** a constant cast folds at preparation. An out-of-range constant fails
  at prepare with the overflow message (`int-width-cast-overflow-*`).
- **Same-type casts:** a cast to the source's own type folds away: `CAST(n.i8 AS INT8)` and
  `CAST(n.s AS SERIAL)` are named `n.i8` and `n.s` (`int-width-cast-same-type`).
- **Source/target pairs:** every source width × target pair is captured over its bounds and
  their neighbours in the `int-cast` and `int-cast-error` records. A cast fails exactly when the
  target range does not contain the value.
- **Casts outside the integer pairs:** native also casts to and from `STRING`, `DOUBLE`,
  `INT128` and `UINT128`. Ladybug4j rejects these (change 121, P4) in the
  `int-width-cast-*-to-*` unsupported entries.

## 6. Aggregates

- `SUM` returns `INT128` over every signed width and `SERIAL`, and `UINT128` over every unsigned
  width.
- `AVG` returns `DOUBLE`.
- `MIN` and `MAX` return the argument type, `SERIAL` included.

These come from `src/function/aggregate_function.cpp:32-59` and `src/function/aggregate/min_max.cpp:11-29`. They are
captured in `int-width-aggregate-signed`, `int-width-aggregate-unsigned` and
`int-width-sum-u*`.

## 7. Hashing

`murmurhash64` takes a `uint64_t` (`src/include/function/hash/hash_functions.h:20`), and
`Hash::operation` passes every integer key straight to it (`:70-107`). The implicit conversion
sign-extends signed keys and zero-extends unsigned keys. So `INT8` -1 hashes as
`murmurhash64(0xffffffffffffffff)`, and `UINT8` 255 hashes as `murmurhash64(0xff)`. The
`int-hash` records derive these values from the formula.

## 8. SERIAL read quirk of the C API

`lbug_value_get_int64` (`src/c_api/value.cpp:933-950`) returns `LbugError` unless the value's
logical type is exactly `INT64`, so it rejects `SERIAL` values. Fixture generators therefore
read `SERIAL` values through `lbug_value_to_string`. The C API has no `SERIAL` parameter bind;
the exact-width binds are `lbug_prepared_statement_bind_{int8,…,uint64}`
(`src/c_api/prepared_statement.cpp:111-245`).

## 9. UNION_EXTRACT tag

`UNION_EXTRACT(u, 'tag')` returns the union's `UINT16` tag. A one-member union value has tag 0
(`int-width-union-extract-tag`, `union-extract-tag`).
