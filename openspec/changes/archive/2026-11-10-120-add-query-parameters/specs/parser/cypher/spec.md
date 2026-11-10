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
- **WHEN** a read query uses a factorial, a bitwise operator, or a cast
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

### Requirement: Parameter expressions
A `$name` or `$<decimal integer>` atom SHALL parse to a parameter expression of native expression type `PARAMETER` (100). Its name SHALL be the raw text after `$`, exactly as native `transformParameterExpression` takes it: a backquoted name keeps its backquotes. Its raw name SHALL be the whole atom text, and its span SHALL cover the atom.

#### Scenario: Named parameter
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is parsed
- **THEN** the right operand of the comparison is a parameter expression named `id` with raw name `$id` and the span of `$id`

#### Scenario: Numbered parameter
- **WHEN** `RETURN $1 + 1` is parsed
- **THEN** the left operand of `+` is a parameter expression named `1`

#### Scenario: Backquoted name keeps its quotes
- **WHEN** ``RETURN $`my p` `` is parsed
- **THEN** the parameter expression is named `` `my p` ``, as native names it

#### Scenario: Parameter in a property map
- **WHEN** `MATCH (p:Person {ID: $id}) RETURN p.ID` is parsed
- **THEN** the inline property map holds a parameter expression for `ID`

#### Scenario: Parameter as a whole property map
- **WHEN** `MATCH (n $param) RETURN n` is parsed
- **THEN** parsing fails with the native syntax error recorded in the parser corpus, as the grammar rejects it
