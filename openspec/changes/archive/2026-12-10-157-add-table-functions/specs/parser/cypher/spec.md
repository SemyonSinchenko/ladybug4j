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
- **WHEN** a read query uses `LOAD FROM`, including inside a `WITH` query part
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Join hint on an optional match
- **WHEN** an `OPTIONAL MATCH` clause carries a join hint
- **THEN** parsing fails with the same join-hint feature identifier and span as for a hinted `MATCH`

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts

## ADDED Requirements

### Requirement: In-query CALL transforms
An in-query `CALL` reading clause SHALL transform into a call clause holding the function invocation, the optional `WHERE` predicate, and the `YIELD` items in order, each a column name with an optional alias, with the clause's source span. The unsupported-syntax code 44 (`IN_QUERY_CALL`) SHALL be retired. A standalone `CALL` statement SHALL keep failing as unsupported syntax.

#### Scenario: CALL with WHERE and YIELD
- **WHEN** `CALL table_info('Person') WHERE name <> 'ID' YIELD name AS n, type RETURN n` is parsed
- **THEN** the reading clause is a call of `table_info` with one argument, the predicate `name <> 'ID'`, and the yield items `name AS n` and `type`

#### Scenario: Bare CALL
- **WHEN** `CALL show_tables() RETURN name` is parsed
- **THEN** the call clause has no predicate and no yield items
