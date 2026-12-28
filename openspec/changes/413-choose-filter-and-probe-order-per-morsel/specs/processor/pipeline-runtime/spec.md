## MODIFIED Requirements

### Requirement: Result ordering
Without an ordering operator, only the multiset of a result's rows SHALL be guaranteed, with any number of workers: neither the row order nor the batch boundaries are promised, and repeated runs MAY list rows in different orders (maintainer decision of 2026-12-28, so that run-time choices such as a measured probe order may change the order). A result below an order-by SHALL list its rows in that order with any number of workers, across batches, the hand-off, and the Arrow stream.

#### Scenario: Unordered results are equal as multisets
- **WHEN** a plan without an ordering operator runs twice with one worker, and twice with four workers
- **THEN** all four results hold the same multiset of rows

#### Scenario: Order kept across batches and workers
- **WHEN** an ordered query whose result spans several batches runs with four workers and is read through the Arrow stream
- **THEN** the concatenated batches list the rows in a valid order of the query's keys
