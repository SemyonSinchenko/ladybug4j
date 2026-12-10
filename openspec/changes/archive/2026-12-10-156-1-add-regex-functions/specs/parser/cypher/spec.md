## ADDED Requirements

### Requirement: Regular-expression match operator
The parser SHALL transform `a =~ b` as the pinned native transformer does: a function call named `REGEXP_FULL_MATCH` whose children are `a` and `b`, with the raw name and source span built as for `STARTS WITH`. The unsupported-syntax code 83 (`REGEX_MATCH`) SHALL be retired.

#### Scenario: Match operator
- **WHEN** `MATCH (a:Person) WHERE a.firstName =~ 'A.*' RETURN a.ID` is parsed
- **THEN** the `WHERE` expression is a `REGEXP_FULL_MATCH` call over `a.firstName` and `'A.*'`, and parsing reports no unsupported syntax
