# Spec Delta

## ADDED Requirements

### Requirement: Query parts and WITH
The parser SHALL transform each `iC_QueryPart` of a multi-part query into a query part, in source order, that holds its reading clauses, its `WITH` projection body, and its optional `WITH … WHERE` expression, as native `transformWith` does. The final single-part query SHALL keep its reading clauses and `RETURN`. Raw names and spans SHALL follow the pinned transformer.

#### Scenario: Two parts
- **WHEN** `MATCH (a:Person) WITH a, a.ID AS id WHERE id > 1 MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is parsed
- **THEN** the single query has one query part with one match clause, a projection body of items `a` and `a.ID AS id`, and the WHERE expression `id > 1`, followed by one match clause and a return projection of `b.ID`

#### Scenario: Projection modifiers in WITH
- **WHEN** `MATCH (a:Person) WITH DISTINCT a.ID AS id ORDER BY id DESC SKIP 1 LIMIT 2 RETURN id` is parsed
- **THEN** the query part's projection body is distinct with one item, one descending order key `id`, skip INT64 `1` and limit INT64 `2`

#### Scenario: Several WITH parts
- **WHEN** a query has three `WITH` clauses before its `RETURN`
- **THEN** it has three query parts in source order

#### Scenario: Unaliased WITH item is syntax
- **WHEN** `MATCH (a:Person) WITH a.ID RETURN 1` is parsed
- **THEN** parsing succeeds and the item has no alias; the native alias error is the binder's

#### Scenario: Query ending with WITH
- **WHEN** `MATCH (a:Person) WITH a` is parsed
- **THEN** it fails with the native syntax error recorded by the `v0.22.1` oracle in the syntax-error corpus

## MODIFIED Requirements

### Requirement: Projection modifiers
The parser SHALL transform `RETURN`, `RETURN DISTINCT`, aliases, `ORDER BY` with per-key `ASC`/`DESC`, `SKIP`, and `LIMIT` into the projection body, preserving item and key order. SKIP and LIMIT MUST stay parsed expressions, not evaluated by the parser. The star `*` of `RETURN *` and `WITH *`, alone or followed by further items, SHALL be recorded as a star item at its position with its span, as native `ExpressionType::STAR` is; the property star `a.*` MUST still fail as unsupported.

#### Scenario: Order by descending with limit
- **WHEN** benchmark query 11 is parsed
- **THEN** the projection body has two items, one order key `num_e` marked descending, and limit expression INT64 `1`

#### Scenario: Distinct projection
- **WHEN** benchmark query 5 is parsed
- **THEN** the projection body is marked distinct with two items and limit INT64 `10`

#### Scenario: Star projection is unsupported
- **WHEN** `MATCH (a:Person) RETURN *` or `MATCH (a:Person) WITH *, a.ID AS id RETURN *` is parsed
- **THEN** parsing succeeds, and each star is a star item with the span of its `*`, followed in the WITH by the aliased item `id`

#### Scenario: Property star stays unsupported
- **WHEN** `MATCH (a:Person) RETURN a.*` is parsed
- **THEN** parsing fails with the unsupported-feature diagnostic for star property lookup and the span of `.*`, as before this change

### Requirement: Unsupported syntax fails with source location
Input the grammar accepts but whose construct is not yet transformed (a `PLACEHOLDER` or excluded `PARTIAL` support entry) SHALL fail with the stable unsupported-feature diagnostic naming a parser feature identifier and the exact source span of the unsupported construct. Writes, DDL, transactions, and other non-query statements MUST NOT be reinterpreted, dropped, or partially parsed.

#### Scenario: Write clause is not ignored
- **WHEN** `MATCH (a:Person) SET a.x = 1 RETURN a` is parsed
- **THEN** parsing fails with the unsupported-feature diagnostic for updating clauses and the span of `SET a.x = 1`

#### Scenario: Unsupported statement kind
- **WHEN** `CREATE NODE TABLE T(id INT64, PRIMARY KEY(id))`, `BEGIN TRANSACTION`, or `COPY T FROM 'x.csv'` is parsed
- **THEN** parsing fails with a feature identifier for that statement type and the statement's span

#### Scenario: Unsupported expression
- **WHEN** a read query uses a `CASE` expression, arithmetic, a parameter, or an `EXISTS` subquery
- **THEN** parsing fails with a feature identifier for that expression kind and the expression's span

#### Scenario: Unsupported query structure
- **WHEN** a read query uses `OPTIONAL MATCH`, `UNION`, `UNWIND`, in-query `CALL`, or a `SHORTEST`, `ALL SHORTEST`, `WSHORTEST` or `ALL WSHORTEST` relationship, including inside a `WITH` query part
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts
