## MODIFIED Requirements

### Requirement: Tie contract
Rows whose order keys are all equal are tied. Any arrangement of tied rows SHALL be correct, and a cut by `SKIP` or `LIMIT` through a tied run SHALL be correct with any members of that run. Tests and oracle comparisons SHALL accept every valid arrangement. With any number of workers, including one, repeated runs MAY arrange tied rows differently; every result SHALL be a valid order, equal to the others up to tied rows.

#### Scenario: Ties in a full sort
- **WHEN** a result holds several rows with equal keys and different payloads
- **THEN** the tied rows are adjacent, and the comparison accepts them in any order

#### Scenario: Limit cuts through a tie
- **WHEN** `ORDER BY` with `LIMIT 2` runs over keys `1`, `2`, `2`, `2`, and `3`
- **THEN** the result is the row with key `1` followed by one of the three rows with key `2`

#### Scenario: Worker sweep
- **WHEN** an ordered query with ties runs twice with one worker, and a full sort and a top-k over string and integer keys with ties run with 1 and 4 workers
- **THEN** every result is a valid order equal to the others up to tied rows
