# Spec Delta

## ADDED Requirements

### Requirement: Quantifier transformation
The parser SHALL transform `ALL`, `ANY`, `NONE` and `SINGLE` `(x IN list WHERE predicate)` as the pinned native transformer does: a function call named `ALL`, `ANY`, `NONE` or `SINGLE` whose children are the list expression and a lambda with the one parameter `x` and the predicate as its body. Raw names and spans SHALL follow the pinned transformer. Quantifiers SHALL no longer fail as unsupported syntax.

#### Scenario: Quantifier shapes
- **WHEN** `RETURN all(x IN [1,2] WHERE x > 0), any(x IN [1] WHERE x = 1), none(x IN [] WHERE x = 1), single(x IN [1,2] WHERE x = 2)` is parsed
- **THEN** the four projections are function calls `ALL`, `ANY`, `NONE` and `SINGLE`, each with the list as its first child and a lambda over `x` as its second, and their raw names equal the native transformer's

#### Scenario: Quantifier over a path function
- **WHEN** `MATCH p = (a)-[:R*1..2]->(b) WHERE all(r IN rels(p) WHERE r.w > 1) RETURN b` is parsed
- **THEN** the `WHERE` expression is an `ALL` call over `rels(p)` with a lambda over `r`, and parsing reports no unsupported syntax

#### Scenario: Quantifier without WHERE
- **WHEN** `RETURN all(x IN [1,2])` is parsed
- **THEN** it fails with the native syntax diagnostic, because the pinned grammar requires the `WHERE` part
