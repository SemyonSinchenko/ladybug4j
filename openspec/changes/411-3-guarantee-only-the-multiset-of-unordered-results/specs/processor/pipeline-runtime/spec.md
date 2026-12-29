## REMOVED Requirements

### Requirement: Result ordering
**Reason**: Replaced by "Unordered result rows" and "Ordered result rows". Its scenario "Single-worker determinism" promised one order for one worker, which run-time choices of probe order, extend variant and path no longer keep (maintainer decision of 2026-12-29).

### Requirement: Early completion results and resources
**Reason**: Replaced by "Results and resources after early completion", which drops the promise that one worker returns the first rows of the unlimited plan in its order (scenario "Single-worker determinism").

## ADDED Requirements

### Requirement: Unordered result rows
Without an ordering operator, only the multiset of a result's rows SHALL be guaranteed, with any number of workers including one: neither the row order nor the batch boundaries are promised, and repeated runs MAY list rows in different orders. A value that depends on the order in which rows arrive MAY differ between runs: the rows kept by a `SKIP` or `LIMIT` without a total order below it, the element order of a `COLLECT`, and the rounding of a `SUM` or `AVG` over floating values. Every such value SHALL still be one that some order of the input rows gives.

#### Scenario: Unordered results are equal as multisets
- **WHEN** a plan without an ordering operator, `SKIP`, `LIMIT`, `COLLECT` or floating-point aggregate runs twice with one worker, and twice with four workers
- **THEN** all four results hold the same multiset of rows

#### Scenario: Limit without an order
- **WHEN** a query returns rows under `LIMIT 10` without `ORDER BY`, from an input of more than ten rows, under two different probe orders
- **THEN** each result has ten rows, and each is a sub-multiset of the result without the limit

#### Scenario: Collected elements are equal as multisets
- **WHEN** a grouped `COLLECT` of one property runs under two different probe orders
- **THEN** each group's lists hold the same multiset of elements

### Requirement: Ordered result rows
A result below an order-by SHALL list its rows in that order with any number of workers, across batches, the hand-off, and the Arrow stream.

#### Scenario: Order kept across batches and workers
- **WHEN** an ordered query whose result spans several batches runs with four workers and is read through the Arrow stream
- **THEN** the concatenated batches list the rows in a valid order of the query's keys

### Requirement: Results and resources after early completion
Early completion MUST NOT change a result beyond what the plan allows: a limit SHALL return exactly `min(limit, input rows)` rows, each a row of the plan without it, and an existence check the same Boolean with any number of workers. Every pin, lease, owner, worker scope, and open morsel of stopped operators SHALL be released once, waits for stopped workers stay bounded by the deadline, and observing completion SHALL cost at most one shared read per batch and morsel.

#### Scenario: Existence with and without a match
- **WHEN** `COUNT(*) > 0` over a filtered scan runs with and without a matching row, with 1 and 4 workers, repeated several times, and an existence check reads `LIMIT 1` of an empty input
- **THEN** each run returns `true` when a row matches and `false` when none does; the empty input gives one row `false` with no early completion counted and no error

#### Scenario: Limited rows come from the unlimited plan
- **WHEN** a limited plan runs twice with one worker and twice with four workers
- **THEN** each result has `min(limit, input rows)` rows and is a sub-multiset of the unlimited plan's result

#### Scenario: Balances after early completion
- **WHEN** a limit completes its pipeline with 4 workers while other workers hold open storage ranges
- **THEN** native bytes, page pins, owners, and leases return to their baselines, except taken result batches, and the query scope reports no leak

#### Scenario: Steady-state limit allocation
- **WHEN** a skip and limit plan streams many batches with one worker before its limit is reached
- **THEN** per-thread heap bytes per batch stay within the skip and limit budget, native allocations are unchanged, and no lock or shared write happens except once when the pipeline completes

#### Scenario: Counters match the stop
- **WHEN** `LIMIT 1` over a scan of many morsels runs with 4 workers, and a plan without a limit hit runs
- **THEN** the limit reports 1 early completion (at most one per execution), the early-completion stops summed over the pipeline's operators, each under the operator that observed it, are at most 4, and no error or cancellation check is attributed to them; without a limit hit every early-completion counter is 0
