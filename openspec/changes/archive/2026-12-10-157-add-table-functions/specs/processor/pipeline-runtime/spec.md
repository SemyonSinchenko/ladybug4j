## ADDED Requirements

### Requirement: Table function call source
The `TABLE_FUNCTION_CALL` source SHALL emit the bound rows of a table function call with one worker, writing at most a chunk's capacity of rows per batch into worker-owned vectors, one output variable per vector slot. It SHALL write `BOOL`, `INT32`, `INT64`, `UINT64`, `STRING` and `STRING` list values.

#### Scenario: Rows over several batches
- **WHEN** `CALL table_info('Wide') RETURN count(*)` runs with three workers over a node table of 5000 properties
- **THEN** every property is returned once, across several batches
