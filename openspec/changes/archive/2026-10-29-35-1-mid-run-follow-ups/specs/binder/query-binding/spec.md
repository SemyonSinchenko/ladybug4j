# Spec Delta

## ADDED Requirements

### Requirement: Multi-part bound statement shape
A bound regular query SHALL be an ordered list of normalized single queries. Each one SHALL be an ordered list of normalized query parts, and each part SHALL hold its reading clauses, its projection body, and an optional projection-body predicate, as native `NormalizedQueryPart` does. A query without `WITH` and `UNION` SHALL bind to one single query with one part and no projection-body predicate.

#### Scenario: Single-part shape is unchanged
- **WHEN** any of the 30 benchmark queries is bound
- **THEN** the bound statement has one single query with one part, no projection-body predicate, and the binding golden is unchanged

### Requirement: Scope save and restore
The binder SHALL be able to save the current variable scope and later restore it, as native `saveScope` and `restoreScope` do. A restored scope SHALL contain exactly the saved variables in insertion order. Variables added after the save MUST NOT resolve after the restore.

#### Scenario: Restore drops later variables
- **WHEN** the scope holds `p`, is saved, `q` is added, and the saved scope is restored
- **THEN** `p` resolves to the same expression as before and `q` fails with `Variable q is not in scope.`

#### Scenario: Saved scope is independent
- **WHEN** a scope is saved and the live scope is then cleared and refilled
- **THEN** restoring the saved scope yields its original variables and order

### Requirement: Exhaustive reading-clause dispatch
The binder SHALL bind each reading clause through an exhaustive dispatch over the closed set of reading-clause kinds. An unchecked cast to a specific clause kind MUST NOT occur. Adding a reading-clause kind MUST fail compilation at every dispatch site until that site handles it.

#### Scenario: Match clause dispatch
- **WHEN** a statement with two consecutive `MATCH` clauses is bound
- **THEN** both clauses bind through the dispatch and merge into one bound match clause, as before

### Requirement: Shared projection-body binding
The projection items, `DISTINCT`, grouping and aggregate analysis, `ORDER BY`, `SKIP`, and `LIMIT` of a `RETURN` SHALL be bound by one projection-body routine. That routine takes the clause kind as input, so a later `WITH` binds through the same routine. Results for `RETURN` SHALL be unchanged.

#### Scenario: Return binding unchanged
- **WHEN** the binder compatibility corpus and the binder examples are bound
- **THEN** every result, column name, and error equals the committed expectation

### Requirement: Unbound query shapes keep their stable codes
A parsed statement with more than one single query, or with a `WITH` query part, SHALL fail in the binder with the same `LBJ-parser-unsupported-syntax` diagnostic and syntax code that the parser uses for `UNION` and `WITH`. This covers statements built directly rather than parsed. The binder MUST NOT throw an untyped argument error for them.

#### Scenario: Hand-built WITH part
- **WHEN** a parsed statement containing one query part is constructed directly and bound
- **THEN** binding fails with `LBJ-parser-unsupported-syntax` carrying the `WITH` syntax code, and no bound statement is observable

#### Scenario: Parsed rejections unchanged
- **WHEN** queries with `WITH`, `UNWIND`, `OPTIONAL MATCH`, `UNION`, or an `EXISTS` subquery are parsed
- **THEN** each fails in the parser with the same diagnostic and syntax code as before this change

### Requirement: Parameterized property types stay unsupported in expressions
A property whose catalog type is `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, or `UNION` SHALL bind with its parameterized type when every candidate table declares the same type. Any use of it in an expression or projection MUST fail with `LBJ-binder-unsupported-types` and the same message as before this change.

#### Scenario: Nested property use
- **WHEN** a query projects a property declared as `INT64[]`
- **THEN** binding fails with `LBJ-binder-unsupported-types` before planning
