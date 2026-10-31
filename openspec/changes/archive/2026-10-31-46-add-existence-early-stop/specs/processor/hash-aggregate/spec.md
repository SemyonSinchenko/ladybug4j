# Spec Delta

## MODIFIED Requirements

### Requirement: Distinct limit cap
A distinct whose plan records a skip and a limit SHALL be capped at `skip + limit` groups. A limit of 0 SHALL record no cap, as in native `mapDistinct`. A worker SHALL stop pulling its input after the batch at which its directory holds at least the cap of distinct entries since its last reset. That stop SHALL complete the pipeline early: the other workers SHALL stop pulling their input at their next batch or morsel. Every worker SHALL combine its partitions and close its pipeline state.

#### Scenario: Capped result is a valid limit
- **WHEN** `RETURN DISTINCT p.firstName SKIP 2 LIMIT 3` runs over more than five distinct names, with 1 and with 4 workers
- **THEN** each result has exactly 3 rows, the rows are pairwise distinct, and each is a distinct value of the uncapped query

#### Scenario: Early stop reads less input
- **WHEN** a capped distinct with cap 1 runs with one worker over an input of many morsels
- **THEN** the worker stops after its first batch, the distinct's input rows are fewer than the input's rows, and the worker reports one early stop

#### Scenario: Cap stops every worker
- **WHEN** a capped distinct with cap 1 runs with 4 workers over an input of many morsels
- **THEN** the source claims fewer morsels than the input has, at least one worker reports an early stop at the cap, the distinct reports one early completion of its pipeline, and the result holds 1 row

#### Scenario: Fewer distinct values than the cap
- **WHEN** a capped distinct runs over an input with fewer distinct values than its cap
- **THEN** no worker stops early, and the result holds every distinct value

#### Scenario: Limit 0 records no cap
- **WHEN** a distinct is mapped with limit 0 and no skip
- **THEN** the mapped distinct has no cap, its explanation shows none, and execution reads its whole input

#### Scenario: Early stop releases its resources
- **WHEN** a capped distinct stops its workers early, and when a query is cancelled while one worker has stopped early and another is still pulling input
- **THEN** every page pin, lease, and owner of the stopped workers' input is released, the query scope reports no leak, and the cancelled query fails with the cancellation diagnostic
