## MODIFIED Requirements

### Requirement: Benchmark functions and operators
The registry SHALL implement `EQUALS`, `NOT_EQUALS`, `LESS_THAN`, `LESS_THAN_EQUALS`, `GREATER_THAN`, `GREATER_THAN_EQUALS` for the supported types (`INTERNAL_ID`, `BOOL`, every integer type from `INT8` to `UINT64` and `SERIAL`, `DOUBLE`, `FLOAT`, `STRING`, `DATE`), three-valued `AND`, three-valued `OR`, three-valued `NOT`, `CONTAINS`, the string functions of the requirement "String functions" in `function/byte-strings`, `IS_NULL`, `IS_NOT_NULL`, the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over each of those integer and floating types, `^` over `DOUBLE`, the casts between integer and floating types, `DATE` string conversion, `COUNT`, `COUNT(DISTINCT)`, and `COUNT_STAR`, each with a scalar implementation matching native semantics. Other parsed operators MUST fail as explicit unsupported features.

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
- **WHEN** a parsed query uses `XOR`
- **THEN** binding fails with the stable unsupported-feature diagnostic naming the operator

#### Scenario: STARTS WITH and ENDS WITH bind to their functions
- **WHEN** `MATCH (p:Person) WHERE p.firstName STARTS WITH "A" AND p.firstName ENDS WITH "n" RETURN p.ID` is bound
- **THEN** the predicate's conjuncts are the `STARTS_WITH` and `ENDS_WITH` functions over `STRING`, typed `BOOL`, as native lowers the operators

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

### Requirement: Registry version pinning
Comparisons and `COUNT` SHALL register every native overload, with overloads over unsupported types marked `UNIMPLEMENTED`. A committed native function-name list SHALL separate natively known functions (`LBJ-function-unsupported-builtin`) from unknown ones (native catalog message). `FunctionRegistry.VERSION` SHALL be pinned together with a fingerprint of every descriptor, every rewrite function set, and the name list, so any registry change fails the build until the version changes. Verifying the name list MUST NOT need the `ladybug/` checkout.

#### Scenario: Known but unsupported function
- **WHEN** `MATCH (p:Person) RETURN regexp_matches(p.firstName, "A.*")` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin`

#### Scenario: Unbumped change
- **WHEN** a descriptor or a rewrite function set changes without a version bump
- **THEN** `./gradlew check` fails

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`XOR`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions of "Subquery exclusions", a simple `CASE` with a null-literal WHEN value); `LBJ-binder-unsupported-casts` (runtime casts other than casts among the integer, 128-bit, decimal and floating types and casts among `DATE` and the timestamp types, non-constant `DATE`, non-constant STRING to a timestamp type); `LBJ-binder-unsupported-types` (node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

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
