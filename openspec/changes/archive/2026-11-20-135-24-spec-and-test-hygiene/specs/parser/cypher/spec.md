## MODIFIED Requirements

### Requirement: Projection modifiers
The parser SHALL transform `RETURN`, `RETURN DISTINCT`, aliases, `ORDER BY` with per-key `ASC`/`DESC`, `SKIP`, and `LIMIT` into the projection body, preserving item and key order. SKIP and LIMIT MUST stay parsed expressions, not evaluated by the parser. The star `*` of `RETURN *` and `WITH *`, alone or followed by further items, SHALL be recorded as a star item at its position with its span, as native `ExpressionType::STAR` is; the property star `a.*` MUST still fail as unsupported.

#### Scenario: Order by descending with limit
- **WHEN** benchmark query 11 is parsed
- **THEN** the projection body has two items, one order key `num_e` marked descending, and limit expression INT64 `1`

#### Scenario: Distinct projection
- **WHEN** benchmark query 5 is parsed
- **THEN** the projection body is marked distinct with two items and limit INT64 `10`

#### Scenario: Star projection is unsupported
- **WHEN** `MATCH (a:Person) RETURN *` or `MATCH (a:Person) WITH *, a.ID AS id RETURN *` is parsed
- **THEN** parsing succeeds, and each star is a star item with the span of its `*`, followed in the WITH by the aliased item `id`

#### Scenario: Property star stays unsupported
- **WHEN** `MATCH (a:Person) RETURN a.*` is parsed
- **THEN** parsing fails with the unsupported-feature diagnostic for star property lookup and the span of `.*`
