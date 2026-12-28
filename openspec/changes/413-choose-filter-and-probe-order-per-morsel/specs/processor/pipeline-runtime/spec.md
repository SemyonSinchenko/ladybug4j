## MODIFIED Requirements

### Requirement: Result ordering
Without an ordering operator, only the multiset of a result's rows SHALL be guaranteed, with any number of workers: neither the row order nor the batch boundaries are promised, and repeated runs MAY list rows in different orders (maintainer decision of 2026-12-28, so that run-time choices such as a measured probe order may change the order). A value that depends on the order in which rows arrive MAY differ between runs: the rows kept by a `SKIP` or `LIMIT` without a total order below it, the element order of a `COLLECT`, and the rounding of a `SUM` or `AVG` over floating values. Every such result SHALL still be one that some order of the input rows gives. A result below an order-by SHALL list its rows in that order with any number of workers, across batches, the hand-off, and the Arrow stream.

#### Scenario: Unordered results are equal as multisets
- **WHEN** a plan without an ordering operator, `SKIP`, `LIMIT`, `COLLECT` or floating-point aggregate runs twice with one worker, and twice with four workers
- **THEN** all four results hold the same multiset of rows

#### Scenario: Limit without an order
- **WHEN** a query returns rows under `LIMIT 10` without `ORDER BY`, from an input of more than ten rows, under two different probe orders
- **THEN** each result has ten rows, and each is a sub-multiset of the result without the limit

#### Scenario: Collected elements are equal as multisets
- **WHEN** a grouped `COLLECT` of one property runs under two different probe orders
- **THEN** each group's lists hold the same multiset of elements

#### Scenario: Order kept across batches and workers
- **WHEN** an ordered query whose result spans several batches runs with four workers and is read through the Arrow stream
- **THEN** the concatenated batches list the rows in a valid order of the query's keys