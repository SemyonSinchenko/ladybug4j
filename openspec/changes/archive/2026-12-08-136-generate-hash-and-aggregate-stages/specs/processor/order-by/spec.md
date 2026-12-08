# Spec Delta

## ADDED Requirements

### Requirement: Generated top-k encode and pre-filter
A generated top-k stage SHALL run the leading-key boundary pre-filter where requirement "Top-k boundary pre-filter on the leading key" applies and encode every order key of the kept rows in one pass per row, with the order-key definitions, so each encoded record and each kept row equals the interpreted sink's. Sorting, compaction and record comparison SHALL stay the shared implementation.

#### Scenario: Records equal the interpreted encoding
- **WHEN** seeded batches of one-, two- and three-key schemas over every order-key type, ascending and descending, with nulls, ties, NaN, signed zeros and strings longer than the prefix, run through a generated and an interpreted top-k sink
- **THEN** after every batch both runs hold the same encoded records in the same order, and the profile reports the same boundary-rejected rows

#### Scenario: Top-k window generated
- **WHEN** a top-k whose first key is a `DOUBLE`, `DATE` or `INT64` runs in eager mode with the optimizer rule `GeneratedTopK` over input long enough to reduce, with nulls, ties and a negative zero arriving after the first reduction
- **THEN** its rows equal the full sort's window under the tie contract
