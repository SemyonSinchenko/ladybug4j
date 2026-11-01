# Spec Delta

## MODIFIED Requirements

### Requirement: Distinct as a keys-only hash aggregate
A distinct SHALL execute as a hash aggregate with the distinct keys and no aggregate functions, as native `v0.22.1` does. It SHALL emit each combination of key values in its input exactly once, compared with the group-key equality of this capability, so null equals null. It SHALL ignore multiplicity, and over empty input it SHALL emit no row.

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
