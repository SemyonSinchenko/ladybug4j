# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark logical types
The binder SHALL type expressions with `INTERNAL_ID`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL(p, s)`, `DOUBLE`, `FLOAT`, `STRING`, `DATE`, and `BOOLEAN`, each with nullability. `DATE` values SHALL use the native physical form (signed 32-bit days since 1970-01-01). A `SERIAL` property SHALL bind with type `SERIAL`, not `INT64`. A `DECIMAL` property SHALL bind with its declared precision and scale. `TIMESTAMP` properties SHALL bind with their type, but every expression operation on them MUST fail as an explicit unsupported feature.

#### Scenario: DATE property type
- **WHEN** `p.birthday` is bound
- **THEN** its logical type is `DATE` with an `INT32` physical representation

#### Scenario: Integer-width property types
- **WHEN** properties declared `INT8`, `UINT16`, `UINT64` and `SERIAL` are returned
- **THEN** the result columns have those logical types, with physical types of the same width and `INT64` for `SERIAL`

#### Scenario: Floating property types
- **WHEN** properties declared `FLOAT` and `DOUBLE` are returned
- **THEN** the result columns have those logical types, with the `FLOAT` and `DOUBLE` physical types

#### Scenario: Exact numeric property types
- **WHEN** properties declared `DECIMAL(4, 1)`, `DECIMAL(18, 3)`, `DECIMAL(38, 10)`, `INT128` and `UINT128` are returned
- **THEN** the result columns have those logical types, with the physical types `INT16`, `INT64`, `INT128`, `INT128` and `UINT128`

#### Scenario: TIMESTAMP operation unsupported
- **WHEN** a query compares `p.creationDate` with any value
- **THEN** binding fails with the stable unsupported-feature diagnostic before planning

#### Scenario: Other parsed literal types unsupported
- **WHEN** a query uses a `UINT128` literal in an expression
- **THEN** it no longer fails as unsupported: the literal binds as a `UINT128` constant, and the expression binds or fails as native's overload and common-type rules decide, as the binder corpus records

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, to `INT128` constants when the value is outside the `INT64` range, or to `UINT128` constants when it is also outside the `INT128` range, as native `transformIntegerLiteral` does; decimal and exponent literals to `DOUBLE` constants holding the parser's value, as native `transformDoubleLiteral` does; `DATE` constants to their day count; boolean and null literals to typed constants. An integer literal SHALL never take a narrower or unsigned type from its context, and a `DOUBLE` literal SHALL never become `FLOAT` or `DECIMAL` from its context; a constant cast to an integer, 128-bit, decimal or floating type SHALL fold to a typed constant of that type. Literal unique names SHALL follow the native `_<id>_<value>` form, with native's value text.

#### Scenario: Unicode string constant
- **WHEN** a `WHERE` compares a property with a multibyte string literal
- **THEN** the bound constant holds the exact UTF-8 bytes, encoding fact, and native hash, and no executable node holds a `String`

#### Scenario: Shared constant
- **WHEN** the same string literal occurs twice in one statement
- **THEN** both bound constants reference the same immutable pooled constant

#### Scenario: Integer literal beyond INT64
- **WHEN** `RETURN 9223372036854775808` and `RETURN -170141183460469231731687303715884105728` are bound
- **THEN** each item is an `INT128` constant holding the exact value, named by the native rule

#### Scenario: Integer literal beyond INT128
- **WHEN** `RETURN 170141183460469231731687303715884105728` and `RETURN 340282366920938463463374607431768211455` are bound
- **THEN** each item is a `UINT128` constant holding the exact value, with the column and unique names the binder corpus records

#### Scenario: Folded integer cast constant
- **WHEN** `RETURN CAST(200 AS UINT8) AS u` is bound
- **THEN** the item is a `UINT8` constant holding 200, with the column name `u`

#### Scenario: Double literals
- **WHEN** `RETURN 1.5, .5, 1e3, -2.5E-3, 1e400` is bound
- **THEN** each item is a `DOUBLE` constant holding the parser's value, the last one +inf, and the column names and unique names equal the binder corpus captures

#### Scenario: Folded floating cast constant
- **WHEN** `RETURN CAST(1.5 AS FLOAT) AS f, CAST(2.5 AS INT8) AS i` is bound
- **THEN** the items are a `FLOAT` constant holding 1.5 and an `INT8` constant holding 2, with the column names `f` and `i`

#### Scenario: Folded decimal cast constant
- **WHEN** `RETURN CAST(1.375 AS DECIMAL(5, 2)) AS d, CAST(-7 AS DECIMAL(4, 1)) AS e` is bound
- **THEN** the items are a `DECIMAL(5, 2)` constant holding the scaled integer 138, rounded half away from zero, and a `DECIMAL(4, 1)` constant holding -70, with the column names `d` and `e`

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`XOR`, `STARTS WITH`, `ENDS WITH`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions this change excludes, a simple `CASE` with a null-literal WHEN value); `LBJ-binder-unsupported-casts` (runtime casts other than casts among the integer, 128-bit, decimal and floating types, non-constant `DATE`); `LBJ-binder-unsupported-types` (`TIMESTAMP` operations, node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound over the benchmark schema
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `creationDate` and TIMESTAMP, because the path's node values include `Person`'s TIMESTAMP property, and never with `LBJ-binder-recursive-path`

#### Scenario: Cast outside the integer types
- **WHEN** `RETURN CAST('1' AS INT8)`, `RETURN CAST(1 AS STRING)`, `RETURN CAST('1.5' AS DOUBLE)`, `RETURN CAST(1.5 AS STRING)`, `RETURN to_double('1.5')`, `RETURN CAST('1.5' AS DECIMAL(4, 1))` or `RETURN to_int128('7')` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`, or with native's error where native rejects the cast at binding

### Requirement: Implemented aggregate overloads
The binder SHALL bind `SUM` over every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`, `AVG` over the same types, and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`, `DATE`, and `STRING`, each with and without `DISTINCT`, to overloads with the native `v0.22.1` result types: `INT128` for `SUM` over signed integers and `INT128`, `UINT128` for `SUM` over unsigned integers and `UINT128`, `DOUBLE` for `SUM` over the floating types, `DOUBLE` for `AVG`, and the argument type for `MIN` and `MAX`. Their results SHALL be nullable. `COUNT` SHALL also bind over `DECIMAL` arguments, which native rejects, through two overloads registered after native's, so a `COUNT` argument-mismatch message lists `DISTINCT (DECIMAL) -> INT64` and `(DECIMAL) -> INT64` after native's overloads. `COUNT` and `COUNT_STAR` results SHALL stay non-nullable.

#### Scenario: Result types and nullability
- **WHEN** `RETURN SUM(p.ID), AVG(p.ID), MIN(p.birthday), MAX(p.firstName), COUNT(p.ID)` is bound over `MATCH (p:Person)`
- **THEN** the item types are `INT128`, `DOUBLE`, `DATE`, `STRING`, and `INT64`, and only `COUNT` is non-nullable

#### Scenario: Integer-width aggregate types
- **WHEN** `SUM`, `AVG`, `MIN` and `MAX` are bound over an `INT8` property, and `AVG`, `MIN` and `MAX` over a `UINT64` property
- **THEN** the item types are `INT128`, `DOUBLE`, `INT8`, `INT8`, `DOUBLE`, `UINT64` and `UINT64`

#### Scenario: Floating aggregate types
- **WHEN** `SUM`, `AVG`, `MIN` and `MAX` are bound over a `FLOAT` property and over a `DOUBLE` property
- **THEN** the item types are `DOUBLE`, `DOUBLE`, `FLOAT` and `FLOAT`, then `DOUBLE`, `DOUBLE`, `DOUBLE` and `DOUBLE`

#### Scenario: SUM over an unsigned type
- **WHEN** `SUM` is bound over a `UINT8`, `UINT16`, `UINT32`, `UINT64` or `UINT128` argument
- **THEN** the item type is `UINT128`

#### Scenario: 128-bit aggregate types
- **WHEN** `SUM`, `AVG`, `MIN` and `MAX` are bound over an `INT128` property and over a `UINT128` property
- **THEN** the item types are `INT128`, `DOUBLE`, `INT128` and `INT128`, then `UINT128`, `DOUBLE`, `UINT128` and `UINT128`

#### Scenario: No decimal aggregate
- **WHEN** `SUM`, `AVG`, `MIN` or `MAX` is bound over a `DECIMAL(18, 2)` property, and `COUNT` over the same property
- **THEN** the first four fail with native's argument-mismatch message recorded in the binder corpus, because native defines no such overload, and `COUNT` binds with type `INT64`, beyond native, which rejects it; the binder corpus records native's error with the `beyond-native` intent

#### Scenario: No native overload
- **WHEN** `SUM(p.firstName)` or `MIN(p)` is bound
- **THEN** binding fails with the native argument-mismatch message

#### Scenario: Native overload over a type that is not QUERY
- **WHEN** `SUM` or `MIN` is bound over an argument of a type whose support class is not `QUERY`
- **THEN** binding fails with the stable unsupported-types diagnostic

### Requirement: Integer implicit casts follow the native cost table
Implicit casts between integer types SHALL follow native `v0.22.1` `getCastCost`, which only widens, and the common type of two integer types SHALL be native's `tryGetMaxLogicalType` result, including its argument-order dependence for `SERIAL` and `INT64`. Each operand whose type differs from the chosen type SHALL be wrapped in a runtime cast, rendered as native renders it.

#### Scenario: Narrow column compared with a literal
- **WHEN** `MATCH (n:T) WHERE n.i8 = 1 RETURN n.i8` is bound with an `INT8` property `i8`
- **THEN** the comparison binds the `INT64` overload over `CAST(n.i8, INT64)` and the literal, and the literal is not narrowed

#### Scenario: Mixed-sign common types
- **WHEN** an `INT8` is compared with a `UINT8`, an `INT32` with a `UINT32`, and a `UINT32` with an `INT64`
- **THEN** the comparisons bind over `INT16`, `INT64` and `INT64` operands respectively, with casts only on the operands of a different type

#### Scenario: No implicit narrowing
- **WHEN** `RANGE(n.i8, n.id)` is bound with an `INT8` `i8` and an `INT64` `id`
- **THEN** binding selects the `SERIAL` overload as native does, casting `n.i8` and `n.id` to `SERIAL` and never to a type narrower than an argument, and the result type is `LIST(SERIAL)`, as the binder corpus records

#### Scenario: Common type outside the query types
- **WHEN** a `UINT64` property is compared with an `INT64` literal, or added to one
- **THEN** the native common type is `INT128`, both operands are cast to `INT128`, and the result type of the addition is `INT128`, as the binder corpus records

## REMOVED Requirements

### Requirement: Parameterized property types stay unsupported in expressions
**Reason**: `DECIMAL` becomes a query type; decimal properties bind and evaluate under "Benchmark logical types" and the exact-numeric requirements of this change. `STRUCT`, `MAP` and `UNION` properties already follow the recursive nested admission.
**Migration**: None.

### Requirement: Result-only types are never inputs
**Reason**: The `RESULT` support class is removed, because `INT128` becomes a query type and no other row used the class.
**Migration**: None.

## ADDED Requirements

### Requirement: Decimal type names
A cast target written `DECIMAL(p, s)` or `NUMERIC(p, s)`, in `CAST(x AS T)` or in the string form `CAST(x, 'T')`, SHALL bind to `DECIMAL(p, s)`, and a bare `DECIMAL` or `NUMERIC` to `DECIMAL(18, 3)`, as native's type parser does. A precision outside 1 to 38, a scale above the precision, or one parameter only SHALL fail at binding with native's message.

#### Scenario: Parameterized and default decimals
- **WHEN** `CAST(1 AS DECIMAL(10, 2))`, `CAST(1, 'NUMERIC(4,1)')` and `CAST(1 AS DECIMAL)` are bound
- **THEN** their types are `DECIMAL(10, 2)`, `DECIMAL(4, 1)` and `DECIMAL(18, 3)`, with the column names the binder corpus records

#### Scenario: Invalid decimal types
- **WHEN** `CAST(1, 'DECIMAL(39, 0)')`, `CAST(1, 'DECIMAL(5, 6)')` and `CAST(1, 'DECIMAL(5)')` are bound
- **THEN** each fails with native's message for that error, recorded in the binder corpus

### Requirement: Exact numeric implicit casts follow the native cost table
Implicit casts SHALL follow native's cost table: every integer type up to 64 bits casts to `INT128` (cost 103), `DECIMAL` (104), `DOUBLE` (105) and `FLOAT` (110); `INT128` casts only to `DECIMAL`, `DOUBLE` and `FLOAT`, and `DECIMAL` only to `DOUBLE` and `FLOAT`. Nothing casts implicitly to `UINT128`, and `UINT128` to no numeric type.

#### Scenario: Integer argument to a decimal overload
- **WHEN** `n.d + n.i32` is bound with `d` a `DECIMAL(9, 2)` and `i32` an `INT32`
- **THEN** the integer operand is cast to the decimal type native chooses, and the selected overload and casts equal the binder corpus capture

### Requirement: Exact numeric common types
Common types SHALL be native's `tryGetMaxLogicalType`: two decimals give scale `max(s1, s2)` and precision `max(p1 − s1, p2 − s2) + scale`; a decimal and an integer give `DECIMAL(max(d + s, p), s)`, where `d` is the integer type's digit count (3, 5, 10, 19 or 20); a precision above 38, or a decimal with a floating or 128-bit operand, gives `DOUBLE`.

#### Scenario: Decimal comparisons across scales
- **WHEN** a `DECIMAL(10, 2)` property is compared with a `DECIMAL(12, 4)` property and with an `INT32` property
- **THEN** the first comparison binds over `DECIMAL(12, 4)` with a cast on the first operand, and the second over `DECIMAL(12, 2)` with casts on both operands

#### Scenario: Common types that become DOUBLE
- **WHEN** a `DECIMAL(38, 20)` is compared with an `INT64`, a `DECIMAL(18, 2)` with a `DOUBLE`, and a `DECIMAL(18, 2)` with an `INT128`
- **THEN** each comparison binds the `DOUBLE` overload over casts of both operands to `DOUBLE`

#### Scenario: 128-bit common types
- **WHEN** an `INT64` is compared with an `INT128`, and an `INT128` with a `UINT128`
- **THEN** the first binds over `INT128` and the second over `DOUBLE`, as native does

#### Scenario: UINT128 without a common type
- **WHEN** a `UINT128` property is compared with a `UINT64` property
- **THEN** binding fails with native's message for that comparison, recorded in the binder corpus

### Requirement: Decimal arithmetic result types
`+`, `-`, `*`, `%` and `NEGATE` over decimals SHALL bind native's decimal overloads with native's result types, an integer operand taking the decimal operand's type. `+` and `-` give precision `min(38, max(s1, s2) + max(p1 − s1, p2 − s2) + 1)` with native's scale adjustment, `%` gives `min(38, min(p1 − s1, p2 − s2) + max(s1, s2))`, both over operands cast to the result type. `NEGATE` keeps its type. `/` binds native's `DOUBLE` overload.

#### Scenario: Result types
- **WHEN** `n.a + n.b`, `n.a - 1`, `n.a * n.b`, `n.a % n.b`, `-n.a` and `n.a / n.b` are bound with `a` a `DECIMAL(10, 2)` and `b` a `DECIMAL(6, 4)`
- **THEN** each item's type, operand casts and column name equal the native capture recorded in the binder corpus, the last one typed `DOUBLE`

### Requirement: Decimal multiplication result type
Decimal `*` SHALL give `DECIMAL(p1 + p2 + 1, s1 + s2)` over the operands' own types, without operand casts, and SHALL fail at binding with native's message when `p1 + p2 + 1` exceeds 38.

#### Scenario: Multiplication result type
- **WHEN** a `DECIMAL(10, 2)` is multiplied by a `DECIMAL(6, 4)`
- **THEN** the result type is `DECIMAL(17, 6)`, and neither operand is cast

#### Scenario: Multiplication beyond precision 38
- **WHEN** two `DECIMAL(20, 2)` properties are multiplied
- **THEN** binding fails with `Overflow exception: Resulting precision of decimal multiplication greater than 38`

### Requirement: Explicit exact numeric casts
`CAST(x AS T)`, `CAST(x, 'T')`, `TO_INT128` and `TO_UINT128` SHALL bind, with native result types and names, between any two of the integer, `SERIAL`, 128-bit, decimal and floating types where native defines the cast. Native defines no `TO_DECIMAL`, and `TO_*` functions take no decimal argument. A constant argument SHALL fold at binding, and a value outside the target's range SHALL fail with native's message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.i64 AS DECIMAL(20, 2)), CAST(n.d AS INT32), to_int128(n.u64), to_uint128(n.i8), CAST(n.d, 'DOUBLE')` is bound with `d` a `DECIMAL(18, 3)`
- **THEN** the items are typed `DECIMAL(20, 2)`, `INT32`, `INT128`, `UINT128` and `DOUBLE`, with native's column names

#### Scenario: Folding failures
- **WHEN** `RETURN CAST(1000 AS DECIMAL(4, 1))`, `RETURN CAST(CAST(99.99 AS DECIMAL(4, 2)) AS DECIMAL(3, 1))`, `RETURN CAST(-1 AS UINT128)` and `RETURN CAST(170141183460469231731687303715884105728 AS INT128)` are bound
- **THEN** each fails with native's message for that value and target, recorded in the binder corpus

#### Scenario: No decimal TO function
- **WHEN** `RETURN to_decimal(1)` and `MATCH (n:T) RETURN to_int64(n.d)` are bound with `d` a `DECIMAL(18, 3)`
- **THEN** the first fails with native's message, and the second binds or fails exactly as native's overload selection does, both recorded in the binder corpus

### Requirement: Exact-type corpus entries
The binder corpus SHALL contain a schema with `DECIMAL` properties of precisions 4, 9, 18 and 38 and with `INT128` and `UINT128` properties, and natively captured entries for every exact-numeric binding behavior of this change: literals, type names, implicit casts and common types, arithmetic result types, explicit casts and folding failures, aggregates, and typed parameters.

#### Scenario: Corpus covers the exact types
- **WHEN** the binder corpus check runs
- **THEN** it fails if any listed category has no entry, and every entry's binding matches its native capture
