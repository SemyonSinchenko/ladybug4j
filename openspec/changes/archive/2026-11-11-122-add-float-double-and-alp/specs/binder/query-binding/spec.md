# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark logical types
The binder SHALL type expressions with `INTERNAL_ID`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `DOUBLE`, `FLOAT`, `STRING`, `DATE`, and `BOOLEAN`, each with nullability. `DATE` values SHALL use the native physical form (signed 32-bit days since 1970-01-01). A `SERIAL` property SHALL bind with type `SERIAL`, not `INT64`. `TIMESTAMP` properties SHALL bind with their type, but every expression operation on them MUST fail as an explicit unsupported feature.

#### Scenario: DATE property type
- **WHEN** `p.birthday` is bound
- **THEN** its logical type is `DATE` with an `INT32` physical representation

#### Scenario: Integer-width property types
- **WHEN** properties declared `INT8`, `UINT16`, `UINT64` and `SERIAL` are returned
- **THEN** the result columns have those logical types, with physical types of the same width and `INT64` for `SERIAL`

#### Scenario: Floating property types
- **WHEN** properties declared `FLOAT` and `DOUBLE` are returned
- **THEN** the result columns have those logical types, with the `FLOAT` and `DOUBLE` physical types

#### Scenario: TIMESTAMP operation unsupported
- **WHEN** a query compares `p.creationDate` with any value
- **THEN** binding fails with the stable unsupported-feature diagnostic before planning

#### Scenario: Other parsed literal types unsupported
- **WHEN** a query uses a `UINT128` literal in an expression
- **THEN** binding fails with the stable unsupported-feature diagnostic unless native rules would reject it first

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, or to `INT128` constants when the value is outside the `INT64` range, as native `transformIntegerLiteral` does; decimal and exponent literals to `DOUBLE` constants holding the parser's value, as native `transformDoubleLiteral` does; `DATE` constants to their day count; boolean and null literals to typed constants. An integer literal SHALL never take a narrower or unsigned type from its context, and a `DOUBLE` literal SHALL never become `FLOAT` from its context; a constant cast to an integer or floating type SHALL fold to a typed constant of that type. Literal unique names SHALL follow the native `_<id>_<value>` form, with native's value text.

#### Scenario: Unicode string constant
- **WHEN** a `WHERE` compares a property with a multibyte string literal
- **THEN** the bound constant holds the exact UTF-8 bytes, encoding fact, and native hash, and no executable node holds a `String`

#### Scenario: Shared constant
- **WHEN** the same string literal occurs twice in one statement
- **THEN** both bound constants reference the same immutable pooled constant

#### Scenario: Integer literal beyond INT64
- **WHEN** `RETURN 9223372036854775808` and `RETURN -170141183460469231731687303715884105728` are bound
- **THEN** each item is an `INT128` constant holding the exact value, named by the native rule

#### Scenario: Folded integer cast constant
- **WHEN** `RETURN CAST(200 AS UINT8) AS u` is bound
- **THEN** the item is a `UINT8` constant holding 200, with the column name `u`

#### Scenario: Double literals
- **WHEN** `RETURN 1.5, .5, 1e3, -2.5E-3, 1e400` is bound
- **THEN** each item is a `DOUBLE` constant holding the parser's value, the last one +inf, and the column names and unique names equal the binder corpus captures

#### Scenario: Folded floating cast constant
- **WHEN** `RETURN CAST(1.5 AS FLOAT) AS f, CAST(2.5 AS INT8) AS i` is bound
- **THEN** the items are a `FLOAT` constant holding 1.5 and an `INT8` constant holding 2, with the column names `f` and `i`

### Requirement: Benchmark functions and operators
The registry SHALL implement `EQUALS`, `NOT_EQUALS`, `LESS_THAN`, `LESS_THAN_EQUALS`, `GREATER_THAN`, `GREATER_THAN_EQUALS` for the supported types (`INTERNAL_ID`, `BOOL`, every integer type from `INT8` to `UINT64` and `SERIAL`, `DOUBLE`, `FLOAT`, `STRING`, `DATE`), three-valued `AND`, three-valued `OR`, three-valued `NOT`, `CONTAINS`, `IS_NULL`, `IS_NOT_NULL`, the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over each of those integer and floating types, `^` over `DOUBLE`, the casts between integer and floating types, `DATE` string conversion, `COUNT`, `COUNT(DISTINCT)`, and `COUNT_STAR`, each with a scalar implementation matching native semantics. Other parsed operators MUST fail as explicit unsupported features.

#### Scenario: Three-valued AND
- **WHEN** the `AND` implementation evaluates every combination of true, false, and null
- **THEN** false dominates, null results only when no operand is false, and true results only when both are true

#### Scenario: Comparison null propagation
- **WHEN** any comparison has a null operand
- **THEN** the result is null

#### Scenario: Aggregate result comparison
- **WHEN** benchmark query 21 binds `COUNT(p.ID) > 0`
- **THEN** it binds to `GREATER_THAN` over an `INT64` aggregate result and an `INT64` constant, typed `BOOLEAN`

#### Scenario: Unsupported operator
- **WHEN** a parsed query uses `XOR`, `STARTS WITH`, or `ENDS WITH`
- **THEN** binding fails with the stable unsupported-feature diagnostic naming the operator

#### Scenario: NOT binds as native does
- **WHEN** `MATCH (p:Person) WHERE NOT p.ID > 3 RETURN p.ID` is bound
- **THEN** the predicate is a `NOT` function expression of type `BOOL` over the comparison, its unique name is native's `NOT(` child name `)`, and it is nullable because the comparison is

#### Scenario: NOT over a non-Boolean operand
- **WHEN** `NOT` is applied to an operand that is not `BOOL`
- **THEN** the operand goes through the same implicit cast to `BOOL` as an `AND` operand, with the same native error or unsupported-cast diagnostic

#### Scenario: Integer-width overloads
- **WHEN** each comparison and arithmetic operator is bound with two operands of the same integer type, for every integer type from `INT8` to `UINT64`
- **THEN** it binds that type's overload with no cast, and arithmetic returns that type; over two `SERIAL` operands the bound overload and result type equal the binder corpus capture

#### Scenario: Floating overloads
- **WHEN** each comparison and arithmetic operator is bound with two `FLOAT` operands and with two `DOUBLE` operands
- **THEN** it binds that type's overload with no cast, and arithmetic returns that type

#### Scenario: Power
- **WHEN** `RETURN 2 ^ 3, n.f ^ 2` is bound with a `FLOAT` property `f`
- **THEN** each item binds the `DOUBLE` overload of `^` over operands cast to `DOUBLE` and is typed `DOUBLE`, with native's column names

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`XOR`, `STARTS WITH`, `ENDS WITH`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions this change excludes, a simple `CASE` with a null-literal WHEN value); `LBJ-binder-unsupported-literals` (INT128, UINT128); `LBJ-binder-unsupported-casts` (runtime casts other than casts between integer and floating types, non-constant `DATE`); `LBJ-binder-unsupported-types` (`TIMESTAMP` operations, node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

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
- **WHEN** `RETURN CAST('1' AS INT8)`, `RETURN CAST(1 AS STRING)`, `RETURN CAST('1.5' AS DOUBLE)`, `RETURN CAST(1.5 AS STRING)`, `RETURN to_double('1.5')` or `RETURN CAST(1 AS INT128)` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`, or with native's error where native rejects the cast at binding

### Requirement: Implemented aggregate overloads
The binder SHALL bind `SUM` over `INT64`, `INT32`, `INT16`, `INT8`, `SERIAL`, `DOUBLE` and `FLOAT`, `AVG` over every integer type from `INT8` to `UINT64`, `SERIAL`, `DOUBLE` and `FLOAT`, and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DOUBLE`, `FLOAT`, `DATE`, and `STRING`, each with and without `DISTINCT`, to overloads with the native `v0.22.1` result types: `INT128` for `SUM` over integers, `DOUBLE` for `SUM` over the floating types, `DOUBLE` for `AVG`, and the argument type for `MIN` and `MAX`. Their results SHALL be nullable. `COUNT` and `COUNT_STAR` results SHALL stay non-nullable.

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
- **WHEN** `SUM` is bound over a `UINT8`, `UINT16`, `UINT32` or `UINT64` argument
- **THEN** binding fails with the stable unsupported-types diagnostic naming the native `UINT128` result type, because `UINT128` is not a query type

#### Scenario: No native overload
- **WHEN** `SUM(p.firstName)` or `MIN(p)` is bound
- **THEN** binding fails with the native argument-mismatch message

#### Scenario: Native overload over a type that is not QUERY
- **WHEN** `SUM` or `MIN` is bound over an argument of a type whose support class is not `QUERY`
- **THEN** binding fails with the stable unsupported-types diagnostic

### Requirement: Parameter binding
A parameter expression SHALL bind to a bound parameter whose type is the type of its supplied value: `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE` or `STRING`, or `ANY` for an untyped null. Its unique name and its unaliased column name SHALL be native's `$<name>`. Every occurrence of one name in a statement SHALL denote the same parameter, also inside `WITH` parts and subqueries.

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

### Requirement: Floating implicit casts follow the native cost table
Implicit casts into `FLOAT` and `DOUBLE` SHALL follow native `v0.22.1` `getCastCost`: every integer type and `SERIAL` casts to both, `FLOAT` casts to `DOUBLE`, and no implicit cast leaves `DOUBLE` or goes from a floating type to an integer type. The common type of a floating and another numeric type SHALL be native's `tryGetMaxLogicalType` result, and each operand of a different type SHALL be wrapped in a runtime cast rendered as native renders it.

#### Scenario: Integer column compared with a double literal
- **WHEN** `MATCH (n:T) WHERE n.i64 > 1.5 RETURN n.i64` is bound with an `INT64` property `i64`
- **THEN** the comparison binds the `DOUBLE` overload over `CAST(n.i64, DOUBLE)` and the literal

#### Scenario: Integer meets FLOAT
- **WHEN** `MATCH (n:T) RETURN n.i64 + n.f, n.u64 = n.f` is bound with an `INT64` `i64`, a `UINT64` `u64` and a `FLOAT` `f`
- **THEN** both bind over `FLOAT` operands, as native's common type of an integer and `FLOAT` is `FLOAT`, and the sum is typed `FLOAT`

#### Scenario: FLOAT meets DOUBLE
- **WHEN** `MATCH (n:T) RETURN n.f * n.d, n.f < 0.5` is bound with a `FLOAT` `f` and a `DOUBLE` `d`
- **THEN** both bind over `CAST(n.f, DOUBLE)` and a `DOUBLE` operand, and the product is typed `DOUBLE`

#### Scenario: No implicit narrowing from floating types
- **WHEN** a `DOUBLE` value is passed where only an integer or `FLOAT` overload exists, as in `RANGE(1.5, 3)`
- **THEN** binding fails with native's message for that call, recorded in the binder corpus

### Requirement: Explicit floating casts
`CAST(x AS T)`, `CAST(x, 'T')`, `TO_FLOAT`, `TO_DOUBLE` and the integer `TO_*` functions SHALL bind, with native result types and names, when one of source and target is `FLOAT` or `DOUBLE` and the other is numeric other than `DECIMAL` and the 128-bit types. A constant argument SHALL fold at binding, an `INT128` constant included, and a value outside an integer target's range SHALL fail with native's overflow message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.d AS INT32), to_float(n.i8), CAST(n.f, 'DOUBLE')` is bound
- **THEN** the items are typed `INT32`, `FLOAT` and `DOUBLE` with native's column names

#### Scenario: Floating type names
- **WHEN** `CAST(1 AS REAL)`, `CAST(1 AS FLOAT4)` and `CAST(1, 'float8')` are bound
- **THEN** they resolve to `FLOAT`, `FLOAT` and `DOUBLE`, as native's type-name parser does

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(300.5 AS INT8)` and `RETURN CAST(-0.5 AS UINT32)` are bound
- **THEN** binding fails with native's overflow messages for those values and targets, recorded in the binder corpus

#### Scenario: Wide integer constant to a floating type
- **WHEN** `RETURN CAST(170141183460469231731687303715884105727 AS DOUBLE)` is bound
- **THEN** the item is a `DOUBLE` constant equal to native's conversion of that value

### Requirement: Floating-type corpus entries
The binder corpus SHALL pin, against native `v0.22.1` over a schema with `FLOAT`, `DOUBLE` and integer properties: column names, unique names and types of each floating property, of `DOUBLE` literals, of each implicit-cast comparison and of mixed arithmetic, of `^`, of explicit casts and `TO_FLOAT`/`TO_DOUBLE`, and of the aggregates over each floating type; native folding errors of out-of-range casts; and each typed `FLOAT` and `DOUBLE` parameter bind through the C API.

#### Scenario: Native floating captures
- **WHEN** the binder corpus test runs
- **THEN** every floating-type entry's names, types and values or errors equal the native captures, and entries Ladybug4j rejects name their stable unsupported diagnostic
