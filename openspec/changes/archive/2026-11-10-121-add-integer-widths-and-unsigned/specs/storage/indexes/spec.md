# Spec Delta

## MODIFIED Requirements

### Requirement: Accepted index key matrix
The builtin `_PK` `HASH` index over `INT64` or `SERIAL` (both physical `INT64`) SHALL be read natively (`F2-HASH`) and be rebuildable; `_PK` `HASH` over `STRING` or `DATE` (physical `INT32`) SHALL be rebuild-only; secondary `ART` over `STRING`, `DATE`, or `INT64` SHALL support equality and range lookups natively (`F2-ART`) and by rebuild. Other key codes, including the `INT32`, `INT16`, `INT8` and unsigned integer key widths, composite keys, extension indexes, and unestablished layouts SHALL be unavailable (`SCAN`).

#### Scenario: String primary key
- **WHEN** a `STRING` primary hash index is first used
- **THEN** it is `REBUILT` and native hash pages are not read

#### Scenario: SERIAL primary key
- **WHEN** `MATCH (n:T) WHERE n.id = 3 RETURN n.id` runs over a fixture node table with a `SERIAL` primary key `id`
- **THEN** the lookup reads the native `INT64` hash index, reports `NATIVE`, and returns the row native returns

#### Scenario: Narrow integer primary key
- **WHEN** a fixture node table has an `INT16` or `UINT32` primary key and a query filters on it
- **THEN** the index is reported unavailable (`SCAN`) before any index page is read, and the query returns native's rows through the filter
