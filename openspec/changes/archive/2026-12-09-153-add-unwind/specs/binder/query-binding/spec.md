## MODIFIED Requirements

### Requirement: Unbound query shapes keep their stable codes
A parsed statement with more than one single query SHALL fail in the binder with the same `LBJ-parser-unsupported-syntax` diagnostic and syntax code that the parser uses for `UNION`. This covers statements built directly rather than parsed. The binder MUST NOT throw an untyped argument error for it. A statement with `WITH` query parts, `OPTIONAL_MATCH` clauses or subquery expressions SHALL bind.

#### Scenario: Hand-built WITH part
- **WHEN** a parsed statement containing one query part is constructed directly and bound
- **THEN** it binds to two parts exactly as the parsed text of the same query does

#### Scenario: Hand-built optional clause
- **WHEN** a parsed statement whose match clause has type `OPTIONAL_MATCH` is constructed directly and bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Hand-built subquery
- **WHEN** a parsed statement whose WHERE holds a directly constructed `EXISTS` subquery expression is bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Parsed rejections unchanged
- **WHEN** queries with `UNION` are parsed
- **THEN** each fails in the parser with its stable unsupported-feature diagnostic and syntax code, which the parser tests pin

#### Scenario: Hand-built union
- **WHEN** a parsed statement with two single queries is constructed directly and bound
- **THEN** binding fails with `LBJ-parser-unsupported-syntax` carrying the `UNION` syntax code, and no bound statement is observable

## ADDED Requirements

### Requirement: UNWIND binds
An unwind clause SHALL bind as native `bindUnwindClause`: an `ARRAY` expression is cast to its list, a null literal unwinds as a `STRING` list, and any other expression that is not a list fails with `Binder exception: <expr> has data type <type> but LIST was expected.` A list whose element type holds `ANY` SHALL be cast as native's `purgeAny(type, STRING)`. The alias SHALL be a new variable of the element type, and an alias already in scope fails with `Binder exception: Variable <alias> already exists.` A query part with an unwind SHALL keep its match clauses unmerged, as native's match rewriter does. An untyped null parameter, which native unwinds as `ANY`, and a list of nodes or relationships, which native binds as query nodes, SHALL fail with the unsupported-types diagnostic. List parameter values are not supported yet (see the change 153 design).

#### Scenario: Not a list
- **WHEN** `UNWIND 1 AS a RETURN a` is bound
- **THEN** it fails with `Binder exception: 1 has data type INT64 but LIST was expected.`

#### Scenario: Alias in scope
- **WHEN** `MATCH (a:N) UNWIND [1, 2] AS a RETURN a` is bound
- **THEN** it fails with `Binder exception: Variable a already exists.`
