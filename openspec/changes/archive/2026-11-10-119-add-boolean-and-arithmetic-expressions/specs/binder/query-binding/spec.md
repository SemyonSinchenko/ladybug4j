# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark functions and operators
The registry SHALL implement `EQUALS`, `NOT_EQUALS`, `LESS_THAN`, `LESS_THAN_EQUALS`, `GREATER_THAN`, `GREATER_THAN_EQUALS` for the supported types (`INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`), three-valued `AND`, three-valued `OR`, three-valued `NOT`, `CONTAINS`, `IS_NULL`, `IS_NOT_NULL`, the `INT64` overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE`, `DATE` string conversion, `COUNT`, `COUNT(DISTINCT)`, and `COUNT_STAR`, each with a scalar implementation matching native semantics. Other parsed operators MUST fail as explicit unsupported features.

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

### Requirement: Nullability rules
Nullability SHALL never change native typing. Properties and null literals are nullable; pattern internal IDs, non-null literals, `IS_NULL`, `IS_NOT_NULL`, `COUNT`, `COUNT_STAR`, and `EXISTS` and `COUNT` subqueries are not; comparisons, `CONTAINS`, `TO_DATE`, `AND`, `OR`, `NOT` and arithmetic are nullable when an input is; a `CASE` is nullable when any THEN or the ELSE is nullable or the ELSE is missing. A node or relationship first bound by an `OPTIONAL_MATCH` clause, its value, and its internal ID SHALL be nullable, and SHALL stay nullable in later clauses and parts that carry it.

#### Scenario: Count is non-null
- **WHEN** `MATCH (p:Person) RETURN COUNT(p.ID) > 0 AS liked, COUNT(*)` is bound
- **THEN** the columns are `liked:BOOL, COUNT_STAR():INT64` and `COUNT_STAR()` is non-nullable

#### Scenario: Optional variables are nullable
- **WHEN** `MATCH (a:Organisation) OPTIONAL MATCH (a)-[:organisationIsLocatedIn]->(b:Place) RETURN a, b` is bound
- **THEN** the column types are unchanged, the internal ID and value of `a` are non-nullable, and the internal ID and value of `b` are nullable

#### Scenario: Subqueries are non-null
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN EXISTS { MATCH (b)-[:knows]->(c:Person) }, COUNT { MATCH (b)-[:knows]->(c:Person) }` is bound
- **THEN** both columns are non-nullable, although `b` is nullable

#### Scenario: Null tests and CASE
- **WHEN** `MATCH (p:Person) RETURN p.ID IS NULL, CASE WHEN p.ID > 1 THEN 1 ELSE 0 END, CASE WHEN p.ID > 1 THEN 1 END` is bound
- **THEN** the first two columns are non-nullable and the third is nullable

### Requirement: Bind-time constant folding
Constant expressions SHALL fold at bind time through the scalar functions, consuming one unique-name ID for the folded literal, which keeps the original rendering as its alias. Before folding, the binder SHALL simplify as native `simplifyExpression` does: `AND`, `OR` and `NOT` with non-null Boolean literal operands, `CASE` alternatives with literal WHENs, and the arithmetic identities `x+0`, `0+x`, `x-0`, `x*1`, `1*x` and `x/1` when the result type equals the survivor's. A simplified-away operand SHALL NOT be evaluated. A folding error SHALL fail binding with the native message.

#### Scenario: Folded columns
- **WHEN** `RETURN "abc" CONTAINS "b" AS found, 1 < 2, true AND NULL` is bound
- **THEN** the columns are `found:BOOL, LESS_THAN(1,2):BOOL, :BOOL`

#### Scenario: OR and NOT simplification
- **WHEN** `MATCH (p:Person) RETURN p.ID > 1 OR true, false OR p.ID > 1, NOT NOT p.ID > 1, NOT true` is bound
- **THEN** each column has the expression, type and name native `v0.22.1` binds for it

#### Scenario: Simplified operand is not evaluated
- **WHEN** `MATCH (p:Person) WHERE p.ID / 0 = 1 OR true RETURN p.ID` is executed
- **THEN** no division error is raised, as in native

#### Scenario: Arithmetic identity
- **WHEN** `MATCH (p:Person) RETURN p.ID + 0, p.ID * 1, p.ID * 0` is bound
- **THEN** the first two bind to the property `p.ID` with the original renderings as aliases, and the third stays a multiplication

#### Scenario: Folding error
- **WHEN** `RETURN 1 / 0` and `RETURN 9223372036854775807 + 1` are bound
- **THEN** binding fails with native's `Runtime exception: Divide by zero.` and `Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.`

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`XOR`, `STARTS WITH`, `ENDS WITH`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions this change excludes, a simple `CASE` with a null-literal WHEN value); `LBJ-binder-unsupported-literals` (DOUBLE, INT128, UINT128); `LBJ-binder-unsupported-casts` (implicit runtime casts, non-constant `DATE`); `LBJ-binder-unsupported-types` (`TIMESTAMP` operations, node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound over the benchmark schema
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `creationDate` and TIMESTAMP, because the path's node values include `Person`'s TIMESTAMP property, and never with `LBJ-binder-recursive-path`

### Requirement: Lexical list lambda binding
LIST_TRANSFORM and LIST_FILTER SHALL bind their lambda parameters to the input child type in a temporary lexical scope, with native arity checks. Captured outer expressions SHALL remain in the parent domain. LIST_FILTER SHALL require a BOOL body; LIST_TRANSFORM SHALL return LIST of the body's complete admitted type. A parameter name already in scope SHALL be rejected, as native does. Scope SHALL restore after success or failure.

#### Scenario: Captured outer value
- **WHEN** `MATCH (n:T) RETURN list_filter(n.values, x -> x > n.threshold)` is bound with INT64 list and threshold properties
- **THEN** x denotes the list element, n.threshold denotes the current parent row and no lambda variable escapes into subsequent projections

#### Scenario: Nested lambda reusing a parameter name
- **WHEN** a nested list-transform lambda reuses its enclosing lambda's parameter name, as in `RETURN list_transform([[1]], x -> list_transform(x, x -> x))`
- **THEN** binding fails with native's `Binder exception: Variable x already exists.` and the binder scope is restored as before the outer lambda

#### Scenario: Unsupported body remains unsupported
- **WHEN** a lambda body needs parameters or another not-yet-implemented construct
- **THEN** it fails with that construct's existing stable diagnostic instead of extending a later change's scope

#### Scenario: Arithmetic lambda body
- **WHEN** `RETURN list_transform([1, 2, NULL], x -> x * 2 + 1)` is bound and executed
- **THEN** it returns `[3, 5, NULL]` typed `LIST(INT64)`

### Requirement: Path variables bind for length
A named path SHALL bind its variable to a path over the element's nodes and relationships. `length` SHALL bind as native's rewrite: a recursive relationship gives its INT64 path length, and a path gives its fixed relationship count plus its recursive lengths, combined with the `INT64` `+` overload in native order.

#### Scenario: Length of a variable-length path
- **WHEN** `MATCH p = (a:Person)-[:knows*1..3]->(b:Person) RETURN length(p), count(*)` is bound
- **THEN** `length(p)` binds to the recursive relationship's INT64 length and the column name equals the one native `v0.22.1` reports

#### Scenario: Length of a fixed path
- **WHEN** `MATCH p = (a:Person)-[:knows]->(b:Person) RETURN length(p)` is bound
- **THEN** `length(p)` binds to the INT64 literal 1

#### Scenario: Length that needs addition
- **WHEN** `length(p)` is bound for a path with one fixed and one recursive relationship, and for a path with two recursive relationships
- **THEN** each binds to `+` expressions over the fixed count and the recursive lengths, with the expression shape and column name native `v0.22.1` reports

#### Scenario: Length of something else
- **WHEN** `length(a.firstName)` is bound
- **THEN** binding fails with the native function-signature mismatch message captured from `v0.22.1` (`Function LENGTH did not receive correct arguments:` with actual `(STRING)` and expected `(RECURSIVE_REL)`), because native's only `LENGTH` overload takes `RECURSIVE_REL`

## ADDED Requirements

### Requirement: OR and IS NULL bind as native does
`OR` SHALL bind as native `bindBooleanExpression` does: each operand goes through the implicit cast to `BOOL`, the type is `BOOL`, and the unique name is `OR(` left `,` right `)`. `IS NULL` SHALL bind as native `bindNullOperatorExpression` does, as `IS_NULL` over its operand with an untyped null retyped to `BOOL`.

#### Scenario: OR over comparisons
- **WHEN** `MATCH (p:Person) WHERE p.ID = 1 OR p.ID = 2 RETURN p.ID` is bound
- **THEN** the predicate is an `OR` function expression of type `BOOL` over both comparisons, named as native names it

#### Scenario: OR over a non-Boolean operand
- **WHEN** `MATCH (p:Person) RETURN p.ID OR true` is bound
- **THEN** binding fails with native's `Expression p.ID has data type INT64 but expected BOOL. Implicit cast is not supported.` message

#### Scenario: IS NULL column name
- **WHEN** `MATCH (p:Person) RETURN p.ID IS NULL` is bound
- **THEN** the column is `IS_NULL(p.ID):BOOL`, as native names it

### Requirement: Arithmetic overloads resolve as native does
`+`, `-`, `*`, `/`, `%`, `^` and `NEGATE` SHALL register every native `v0.22.1` overload in native order and resolve by native cast-cost matching. Only the `INT64` overloads of `+ - * / %` and `NEGATE` are implemented. A resolved overload that is not implemented SHALL fail with a stable unsupported diagnostic after its arguments are bound. A failed match SHALL fail with native's message, including native's `+` message when the string overload wins for non-string inputs.

#### Scenario: INT64 arithmetic
- **WHEN** `MATCH (p:Person) RETURN p.ID + 1, p.ID % 7, -p.ID` is bound
- **THEN** the columns are `INT64`, named `+(p.ID,1)`, `%(p.ID,7)` and `NEGATE(p.ID)` as native names them

#### Scenario: Unimplemented overloads
- **WHEN** `p.firstName + "x"`, `p.birthday + 1`, `p.birthday - p.birthday`, `p.ID ^ 2` and `p.ID + 9223372036854775808` are bound
- **THEN** each resolves the overload native resolves, then fails with a stable unsupported diagnostic, never with a native error and never by executing

#### Scenario: Mismatch messages
- **WHEN** `true - 1` and `true + 1` are bound
- **THEN** the first fails with native's `Function - did not receive correct arguments:` message and the second with native's `Cannot match a built-in function for given function +(BOOL,INT64).` message, each listing native's signatures

### Requirement: CASE binds as native does
`CASE` SHALL bind as native `bindCaseExpression` does: the result type from native data-type combination over the THENs and the ELSE, falling back to the last THEN's type; a missing ELSE as a null of the result type; each searched WHEN cast to `BOOL`; each simple WHEN value cast to the operand's type and compared with `EQUALS`; and unique names consumed in native order.

#### Scenario: Result type with a null branch
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN 1 ELSE NULL END` is bound
- **THEN** the column type is `INT64` and the column name equals native's

#### Scenario: Asymmetric result types
- **WHEN** `CASE WHEN p.ID > 1 THEN 'a' ELSE 1 END` and `CASE WHEN p.ID > 1 THEN 1 ELSE 'a' END` are bound
- **THEN** the first is typed `STRING` as native types it, or fails with the unsupported-cast diagnostic where native's cast of the ELSE happens at runtime, and the second fails with native's `Expression a has data type STRING but expected INT64. Implicit cast is not supported.` message

#### Scenario: Simple form
- **WHEN** `MATCH (p:Person) RETURN CASE p.ID WHEN 1 THEN 'one' WHEN 2 THEN 'two' END` is bound
- **THEN** each alternative's condition is `EQUALS(p.ID, <value>)`, the type is `STRING`, and the column name equals native's

#### Scenario: Unique names
- **WHEN** a statement with a `CASE` followed by a literal is bound
- **THEN** every unique name, including the literal's, equals the one native assigns

### Requirement: A null WHEN value in a simple CASE is rejected
A simple `CASE` whose WHEN value is a null literal SHALL fail with `LBJ-binder-unsupported-expressions` after its children bind. This is a recorded divergence from native `v0.22.1`, which rewrites that WHEN as `IS_NULL(NULL)` and so selects it for every row.

#### Scenario: Null WHEN value
- **WHEN** `MATCH (p:Person) RETURN CASE p.ID WHEN NULL THEN 'n' ELSE 'e' END` is bound
- **THEN** binding fails with `LBJ-binder-unsupported-expressions` naming the null WHEN value

#### Scenario: Searched null WHEN is not rejected
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN NULL THEN 'n' ELSE 'e' END` is bound
- **THEN** it binds, and native simplification drops the null alternative
