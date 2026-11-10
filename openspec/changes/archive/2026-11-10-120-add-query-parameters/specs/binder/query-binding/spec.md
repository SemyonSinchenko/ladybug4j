# Spec Delta

## MODIFIED Requirements

### Requirement: Projection, ordering, and limit
The bound projection SHALL record items, `DISTINCT`, order keys with direction, and `SKIP`/`LIMIT` as `INT64` literal values. `ORDER BY` SHALL resolve aliases and expressions under native `v0.22.1` scoping rules: after an aggregation or `DISTINCT`, an order key may name an aliased projection item by its alias or by its expression text. A `SKIP`/`LIMIT` that is neither a literal nor a parameter MUST fail with the native message; negative values MUST fail with the native message. A parameter `SKIP`/`LIMIT` SHALL bind to its supplied value under the same checks, with native's message for a value that cannot be evaluated as a row count.

#### Scenario: Order by alias
- **WHEN** benchmark query 17 binds `ORDER BY tag_count DESC LIMIT 1`
- **THEN** the order key is the `COUNT_STAR` aggregate, descending, and the limit is 1

#### Scenario: Distinct projection
- **WHEN** benchmark query 5 binds `RETURN DISTINCT p.firstName, p.lastName LIMIT 10`
- **THEN** the projection is distinct over two keys with limit 10

#### Scenario: Order by out of scope after aggregation
- **WHEN** a query returns only an aggregate and orders by a non-projected variable property
- **THEN** binding fails with the native out-of-scope message

#### Scenario: Order by the expression text of an aliased item
- **WHEN** a query binds `RETURN DISTINCT a.name AS n ORDER BY a.name`
- **THEN** binding succeeds, the order key is the projected item `n`, and the result equals the native `v0.22.1` result recorded in the binder fixture

#### Scenario: Parameter limit
- **WHEN** `MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT $n` is bound with `n` = 3 as `INT64`
- **THEN** the limit is 3

#### Scenario: Invalid parameter limit
- **WHEN** the same query is bound with `n` = -1, with `n` as a `STRING`, or with an untyped null `n`
- **THEN** binding fails with the native message recorded in the binder corpus for that value

### Requirement: Lexical list lambda binding
LIST_TRANSFORM and LIST_FILTER SHALL bind their lambda parameters to the input child type in a temporary lexical scope, with native arity checks. Captured outer expressions SHALL remain in the parent domain. LIST_FILTER SHALL require a BOOL body; LIST_TRANSFORM SHALL return LIST of the body's complete admitted type. A parameter name already in scope SHALL be rejected, as native does. Scope SHALL restore after success or failure.

#### Scenario: Captured outer value
- **WHEN** `MATCH (n:T) RETURN list_filter(n.values, x -> x > n.threshold)` is bound with INT64 list and threshold properties
- **THEN** x denotes the list element, n.threshold denotes the current parent row and no lambda variable escapes into subsequent projections

#### Scenario: Nested lambda reusing a parameter name
- **WHEN** a nested list-transform lambda reuses its enclosing lambda's parameter name, as in `RETURN list_transform([[1]], x -> list_transform(x, x -> x))`
- **THEN** binding fails with native's `Binder exception: Variable x already exists.` and the binder scope is restored as before the outer lambda

#### Scenario: Unsupported body remains unsupported
- **WHEN** a lambda body needs a not-yet-implemented construct
- **THEN** it fails with that construct's existing stable diagnostic instead of extending a later change's scope

#### Scenario: Arithmetic lambda body
- **WHEN** `RETURN list_transform([1, 2, NULL], x -> x * 2 + 1)` is bound and executed
- **THEN** it returns `[3, 5, NULL]` typed `LIST(INT64)`

#### Scenario: Query parameter in a lambda body
- **WHEN** `MATCH (n:T) RETURN list_filter(n.values, x -> x > $min)` is bound and executed with `min` as an `INT64`
- **THEN** `$min` binds as a query parameter, not a lambda variable, and every row is filtered by the supplied value

#### Scenario: Query parameter in a quantifier body
- **WHEN** `RETURN all(x IN [1, 2] WHERE x > $p)` is bound and executed with `p` = 0 as an `INT64`
- **THEN** it returns `true`; native `v0.22.1` fails on a parameter in any lambda or quantifier body with an internal assertion, and Ladybug4j binds it instead

## ADDED Requirements

### Requirement: Parameter binding
A parameter expression SHALL bind to a bound parameter whose type is the type of its supplied value: `BOOL`, `INT64`, `DATE` or `STRING`, or `ANY` for an untyped null. Its unique name and its unaliased column name SHALL be native's `$<name>`. Every occurrence of one name in a statement SHALL denote the same parameter, also inside `WITH` parts and subqueries.

#### Scenario: Typed parameter in a comparison
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an `INT64`
- **THEN** the comparison binds the `INT64` equality overload over the property and the parameter, with no cast

#### Scenario: Column name and type
- **WHEN** `RETURN $x, $x AS y` is bound with `x` as a `DATE`
- **THEN** the columns are `$x` and `y`, both typed `DATE`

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
- **WHEN** a parameter's context needs a runtime cast, as a `STRING` `id` in `a.ID = $id`, which native binds as a comparison over `CAST($id, INT64)`
- **THEN** binding fails with the unsupported-casts diagnostic, as the same context does with a literal

### Requirement: Parameters are never constant
A bound parameter SHALL NOT be a constant for folding, simplification or any rewrite that reads a value. Only `SKIP`/`LIMIT` read a parameter's value at binding. Except for those, the bound statement SHALL depend on parameter names and types only.

#### Scenario: No folding over a parameter
- **WHEN** `RETURN $a + 1` is bound with `a` = 1 as `INT64`
- **THEN** the projection is the `+` function over the parameter and the literal, with column name `+($a,1)`, not a folded literal

#### Scenario: No simplification over a parameter
- **WHEN** `MATCH (a:Person) WHERE $flag AND a.ID > 0 RETURN a.ID` is bound with `flag` = true as `BOOL`
- **THEN** the `AND` keeps both operands

#### Scenario: Binding is value independent
- **WHEN** one statement without parameter `SKIP`/`LIMIT` is bound twice with different values of the same types
- **THEN** the two bound statements are equal

### Requirement: Missing and unused parameters
A parameter without a supplied value SHALL fail binding with native's `Parameter <name> not found.` naming the first such parameter in source order. A supplied value that no parameter of the statement uses SHALL be ignored, as native does.

#### Scenario: Missing parameter
- **WHEN** `MATCH (a:Person) WHERE a.ID = $n RETURN a.ID` is bound without a value for `n`
- **THEN** binding fails with the message recorded in the binder corpus for native's `Parameter n not found.`

#### Scenario: Several missing parameters
- **WHEN** `RETURN $b, $a` is bound without values
- **THEN** the failure names `b`

#### Scenario: Unused value
- **WHEN** `RETURN $a` is bound with values for `a` and `z`
- **THEN** binding succeeds and `z` is ignored

### Requirement: Parameter corpus entries
The binder compatibility corpus SHALL hold entries that bind with parameter values, each value with its native type. The fixture generator SHALL pass them to the released `liblbug` through the C API's typed bind functions, and the corpus test SHALL bind them with the same values.

#### Scenario: Native parameter captures
- **WHEN** the binder corpus test runs the parameter entries
- **THEN** every column name, column type and error message equals the `v0.22.1` capture

### Requirement: Beyond-native corpus entries
A `beyond-native` corpus entry SHALL record a query on which native fails internally (a crash, an internal error or an assertion) while Ladybug4j binds it on purpose. The corpus test SHALL require it to bind, and unit tests SHALL pin its result.

#### Scenario: Beyond native
- **WHEN** the corpus test runs the entry for a parameter in a lambda body
- **THEN** the recorded native outcome is the internal assertion, and Ladybug4j binds the query
