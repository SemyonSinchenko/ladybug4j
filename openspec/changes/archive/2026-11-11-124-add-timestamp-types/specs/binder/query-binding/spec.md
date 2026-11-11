# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark logical types
The binder SHALL type expressions with `INTERNAL_ID`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL(p, s)`, `DOUBLE`, `FLOAT`, `STRING`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, and `BOOLEAN`, each with nullability. `DATE` values SHALL use the native physical form (signed 32-bit days since 1970-01-01). Timestamp values SHALL use the native physical form (a signed 64-bit count since 1970-01-01 00:00:00 UTC in the type's unit). A `SERIAL` property SHALL bind with type `SERIAL`, not `INT64`. A `DECIMAL` property SHALL bind with its declared precision and scale.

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

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, to `INT128` constants when the value is outside the `INT64` range, or to `UINT128` constants when it is also outside the `INT128` range, as native `transformIntegerLiteral` does; decimal and exponent literals to `DOUBLE` constants holding the parser's value, as native `transformDoubleLiteral` does; `DATE` constants to their day count; timestamp constants to their count in the type's unit; boolean and null literals to typed constants. An integer literal SHALL never take a narrower or unsigned type from its context, and a `DOUBLE` literal SHALL never become `FLOAT` or `DECIMAL` from its context; a constant cast to an integer, 128-bit, decimal, floating, `DATE` or timestamp type SHALL fold to a typed constant of that type. Literal unique names SHALL follow the native `_<id>_<value>` form, with native's value text.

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

#### Scenario: Folded timestamp cast constant
- **WHEN** `RETURN CAST(DATE('2020-01-02') AS TIMESTAMP_MS) AS t` is bound
- **THEN** the item is a `TIMESTAMP_MS` constant holding 1577923200000, with the column name `t`

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`XOR`, `STARTS WITH`, `ENDS WITH`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions this change excludes, a simple `CASE` with a null-literal WHEN value); `LBJ-binder-unsupported-casts` (runtime casts other than casts among the integer, 128-bit, decimal and floating types and casts among `DATE` and the timestamp types, non-constant `DATE`, non-constant STRING to a timestamp type); `LBJ-binder-unsupported-types` (node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound over an in-memory schema whose `Person` has a `UUID` property `token`
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `token` and UUID, because the path's node values include `Person`'s UUID property, and never with `LBJ-binder-recursive-path`

#### Scenario: Cast outside the integer types
- **WHEN** `RETURN CAST('1' AS INT8)`, `RETURN CAST(1 AS STRING)`, `RETURN CAST('1.5' AS DOUBLE)`, `RETURN CAST(1.5 AS STRING)`, `RETURN to_double('1.5')`, `RETURN CAST('1.5' AS DECIMAL(4, 1))` or `RETURN to_int128('7')` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`, or with native's error where native rejects the cast at binding

#### Scenario: Timestamp casts that stay unsupported
- **WHEN** `MATCH (p:Person) RETURN CAST(p.firstName AS TIMESTAMP)`, `MATCH (p:Person) RETURN timestamp(p.firstName)` or `MATCH (p:Person) RETURN CAST(p.creationDate AS STRING)` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

### Requirement: Implemented aggregate overloads
The binder SHALL bind `SUM` over every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`, `AVG` over the same types, and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, and `STRING`, each with and without `DISTINCT`, to overloads with the native `v0.22.1` result types: `INT128` for `SUM` over signed integers and `INT128`, `UINT128` for `SUM` over unsigned integers and `UINT128`, `DOUBLE` for `SUM` over the floating types, `DOUBLE` for `AVG`, and the argument type for `MIN` and `MAX`. Their results SHALL be nullable. `COUNT` SHALL also bind over `DECIMAL` arguments, which native rejects, through two overloads registered after native's, so a `COUNT` argument-mismatch message lists `DISTINCT (DECIMAL) -> INT64` and `(DECIMAL) -> INT64` after native's overloads. `COUNT` and `COUNT_STAR` results SHALL stay non-nullable.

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

### Requirement: Parameter binding
A parameter expression SHALL bind to a bound parameter whose type is the type of its supplied value: `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ` or `STRING`, or `ANY` for an untyped null. Its unique name and its unaliased column name SHALL be native's `$<name>`. Every occurrence of one name in a statement SHALL denote the same parameter, also inside `WITH` parts and subqueries.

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

## ADDED Requirements

### Requirement: TIMESTAMP literal conversion
`TIMESTAMP(<string constant>)`, and `CAST(<string constant> AS T)` or `CAST(<string constant>, 'T')` for each timestamp type `T`, SHALL be converted at bind time into a constant of that type by native `v0.22.1`'s timestamp parser. For `TIMESTAMP` the parser SHALL ignore a UTC offset in the text; for the other four types it SHALL apply it. Strings native rejects MUST fail with native's conversion message. The folded constant keeps native's column name of the original call.

#### Scenario: Window literal
- **WHEN** `RETURN timestamp('2024-06-01 00:00:00.000001')` is bound
- **THEN** the item is a `TIMESTAMP` constant holding 1717200000000001

#### Scenario: Offsets
- **WHEN** `RETURN timestamp('1970-01-01 00:00:00-10'), CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_TZ)` is bound
- **THEN** the items hold 0 and 36000000000, as the binder corpus records

#### Scenario: Native grammar
- **WHEN** `RETURN timestamp('2020/01/02T03:04:05.1234567Z'), CAST('2020-01-02' AS TIMESTAMP_SEC), CAST('1970-01-01 00:00:00.0046' AS TIMESTAMP_MS)` is bound
- **THEN** the items hold the values native's parser gives, extra fraction digits dropped and the MS value truncated toward zero, as the binder corpus records

#### Scenario: Invalid timestamp
- **WHEN** `RETURN timestamp('2020-01-01 24:00:00')` or `RETURN CAST('x' AS TIMESTAMP_NS)` is bound
- **THEN** binding fails with native's message `Error occurred during parsing TIMESTAMP. Given: "2020-01-01 24:00:00". Expected format: (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])`, or its `TIMESTAMP_NS` form, with native's exception prefix

### Requirement: String constants compared with timestamps
A STRING constant that a comparison casts to a timestamp type SHALL be converted at bind time by the same parser and offset rule, keeping native's name `CAST(<text>, <type>)`. Native keeps that cast at run time, so invalid text fails earlier than in native.

#### Scenario: String constant compared with a timestamp
- **WHEN** `MATCH (p:Person) WHERE p.creationDate >= '2012-01-01' RETURN p.ID` is bound
- **THEN** the string constant folds to a `TIMESTAMP` constant by the same parser, and the comparison binds the `TIMESTAMP` overload with no remaining cast

#### Scenario: Invalid string constant compared with a timestamp
- **WHEN** `MATCH (p:Person) WHERE p.creationDate > 'x' RETURN p.ID` is bound
- **THEN** binding fails with native's `TIMESTAMP` conversion message for `x`, earlier than native, which keeps the comparison's cast of the constant at run time and fails only on the first evaluated row; a binder unit test pins the failure

### Requirement: Timestamp implicit casts and common types
Implicit casts SHALL follow native's cost table: `DATE` and each of `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` cast to `TIMESTAMP` at cost 120, and `TIMESTAMP` casts implicitly to no temporal type. The common type of two temporal types SHALL be native's: the target of a defined implicit cast, otherwise the later of `DATE`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP`, `TIMESTAMP_TZ`, `TIMESTAMP_NS`.

#### Scenario: Mixed comparisons
- **WHEN** a `DATE` property is compared with a `TIMESTAMP` property, a `TIMESTAMP_NS` property with a `TIMESTAMP` property, a `TIMESTAMP_SEC` property with a `TIMESTAMP_MS` property, and a `DATE` property with a `TIMESTAMP_TZ` property
- **THEN** they bind over the common types `TIMESTAMP`, `TIMESTAMP`, `TIMESTAMP_MS` and `TIMESTAMP_TZ`, with casts on the operands of the other type, as the binder corpus records

#### Scenario: Timestamp against a number
- **WHEN** a `TIMESTAMP` property is compared with an `INT64` property
- **THEN** binding fails with `Type Mismatch: Cannot compare types TIMESTAMP and INT64`

### Requirement: Explicit timestamp casts
`CAST(x AS T)` and `CAST(x, 'T')` SHALL bind between any two of `DATE` and the five timestamp types, with native's result types and names. The type names `TIMESTAMP_S` and `TIMESTAMP_SEC` SHALL denote the same type. A cast between a temporal type and a numeric type SHALL fail with native's `Unsupported casting function from <a> to <b>.` message. A constant argument SHALL fold at binding, and an overflow SHALL fail with native's message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.ts AS DATE), CAST(n.ns AS TIMESTAMP_MS), CAST(n.d, 'TIMESTAMP_S')` is bound
- **THEN** the items are typed `DATE`, `TIMESTAMP_MS` and `TIMESTAMP_SEC`, with native's column names

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(CAST('2262-04-12' AS TIMESTAMP) AS TIMESTAMP_NS)` is bound
- **THEN** binding fails with the overflow message `Value 9223372800000000 * 1000 is not within INT64 range.` and the overflow exception prefix, beyond native, which binds the wrapped value `1677-09-21 00:25:26.290449`; a binder unit test pins the failure, and the expression fixture records native's wrapped value with the `beyond-native` intent

#### Scenario: No numeric cast
- **WHEN** `MATCH (n:T) RETURN CAST(n.ts AS INT64)` is bound
- **THEN** binding fails with `Unsupported casting function from TIMESTAMP to INT64.`

### Requirement: Timestamp corpus entries
The binder corpus SHALL contain a schema with properties of `DATE` and of each timestamp type, and natively captured entries for every timestamp binding behavior of this change: type names, literal conversion with each grammar branch and offset rule, implicit casts and common types, explicit casts and folding failures, comparisons, aggregates, and typed parameters.

#### Scenario: Corpus covers the timestamp types
- **WHEN** the binder corpus check runs
- **THEN** it fails if any listed category has no entry, and every entry's binding matches its native capture
