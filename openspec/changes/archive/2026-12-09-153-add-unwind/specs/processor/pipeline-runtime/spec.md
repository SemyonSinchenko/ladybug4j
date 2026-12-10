## ADDED Requirements

### Requirement: UNWIND results
An unwind SHALL emit, for each input tuple, one tuple per element of the tuple's list, the input's other groups repeating, as native `Unwind` does; a null or empty list emits nothing, and `[NULL]` one null element. A list that is not an input column SHALL be computed by a projection first. Elements SHALL be copied into the alias's chunk, at most its capacity per batch.

#### Scenario: Native unwind cases
- **WHEN** native's `unwind.test` cases run: literal, string and nested lists, expressions over the alias, a WITH filter, two nested unwinds, lists over node properties, a carried list, `WITH DISTINCT` after an unwind, and `range(1, 5000)`, with 1 and 3 workers
- **THEN** each returns native's rows

#### Scenario: Null and empty lists
- **WHEN** `UNWIND NULL`, `UNWIND []` and `UNWIND [NULL]` run
- **THEN** they return no row, no row, and one null row
