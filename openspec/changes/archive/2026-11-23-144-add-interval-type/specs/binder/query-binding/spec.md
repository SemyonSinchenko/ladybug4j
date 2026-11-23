# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark logical types
The binder SHALL type expressions with `INTERNAL_ID`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL(p, s)`, `DOUBLE`, `FLOAT`, `STRING`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL`, and `BOOLEAN`, each with nullability. `DATE` values SHALL use the native physical form (signed 32-bit days since 1970-01-01). Timestamp values SHALL use the native physical form (a signed 64-bit count since 1970-01-01 00:00:00 UTC in the type's unit). `INTERVAL` values SHALL use the native physical form (signed 32-bit months, signed 32-bit days, signed 64-bit microseconds). A `SERIAL` property SHALL bind with type `SERIAL`, not `INT64`. A `DECIMAL` property SHALL bind with its declared precision and scale.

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

#### Scenario: Timestamp property types
- **WHEN** `p.creationDate` and properties declared `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` are returned
- **THEN** the result columns have the logical types `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ`, each with an `INT64` physical representation

#### Scenario: TIMESTAMP operation unsupported
- **WHEN** a query compares `p.creationDate` with any value
- **THEN** it no longer fails as unsupported: a `TIMESTAMP` value binds the `TIMESTAMP` comparison overload with no cast, and other values bind or fail as native's common-type rules decide, as the binder corpus records

#### Scenario: Other parsed literal types unsupported
- **WHEN** a query uses a `UINT128` literal in an expression
- **THEN** it no longer fails as unsupported: the literal binds as a `UINT128` constant, and the expression binds or fails as native's overload and common-type rules decide, as the binder corpus records

#### Scenario: Interval property type
- **WHEN** `MATCH (n:T) RETURN n.i` is bound over an `INTERVAL` property
- **THEN** the column has type `INTERVAL` and is nullable

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, to `INT128` constants when the value is outside the `INT64` range, or to `UINT128` constants when it is also outside the `INT128` range, as native `transformIntegerLiteral` does; decimal and exponent literals to `DOUBLE` constants holding the parser's value, as native `transformDoubleLiteral` does; `DATE` constants to their day count; timestamp constants to their count in the type's unit; `INTERVAL` constants to their months, days and microseconds; boolean and null literals to typed constants. An integer literal SHALL never take a narrower or unsigned type from its context, and a `DOUBLE` literal SHALL never become `FLOAT` or `DECIMAL` from its context; a constant cast to an integer, 128-bit, decimal, floating, `DATE`, timestamp or, from a string, `INTERVAL` type SHALL fold to a typed constant of that type. Literal unique names SHALL have the native `_<id>_<value>` form, with native's value text; the `<id>` follows "Expression identity and unique names" and need not equal the number native allocates.

#### Scenario: Unicode string constant
- **WHEN** a `WHERE` compares a property with a multibyte string literal
- **THEN** the bound constant holds the exact UTF-8 bytes, encoding fact, and native hash, and no executable node holds a `String`

#### Scenario: Shared constant
- **WHEN** the same string literal occurs twice in one statement
- **THEN** both bound constants reference the same immutable pooled constant

#### Scenario: Integer literal beyond INT64
- **WHEN** `RETURN 9223372036854775808` and `RETURN -170141183460469231731687303715884105728` are bound
- **THEN** each item is an `INT128` constant holding the exact value, with the column name the binder corpus records and a unique name of the `_<id>_<value>` form with native's value text

#### Scenario: Integer literal beyond INT128
- **WHEN** `RETURN 170141183460469231731687303715884105728` and `RETURN 340282366920938463463374607431768211455` are bound
- **THEN** each item is a `UINT128` constant holding the exact value, with the column name the binder corpus records and a unique name of the `_<id>_<value>` form with native's value text

#### Scenario: Folded integer cast constant
- **WHEN** `RETURN CAST(200 AS UINT8) AS u` is bound
- **THEN** the item is a `UINT8` constant holding 200, with the column name `u`

#### Scenario: Double literals
- **WHEN** `RETURN 1.5, .5, 1e3, -2.5E-3, 1e400` is bound
- **THEN** each item is a `DOUBLE` constant holding the parser's value, the last one +inf, the column names equal the binder corpus captures, and each unique name has the `_<id>_<value>` form with native's value text

#### Scenario: Folded floating cast constant
- **WHEN** `RETURN CAST(1.5 AS FLOAT) AS f, CAST(2.5 AS INT8) AS i` is bound
- **THEN** the items are a `FLOAT` constant holding 1.5 and an `INT8` constant holding 2, with the column names `f` and `i`

#### Scenario: Folded decimal cast constant
- **WHEN** `RETURN CAST(1.375 AS DECIMAL(5, 2)) AS d, CAST(-7 AS DECIMAL(4, 1)) AS e` is bound
- **THEN** the items are a `DECIMAL(5, 2)` constant holding the scaled integer 138, rounded half away from zero, and a `DECIMAL(4, 1)` constant holding -70, with the column names `d` and `e`

#### Scenario: Folded timestamp cast constant
- **WHEN** `RETURN CAST(DATE('2020-01-02') AS TIMESTAMP_MS) AS t` is bound
- **THEN** the item is a `TIMESTAMP_MS` constant holding 1577923200000, with the column name `t`

#### Scenario: Folded interval constant
- **WHEN** `RETURN interval('1 day') AS a, CAST('2 hours' AS INTERVAL) AS b` is bound
- **THEN** both columns are typed `INTERVAL` constants holding (0, 1, 0) and (0, 0, 7200000000), and no row is evaluated to produce them

### Requirement: Implemented aggregate overloads
The binder SHALL bind `SUM` over every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`, `AVG` over the same types, and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `INTERVAL`, and `STRING`, each with and without `DISTINCT`, to overloads with the native `v0.22.1` result types: `INT128` for `SUM` over signed integers and `INT128`, `UINT128` for `SUM` over unsigned integers and `UINT128`, `DOUBLE` for `SUM` over the floating types, `DOUBLE` for `AVG`, and the argument type for `MIN` and `MAX`. Their results SHALL be nullable. `COUNT` SHALL also bind over `DECIMAL` arguments, which native rejects, through two overloads registered after native's, so a `COUNT` argument-mismatch message lists `DISTINCT (DECIMAL) -> INT64` and `(DECIMAL) -> INT64` after native's overloads. `COUNT` and `COUNT_STAR` results SHALL stay non-nullable.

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

#### Scenario: Timestamp aggregate types
- **WHEN** `MIN`, `MAX` and `COUNT` are bound over a property of each timestamp type, and `SUM` and `AVG` over a `TIMESTAMP` property
- **THEN** `MIN` and `MAX` have the property's type, `COUNT` has type `INT64`, and `SUM` and `AVG` fail with native's argument-mismatch message recorded in the binder corpus

#### Scenario: No native overload
- **WHEN** `SUM(p.firstName)` or `MIN(p)` is bound
- **THEN** binding fails with the native argument-mismatch message

#### Scenario: Native overload over a type that is not QUERY
- **WHEN** `SUM` or `MIN` is bound over an argument of a type whose support class is not `QUERY`
- **THEN** binding fails with the stable unsupported-types diagnostic

#### Scenario: Interval aggregate types
- **WHEN** `MIN(n.i)`, `MAX(DISTINCT n.i)`, `COUNT(n.i)`, `SUM(n.i)` and `AVG(n.i)` are bound over an `INTERVAL` property
- **THEN** `MIN` and `MAX` return a nullable `INTERVAL`, `COUNT` a non-nullable `INT64`, and `SUM` and `AVG` fail with native's `did not receive correct arguments` message

### Requirement: Value properties outside query support
A node or relationship value SHALL fail binding with `LBJ-binder-unsupported-types`, naming the variable, property and type, when any of its properties has a type outside top-level graph value admission, has the unmappable combined type `ANY`, or is declared by some bound table with a type different from the combined type, because that table's values would need a runtime cast.

#### Scenario: Unreadable property
- **WHEN** `MATCH (p:Person) RETURN p` is prepared over an in-memory schema whose `Person` has a `token UUID` property
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `p`, `token` and UUID, while `MATCH (p:Person) RETURN p.firstName` still binds

#### Scenario: Timestamp property is readable
- **WHEN** `MATCH (p:Person) RETURN p` is prepared over the benchmark schema, whose `Person` has a `creationDate TIMESTAMP` property
- **THEN** it binds, and the node value's fields include `creationDate` typed `TIMESTAMP`

#### Scenario: Property needing a cast
- **WHEN** `MATCH (n:P:M) RETURN n` is prepared where `P.name` is STRING and `M.name` is INT64
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `name`, because native's combined STRING type would cast `M`'s INT64 values

#### Scenario: Interval property is readable
- **WHEN** `MATCH (n:T) RETURN n` is bound over a table with an `INTERVAL` property
- **THEN** the node value binds with the `INTERVAL` field

### Requirement: Parameter binding
A parameter expression SHALL bind to a bound parameter whose type is the type of its supplied value: `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL` or `STRING`, or `ANY` for an untyped null. Its unique name and its unaliased column name SHALL be native's `$<name>`. Every occurrence of one name in a statement SHALL denote the same parameter, also inside `WITH` parts and subqueries.

#### Scenario: Typed parameter in a comparison
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an `INT64`
- **THEN** the comparison binds the `INT64` equality overload over the property and the parameter, with no cast

#### Scenario: Column name and type
- **WHEN** `RETURN $x, $x AS y` is bound with `x` as a `DATE`
- **THEN** the columns are `$x` and `y`, both typed `DATE`

#### Scenario: Narrow parameter widens to its context
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an `INT8`
- **THEN** the parameter keeps type `INT8` and the comparison binds over `CAST($id, INT64)`, as native does

#### Scenario: Floating parameter in an integer context
- **WHEN** `MATCH (a:Person) WHERE a.ID = $x RETURN a.ID` is bound with `x` as a `DOUBLE`
- **THEN** the comparison binds the `DOUBLE` overload over `CAST(a.ID, DOUBLE)` and the parameter, as native does

#### Scenario: Timestamp parameter in a comparison
- **WHEN** `MATCH (p:Person) WHERE p.creationDate > $t RETURN p.ID` is bound with `t` as a `TIMESTAMP_TZ`
- **THEN** the parameter keeps type `TIMESTAMP_TZ` and the comparison binds over `CAST($t, TIMESTAMP)`, as native does

#### Scenario: Untyped null takes its type from context
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an untyped null
- **THEN** the parameter takes type `INT64` from the comparison, as native's static cast of a null parameter does, and the query returns no rows

#### Scenario: Parameter inside a subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID = $id } RETURN a.ID` is bound with `id` as an `INT64`
- **THEN** the subquery's comparison refers to the same parameter as any other `$id` of the statement

#### Scenario: Ill-typed parameter
- **WHEN** a parameter's supplied type has no implicit cast to the type its context needs, as a `STRING` `id` in `RETURN [1, $id]` or a `BOOL` `id` in `a.ID = $id`
- **THEN** binding fails with native's message for that context, recorded in the binder corpus

#### Scenario: Parameter that needs a runtime cast
- **WHEN** a parameter's context needs a runtime cast outside the integer and floating types, as a `STRING` `id` in `a.ID = $id`, which native binds as a comparison over `CAST($id, INT64)`
- **THEN** binding fails with the unsupported-casts diagnostic, as the same context does with a literal

#### Scenario: Interval parameter
- **WHEN** `MATCH (n:T) WHERE n.i > $p RETURN n.i` is bound with `p` an `INTERVAL` value
- **THEN** the parameter has type `INTERVAL`, and the comparison resolves to the `INTERVAL` overload without a cast

### Requirement: Arithmetic overloads resolve as native does
`+`, `-`, `*`, `/`, `%`, `^` and `NEGATE` SHALL register every native `v0.22.1` overload in native order and resolve by native cast-cost matching. The overloads that other requirements of this capability and expression/scalar-engine name are implemented, and `*` also registers `(INTERVAL, INT64)` and `(INT64, INTERVAL)` after every native overload. A resolved overload that is not implemented SHALL fail with a stable unsupported diagnostic after its arguments are bound. A failed match SHALL fail with native's message, including native's `+` message when the string overload wins for non-string inputs.

#### Scenario: INT64 arithmetic
- **WHEN** `MATCH (p:Person) RETURN p.ID + 1, p.ID % 7, -p.ID` is bound
- **THEN** the columns are `INT64`, named `+(p.ID,1)`, `%(p.ID,7)` and `NEGATE(p.ID)` as native names them

#### Scenario: Unimplemented overloads
- **WHEN** `p.firstName + "x"`, `p.birthday + 1`, `p.ID ^ 2` and `p.ID + 9223372036854775808` are bound
- **THEN** each resolves the overload native resolves, then fails with a stable unsupported diagnostic, never with a native error and never by executing

#### Scenario: Mismatch messages
- **WHEN** `true - 1` and `true + 1` are bound
- **THEN** the first fails with native's `Function - did not receive correct arguments:` message and the second with native's `Cannot match a built-in function for given function +(BOOL,INT64).` message, each listing native's signatures

#### Scenario: Date difference is implemented
- **WHEN** `p.birthday - p.birthday` is bound
- **THEN** it resolves native's `(DATE, DATE) -> INT64` overload and is executable

## ADDED Requirements

### Requirement: INTERVAL literal conversion
`interval(s)` and `duration(s)` over a STRING constant SHALL fold at bind time with native `v0.22.1` `Interval::fromCString`, keeping native's column name `TO_INTERVAL(<text>)`. A null constant SHALL fold to a typed null. Malformed, negative or out-of-range text SHALL fail with native's message.

#### Scenario: Accepted spellings
- **WHEN** `interval('1 year 2 mons 3 days 04:05:06.5')` and `duration('1 day 2 hours')` are bound
- **THEN** they fold to (14, 3, 14706500000) and (0, 1, 7200000000), and print as `1 year 2 months 3 days 04:05:06.5` and `1 day 02:00:00`

#### Scenario: Negative text is rejected
- **WHEN** `interval('-1 day')` and `interval('1 day ago')` are bound
- **THEN** each fails with `Conversion exception: Error occurred during parsing interval. Given: "<text>".`, as native does

#### Scenario: Null argument
- **WHEN** `interval(NULL)` is bound
- **THEN** it is a null constant of type `INTERVAL`

### Requirement: Explicit INTERVAL casts
`CAST(<string constant> AS INTERVAL)` and `CAST(<constant interval> AS STRING)` SHALL fold at bind time with native's parser and formatter. A cast between `INTERVAL` and any type other than STRING SHALL fail with native's `Unsupported casting function` message. A non-constant cast between STRING and `INTERVAL` SHALL fail with `LBJ-binder-unsupported-casts` until change 145 implements it.

#### Scenario: Constant casts fold
- **WHEN** `CAST('1 day' AS INTERVAL)` and `CAST(interval('1 day') AS STRING)` are bound
- **THEN** they fold to an `INTERVAL` constant and to the STRING constant `1 day`

#### Scenario: Casts native does not define
- **WHEN** `CAST(1 AS INTERVAL)`, `CAST(date('2020-01-01') AS INTERVAL)` and `CAST(interval('1 day') AS INT64)` are bound
- **THEN** each fails with `Conversion exception: Unsupported casting function from <source> to <target>.`

#### Scenario: Run-time string casts stay unsupported
- **WHEN** `CAST(n.s AS INTERVAL)` and `CAST(n.i AS STRING)` are bound over non-constant values
- **THEN** each fails with `LBJ-binder-unsupported-casts` before execution

### Requirement: String constants compared with intervals
A comparison of an `INTERVAL` with a STRING constant SHALL fold the constant to `INTERVAL` at bind time and compare under the normalized rule of expression/scalar-engine. Text the parser rejects SHALL fail with native's message.

#### Scenario: Normalized comparison with text
- **WHEN** `interval('1 day') = '24 hours'` is evaluated
- **THEN** it is true, a recorded divergence from native `v0.22.1`, which answers false (corpus intent `beyond-native`, kind `defect`)

#### Scenario: Invalid text
- **WHEN** `interval('1 day') = 'x'` is bound
- **THEN** it fails with `Conversion exception: Error occurred during parsing interval. Given: "x".`

### Requirement: Interval operator overloads
`+` and `-` SHALL resolve native's overloads over `DATE`, `TIMESTAMP` and `INTERVAL`, and other timestamp units and `DATE` SHALL reach them through native's implicit casts. `DATE - DATE` SHALL return `INT64`, `TIMESTAMP - TIMESTAMP` SHALL return `INTERVAL`, and `/` SHALL accept `(INTERVAL, INT64)` only. Each SHALL select its own implementation, never integer subtraction.

#### Scenario: Result types
- **WHEN** `d + i`, `i + d`, `d - i`, `t + i`, `i + t`, `t - i`, `i + i`, `i - i`, `t - t`, `d - d` and `i / 2` are bound
- **THEN** the results are `DATE`, `DATE`, `DATE`, `TIMESTAMP`, `TIMESTAMP`, `TIMESTAMP`, `INTERVAL`, `INTERVAL`, `INTERVAL`, `INT64` and `INTERVAL`

#### Scenario: Other units cast to TIMESTAMP
- **WHEN** a `TIMESTAMP_NS`, `TIMESTAMP_MS`, `TIMESTAMP_SEC` or `TIMESTAMP_TZ` value is added to an interval or subtracted from a value of another timestamp type or from `DATE`
- **THEN** the operand is cast to `TIMESTAMP` as native does, so `TIMESTAMP_NS` loses its sub-microsecond digits, and the result type is that of the `TIMESTAMP` overload

#### Scenario: Native rejections stay
- **WHEN** `interval('1 day') - date('2020-01-01')`, `date('2020-01-01') + date('2020-01-01')`, `interval('1 day') / 1.5`, `interval('1 day') % 2`, `-interval('1 day')` are bound
- **THEN** each fails with native's binder message

#### Scenario: DATE and INT64 stay unimplemented
- **WHEN** `date('2020-01-01') + 1` is bound
- **THEN** it resolves native's overload and fails with a stable unsupported diagnostic until change 145 implements it

### Requirement: Interval multiplication overloads
`*` SHALL bind `(INTERVAL, INT64)` and `(INT64, INTERVAL)` to `INTERVAL`, registered after the native overloads, so overload ties keep their native outcome. These overloads are a recorded extension beyond native (corpus intent `beyond-native`, kind `binder-error`).

#### Scenario: Both operand orders
- **WHEN** `interval('1 day') * 2` and `2 * interval('1 day')` are bound
- **THEN** both return `INTERVAL`

#### Scenario: Null stays INT64
- **WHEN** `NULL * 2` is bound
- **THEN** it resolves the `INT64` overload, as native does

#### Scenario: No fractional factor
- **WHEN** `interval('1 day') * 1.5` is bound
- **THEN** it fails with a binder error

### Requirement: Interval corpus entries
The binder corpus SHALL hold captured entries for INTERVAL literals, casts, overloads, aggregates and parameters. A query native answers differently under the normalized rule SHALL use intent `beyond-native` with `native-failure: defect`, and a query native rejects but Ladybug4j binds SHALL use `native-failure: binder-error`.

#### Scenario: Corpus records the divergences
- **WHEN** the binder fixtures are regenerated
- **THEN** `interval('1 month') = interval('30 days')` is recorded as `beyond-native` of kind `defect` with native's outcome `bound`, `interval('1 day') * 2` as `beyond-native` of kind `binder-error`, and every other interval entry equals its native capture
