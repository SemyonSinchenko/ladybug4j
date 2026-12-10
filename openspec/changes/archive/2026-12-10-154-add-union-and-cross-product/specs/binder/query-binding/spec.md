## REMOVED Requirements

### Requirement: Unbound query shapes keep their stable codes
**Reason**: Change 154 binds unions, so no statement shape is rejected with the parser's `UNION` code; the hand-built shapes are covered by "Hand-built statements bind like their text".
**Migration**: None.

## ADDED Requirements

### Requirement: Hand-built statements bind like their text
A statement built directly rather than parsed, with `WITH` query parts, `OPTIONAL_MATCH` clauses, subquery expressions or several single queries, SHALL bind exactly as the parsed text of the same query does. The binder MUST NOT throw an untyped argument error for it.

#### Scenario: Hand-built WITH part
- **WHEN** a parsed statement containing one query part is constructed directly and bound
- **THEN** it binds to two parts exactly as the parsed text of the same query does

#### Scenario: Hand-built optional clause
- **WHEN** a parsed statement whose match clause has type `OPTIONAL_MATCH` is constructed directly and bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Hand-built subquery
- **WHEN** a parsed statement whose WHERE holds a directly constructed `EXISTS` subquery expression is bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Hand-built union
- **WHEN** a parsed statement with two single queries is constructed directly and bound
- **THEN** it binds two single queries joined by `UNION`, with the first one's columns

### Requirement: UNION binds
The single queries of a `UNION` SHALL bind each with a cleared scope, as native `bindQuery` does, and SHALL then have the same number of columns, failing otherwise with `Binder exception: The number of columns to union/union all must be the same.`, and each column of the first single query's type, failing otherwise with `Binder exception: <column> has data type <type> but <expected> was expected.` A query SHALL join every single query by `UNION` or every one by `UNION ALL`, failing otherwise with `Binder exception: Union and union all can not be used together.` The statement's columns SHALL be the first single query's, each nullable when it is nullable in any single query.

#### Scenario: Native union errors
- **WHEN** unions with a different column count, a column of another type, and mixed `UNION` and `UNION ALL` are bound
- **THEN** each fails with native's message
