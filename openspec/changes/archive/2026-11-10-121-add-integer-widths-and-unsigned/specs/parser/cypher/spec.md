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
- **WHEN** a read query uses a factorial or a bitwise operator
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

### Requirement: Cast transformation
`CAST(x AS <type>)` and `CAST(x, y)` SHALL parse to a function expression named `CAST`, as native `transformFunctionInvocation` does. For the `AS` form the second child SHALL be a `STRING` literal holding native's type-name text of the data type; for the comma form the children SHALL be the two parsed arguments. The raw name SHALL be the whole invocation text as native takes it.

#### Scenario: Cast with AS
- **WHEN** `RETURN CAST(1 AS INT8)` is parsed
- **THEN** the item is a function expression `CAST` with the children `1` and the `STRING` literal `INT8`, and its raw name equals native's

#### Scenario: Cast with a type-name argument
- **WHEN** `RETURN CAST(1, 'UINT16')` is parsed
- **THEN** the item is a function expression `CAST` with the children `1` and the `STRING` literal `UINT16`

#### Scenario: Nested type name
- **WHEN** `RETURN CAST([1] AS INT8[])` is parsed
- **THEN** the second child is the `STRING` literal of native's rendering of the list type, and binding decides whether the cast is supported

### Requirement: Retired cast syntax code
The unsupported-syntax entry `CAST` (code 88) SHALL be removed and its code retired, not reused. The parser corpus SHALL pin the accepted cast shapes in place of the rejection.

#### Scenario: Retired code
- **WHEN** the unsupported-syntax entries are listed
- **THEN** no entry is named `CAST`, and no entry uses code 88

#### Scenario: Corpus pins accepted casts
- **WHEN** the parser corpus runs
- **THEN** its `CAST ... AS` and comma-form entries parse, and no entry expects a cast rejection
