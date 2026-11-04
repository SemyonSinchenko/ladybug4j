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
- **WHEN** a read query uses a `CASE` expression, arithmetic, a parameter, or an `EXISTS` subquery
- **THEN** parsing fails with a feature identifier for that expression kind and the expression's span

#### Scenario: Unsupported query structure
- **WHEN** a read query uses `OPTIONAL MATCH`, `WITH`, `UNION`, `UNWIND`, in-query `CALL`, a named path, or a variable-length relationship
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts

## ADDED Requirements

### Requirement: Pinned list expression transformation
The parser SHALL transform list literals, extraction, colon and dot-dot slices, IN and lambda function arguments according to the pinned native transformer, preserving child order, raw names and spans. Missing list entries SHALL become null arguments. It SHALL use the existing grammar without accepting bracket-comprehension syntax absent from that grammar.

#### Scenario: List literal holes
- **WHEN** `RETURN [1,,3]` or `RETURN []` is parsed
- **THEN** its LIST_CREATION arguments are respectively 1, null, 3 and no arguments, with native raw names and original spans

#### Scenario: Native operator lowering
- **WHEN** `RETURN 2 IN [1,2], [1,2][-1], [1,2][:]` is parsed
- **THEN** the expressions lower to LIST_CONTAINS(list, element), LIST_EXTRACT(list, index), and LIST_SLICE(list, 1, -1), preserving native argument order

#### Scenario: Lambda syntax
- **WHEN** `RETURN list_transform([1,2], x -> x), list_filter([1,2], x -> x > 1)` is parsed
- **THEN** each lambda records its parameter names and expression body with source spans, without treating its text as executable code

#### Scenario: No invented comprehension syntax
- **WHEN** `RETURN [x IN [1,2] | x]` is parsed
- **THEN** it fails according to the pinned grammar rather than being accepted as a new syntax extension
