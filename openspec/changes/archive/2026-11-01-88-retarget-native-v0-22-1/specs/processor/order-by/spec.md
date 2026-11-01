# Spec Delta

## MODIFIED Requirements

### Requirement: Null placement
A null key value SHALL sort after every non-null value of that key when the key is ascending, and before every non-null value when it is descending, as native `v0.22.1` does. Two null values of one key SHALL be equal for that key.

#### Scenario: Nulls last ascending
- **WHEN** `MATCH (p:Person) RETURN p.ID, p.birthday ORDER BY p.birthday` runs over people of whom some have no birthday
- **THEN** every row with a null birthday follows every row with a birthday

#### Scenario: Nulls first descending
- **WHEN** the same query runs with `ORDER BY p.birthday DESC`
- **THEN** every row with a null birthday precedes every row with a birthday

#### Scenario: Null equal for a later key
- **WHEN** rows `(null, 2)`, `(null, 1)`, and `(5, 0)` are ordered by both keys ascending
- **THEN** the result is `(5, 0)`, `(null, 1)`, `(null, 2)`

### Requirement: Window counts result rows
`SKIP` and `LIMIT` SHALL count result rows, after factorization and multiplicity are expanded. A sorted input row with an unflat payload group of `n` selected tuples and multiplicity `m` SHALL count as `n × m` rows, and a window boundary inside it SHALL cut its tuples.

#### Scenario: Window inside an unflat group
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID < 1000003 RETURN a.ID, b.ID ORDER BY a.ID SKIP 1 LIMIT 3` runs, and the first person has more than four neighbours
- **THEN** it returns 3 pairwise distinct rows, each pairing the first person with one of its neighbours, as native `v0.22.1` does

#### Scenario: Multiplicity in the window
- **WHEN** an ordered input row with multiplicity 3 is the first row of the order and `LIMIT 2` applies
- **THEN** the result holds that row twice
