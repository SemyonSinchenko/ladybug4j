## ADDED Requirements

### Requirement: Variable-length relationship transformation
The parser SHALL transform a relationship pattern with `*` into a recursive relationship pattern that records its kind, its lower and upper bound texts, and its optional recursive comprehension. No type keyword means walk; `TRAIL` and `ACYCLIC` set those kinds. Bound texts follow native defaults: lower `1` and upper empty when omitted, and `*k` sets both to `k`.

#### Scenario: Range forms
- **WHEN** `-[:R*]->`, `-[:R*2]->`, `-[:R*..3]->`, `-[:R*2..]->` and `-[:R*1..3]->` are parsed
- **THEN** their bound texts are (`1`, empty), (`2`, `2`), (`1`, `3`), (`2`, empty) and (`1`, `3`), and each kind is walk

#### Scenario: Path semantics keywords
- **WHEN** `-[e:R* TRAIL 1..2]->` and `-[e:R* ACYCLIC 1..2]->` are parsed
- **THEN** the first pattern has kind trail and the second kind acyclic, each with variable `e` and type `R`

#### Scenario: Recursive comprehension
- **WHEN** `-[:R*1..3 (r, n | WHERE r.w > 1 AND n.x = 2)]->` is parsed
- **THEN** the pattern records relationship variable `r`, node variable `n`, the `WHERE` expression, and no projection lists

### Requirement: Named path transformation
The parser SHALL transform `p = <pattern element>` into a pattern element that carries the path variable `p` and its source span.

#### Scenario: Named variable-length path
- **WHEN** `MATCH p = (a:Person)-[:knows*1..2]->(b:Person) RETURN length(p)` is parsed
- **THEN** the match clause holds one pattern element named `p`, with a recursive relationship pattern between `a` and `b`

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
- **WHEN** a read query uses `OPTIONAL MATCH`, `WITH`, `UNION`, `UNWIND`, in-query `CALL`, or a `SHORTEST`, `ALL SHORTEST`, `WSHORTEST` or `ALL WSHORTEST` relationship
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts

### Requirement: Unsupported syntax categories
`UnsupportedSyntaxException` SHALL report the first unsupported construct in source order, with the diagnostic ID of its category: statements (every non-`QUERY` statement type, `EXPLAIN`, `PROFILE`) → `LBJ-parser-unsupported-statements`; clauses → `LBJ-parser-unsupported-clauses`; `RECURSIVE_RELATIONSHIP` (shortest-path kinds only) → `LBJ-parser-unsupported-patterns`; expression identifiers including `INVALID_UNICODE_ESCAPE` → `LBJ-parser-unsupported-expressions`.

#### Scenario: Category diagnostic
- **WHEN** `BEGIN TRANSACTION` is parsed
- **THEN** it fails with identifier `TRANSACTION`, diagnostic `LBJ-parser-unsupported-statements`, and the statement's span

#### Scenario: Shortest path stays a pattern placeholder
- **WHEN** `MATCH (a)-[e* SHORTEST 1..3]->(b) RETURN b` is parsed
- **THEN** it fails with identifier `RECURSIVE_RELATIONSHIP`, diagnostic `LBJ-parser-unsupported-patterns`, and the span of the relationship pattern
