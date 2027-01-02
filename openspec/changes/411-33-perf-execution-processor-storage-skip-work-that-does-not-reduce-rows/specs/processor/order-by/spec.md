## MODIFIED Requirements

### Requirement: Bounded top-k state
Each worker's top-k state SHALL hold at most a bound of sorted rows plus one input batch, whatever the input size; the default bound is `max(10 240, 2 × (skip + limit))` rows. A worker SHALL reduce its run for the first time once it holds more than `max(one vector, 2 × (skip + limit))` rows, which sets its boundary, and afterwards once it passes the default bound. A top-k that spills ("Full sort spills sorted runs") SHALL keep that bound for its open run and at most `skip + limit` rows in each sealed run. When `skip + limit` overflows, the order-by SHALL run as a full sort with the window applied at its result. The top-k result SHALL equal the full sort's window under the tie contract, on the interpreted and the generated path.

#### Scenario: Large input, small k
- **WHEN** a top-k with `LIMIT 10` runs with one worker over 200 000 rows
- **THEN** its stored rows never exceed the default bound of 10 240 plus one batch, and its state bytes stay below the full sort's state bytes for the same input

#### Scenario: Overflowing window
- **WHEN** an order-by with skip `2^62` and limit `2^62` is executed
- **THEN** it runs as a full sort and returns no row for an input shorter than the skip

#### Scenario: Top-k equals the sorted window
- **WHEN** a top-k whose first key is a `DOUBLE`, `DATE` or `INT64` runs over input long enough to reduce, with nulls, ties and a negative zero arriving after the first reduction, interpreted and in eager mode with the optimizer rule `GeneratedTopK`
- **THEN** its rows equal the full sort's window under the tie contract, and the profile reports boundary-rejected rows

#### Scenario: Generated records equal interpreted ones
- **WHEN** seeded batches of one-, two- and three-key schemas over every order-key type, ascending and descending, with nulls, ties, NaN, signed zeros and strings longer than the prefix, run through a generated and an interpreted top-k sink
- **THEN** after every batch both runs hold the same encoded records in the same order, and the profile reports the same boundary-rejected rows

#### Scenario: A short input gets a boundary
- **WHEN** a top-k with `LIMIT 20` and a first-key boundary runs with one worker over 6 000 rows in batches of 2 048, interpreted and with the optimizer rule `GeneratedTopK`
- **THEN** the profile reports at least one reduction and a positive count of boundary-rejected rows, and its rows equal the full sort's window under the tie contract
