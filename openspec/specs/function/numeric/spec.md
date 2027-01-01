# numeric Specification

## Purpose

Defines numeric typing and evaluation: implicit casts and common types, explicit casts, arithmetic overloads and result types, and the checked evaluation of integer, floating, 128-bit and decimal arithmetic and casts with their errors.

## Requirements

### Requirement: Implicit casts and common types
Overload resolution SHALL use the cast-cost table of "Numeric implicit cast table", which only widens. The common type of two numeric types SHALL be the max-logical-type result of the native type system, including its argument-order dependence for `SERIAL` and `INT64`, except as "Exact numeric common types" and "Exact comparisons of mismatched exact types" state. Each operand of another type SHALL be wrapped in a runtime cast rendered `CAST(<expr>, <type>)`.

#### Scenario: Narrow column compared with a literal
- **WHEN** `MATCH (n:T) WHERE n.i8 = 1 RETURN n.i8` is bound with an `INT8` property `i8`
- **THEN** the comparison binds the `INT64` overload over `CAST(n.i8, INT64)` and the literal, and the literal is not narrowed

#### Scenario: Mixed-sign common types
- **WHEN** an `INT8` is compared with a `UINT8`, an `INT32` with a `UINT32`, and a `UINT32` with an `INT64`
- **THEN** the comparisons bind over `INT16`, `INT64` and `INT64` operands respectively, with casts only on the operands of a different type

#### Scenario: No implicit narrowing
- **WHEN** `RANGE(n.i8, n.id)` is bound with an `INT8` `i8` and an `INT64` `id`, and `RANGE(1.5, 3)` is bound
- **THEN** the first selects the `SERIAL` overload, casting both arguments to `SERIAL`, with result `LIST(SERIAL)`, and the second fails with the argument-mismatch binder error

#### Scenario: Common type outside the narrow types
- **WHEN** a `UINT64` property is compared with an `INT64` literal, or added to one
- **THEN** the common type is `INT128`, both operands are cast to `INT128`, and the sum is typed `INT128`

#### Scenario: Integer and floating common types
- **WHEN** `n.i64 > 1.5`, `n.i64 + n.f`, `n.u64 = n.f`, `n.f * n.d` and `n.f < 0.5` are bound with `INT64` `i64`, `UINT64` `u64`, `FLOAT` `f` and `DOUBLE` `d`
- **THEN** the first binds the `DOUBLE` overload over `CAST(n.i64, DOUBLE)`, the next two bind over `FLOAT` operands with a `FLOAT` sum, and the last two over `CAST(n.f, DOUBLE)` with a `DOUBLE` product

### Requirement: Numeric implicit cast table
An integer type SHALL cast implicitly only to wider integer types able to hold it, to `INT128` (cost 103), `DECIMAL` (104), `DOUBLE` (105) and `FLOAT` (110); `SERIAL` like `INT64`. `FLOAT` SHALL cast to `DOUBLE`; nothing casts implicitly from `DOUBLE`, or from a floating type to an integer type. `INT128` SHALL cast only to `DECIMAL`, `DOUBLE` and `FLOAT`, and `DECIMAL` only to `DOUBLE` and `FLOAT`. Nothing casts implicitly to `UINT128`, and `UINT128` to no numeric type.

#### Scenario: Integer argument to a decimal overload
- **WHEN** `n.d + n.i32` is bound with `d` a `DECIMAL(9, 2)` and `i32` an `INT32`
- **THEN** the integer operand is cast to the decimal type of "Decimal addition and subtraction types", and the selected overload and casts equal the binder corpus capture

#### Scenario: UINT128 without a common type
- **WHEN** a `UINT128` property is compared with a `UINT64` property
- **THEN** binding fails with a binder error naming both types

### Requirement: Exact numeric common types
Two decimals SHALL have the common type with scale `max(s1, s2)` and precision `max(p1 − s1, p2 − s2) + scale`; a decimal and an integer `DECIMAL(max(d + s, p), s)`, `d` the integer type's digit count (3, 5, 10, 19 or 20). A precision above 38, or a decimal with a floating or 128-bit operand, gives `DOUBLE`. An `INT64` and an `INT128` give `INT128`.

#### Scenario: Decimal comparisons across scales
- **WHEN** a `DECIMAL(10, 2)` property is compared with a `DECIMAL(12, 4)` property and with an `INT32` property
- **THEN** the first comparison binds over `DECIMAL(12, 4)` with a cast on the first operand, and the second over `DECIMAL(12, 2)` with casts on both operands

#### Scenario: Decimal with a floating operand
- **WHEN** a `DECIMAL(18, 2)` is compared with a `DOUBLE`
- **THEN** it binds the `DOUBLE` overload over a `DOUBLE` cast of the decimal

### Requirement: Exact comparisons of mismatched exact types
A comparison of two exact operands (integer, `SERIAL`, 128-bit or decimal) whose common type would be `DOUBLE`, or of `INT128` with `UINT128`, SHALL instead cast an integer of at most 64 bits to `INT128` and a decimal of precision at most 18 to `DECIMAL(38, s)`, and bind the exact comparison overload, typed `BOOL`, without an alias. `INT128` and `UINT128` compare exactly without casts.

#### Scenario: Exact comparison bindings
- **WHEN** a `DECIMAL(38, 20)` is compared with an `INT64`, a `DECIMAL(18, 2)` with an `INT128`, and an `INT128` with a `UINT128`
- **THEN** they bind `EQUALS(n.g,CAST(n.i64, INT128))`, `EQUALS(CAST(n.s2, DECIMAL(38, 2)),n.h)`, and an exact comparison of `n.h` and `n.u` without casts

#### Scenario: Exact comparison values
- **WHEN** `RETURN CAST(9007199254740993 AS UINT128) = 9007199254740992, CAST(-1 AS INT128) < CAST(0 AS UINT128), CAST(0.1 AS DECIMAL(38, 38)) < CAST(1 AS DECIMAL(38, 0))` is bound
- **THEN** the items fold to false, true and true

#### Scenario: Exact comparisons in every tier
- **WHEN** each mismatched exact pair is compared with each operator over columns holding the 128-bit limits, values one unit around 2^53, 2^63 and 2^64, negative against unsigned values, decimals at different scales and nulls, as a filter and as a projection, in interpreted, eager and adaptive execution
- **THEN** every result equals the exact comparison of the values, and a null operand gives null

#### Scenario: Unaliased exact comparison in WITH
- **WHEN** `MATCH (n:T) WITH n.h = n.u RETURN 1` is bound with `h` an `INT128` and `u` a `UINT128`
- **THEN** binding fails with the unaliased-`WITH`-expression binder error

### Requirement: Arithmetic overloads and result types
`+`, `-`, `*`, `/`, `%`, `^` and `NEGATE` SHALL register every native overload in native order, then `*` over `(INTERVAL, INT64)` and `(INT64, INTERVAL)` and `/` over `(DECIMAL, DECIMAL)`, which native leaves commented out, resolving by summed cast cost and registration order; the result type is the selected overload's (`SERIAL` when a narrower integer meets `INT64`). An unimplemented resolved overload SHALL fail as unsupported after its arguments bind; no match, with the argument-mismatch binder error. Identity simplification needs result type = operand type.

#### Scenario: INT64 arithmetic
- **WHEN** `MATCH (p:Person) RETURN p.ID + 1, p.ID % 7, -p.ID` is bound
- **THEN** the columns are `INT64`, named `+(p.ID,1)`, `%(p.ID,7)` and `NEGATE(p.ID)`

#### Scenario: Unimplemented overloads
- **WHEN** `p.firstName + "x"`, `p.ID ^ 2` and `p.ID + 9223372036854775808` are bound
- **THEN** each resolves its overload, then fails with a stable unsupported diagnostic

#### Scenario: Mismatches
- **WHEN** `true - 1` and `true + 1` are bound
- **THEN** each fails with the argument-mismatch binder error naming the operator and `(BOOL,INT64)`, also when the string overload of `+` wins the match

#### Scenario: Narrow integer operands
- **WHEN** `MATCH (n:T) RETURN n.i8 + 1, n.u32 * 2, n.i16 + n.i8, n.i8 + 0` is bound
- **THEN** each item's type and column name equal the native capture recorded in the binder corpus, and `n.i8 + 0` is simplified only if the selected overload's result type is `INT8`

### Requirement: Decimal addition and subtraction types
For decimal `+`, `-` and `*`, an integer column or expression operand SHALL take `DECIMAL(d, 0)`, `d` its type's digit count (3, 5, 10, 19 signed and `SERIAL`; 3, 5, 10, 20 unsigned; 38 for 128-bit), and an integer constant `DECIMAL(d, 0)` with `d` its value's digit count, at least 1. `+` and `-` SHALL give `DECIMAL(min(c, i + s + 1), s)`, `i = max(p1 − s1, p2 − s2)`, `s = max(s1, s2)`, cap `c` 18 when both precisions are at most 18, else 38.

#### Scenario: Result types
- **WHEN** `n.a + n.b` and `n.a - 1` are bound with `a` a `DECIMAL(10, 2)` and `b` a `DECIMAL(6, 4)`
- **THEN** they are `+(CAST(n.a, DECIMAL(13, 4)),CAST(n.b, DECIMAL(13, 4)))` of type `DECIMAL(13, 4)` and `-(CAST(n.a, DECIMAL(11, 2)),CAST(1, DECIMAL(11, 2)))` of type `DECIMAL(11, 2)`

#### Scenario: Added integer digit
- **WHEN** `RETURN CAST(9.5 AS DECIMAL(2, 1)) + CAST(0.5 AS DECIMAL(2, 1))` is bound
- **THEN** it folds to 10.0 of type `DECIMAL(3, 1)`

#### Scenario: Precision-18 cap
- **WHEN** two `DECIMAL(18, 2)` properties are added, and `RETURN CAST(999999999999999999 AS DECIMAL(18, 0)) + CAST(1 AS DECIMAL(18, 0))` is bound
- **THEN** the sum's type is `DECIMAL(18, 2)`, backed by `INT64`, and the folded sum fails with the decimal-addition overflow error

#### Scenario: Integer operands
- **WHEN** `n.a + 1`, `n.a + n.i64`, `n.a * 100` and `RETURN CAST(1.5 AS DECIMAL(4, 2)) * 100` are bound with `a` a `DECIMAL(10, 2)` and `i64` an `INT64`
- **THEN** the types are `DECIMAL(11, 2)` backed by `INT64`, `DECIMAL(22, 2)` backed by `INT128` and `DECIMAL(14, 2)` backed by `INT64`, and the last folds to 150.00 of type `DECIMAL(8, 2)`

### Requirement: Decimal multiplication, remainder and division types
Decimal `*` SHALL give `DECIMAL(p1 + p2 + 1, s1 + s2)` without casting a decimal. Above 38, a product with an integer operand whose decimal precision `p` has `2p + 1 ≤ 38` SHALL be `DECIMAL(38, s1 + s2)`, failing at run time from magnitude `10^38`; any other SHALL fail at binding with an overflow error naming the precision limit 38. `%` SHALL give native's `DECIMAL(min(38, min(p1 − s1, p2 − s2) + max(s1, s2)), max(s1, s2))`, an integer operand typed as for `*`, over operands cast to it when both have its integer digits (`p1 − s1 = p2 − s2` and `p1 − s1 + max(s1, s2) ≤ 38`), else over operands cast to `DECIMAL(38, s1)` and `DECIMAL(38, s2)`; native casts them to the result type always, which fails for the operand with more integer digits. `NEGATE` keeps the type. `/` over two decimals, or a decimal and an integer typed as for `*`, SHALL give Spark SQL's quotient type with precision loss allowed: with integer digits `i = p1 − s1 + s2` and scale `s0 = max(6, s1 + p2 + 1)`, `DECIMAL(i + s0, s0)` when `i + s0 ≤ 38`, else `DECIMAL(38, max(38 − i, min(s0, 6)))`, over operands cast to `DECIMAL(38, s1)` and `DECIMAL(38, s2)`; native binds `DOUBLE` (its decimal overload is commented out). A decimal divided by a `DOUBLE` or `FLOAT`, or the reverse, keeps native's floating overloads.

#### Scenario: Multiplication result type
- **WHEN** a `DECIMAL(10, 2)` is multiplied by a `DECIMAL(6, 4)`
- **THEN** the result type is `DECIMAL(17, 6)`, and neither operand is cast

#### Scenario: Multiplication beyond precision 38
- **WHEN** two `DECIMAL(20, 2)` properties are multiplied, and a `DECIMAL(20, 2)` property by an `INT64` property
- **THEN** both fail at binding with the decimal-multiplication precision overflow error

#### Scenario: Capped integer product
- **WHEN** a `DECIMAL(4, 1)` property is multiplied by an `INT128` property, and a `UINT64` property by a `DECIMAL(18, 2)` property
- **THEN** they bind as `DECIMAL(38, 1)` and `DECIMAL(38, 2)`

#### Scenario: Remainder, negation and division
- **WHEN** `n.d4 % n.i64`, `-n.a` and `n.a / n.b` are bound with `d4` a `DECIMAL(4, 1)`, `i64` an `INT64`, `a` a `DECIMAL(10, 2)` and `b` a `DECIMAL(6, 4)`
- **THEN** the first is `%(CAST(n.d4, DECIMAL(38, 1)),CAST(n.i64, DECIMAL(38, 0)))` of type `DECIMAL(4, 1)`, the second `NEGATE(n.a)` of type `DECIMAL(10, 2)`, and the third `/(CAST(n.a, DECIMAL(38, 2)),CAST(n.b, DECIMAL(38, 4)))` of type `DECIMAL(21, 9)`

#### Scenario: Remainder operands
- **WHEN** `n.d4 % n.d4`, `n.a % n.c`, `n.e % n.d4` and `n.d38 % n.g` are bound with `d4` a `DECIMAL(4, 1)`, `a` a `DECIMAL(10, 2)`, `c` a `DECIMAL(12, 4)`, `e` a `DECIMAL(20, 2)`, `d38` a `DECIMAL(38, 10)` and `g` a `DECIMAL(38, 20)`
- **THEN** they are `%(n.d4,n.d4)` of type `DECIMAL(4, 1)`, `%(CAST(n.a, DECIMAL(12, 4)),n.c)` of type `DECIMAL(12, 4)`, `%(CAST(n.e, DECIMAL(38, 2)),CAST(n.d4, DECIMAL(38, 1)))` of type `DECIMAL(5, 2)` and `%(n.d38,n.g)` of type `DECIMAL(38, 20)`, pinned by binder unit tests, and the binder corpus entry `exact-arith-decimal-modulo-columns` records native's casts to the result type as beyond native

#### Scenario: Quotient types
- **WHEN** `/` is bound for two `DECIMAL(18, 2)` operands, two `DECIMAL(38, 10)` operands, a `DECIMAL(4, 1)` by the constant 2, an `INT64` property by a `DECIMAL(4, 1)`, a `DECIMAL(4, 1)` by a `DOUBLE`, and a `DECIMAL(38, 20)` by an `INT8` property
- **THEN** the types are `DECIMAL(38, 20)`, `DECIMAL(38, 6)`, `DECIMAL(9, 6)`, `DECIMAL(26, 6)`, `DOUBLE` and `DECIMAL(38, 20)`, pinned by binder unit tests, while the binder corpus entries `decimal-divide-types` and `decimal-divide-integer` record native's `DOUBLE` quotients as beyond native and `decimal-divide-uint128` native's mismatch error over a `UINT128` divisor, which Ladybug4j keeps

### Requirement: Explicit casts and type names
`CAST(x AS T)`, `CAST(x, 'T')`, `TO_INT8` … `TO_UINT64`, `TO_SERIAL`, `TO_FLOAT`, `TO_DOUBLE`, `TO_INT128`, `TO_UINT128` and `TO_BOOL` SHALL bind among integer, `SERIAL`, 128-bit, decimal, floating, `BOOL` and `STRING` types where the native type system defines the cast, with native result types and names; there is no `TO_DECIMAL`. A cast between `BOOL` and a number SHALL fail at binding with native's `Conversion exception: Unsupported casting function from <source> to <target>.` `REAL`/`FLOAT4` mean `FLOAT`, `FLOAT8` `DOUBLE`, `DECIMAL`/`NUMERIC(p, s)` `DECIMAL(p, s)` (bare: `(18, 3)`). Constants fold; an out-of-range value fails naming value and target.

#### Scenario: Casts of columns
- **WHEN** `CAST(n.id AS INT8)`, `to_uint16(n.i8)`, `CAST(n.d AS INT32)`, `to_float(n.i8)`, `CAST(n.f, 'DOUBLE')`, `CAST(n.i64 AS DECIMAL(20, 2))`, `to_int128(n.u64)` and `to_uint128(n.i8)` are bound
- **THEN** the items are typed `INT8`, `UINT16`, `INT32`, `FLOAT`, `DOUBLE`, `DECIMAL(20, 2)`, `INT128` and `UINT128` with native's column names

#### Scenario: Type names
- **WHEN** `CAST(1 AS REAL)`, `CAST(1 AS FLOAT4)`, `CAST(1, 'float8')`, `CAST(1 AS DECIMAL(10, 2))`, `CAST(1, 'NUMERIC(4,1)')` and `CAST(1 AS DECIMAL)` are bound
- **THEN** they resolve to `FLOAT`, `FLOAT`, `DOUBLE`, `DECIMAL(10, 2)`, `DECIMAL(4, 1)` and `DECIMAL(18, 3)`

#### Scenario: Invalid decimal types
- **WHEN** `CAST(1, 'DECIMAL(39, 0)')`, `CAST(1, 'DECIMAL(5, 6)')` and `CAST(1, 'DECIMAL(5)')` are bound
- **THEN** each fails at binding with a binder error naming the invalid decimal type

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(300 AS INT8)`, `RETURN CAST(-1 AS UINT32)`, `RETURN CAST(300.5 AS INT8)` and `RETURN CAST(-0.6 AS UINT32)` are bound
- **THEN** each fails with an overflow error naming the value and the target type

#### Scenario: Folding into the range
- **WHEN** `RETURN CAST(-0.5 AS UINT32)` and `RETURN CAST(170141183460469231731687303715884105727 AS DOUBLE)` are bound
- **THEN** the first folds to the `UINT32` 0 and the second to the `DOUBLE` nearest the value

#### Scenario: Exact folding failures
- **WHEN** `RETURN CAST(1000 AS DECIMAL(4, 1))`, `RETURN CAST(CAST(99.99 AS DECIMAL(4, 2)) AS DECIMAL(3, 1))`, `RETURN CAST(-1 AS UINT128)` and `RETURN CAST(170141183460469231731687303715884105728 AS INT128)` are bound
- **THEN** each fails with an error naming that value and target

#### Scenario: Unknown and absent casts
- **WHEN** `RETURN CAST(1 AS TINYINT)`, `RETURN to_decimal(1)` and `MATCH (n:T) RETURN to_int64(n.d)` with `d` a `DECIMAL(18, 3)` are bound
- **THEN** the first fails with a binder error naming the unknown type `TINYINT`, the second with one naming the unknown function, and the third binds or fails as overload selection decides, as the binder corpus records

#### Scenario: Casts between BOOL and numbers
- **WHEN** `RETURN CAST(1 AS BOOL)` and `RETURN CAST(true AS INT64)` are bound
- **THEN** they fail with `Conversion exception: Unsupported casting function from INT64 to BOOL.` and `… from BOOL to INT64.`

### Requirement: Checked integer arithmetic
Integer and `SERIAL` `+`, `-`, `*` SHALL fail on overflow of the overload's type, never wrap. `/` truncates toward zero, `%` takes the dividend's sign, a zero divisor fails with a divide- or modulo-by-zero runtime error. Signed minimum `/` or `%` `-1` and its negation SHALL fail as overflow; negating a non-zero unsigned value fails as `0 - x`, 0 gives 0. An overflow error SHALL name the operands (unsigned ones unsigned), the operator and the type.

#### Scenario: Truncation and sign
- **WHEN** `-7 / 2`, `7 / -2`, `-7 % 2` and `7 % -2` are evaluated over columns
- **THEN** the results are `-3`, `-3`, `-1` and `1`

#### Scenario: Overflow
- **WHEN** `9223372036854775807 + 1`, `-9223372036854775808 - 1`, `4611686018427387904 * 2`, `-9223372036854775808 / -1`, `-9223372036854775808 % -1` and the negation of `-9223372036854775808` are evaluated over columns
- **THEN** each fails, and no result of the batch is published, the first naming `9223372036854775807`, `+`, `1` and `INT64`, and the fourth `-9223372036854775808`, `/`, `-1` and `INT64`

#### Scenario: Narrow and unsigned overflow
- **WHEN** `INT8` 127 + 1, `INT16` -32768 / -1, `UINT8` 1 - 2, `UINT32` 65536 * 65536, `UINT64` 18446744073709551615 + 1 and a `SERIAL` addition overflow over columns
- **THEN** each fails as overflow of its own type, naming its operands in the form of that type, and no result of the batch is published

#### Scenario: Unsigned negation
- **WHEN** the negations of `UINT8` 24, `UINT64` 18446744073709551615 and `UINT8` 0 are evaluated over a column in interpreted, eager and adaptive execution
- **THEN** the first two fail with overflow errors naming `0 - 24` and `UINT8`, and `0 - 18446744073709551615` and `UINT64`, and the last gives 0

#### Scenario: Folding and execution errors
- **WHEN** `RETURN 1 / 0`, `RETURN 9223372036854775807 + 1` and an unsigned `0 - 5` over `UINT8` are bound, and a query projecting `p.id * 9223372036854775807` overflows in interpreted, eager or adaptive execution
- **THEN** binding fails with a divide-by-zero runtime error and overflow errors naming their operands and type, and the query fails with an overflow error naming `* 9223372036854775807` and `INT64`

### Requirement: Integer and floating cast evaluation
An integer cast SHALL keep the value, widening never failing. A cast into a floating type SHALL round to nearest-even and never fail (beyond `FLOAT` range: infinity; `FLOAT` to `DOUBLE` exact). A floating-to-integer cast SHALL round half to even and fail when the result is out of range, NaN or infinite. Out-of-range values SHALL fail with an overflow error naming the value (floats in `%f` text) and target, `SERIAL` named `INT64`. Null casts to null.

#### Scenario: Widening and narrowing values
- **WHEN** `INT8` -1 is cast to `INT64` and to `INT16`, `UINT8` 255 to `INT16`, and `INT64` 100 to `UINT8`
- **THEN** the results are -1, -1, 255 and 100

#### Scenario: Out-of-range integer casts
- **WHEN** `INT64` 300 is cast to `INT8`, `INT8` -1 to `UINT64`, and `UINT64` 18446744073709551615 to `INT64` over columns
- **THEN** each fails with an overflow error naming that value and target, and no result of the batch is published

#### Scenario: Rounding to integers
- **WHEN** the `DOUBLE` values 2.5, 3.5, -2.5 and 127.4 are cast to `INT8`
- **THEN** the results are 2, 4, -2 and 127

#### Scenario: Out-of-range and NaN
- **WHEN** the `DOUBLE` values 128.0, 127.6, NaN and +inf are cast to `INT8`, and -0.6 to `UINT8`, over columns
- **THEN** each fails, the first two naming `128.000000` and `127.600000` with `INT8`, and no result of the batch is published

#### Scenario: Rounding into the range
- **WHEN** the `DOUBLE` values -128.4, -128.5 and -128.6 are cast to `INT8`, and -0.4 and -0.5 to `UINT8`, in interpreted, eager and adaptive execution
- **THEN** the results are -128, -128, a failure naming `-128.600000` and `INT8`, 0 and 0

#### Scenario: Unsigned and wide integer sources
- **WHEN** `UINT64` 18446744073709551615 and `INT64` 9007199254740993 are cast to `DOUBLE`
- **THEN** the results are 18446744073709551616.0 and 9007199254740992.0

### Requirement: Floating arithmetic follows IEEE 754 without errors
`+`, `-`, `*` and `/` over `FLOAT` and `DOUBLE` SHALL compute in the overload's type with IEEE 754 round-to-nearest-even, `%` SHALL be C `fmod`, `NEGATE` SHALL flip the sign, also of zero and NaN, and `^` SHALL equal C `pow` for the expression fixture pairs. No floating operation SHALL fail: overflow gives an infinity, and a zero divisor an infinity or NaN. With two NaN operands, `+`, `-`, `*`, `/` and `^` SHALL return the left operand's NaN, `ATAN2(y, x)` the NaN of `x`, and `%` the positive quiet NaN, as native does on x86-64; the result, sign bit included, SHALL be the same in constant folding, the interpreter and fused stages at every JIT tier.

#### Scenario: Division and modulo by zero
- **WHEN** `1.0 / 0.0`, `-1.0 / 0.0`, `0.0 / 0.0` and `5.5 % 0.0` are evaluated over columns
- **THEN** the results are +inf, -inf, NaN and NaN, and no error is raised

#### Scenario: Two NaN operands
- **WHEN** the corpus entry `num-fold-two-nans` is bound, and the same operations run over 4,096-row columns of NaN pairs of both signs, passed often enough for the kernels to be compiled
- **THEN** `(0.0 / 0.0) + (-(0.0 / 0.0))` renders `-nan`, its mirror `nan`, both `%` orders `nan`, and `atan2(0.0 / 0.0, -(0.0 / 0.0))` `nan`, as native's; and every column row is the quiet form of the operand NaN the rule names, in every pass

#### Scenario: Overflow to infinity
- **WHEN** the largest finite `DOUBLE` is multiplied by 2, and the largest finite `FLOAT` is added to itself
- **THEN** the results are +inf in their own types, and no error is raised

#### Scenario: Single precision
- **WHEN** an `INT64` column holding 16777217 is added to a `FLOAT` column holding 0.0
- **THEN** the result is the `FLOAT` 16777216, because the integer is cast to `FLOAT` first

#### Scenario: Negating zero
- **WHEN** the negation of the `DOUBLE` 0.0 is evaluated over a column
- **THEN** the result is -0.0

### Requirement: 128-bit arithmetic and casts are checked
128-bit `+ - * / %` and `NEGATE` SHALL compute exactly, truncating toward zero; an unrepresentable result SHALL fail with an overflow error naming the type and the operation (add, subtract, multiply, or negating `INT128_MIN`), a zero divisor with a runtime error. Casts among `INT128`, `UINT128`, narrower integers and floats SHALL be exact where the value fits, round as integer and floating casts do, and fail for out-of-range values, NaN and negatives to `UINT128`, naming value and target.

#### Scenario: Carries and overflow
- **WHEN** `2^64 − 1 + 1`, `2^127 − 1 + 1` and `2^127 − 1 * 2` are evaluated over `INT128` columns
- **THEN** the first gives 2^64, and the others fail with the `INT128` add and multiply overflow errors

#### Scenario: Unsigned limits
- **WHEN** `2^128 − 1 + 1`, `0 − 1`, `-(1)` and `-(0)` are evaluated over `UINT128` columns
- **THEN** the first fails with the `UINT128` add overflow error, the next two with the `UINT128` subtract overflow error, and the last gives 0

#### Scenario: Division
- **WHEN** `-7 / 2`, `-7 % 2`, `x / 0` and `-2^127 / -1` are evaluated over `INT128` columns
- **THEN** the results are -3 and -1, then the zero-divisor error, then the `INT128_MIN` negation overflow error

#### Scenario: INT128_MIN results and operands
- **WHEN** `-2^127 - 0`, `-1 - (2^127 − 1)`, `-2^127 * 1`, `-2^127 * 0`, `-2^127 / 1`, `-2^127 % 3`, `-2^127 % -1`, `-2^127 * -1`, `-2^127 / -1` and `-2^127 - 1` are evaluated over `INT128` columns
- **THEN** the first seven give `-2^127`, `-2^127`, `-2^127`, 0, `-2^127`, -2 and 0; the next two fail with the `INT128_MIN` negation overflow error, and the last with the subtract overflow error

#### Scenario: Narrowing and sign
- **WHEN** the `INT128` values 2^63 and -1 are cast to `INT64` and to `UINT128`, and the `UINT128` 2^127 to `INT128`
- **THEN** 2^63 to `INT64` fails naming `9223372036854775808` and `INT64`, -1 to `INT64` gives -1, -1 to `UINT128` fails naming the negative value `-1`, and 2^127 to `INT128` fails naming `170141183460469231731687303715884105728` and `INT128`

#### Scenario: Floating sources beyond the range
- **WHEN** the `DOUBLE` values 1e39, -1e39, NaN and 2.5 are cast to `INT128` over a column
- **THEN** the first three fail with the narrowing overflow error, and 2.5 gives 2

### Requirement: Decimal arithmetic and cast evaluation
Decimal `+`, `-`, `*` SHALL compute scaled integers in the result's physical type, failing with an overflow error naming the operation once the magnitude reaches `10^p`; `NEGATE` negates. `%` SHALL return the exact remainder of the operands at the larger of their scales, truncated with the dividend's sign, which always fits the result type; a zero divisor SHALL fail with the runtime error `Modulo by zero.` Over widened operands, folding, the interpreter and fused stages SHALL evaluate it through one definition per result width, without allocating per value. `/` SHALL return the exact quotient `L · 10^(s − s1 + s2) / R` of the unscaled operands rounded half away from zero, without allocating per value, where native's unused decimal division truncates; a zero divisor SHALL fail with the runtime error `Divide by zero.` and a quotient whose magnitude reaches `10^p` with the overflow error `Overflow encountered when attempting to divide decimals`, native's messages. Folding, the interpreter and fused stages SHALL evaluate `/` through one definition per result width. Casts to, between and from decimals SHALL scale by powers of ten rounding half away from zero (to a float: dividing in that type). A negative value to `UINT128` SHALL fail before rounding; an out-of-range result fails naming value and target, never wrapping.

#### Scenario: Exact decimal results
- **WHEN** `a + b`, `a * b` and `a % b` are evaluated over `DECIMAL(4, 2)` columns with `a` = -1.10 and `b` = 2.25
- **THEN** the results are 1.15 as `DECIMAL(5, 2)`, -2.4750 as `DECIMAL(9, 4)` and -1.10 as `DECIMAL(4, 2)`

#### Scenario: Remainders across integer digits
- **WHEN** `CAST(123.45 AS DECIMAL(5, 2)) % CAST(1000 AS DECIMAL(6, 0))`, `CAST(99.99 AS DECIMAL(4, 2)) % CAST(100 AS DECIMAL(3, 0))`, `CAST(123 AS DECIMAL(3, 0)) % CAST(1.5 AS DECIMAL(2, 1))`, `CAST(12.345 AS DECIMAL(5, 3)) % CAST(0.1 AS DECIMAL(2, 1))`, `CAST(7.5 AS DECIMAL(4, 2)) % 1000` and `1000 % CAST(7.5 AS DECIMAL(4, 2))` are folded, remainders between `DECIMAL(4, 1)`, `DECIMAL(9, 2)`, `DECIMAL(18, 3)` and `DECIMAL(38, 10)` columns and an integer constant are evaluated on every tier with 1 and 3 workers, and a divisor is zero
- **THEN** the folded results are 123.45, 99.99, 0.0, 0.045, 7.50 and 2.50, where native fails each with a decimal cast overflow; every column result equals the `BigDecimal` remainder; and the zero divisor fails with `Modulo by zero.`

#### Scenario: Precision overflow
- **WHEN** `99.9 + 0.1` over two `DECIMAL(4, 1)` columns, `99.99 + 0.01` over two `DECIMAL(4, 2)` columns, `(10^18 − 1) + 1` over two `DECIMAL(18, 0)` columns and `(10^38 − 1) + (10^38 − 1)` over two `DECIMAL(38, 0)` columns are evaluated
- **THEN** the first two give 100.0 as `DECIMAL(5, 1)` and 100.00 as `DECIMAL(5, 2)`, and the last two fail with the decimal-addition overflow error at the caps 18 and 38

#### Scenario: Capped product
- **WHEN** a `DECIMAL(4, 2)` column is multiplied by an `INT128` column, typed `DECIMAL(38, 2)`, over the rows 1.50 × 10^35, 0.01 × (10^38 − 1) and a row whose scaled product reaches 10^38, on every tier
- **THEN** the first two products are exact, and the third fails with the decimal-multiplication overflow error

#### Scenario: Rounding half away from zero
- **WHEN** `DECIMAL(6, 3)` values 123.125, -123.125 and 0.005 are cast to `DECIMAL(5, 2)`, and the `DECIMAL(3, 1)` values 2.5 and -2.5 to `INT8`
- **THEN** the results are 123.13, -123.13 and 0.01, then 3 and -3

#### Scenario: Range failures
- **WHEN** the `INT64` 1000 is cast to `DECIMAL(4, 1)`, the `DECIMAL(5, 1)` 1000.0 to `DECIMAL(4, 1)`, the `DECIMAL(4, 1)` 200.0 to `INT8`, and the `INT64` 65541 to `DECIMAL(4, 0)` over columns
- **THEN** each fails with an error naming the value (`1000`, `1000.0`, `200.0`, `65541`) and the target type, and no result of the batch is published

#### Scenario: UINT128 casts of decimals
- **WHEN** the `DECIMAL(38, 10)` values 0, 1.5, 2.5 and -0.5 and the `DECIMAL(4, 2)` values -0.01 and 1.25 are cast to `UINT128` over columns
- **THEN** the results are 0, 2, 3, a negative-value failure although -0.5 would round to zero, the same failure, and 1

#### Scenario: Exact quotients
- **WHEN** `a / b` is evaluated over `DECIMAL(4, 2)` columns for (1.00, 3.00), (2.00, 3.00), (-2.00, 3.00) and (0.05, 0.02); over `DECIMAL(38, 0)` columns for (10^31, 3); and over `DECIMAL(38, 20)` columns for seeded operands whose unscaled divisors lie above 2^64; on every tier with 1 and 4 workers, and the same constants are folded
- **THEN** the first four are 0.3333333, 0.6666667, -0.6666667 and 2.5000000 as `DECIMAL(11, 7)`, the fifth is 3333333333333333333333333333333.333333 as `DECIMAL(38, 6)`, every result equals the `BigDecimal` quotient rounded half up to the result scale, and every tier and the folded constant agree

#### Scenario: Division failures
- **WHEN** a `DECIMAL(4, 2)` is divided by a zero `DECIMAL(4, 2)`, and the `DECIMAL(38, 0)` 10^37 by the `DECIMAL(38, 10)` 0.0000000001, over columns and as constants
- **THEN** the first fails with `Divide by zero.` and the second with `Overflow encountered when attempting to divide decimals`, and no result of the batch is published

### Requirement: Numeric scalar functions
The registry SHALL implement native's numeric scalar functions with native's names, overloads, result types and bound names: `ABS`, `FLOOR`, `CEIL` (alias `CEILING`, bound as `CEIL`) over every numerical type in native's order (`INT128`, `INT64`, `INT32`, `INT16`, `INT8`, `SERIAL`, `UINT128`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`), returning the operand type, then over `DECIMAL(p, s)`, where `ABS` returns `DECIMAL(p, s)` and `FLOOR` and `CEIL` return `DECIMAL(p, 0)`; `SIGN` over `INT64`, `FLOAT` and `DOUBLE`, returning `INT64`; `SQRT`, `CBRT`, `LN`, `LOG` (alias `LOG10`, bound as `LOG`, base 10), `LOG2`, `SIN`, `COS`, `TAN`, `COT`, `ASIN`, `ACOS`, `ATAN`, `DEGREES`, `RADIANS`, `EVEN`, `GAMMA`, `LGAMMA` over `DOUBLE`; `ATAN2(DOUBLE, DOUBLE)`; `ROUND(DOUBLE, INT64)`; `FACTORIAL(INT64)`; `PI()`; and `POW` as an alias of the `^` operator, bound as `^`. A null argument selects the first overload, so `abs(NULL)` is an `INT128` null. Values SHALL equal native's: `ROUND(x, d)` is `round(x * 10^d) / 10^d` with halves away from zero and the power of `^`; `EVEN` rounds away from zero to an integer and then to the next even one; `DEGREES` and `RADIANS` compute `x * 180 / pi` and `x * pi / 180` in that order; `LOG2` is exact for powers of two; `FACTORIAL` of a value below 2 is 1; `FLOOR` and `CEIL` of an integer or 128-bit operand are the operand, where native rounds a 64-bit operand through a double (`upstream-defects.md`), and of a decimal the exact floor and ceiling of its value. `GAMMA` and `LGAMMA` SHALL return glibc's special values (`GAMMA` of ±0 is ±inf, of a negative integer or `-inf` NaN, of `+inf` and from 171.62 `+inf`, below -184 a signed zero; `LGAMMA` of zero, a negative integer or ±inf `+inf`), the exact nearest double for `GAMMA` of an integer up to 171, and otherwise values within 8 ulp of glibc's for `GAMMA` and within 2 ulp for `LGAMMA` of a positive operand and `1e-15 · max(1, |lgamma|)` of a negative one. A logarithm of a negative operand and `ASIN` or `ACOS` outside [-1, 1] SHALL be the positive quiet NaN, as glibc returns them; the other functions keep the sign of a NaN operand, and `ABS` clears it. `ABS` of the minimum of a signed type up to 64 bits SHALL fail with native's overflow error `Cannot take the absolute value of <value> within <type> range.`, and of `INT128_MIN` with native's `INT128 is out of range: cannot negate INT128_MIN`. `FACTORIAL` above 20 SHALL fail with an overflow error naming the operand, where native wraps (`upstream-defects.md`). Null operands give null. Every implemented function SHALL evaluate through one per-value definition used by constant folding, the interpreter and fused stages; `PI()` has no operand and is always folded.

#### Scenario: Native names and types
- **WHEN** the binder corpus entries `num-abs-floor-ceil`, `num-sign`, `num-unary-double`, `num-unary-cast-arguments`, `num-binary`, `num-factorial-bitwise`, `num-pi`, `num-wide-abs-floor-ceil`, `num-decimal-abs-floor-ceil`, `num-gamma` and `num-null-first-overload` are bound
- **THEN** every column has native's name and type, including `CEIL(n.d)` for `ceiling(n.d)`, `LOG(n.d)` for `log10(n.d)`, `^(n.d,CAST(2, DOUBLE))` for `pow(n.d, 2)`, `SIGN(CAST(n.i8, INT64))`, `DECIMAL(4, 1)` for `abs(n.d4)`, `DECIMAL(38, 0)` for `floor(n.d38)` and `INT128` for `abs(NULL)`

#### Scenario: Folded values
- **WHEN** the corpus entries `num-fold-rounding`, `num-fold-transcendental`, `num-fold-special`, `num-fold-nan-signs`, `num-fold-integer`, `num-fold-wide`, `num-fold-decimal` and `num-fold-gamma` are bound
- **THEN** each folded constant renders as native's value, including `round(-2.5, 0)` = -3.0, `round(1234.5, -2)` = 1200.0, `even(-1.5)` = -2.0, `ln(-2.0)` = NaN with the sign bit clear, `sqrt(-2.0)` = NaN with it set, `floor(CAST(-0.50 AS DECIMAL(4, 2)))` = -1, `ceil(CAST(-0.50 AS DECIMAL(4, 2)))` = 0 and `gamma(5.0)` = 24.0

#### Scenario: Columns agree with constants
- **WHEN** `abs`, `sign`, `floor`, `ceil`, `round`, `sqrt`, `log2`, `ln`, `cbrt`, `log10`, `sin`, `cos`, `pi`, `degrees`, `radians`, `factorial`, `gamma` and `lgamma` are evaluated over columns, and `abs`, `floor` and `ceil` over `INT128`, `UINT128` and decimal columns of every physical width, interpreted and with eager code generation
- **THEN** each result equals the folded value of the same expression over constants, and a null operand gives null

#### Scenario: Decimal floor and ceiling
- **WHEN** `floor` and `ceil` are evaluated over `DECIMAL(4, 2)` values -12.35, 99.99, -0.50 and -99.99, the `DECIMAL(38, 38)` value -0.99999999999999999999999999999999999999 and the `DECIMAL(38, 0)` value 10^38 − 1
- **THEN** the results are -13 and -12, 99 and 100, -1 and 0, -100 and -99, -1 and 0, and 10^38 − 1 twice, typed `DECIMAL(4, 0)` and `DECIMAL(38, 0)`

#### Scenario: Gamma against glibc
- **WHEN** `GAMMA` and `LGAMMA` are evaluated over the committed table of operands and glibc 2.43 values, and over 0.0, -0.0, -1.0, 172.0, -inf, +inf and NaN
- **THEN** every finite value is within the stated distance of glibc's, `gamma(171.0)` is 7.257415615307999e306 exactly, and the special operands give inf, -inf, NaN, inf, NaN, inf and NaN for `GAMMA` and inf, inf, inf, a finite value, inf, inf and NaN for `LGAMMA`

#### Scenario: Overflow
- **WHEN** `RETURN abs(CAST(-128 AS INT8))`, `RETURN factorial(21)` and `RETURN abs(CAST(-170141183460469231731687303715884105728 AS INT128))` are bound, and `factorial` is evaluated over a column holding 21 and `abs` over an `INT128` column holding `INT128_MIN`
- **THEN** the first fails with native's overflow error `Cannot take the absolute value of -128 within INT8 range.`, the factorials with `FACTORIAL of 21 is out of the INT64 range.`, where native returns -4249290049419214848, and both `INT128` cases with `INT128 is out of range: cannot negate INT128_MIN`

### Requirement: Bitwise functions and operators
`BITWISE_AND`, `BITWISE_OR`, `BITWISE_XOR`, `BITSHIFT_LEFT` and `BITSHIFT_RIGHT` SHALL be implemented over `INT64` operands with an `INT64` result, and the operators `&`, `|`, `<<` and `>>` SHALL bind to the first, second, fourth and fifth. A shift SHALL use the low six bits of its count, as native does on x86-64, and `>>` SHALL be arithmetic. Null operands give null.

#### Scenario: Operators and functions
- **WHEN** `RETURN 12 & 10, 12 | 3, 1 << 62, -16 >> 2, bitwise_xor(12, 10), 1 << 64, 1 << -1` is bound
- **THEN** the folded values are 8, 15, 4611686018427387904, -4, 6, 1 and -9223372036854775808, as native returns them

#### Scenario: Casts to INT64
- **WHEN** `MATCH (n:T) RETURN n.i64 & n.i32, n.i8 << 2` is bound
- **THEN** the columns are `BITWISE_AND(n.i64,CAST(n.i32, INT64))` and `BITSHIFT_LEFT(CAST(n.i8, INT64),2)`, typed `INT64`

### Requirement: Casts between STRING and the scalar types
A cast to `STRING` of `BOOL`, every integer width and `SERIAL`, `INT128`, `UINT128`, `FLOAT`, `DOUBLE` and `DECIMAL(p, s)` SHALL bind at run time, explicit or inserted by the binder (a string function over another type, `CONTAINS` over a parameter, a `CASE` whose branches mix `STRING` and another type), rendered `CAST(<expr>, STRING)`, with native `CastToString`'s text: `True` or `False`; the decimal digits with a leading `-` for a negative value, unsigned values read as unsigned; for `DOUBLE`, and `FLOAT` widened exactly, `%f`: the exact binary value rounded half-even to six places, the sign kept for `-0.0` and for values that round to zero, and `inf`, `-inf`, `nan` or `-nan`; for `DECIMAL(p, s)` the digits with a point before the last `s`, a leading `0` and the trailing zeros kept; `NULL` for `NULL`.

A cast of `STRING` to `BOOL`, an integer type, `INT128`, `UINT128`, `FLOAT`, `DOUBLE` or `DECIMAL(p, s)` (explicit, `TO_<type>`, or the binder's cast of the `STRING` side of a comparison, of an inline-map property value or of a parameter) SHALL parse as native does after trimming C whitespace: an integer is `-?[0-9]+` within the target's range, an unsigned target accepting `-` only before zeros; a `BOOL` is `true`, `t` or `1`, or `false`, `f` or `0`, in any case; a `FLOAT` or `DOUBLE` follows native's fast_float grammar (no `+`, no leading `0` before a digit, `inf`, `infinity` and `nan` in any case after an optional `-`), correctly rounded to the target width, an overflow giving infinity; a `DECIMAL(p, s)` is `-?` digits with at most one point, rounded at scale `s` by the first dropped digit, half away from zero, within `p` digits. Text outside the grammar or the range SHALL fail with native's conversion message naming the untrimmed text: `Cast failed. Could not convert "<text>" to <type>.` for an integer, `Value <text> is not a valid boolean`, and `Cast failed. <text> is not in <type> range.` for a floating or decimal target. A constant folds at binding, a failure being a conversion error there; a column fails on its first failing row. Native's acceptance of a lone `-` or `.`, a second point and trailing text in decimal text is a recorded native defect and fails here.

The kernels parse and write without allocating per value, except for a floating text with more than 19 significant digits whose first 19 do not decide the value, which the JDK parser reads. The casts of `DATE` and the timestamp types are in function/temporal "Explicit temporal casts"; casts of list, array and struct elements are not covered here.

#### Scenario: Integer range edges in every tier
- **WHEN** `CAST(x AS STRING)` runs over each integer type at its minimum, maximum, zero and `NULL`, in every tier with 1 and 4 workers
- **THEN** it returns the decimal text (`-9223372036854775808`, `18446744073709551615`, `0`) and `NULL`

#### Scenario: Concatenated as in SNB ic1
- **WHEN** `'year' + '\u0001' + CAST(t.i32 AS STRING)` runs
- **THEN** it returns the concatenation, and SNB Interactive ic1 binds past the cast over SNB SF0.1

#### Scenario: Native inserts the cast
- **WHEN** `MATCH (p:Person) RETURN lower(p.ID)`, `RETURN $i CONTAINS 'a'` with an `INT64` `$i`, and `CASE WHEN p.ID > 1 THEN 'a' ELSE 1 END` are bound, and `t.d CONTAINS '1.5'`, `lower(t.d)`, `upper(t.b)` and `size(t.dec)` run over a `DOUBLE` 1.5, a `BOOL` true and a `DECIMAL(9, 2)` 1.50
- **THEN** they bind as native does, with native's column names (`CASE WHEN GREATER_THAN(p.ID,1) THEN a ELSE CAST(1, STRING)`), and return true, `1.500000`, `TRUE` and 5

#### Scenario: Text of the other scalar types in every tier
- **WHEN** `CAST(x AS STRING)` runs, in every tier with 1 and 4 workers, over the `FLOAT` values 0.1 and 1e30, the `DOUBLE` values -1e-7 and 1e20, `BOOL` true, the `INT128` minimum, the `UINT128` maximum, and the `DECIMAL(9, 2)` -0.05 and `DECIMAL(38, 3)` -0.001
- **THEN** it returns `0.100000`, `1000000015047466219876688855040.000000`, `-0.000000`, `100000000000000000000.000000`, `True`, `-170141183460469231731687303715884105728`, `340282366920938463463374607431768211455`, `-0.05` and `-0.001`

#### Scenario: Constants fold
- **WHEN** `RETURN CAST(' 12 ' AS INT64), CAST('-0' AS UINT128), to_bool('T'), CAST('1.235' AS DECIMAL(5, 2)), CAST('1e3' AS DOUBLE), to_serial('7')`, `RETURN CAST('1.25' AS DECIMAL(4, 1))` and `RETURN CAST('1e400' AS DOUBLE)` are bound
- **THEN** they fold to 12, 0, true, 1.24, 1000.0 and 7, to 1.3, and to infinity

#### Scenario: Constants fail at binding
- **WHEN** `RETURN CAST('+1' AS INT64)`, `RETURN to_double('x')`, `RETURN CAST('999.995' AS DECIMAL(5, 2))`, `RETURN CAST('1.2.3' AS DECIMAL(5, 2))` and `RETURN to_bool('yes')` are bound
- **THEN** each fails with a conversion error: `Cast failed. Could not convert "+1" to INT64.`, `Cast failed. x is not in DOUBLE range.`, `Cast failed. 999.995 is not in DECIMAL(5, 2) range.`, `Cast failed. 1.2.3 is not in DECIMAL(5, 2) range.` and `Value yes is not a valid boolean`

#### Scenario: Columns and comparisons in every tier
- **WHEN** a `STRING` column holding ` 12 `, `-7`, `1.5` and `NULL` is cast to `INT64`, `INT8`, `INT128`, `DOUBLE`, `FLOAT` and `DECIMAL(5, 2)`, and `p.id = ' 2 '`, `{id: '10'}`, `t.dec = '1.499'` and `p.id = $id` with the `STRING` parameter ` 10 ` filter `INT64` and `DECIMAL(9, 2)` columns, in every tier with 1 and 4 workers
- **THEN** the values parse as native does, the `STRING` side is cast to the other operand's type, and `1.5` to `INT64`, `-7` to `UINT8`, ` 12 ` to `BOOL`, `Ann` compared with 1 and the parameter `x` fail on their row with native's message

#### Scenario: Seeded differential against the row oracle
- **WHEN** seeded columns of every scalar type with extremes and nulls are cast to `STRING`, and back to every integer, floating and decimal target, and seeded words are cast to those targets and `BOOL`
- **THEN** the interpreted evaluators agree with an independent row oracle (regular expressions, `BigDecimal`, the JDK parsers and `java.time`) on values, nulls, selections and the first error and its row
