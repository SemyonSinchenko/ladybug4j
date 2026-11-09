# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark functions and operators
The registry SHALL implement `EQUALS`, `NOT_EQUALS`, `LESS_THAN`, `LESS_THAN_EQUALS`, `GREATER_THAN`, `GREATER_THAN_EQUALS` for the supported types (`INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`), three-valued `AND`, three-valued `NOT`, `CONTAINS`, `IS_NOT_NULL`, `DATE` string conversion, `COUNT`, `COUNT(DISTINCT)`, and `COUNT_STAR`, each with a scalar implementation matching native semantics. Other parsed operators MUST fail as explicit unsupported features.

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
- **WHEN** a parsed query uses `OR`, `XOR`, `IS NULL`, `STARTS WITH`, or `ENDS WITH`
- **THEN** binding fails with the stable unsupported-feature diagnostic naming the operator

#### Scenario: NOT binds as native does
- **WHEN** `MATCH (p:Person) WHERE NOT p.ID > 3 RETURN p.ID` is bound
- **THEN** the predicate is a `NOT` function expression of type `BOOL` over the comparison, its unique name is native's `NOT(` child name `)`, and it is nullable because the comparison is

#### Scenario: NOT over a non-Boolean operand
- **WHEN** `NOT` is applied to an operand that is not `BOOL`
- **THEN** the operand goes through the same implicit cast to `BOOL` as an `AND` operand, with the same native error or unsupported-cast diagnostic

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`OR`, `XOR`, `IS NULL`, `STARTS WITH`, `ENDS WITH`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions this change excludes); `LBJ-binder-unsupported-literals` (DOUBLE, INT128, UINT128); `LBJ-binder-unsupported-casts` (implicit runtime casts, non-constant `DATE`); `LBJ-binder-unsupported-types` (`TIMESTAMP` operations, node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound over the benchmark schema
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `creationDate` and TIMESTAMP, because the path's node values include `Person`'s TIMESTAMP property, and never with `LBJ-binder-recursive-path`

### Requirement: Nullability rules
Nullability SHALL never change native typing. Properties and null literals are nullable; pattern internal IDs, non-null literals, `IS_NOT_NULL`, `COUNT`, `COUNT_STAR`, and `EXISTS` and `COUNT` subqueries are not; comparisons, `CONTAINS`, `TO_DATE`, `AND`, and `NOT` are nullable when an input is. A node or relationship first bound by an `OPTIONAL_MATCH` clause, its value, and its internal ID SHALL be nullable, and SHALL stay nullable in later clauses and parts that carry it.

#### Scenario: Count is non-null
- **WHEN** `MATCH (p:Person) RETURN COUNT(p.ID) > 0 AS liked, COUNT(*)` is bound
- **THEN** the columns are `liked:BOOL, COUNT_STAR():INT64` and `COUNT_STAR()` is non-nullable

#### Scenario: Optional variables are nullable
- **WHEN** `MATCH (a:Organisation) OPTIONAL MATCH (a)-[:organisationIsLocatedIn]->(b:Place) RETURN a, b` is bound
- **THEN** the column types are unchanged, the internal ID and value of `a` are non-nullable, and the internal ID and value of `b` are nullable

#### Scenario: Subqueries are non-null
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN EXISTS { MATCH (b)-[:knows]->(c:Person) }, COUNT { MATCH (b)-[:knows]->(c:Person) }` is bound
- **THEN** both columns are non-nullable, although `b` is nullable

### Requirement: Unbound query shapes keep their stable codes
A parsed statement with more than one single query SHALL fail in the binder with the same `LBJ-parser-unsupported-syntax` diagnostic and syntax code that the parser uses for `UNION`. This covers statements built directly rather than parsed. The binder MUST NOT throw an untyped argument error for it. A statement with `WITH` query parts, `OPTIONAL_MATCH` clauses or subquery expressions SHALL bind.

#### Scenario: Hand-built WITH part
- **WHEN** a parsed statement containing one query part is constructed directly and bound
- **THEN** it binds to two parts exactly as the parsed text of the same query does

#### Scenario: Hand-built optional clause
- **WHEN** a parsed statement whose match clause has type `OPTIONAL_MATCH` is constructed directly and bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Hand-built subquery
- **WHEN** a parsed statement whose WHERE holds a directly constructed `EXISTS` subquery expression is bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Parsed rejections unchanged
- **WHEN** queries with `UNWIND` or `UNION` are parsed
- **THEN** each fails in the parser with the same diagnostic and syntax code as before this change

#### Scenario: Hand-built union
- **WHEN** a parsed statement with two single queries is constructed directly and bound
- **THEN** binding fails with `LBJ-parser-unsupported-syntax` carrying the `UNION` syntax code, and no bound statement is observable

## ADDED Requirements

### Requirement: Subquery expressions bind as native does
A subquery expression SHALL bind as native `bindSubqueryExpression` does: save the scope, bind the pattern, then the WHERE, then apply the self-loop and inline-property rewrites into the subquery's predicate, then restore the scope. Its type SHALL be `BOOL` for `EXISTS` and `INT64` for `COUNT`. It SHALL carry its query graph collection, its predicate, a `COUNT_STAR` aggregate, and a projection expression: that aggregate for `COUNT`, and that aggregate `> 0` for `EXISTS`.

#### Scenario: Exists subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN a.ID` is bound
- **THEN** the predicate is a `BOOL` subquery expression whose graph reuses `a`, whose predicate is `b.ID > 3`, and whose projection is `COUNT_STAR() > 0`

#### Scenario: Count subquery
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n` is bound
- **THEN** the column `n` is a non-nullable `INT64` subquery expression whose projection is its `COUNT_STAR` aggregate

#### Scenario: Pattern expression
- **WHEN** `MATCH (a:Person) WHERE (a)-[:knows]->(:Person {ID: 3}) RETURN a.ID` is bound
- **THEN** it binds as the equivalent `EXISTS` subquery, with the inline `EQUALS` as the subquery's predicate

#### Scenario: Unknown variable inside a subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE z.ID = 1 } RETURN a.ID` is bound
- **THEN** binding fails with `Variable z is not in scope.` and the span of `z`

### Requirement: Subquery scope
Variables in scope before a subquery SHALL be reused inside it, which makes them correlated. Variables a subquery introduces SHALL be visible only inside it, including in nested subqueries, and MUST NOT resolve after it. A nested subquery SHALL see the variables of every enclosing subquery.

#### Scenario: Inner variable does not leak
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) } RETURN b.ID` is bound
- **THEN** binding fails with `Variable b is not in scope.`

#### Scenario: Nested subquery sees the enclosing subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH (b)-[:knows]->(c:Person) WHERE c.ID <> a.ID } } RETURN a.ID` is bound
- **THEN** the inner subquery's graph reuses `b` of the outer subquery, and its predicate reads `a` of the query

### Requirement: Subquery names
A subquery expression's unique name SHALL be native's, built from its raw name, and its projection expression SHALL carry the same unique name. Unique-name counters SHALL be consumed in native order: the subquery, its `COUNT_STAR` aggregate, then, for `EXISTS`, the literal `0`. An unaliased projected subquery SHALL be named by its raw text, as native does.

#### Scenario: Native column name
- **WHEN** `MATCH (a:Person) RETURN EXISTS { MATCH (a)-[:knows]->(b:Person) }` is bound
- **THEN** the column name and type equal the binder corpus entry captured from native `v0.22.1`

### Requirement: Subquery exclusions
A subquery SHALL fail while binding, after its children bind so that a native error inside them takes precedence: with `LBJ-binder-unsupported-patterns` when it contains a recursive relationship or a named path; with `LBJ-binder-unsupported-expressions` when it appears in the WHERE of an `OPTIONAL_MATCH` clause, inside a lambda or quantifier body, or in an `ORDER BY` key that is not a projected column.

#### Scenario: Recursive relationship inside a subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows*1..2]->(b:Person) } RETURN a.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Subquery in an optional WHERE
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH (b)-[:knows]->(c:Person) } RETURN b.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-expressions`

#### Scenario: Subquery in an ORDER BY key
- **WHEN** `MATCH (a:Person) RETURN a.ID ORDER BY COUNT { MATCH (a)-[:knows]->(b:Person) }` is bound
- **THEN** it fails with `LBJ-binder-unsupported-expressions`, while ordering by the alias of a projected subquery binds

#### Scenario: Empty alias is not a pattern variable
- **WHEN** an anonymous node or relationship binds while the scope holds an unaliased projection item under the empty name, as in the `ORDER BY` query above
- **THEN** the pattern does not resolve to that item, unlike native `v0.22.1`, which fails with `Binder exception: a.ID has data type INT64 but REL was expected.`; Ladybug4j does not port that collision
