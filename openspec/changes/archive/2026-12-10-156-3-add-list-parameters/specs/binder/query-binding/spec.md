## MODIFIED Requirements

### Requirement: Parameter binding
A parameter expression SHALL bind to a bound parameter whose type is the type of its supplied value: `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL`, `STRING`, `BLOB`, `UUID`, a list typed as native `lbug_value_create_list` types it (change 156.3: a list's element type is the maximum of its elements' types, where `STRING` absorbs any other type at that list, `INT64` widens to `DOUBLE`, and a list whose leaf type stays unknown is a list of `STRING`), or `ANY` for an untyped null. Its unique name and its unaliased column name SHALL be native's `$<name>`. Every occurrence of one name in a statement SHALL denote the same parameter, also inside `WITH` parts and subqueries.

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

#### Scenario: List parameter
- **WHEN** `UNWIND $p AS x RETURN x` is bound with `p` as the list `[1, null, 3]`, and `RETURN $p` with `[2.5, "a", true, 7]`
- **THEN** `x` is an `INT64` column of 1, null and 3, and `$p` is a `STRING[]` of `2.500000`, `a`, `True` and `7`

### Requirement: UNWIND binds
An unwind clause SHALL bind as native `bindUnwindClause`: an `ARRAY` expression is cast to its list, a null literal unwinds as a `STRING` list, and any other expression that is not a list fails with `Binder exception: <expr> has data type <type> but LIST was expected.` A list whose element type holds `ANY` SHALL be cast as native's `purgeAny(type, STRING)`. The alias SHALL be a new variable of the element type, and an alias already in scope fails with `Binder exception: Variable <alias> already exists.` A query part with an unwind SHALL keep its match clauses unmerged, as native's match rewriter does. An untyped null parameter, which native unwinds as `ANY`, and a list of nodes or relationships, which native binds as query nodes, SHALL fail with the unsupported-types diagnostic. A list parameter value (change 156.3) unwinds like any list; an empty one is a list of `STRING` and gives no rows.

#### Scenario: Not a list
- **WHEN** `UNWIND 1 AS a RETURN a` is bound
- **THEN** it fails with `Binder exception: 1 has data type INT64 but LIST was expected.`

#### Scenario: Alias in scope
- **WHEN** `MATCH (a:N) UNWIND [1, 2] AS a RETURN a` is bound
- **THEN** it fails with `Binder exception: Variable a already exists.`
