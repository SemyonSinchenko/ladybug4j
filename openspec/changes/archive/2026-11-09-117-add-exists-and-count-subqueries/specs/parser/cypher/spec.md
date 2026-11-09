# Spec Delta

## MODIFIED Requirements

### Requirement: Unsupported syntax fails with source location
Input the grammar accepts but whose construct is not yet transformed (a `PLACEHOLDER` or excluded `PARTIAL` support entry) SHALL fail with the stable unsupported-feature diagnostic naming a parser feature identifier and the exact source span of the unsupported construct. Writes, DDL, transactions, and other non-query statements MUST NOT be reinterpreted, dropped, or partially parsed.

#### Scenario: Write clause is not ignored
- **WHEN** `MATCH (a:Person) SET a.x = 1 RETURN a` is parsed
- **THEN** parsing fails with the unsupported-feature diagnostic for updating clauses and the span of `SET a.x = 1`

#### Scenario: Unsupported statement kind
- **WHEN** `CREATE NODE TABLE T(id INT64, PRIMARY KEY(id))`, `BEGIN TRANSACTION`, or `COPY T FROM 'x.csv'` is parsed
- **THEN** parsing fails with a feature identifier for that statement type and the statement's span

#### Scenario: Unsupported expression
- **WHEN** a read query uses a `CASE` expression, arithmetic, or a parameter
- **THEN** parsing fails with a feature identifier for that expression kind and the expression's span

#### Scenario: Unsupported query structure
- **WHEN** a read query uses `UNION`, `UNWIND`, in-query `CALL`, or a `SHORTEST`, `ALL SHORTEST`, `WSHORTEST` or `ALL WSHORTEST` relationship, including inside a `WITH` query part, an `OPTIONAL MATCH` pattern or a subquery pattern
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Join hint on an optional match
- **WHEN** an `OPTIONAL MATCH` clause carries a join hint
- **THEN** parsing fails with the same join-hint feature identifier and span as for a hinted `MATCH`

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts

## ADDED Requirements

### Requirement: Subquery expressions
`EXISTS { MATCH … }` and `COUNT { MATCH … }` SHALL become a subquery expression, as native `transformExistCountSubquery` builds it: its subquery type (`COUNT` code 1, `EXISTS` code 2), its pattern elements, its optional WHERE, its span, and its raw name, the source text of the subquery. It SHALL be allowed wherever an atom is.

#### Scenario: Exists subquery in a WHERE
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN a.ID` is parsed
- **THEN** the WHERE is a subquery expression of type `EXISTS` with one pattern element and the WHERE `b.ID > 3`, where it previously failed with `LBJ-parser-unsupported-expressions`

#### Scenario: Count subquery in a projection
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n` is parsed
- **THEN** the second projection item is a subquery expression of type `COUNT` aliased `n`, whose raw name is the subquery's source text

#### Scenario: Several pattern parts
- **WHEN** a subquery's pattern lists two comma-separated pattern parts
- **THEN** the subquery expression holds both pattern elements in source order

#### Scenario: Nested subquery
- **WHEN** a subquery's WHERE contains another `EXISTS` subquery
- **THEN** the inner subquery is an expression inside the outer subquery's WHERE

#### Scenario: Short form is a syntax error
- **WHEN** `MATCH (a:Person) WHERE EXISTS { (a)-[:knows]->(b) } RETURN a.ID` is parsed
- **THEN** it fails with the native syntax diagnostic, because the pinned grammar requires `MATCH` inside the braces

#### Scenario: Join hint inside a subquery
- **WHEN** a subquery carries a join hint
- **THEN** parsing fails with the same join-hint feature identifier as for a hinted `MATCH`, with the hint's span

### Requirement: Pattern expressions become exists subqueries
A pattern expression, a node pattern followed by at least one relationship chain in expression position, SHALL become a subquery expression of type `EXISTS` with that single pattern element and no WHERE, as native `transformPathPattern` does. `NOT` before it SHALL wrap the subquery expression.

#### Scenario: Negated pattern expression
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN a.ID` is parsed
- **THEN** the WHERE is a `NOT` operator over a subquery expression of type `EXISTS` holding the pattern `(b)-[:knows]->(a)` and no WHERE

#### Scenario: Plain pattern expression
- **WHEN** `MATCH (a:Person) WHERE (a)-[:knows]->() RETURN a.ID` is parsed
- **THEN** the WHERE is a subquery expression of type `EXISTS`, where it previously failed with `LBJ-parser-unsupported-expressions`

### Requirement: Retired subquery syntax codes
The unsupported-syntax entries `SUBQUERY` (code 90) and `PATTERN_EXPRESSION` (code 91) SHALL be removed and their codes retired, not reused. The parser corpus SHALL pin the accepted subquery and pattern-expression shapes in place of their rejections.

#### Scenario: Retired codes
- **WHEN** the unsupported-syntax entries are listed
- **THEN** no entry is named `SUBQUERY` or `PATTERN_EXPRESSION`, and no entry uses code 90 or 91

#### Scenario: Corpus pins accepted shapes
- **WHEN** the parser corpus runs
- **THEN** its exists, count, nested, negated and plain pattern-expression entries parse to the committed AST, and no entry expects a subquery rejection
