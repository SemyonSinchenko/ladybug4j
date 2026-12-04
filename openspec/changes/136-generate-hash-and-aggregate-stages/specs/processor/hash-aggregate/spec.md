# Spec Delta

## ADDED Requirements

### Requirement: Generated aggregate updates equal interpreted updates
A generated hash or simple aggregate stage SHALL leave, after every batch, the state the interpreted updates leave, for every implemented function grouped and ungrouped, its `DISTINCT` form included. All aggregates of a batch SHALL be updated in one pass per state area, every entry seeing its rows in row order, so floating sums, NaN and signed zeros give identical bits.

#### Scenario: Every function against the interpreted state
- **WHEN** seeded batches with nulls, repeated groups, three state areas and offset argument windows update every implemented function over every argument type, grouped and ungrouped, generated and interpreted
- **THEN** after every batch each entry's state bytes are identical on both paths

#### Scenario: Floating sum order
- **WHEN** a generated and an interpreted `SUM` over `DOUBLE` values whose rounding depends on order run over the same batches with multiplicity 3
- **THEN** the result bit patterns are identical

### Requirement: Generated updates keep multiplicity semantics
A generated aggregate stage SHALL weight tuples by the multiplicity of requirement "Multiplicity and factorized inputs" without flattening factorized input: `COUNT_STAR`, `COUNT`, `SUM` and `AVG` fold the multiplicity in per batch, and `MIN`, `MAX` and `DISTINCT` aggregates ignore it.

#### Scenario: Factorized count and sum generated
- **WHEN** a flat key group is aggregated with `COUNT(*)`, `COUNT(x)` and `SUM(x)` over an unflat neighbour group while another unflat group of selected size 3 is in scope, in eager mode
- **THEN** every result equals the result over the explicitly flattened tuples, and no copied or flattened rows are recorded for the aggregate

### Requirement: Generated distinct and group keys
A generated aggregate or distinct stage SHALL compute the group hash of every scalar key schema, and the probe key words where requirement "Group keys compared as words" applies; the same entries SHALL be found or appended as on the interpreted path, under the distinct limit cap too. A schema with a nested key SHALL run interpreted with a recorded reason.

#### Scenario: Grouping and distinct equivalence
- **WHEN** `GROUP BY`, `DISTINCT` and `COUNT(DISTINCT)` run in eager and interpreted mode over every supported key type, NaNs, signed zeros, interval spellings and null keys, with 1 and 4 workers and directory resets
- **THEN** every run returns the same rows, and the profile reports the same entries stored and resets on both paths

#### Scenario: Limit cap generated
- **WHEN** `MATCH (n:T) RETURN DISTINCT n.k LIMIT 5` runs in eager mode
- **THEN** the sink stops at the cap as on the interpreted path, and the result has 5 distinct rows
