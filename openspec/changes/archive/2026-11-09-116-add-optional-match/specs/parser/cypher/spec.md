# Spec Delta

## ADDED Requirements

### Requirement: Optional match clauses
`OPTIONAL MATCH` SHALL become a match clause of type `OPTIONAL_MATCH` (native code 1) with its pattern elements, its own WHERE and its span, in any query part and in any position among the reading clauses, as native `transformMatch` does. The parser SHALL NOT merge, reorder or drop reading clauses. Its unsupported-syntax entry SHALL be removed and its code 42 retired, not reused.

#### Scenario: Optional match after a match
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID, b.ID` is parsed
- **THEN** the single query has two reading clauses in source order, the first of type `MATCH` without WHERE and the second of type `OPTIONAL_MATCH` whose WHERE is the comparison

#### Scenario: Optional match as the first clause
- **WHEN** `OPTIONAL MATCH (a:Person) RETURN a.ID` is parsed
- **THEN** it parses to one reading clause of type `OPTIONAL_MATCH`, where it previously failed with `LBJ-parser-unsupported-clauses`

#### Scenario: Optional match inside a WITH part
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WITH a, b OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN a.ID, c.ID` is parsed
- **THEN** the first part holds a `MATCH` and an `OPTIONAL_MATCH` clause, and the final reading clauses hold one `OPTIONAL_MATCH` clause

#### Scenario: Retired code
- **WHEN** the unsupported-syntax entries are listed
- **THEN** no entry is named `OPTIONAL_MATCH`, and no entry uses code 42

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
- **WHEN** a read query uses `UNION`, `UNWIND`, in-query `CALL`, or a `SHORTEST`, `ALL SHORTEST`, `WSHORTEST` or `ALL WSHORTEST` relationship, including inside a `WITH` query part or an `OPTIONAL MATCH` pattern
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Join hint on an optional match
- **WHEN** an `OPTIONAL MATCH` clause carries a join hint
- **THEN** parsing fails with the same join-hint feature identifier and span as for a hinted `MATCH`

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts
