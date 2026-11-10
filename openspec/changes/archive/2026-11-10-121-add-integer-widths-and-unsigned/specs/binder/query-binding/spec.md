# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark logical types
The binder SHALL type expressions with `INTERNAL_ID`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `STRING`, `DATE`, and `BOOLEAN`, each with nullability. `DATE` values SHALL use the native physical form (signed 32-bit days since 1970-01-01). A `SERIAL` property SHALL bind with type `SERIAL`, not `INT64`. `TIMESTAMP` properties SHALL bind with their type, but every expression operation on them MUST fail as an explicit unsupported feature.

#### Scenario: DATE property type
- **WHEN** `p.birthday` is bound
- **THEN** its logical type is `DATE` with an `INT32` physical representation

#### Scenario: Integer-width property types
- **WHEN** properties declared `INT8`, `UINT16`, `UINT64` and `SERIAL` are returned
- **THEN** the result columns have those logical types, with physical types of the same width and `INT64` for `SERIAL`

#### Scenario: TIMESTAMP operation unsupported
- **WHEN** a query compares `p.creationDate` with any value
- **THEN** binding fails with the stable unsupported-feature diagnostic before planning

#### Scenario: Other parsed literal types unsupported
- **WHEN** a query uses a `DOUBLE` or `UINT128` literal in an expression
- **THEN** binding fails with the stable unsupported-feature diagnostic unless native rules would reject it first

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, or to `INT128` constants when the value is outside the `INT64` range, as native `transformIntegerLiteral` does; `DATE` constants to their day count; boolean and null literals to typed constants. An integer literal SHALL never take a narrower or unsigned type from its context; a constant cast to an integer type SHALL fold to a typed constant of that type. Literal unique names SHALL follow the native `_<id>_<value>` form.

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

### Requirement: Benchmark functions and operators
The registry SHALL implement `EQUALS`, `NOT_EQUALS`, `LESS_THAN`, `LESS_THAN_EQUALS`, `GREATER_THAN`, `GREATER_THAN_EQUALS` for the supported types (`INTERNAL_ID`, `BOOL`, every integer type from `INT8` to `UINT64` and `SERIAL`, `STRING`, `DATE`), three-valued `AND`, three-valued `OR`, three-valued `NOT`, `CONTAINS`, `IS_NULL`, `IS_NOT_NULL`, the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over each of those integer types, the integer casts, `DATE` string conversion, `COUNT`, `COUNT(DISTINCT)`, and `COUNT_STAR`, each with a scalar implementation matching native semantics. Other parsed operators MUST fail as explicit unsupported features.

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

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`XOR`, `STARTS WITH`, `ENDS WITH`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions this change excludes, a simple `CASE` with a null-literal WHEN value); `LBJ-binder-unsupported-literals` (DOUBLE, INT128, UINT128); `LBJ-binder-unsupported-casts` (runtime casts other than casts between integer types, non-constant `DATE`); `LBJ-binder-unsupported-types` (`TIMESTAMP` operations, node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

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
- **WHEN** `RETURN CAST('1' AS INT8)`, `RETURN CAST(1 AS STRING)`, `RETURN CAST(1 AS DOUBLE)` or `RETURN CAST(1 AS INT128)` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`, or with native's error where native rejects the cast at binding

### Requirement: Implemented aggregate overloads
The binder SHALL bind `SUM` over `INT64`, `INT32`, `INT16`, `INT8` and `SERIAL`, `AVG` over every integer type from `INT8` to `UINT64` and `SERIAL`, and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DATE`, and `STRING`, each with and without `DISTINCT`, to overloads with the native `v0.22.1` result types: `INT128` for `SUM`, `DOUBLE` for `AVG`, and the argument type for `MIN` and `MAX`. Their results SHALL be nullable. `COUNT` and `COUNT_STAR` results SHALL stay non-nullable.

#### Scenario: Result types and nullability
- **WHEN** `RETURN SUM(p.ID), AVG(p.ID), MIN(p.birthday), MAX(p.firstName), COUNT(p.ID)` is bound over `MATCH (p:Person)`
- **THEN** the item types are `INT128`, `DOUBLE`, `DATE`, `STRING`, and `INT64`, and only `COUNT` is non-nullable

#### Scenario: Integer-width aggregate types
- **WHEN** `SUM`, `AVG`, `MIN` and `MAX` are bound over an `INT8` property, and `AVG`, `MIN` and `MAX` over a `UINT64` property
- **THEN** the item types are `INT128`, `DOUBLE`, `INT8`, `INT8`, `DOUBLE`, `UINT64` and `UINT64`

#### Scenario: SUM over an unsigned type
- **WHEN** `SUM` is bound over a `UINT8`, `UINT16`, `UINT32` or `UINT64` argument
- **THEN** binding fails with the stable unsupported-types diagnostic naming the native `UINT128` result type, because `UINT128` is not a query type

#### Scenario: No native overload
- **WHEN** `SUM(p.firstName)` or `MIN(p)` is bound
- **THEN** binding fails with the native argument-mismatch message

#### Scenario: Native overload over a type that is not QUERY
- **WHEN** `SUM` or `MIN` is bound over an argument of a type whose support class is not `QUERY`
- **THEN** binding fails with the stable unsupported-types diagnostic

### Requirement: Declared list function tranche
The binder SHALL implement the enumerated list function families and their native aliases with native overload order, arity, child-type resolution and result types. RANGE SHALL be limited to the integer types from `INT8` to `UINT64` and `SERIAL`. Native-valid unlisted functions or overloads SHALL retain their stable unsupported diagnostic; a missing native overload SHALL retain the native mismatch diagnostic.

#### Scenario: Registered function families
- **WHEN** the implemented list families are enumerated
- **THEN** they include LIST_CREATION, ARRAY_VALUE, SIZE/CARDINALITY, LIST_EXTRACT/LIST_ELEMENT, LIST_SLICE/ARRAY_SLICE, LIST_CONTAINS/LIST_HAS/ARRAY_CONTAINS/ARRAY_HAS, LIST_POSITION/LIST_INDEXOF/ARRAY_POSITION/ARRAY_INDEXOF, LIST_CONCAT/LIST_CAT/ARRAY_CONCAT/ARRAY_CAT, LIST_APPEND/ARRAY_APPEND/ARRAY_PUSH_BACK, LIST_PREPEND/ARRAY_PREPEND/ARRAY_PUSH_FRONT, LIST_REVERSE, RANGE, LIST_TRANSFORM and LIST_FILTER, with only native overloads over admitted types

#### Scenario: Range overloads
- **WHEN** RANGE is called with two or three INT64 arguments
- **THEN** it binds as LIST(INT64)

#### Scenario: Range over other integer widths
- **WHEN** RANGE is called with two or three arguments of one integer type `T` other than `INT64`, as in `RANGE(CAST(1 AS UINT8), CAST(5 AS UINT8))`
- **THEN** it binds as native does, with the result type recorded in the binder corpus, and returns native's values; RANGE over `INT128` keeps its unsupported status

#### Scenario: Element and slice result types
- **WHEN** extraction and slicing are bound over LIST(INT64) and ARRAY(STRING,2)
- **THEN** extraction returns the child type and slicing returns LIST of that child type, preserving native overloads

#### Scenario: Unsupported list additions
- **WHEN** LIST_REDUCE, LIST_SORT, COLLECT or an array numerical function is requested
- **THEN** it fails through its existing unsupported category without being advertised as implemented

### Requirement: Declared struct, map and union function tranche
The binder SHALL implement `STRUCT_PACK`, `STRUCT_EXTRACT`, `MAP`, `MAP_EXTRACT`/`ELEMENT_AT`, `MAP_KEYS`, `MAP_VALUES`, `SIZE`/`CARDINALITY` over MAP, `UNION_VALUE`, `UNION_TAG` and `UNION_EXTRACT` with native overloads, arity, result types and bind errors. Other native-valid functions or overloads SHALL keep their stable unsupported diagnostic.

#### Scenario: Struct packing names
- **WHEN** `RETURN struct_pack(a := 1, b := 2)`, `RETURN struct_pack(1)` and `RETURN {a: 1, a: 2}` are prepared
- **THEN** the first returns `STRUCT(a INT64, b INT64)`, the second fails with `Cannot infer field name for 1.` and the third with `Found duplicate field a in STRUCT.`

#### Scenario: Map function types
- **WHEN** `MAP_EXTRACT`, `MAP_KEYS`, `MAP_VALUES` and `SIZE` are bound over `MAP(STRING, INT64)`
- **THEN** they return `INT64[]`, `STRING[]`, `INT64[]` and `INT64`, and `map_extract(map([1],[2]), 'x')` fails at prepare with native's `Runtime exception: Unmatched map key type and extract key type`

#### Scenario: Union function types
- **WHEN** `UNION_VALUE(5)`, `UNION_VALUE(k := 'z')`, `UNION_TAG` and `UNION_EXTRACT(u, 'y')` are bound over `UNION(x INT64, y STRING)` values
- **THEN** they return `UNION( INT64)` (one member with an empty name), `UNION(k STRING)`, `STRING` and `STRING`; `union_value(a := 1, b := 2)` fails with native's argument-mismatch message

#### Scenario: Union tag extraction
- **WHEN** `UNION_EXTRACT(u, 'tag')` is bound and executed over `UNION(x INT64, y STRING)` values
- **THEN** it returns native's `UINT16` result with the values native returns, recorded in the binder corpus

#### Scenario: Arguments native cannot resolve
- **WHEN** an untyped `NULL` is the struct, map or union argument of one of these functions, or the key argument of `MAP_EXTRACT`
- **THEN** binding either succeeds with the native result or, where pinned native `v0.22.1` crashes or reports an internal error, fails deterministically with the stable unsupported diagnostic recorded in the binder corpus

### Requirement: Parameter binding
A parameter expression SHALL bind to a bound parameter whose type is the type of its supplied value: `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DATE` or `STRING`, or `ANY` for an untyped null. Its unique name and its unaliased column name SHALL be native's `$<name>`. Every occurrence of one name in a statement SHALL denote the same parameter, also inside `WITH` parts and subqueries.

#### Scenario: Typed parameter in a comparison
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an `INT64`
- **THEN** the comparison binds the `INT64` equality overload over the property and the parameter, with no cast

#### Scenario: Column name and type
- **WHEN** `RETURN $x, $x AS y` is bound with `x` as a `DATE`
- **THEN** the columns are `$x` and `y`, both typed `DATE`

#### Scenario: Narrow parameter widens to its context
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an `INT8`
- **THEN** the parameter keeps type `INT8` and the comparison binds over `CAST($id, INT64)`, as native does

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
- **WHEN** a parameter's context needs a runtime cast outside the integer types, as a `STRING` `id` in `a.ID = $id`, which native binds as a comparison over `CAST($id, INT64)`
- **THEN** binding fails with the unsupported-casts diagnostic, as the same context does with a literal

## ADDED Requirements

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
- **THEN** the native common type is `INT128`, and binding fails with the stable unsupported-types diagnostic naming `INT128`, because `INT128` is a result-only type

### Requirement: Integer arithmetic result types follow native overload selection
Arithmetic over two different integer types SHALL bind the overload native selects by summed cast cost and registration order, so its result type equals native's, including the `SERIAL` overload that native selects when a narrower integer meets an `INT64`. Identity simplification SHALL apply only when the result type equals the operand type, as native does.

#### Scenario: Narrow plus INT64
- **WHEN** `MATCH (n:T) RETURN n.i8 + 1, n.u32 * 2, n.i16 + n.i8` is bound
- **THEN** each item's type and column name equal the native capture recorded in the binder corpus

#### Scenario: Identity over a narrow type
- **WHEN** `MATCH (n:T) RETURN n.i8 + 0` is bound
- **THEN** the expression is simplified only if native's result type for it is `INT8`, and its column name equals native's

### Requirement: Explicit integer casts
`CAST(x AS T)`, `CAST(x, 'T')` and the functions `TO_INT8`, `TO_INT16`, `TO_INT32`, `TO_INT64`, `TO_UINT8`, `TO_UINT16`, `TO_UINT32`, `TO_UINT64` and `TO_SERIAL` SHALL bind when the source and the target are integer types from `INT8` to `UINT64` or `SERIAL`, with native result types and names. A cast to the source's own type SHALL bind as native does. A constant argument SHALL fold at binding, and a value outside the target range SHALL fail with native's overflow message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.id AS INT8), to_uint16(n.i8)` is bound
- **THEN** the items are typed `INT8` and `UINT16` with native's column names

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(300 AS INT8)` and `RETURN CAST(-1 AS UINT32)` are bound
- **THEN** binding fails with `Overflow exception: Value 300 is not within INT8 range` and `Overflow exception: Value -1 is not within UINT32 range`, as native does

#### Scenario: Unknown type name
- **WHEN** `RETURN CAST(1 AS TINYINT)` is bound
- **THEN** binding fails with native's message for an unknown type name

### Requirement: Integer-width corpus entries
The binder corpus SHALL pin, against native `v0.22.1` over a schema with a property of every integer type and a `SERIAL` primary key: column names and types of each property, of each implicit-cast comparison, of mixed-width arithmetic, of explicit casts and `TO_*` functions, of the aggregates over each width, of RANGE over each width and of `UNION_EXTRACT(u, 'tag')`; native folding errors of out-of-range casts; and each typed parameter bind (`INT8` to `UINT64`) through the C API.

#### Scenario: Native integer captures
- **WHEN** the binder corpus test runs
- **THEN** every integer-width entry's names, types and values or errors equal the native captures, and entries Ladybug4j rejects name their stable unsupported diagnostic
