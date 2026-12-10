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
- **WHEN** a read query uses a factorial or a bitwise operator
- **THEN** parsing fails with a feature identifier for that expression kind and the expression's span

#### Scenario: Unsupported query structure
- **WHEN** a read query uses `UNION`, `UNWIND`, or in-query `CALL`, including inside a `WITH` query part, an `OPTIONAL MATCH` pattern or a subquery pattern
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Join hint on an optional match
- **WHEN** an `OPTIONAL MATCH` clause carries a join hint
- **THEN** parsing fails with the same join-hint feature identifier and span as for a hinted `MATCH`

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts

## REMOVED Requirements

### Requirement: Unsupported syntax categories
**Reason**: Change 152 transforms the shortest-path kinds, the only member of the pattern category; the requirement is replaced by "Unsupported syntax category diagnostics", which has no pattern category.
**Migration**: None.

## ADDED Requirements

### Requirement: Unsupported syntax category diagnostics
`UnsupportedSyntaxException` SHALL report the first unsupported construct in source order, with the diagnostic ID of its category: statements (every non-`QUERY` statement type, `EXPLAIN`, `PROFILE`) → `LBJ-parser-unsupported-statements`; clauses → `LBJ-parser-unsupported-clauses`; expression identifiers including `INVALID_UNICODE_ESCAPE` → `LBJ-parser-unsupported-expressions`. Retired identifiers and their stable codes, including `RECURSIVE_RELATIONSHIP` (61), SHALL NOT be reused.

#### Scenario: Category diagnostic
- **WHEN** `BEGIN TRANSACTION` is parsed
- **THEN** it fails with identifier `TRANSACTION`, diagnostic `LBJ-parser-unsupported-statements`, and the statement's span


### Requirement: Shortest-path relationship transformation
Every shortest-path kind native parses SHALL transform as a recursive relationship: `* SHORTEST`, `* ALL SHORTEST`, `* WSHORTEST(key)` and `* ALL WSHORTEST(key)`, with native's bound defaults and recursive comprehension. A weighted kind SHALL carry the property key inside the parentheses as its weight property, as native `weightPropertyName`.

#### Scenario: Every shortest kind transforms
- **WHEN** `MATCH (a)-[e* SHORTEST 1..3]->(b)`, `ALL SHORTEST`, `WSHORTEST(w)` and `ALL WSHORTEST(w)` forms are parsed
- **THEN** each yields a relationship pattern of its native kind with bounds `1` and `3`, and the weighted ones carry the weight property `w`

#### Scenario: Native parse outcomes
- **WHEN** the parser compatibility corpus is checked against native `v0.22.1`
- **THEN** a `SHORTEST` and an `ALL WSHORTEST` query both parse, as native's oracle records
