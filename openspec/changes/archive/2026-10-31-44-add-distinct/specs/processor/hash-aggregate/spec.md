# Spec Delta

## ADDED Requirements

### Requirement: Distinct as a keys-only hash aggregate
A distinct SHALL execute as a hash aggregate with the distinct keys and no aggregate functions, as native `v0.21.1` does. It SHALL emit each combination of key values in its input exactly once, compared with the group-key equality of this capability, so null equals null. It SHALL ignore multiplicity, and over empty input it SHALL emit no row.

#### Scenario: Duplicates and null as a value
- **WHEN** rows with keys `"a"`, null, `"a"`, null, and `"b"` pass a distinct
- **THEN** the result is exactly the three rows `"a"`, null, and `"b"`

#### Scenario: Multi-column keys of every key type
- **WHEN** a distinct over a `BOOL`, an `INT64`, a `DATE`, a `STRING`, and an `INTERNAL_ID` key receives rows that repeat some combinations and differ in only one column in others
- **THEN** it emits each distinct combination once, and two rows differing only in one column's value, or only in whether one column is null, are both emitted

#### Scenario: Multiplicity ignored
- **WHEN** a distinct receives a batch with result-set multiplicity 4, while another unflat group of selected size 3 is in scope
- **THEN** each distinct key combination is emitted once, and no copied or flattened rows are recorded for the distinct

#### Scenario: Distinct over empty input
- **WHEN** `MATCH (p:Person) WHERE p.ID < 0 RETURN DISTINCT p.gender` executes
- **THEN** the result has no row

#### Scenario: Distinct worker and partition sweep
- **WHEN** a distinct over a string and an internal-ID key runs with 1 and 4 workers, with 1 and 16 partitions, and with a worker directory small enough to reset many times
- **THEN** all results are equal as multisets, and each holds every distinct combination once

### Requirement: Distinct limit cap
A distinct whose plan records a skip and a limit SHALL be capped at `skip + limit` groups. A limit of 0 SHALL record no cap, as in native `mapDistinct`. A worker SHALL stop pulling its input after the batch at which its directory holds at least the cap of distinct entries since its last reset. The stopped worker SHALL combine its partitions and close its pipeline state, and the other workers SHALL continue.

#### Scenario: Capped result is a valid limit
- **WHEN** `RETURN DISTINCT p.firstName SKIP 2 LIMIT 3` runs over more than five distinct names, with 1 and with 4 workers
- **THEN** each result has exactly 3 rows, the rows are pairwise distinct, and each is a distinct value of the uncapped query

#### Scenario: Early stop reads less input
- **WHEN** a capped distinct with cap 1 runs with one worker over an input of many morsels
- **THEN** the worker stops after its first batch, the distinct's input rows are fewer than the input's rows, and the worker reports one early stop

#### Scenario: Fewer distinct values than the cap
- **WHEN** a capped distinct runs over an input with fewer distinct values than its cap
- **THEN** no worker stops early, and the result holds every distinct value

#### Scenario: Limit 0 records no cap
- **WHEN** a distinct is mapped with limit 0 and no skip
- **THEN** the mapped distinct has no cap, its explanation shows none, and execution reads its whole input

#### Scenario: Early stop releases its resources
- **WHEN** a capped distinct stops its workers early, and when a query is cancelled while one worker has stopped early and another is still pulling input
- **THEN** every page pin, lease, and owner of the stopped workers' input is released, the query scope reports no leak, and the cancelled query fails with the cancellation diagnostic

### Requirement: Distinct profile
The execution profile SHALL report, per distinct operator, the aggregate counters of this capability with zero aggregate state, plus the number of workers that stopped early at the cap.

#### Scenario: Distinct counters match work
- **WHEN** an uncapped distinct over 1 000 rows with 10 distinct keys runs with one worker and no resets
- **THEN** the profile reports 1 000 input rows, 10 entries stored, 10 groups emitted, 0 resets, and 0 early stops
