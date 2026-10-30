# Spec Delta

## ADDED Requirements

### Requirement: Connection interrupt
`Connection.interrupt()` SHALL request cancellation, from any thread and without waiting, of every query of the connection that is in `execute` or whose result was not read to its end. It SHALL close nothing: an interrupted `execute` or result read SHALL raise `QueryCancelledError` with `LBJ-processor-execution-cancelled`, batches already read SHALL stay valid, and later queries SHALL run normally.

#### Scenario: Interrupt during execute
- **WHEN** one thread waits in `execute` for a query that blocks in the engine and another thread calls `interrupt()`
- **THEN** `interrupt()` returns without waiting for the query, the `execute` raises `QueryCancelledError` with `LBJ-processor-execution-cancelled` within the bound, and no `CLIENT_RESULTS` holder of the query remains

#### Scenario: Interrupt a partly read result
- **WHEN** one batch of a multi-batch result was read with `read_next_batch()`, `interrupt()` is called, and `read_next_batch()` is called again
- **THEN** the second read raises `LBJ-processor-execution-cancelled`, the first batch keeps its values, and closing the result returns `CLIENT_RESULTS` current bytes to their value before the query once the batch is released

#### Scenario: Interrupt with nothing running
- **WHEN** `interrupt()` is called on a connection with no running query and no unread result, and a supported query is executed afterwards
- **THEN** the call has no effect and the query returns its hand-checked rows

#### Scenario: Only the connection's queries
- **WHEN** two connections of one database each have an unread result and `interrupt()` is called on the first
- **THEN** only the first connection's result fails on its next read; the second reads all its rows

#### Scenario: Closed connection
- **WHEN** `interrupt()` is called on a closed connection
- **THEN** it does nothing and raises no error

### Requirement: Batch-by-batch reads
`QueryResult.read_next_batch()` SHALL return the next exported batch of the stream as a `pyarrow.RecordBatch` without copying its buffers, and `None` once the stream ended, after which the result is closed and every further call returns `None`. Batches SHALL stay valid after the result, connection, and database are closed.

#### Scenario: Batches in order
- **WHEN** a multi-batch result is read with `read_next_batch()` until it returns `None`
- **THEN** the concatenated batches equal `get_as_arrow()` of the same query on a fresh result, each batch's buffer addresses are those the stream handed out, and the result is closed

#### Scenario: End is sticky
- **WHEN** `read_next_batch()` is called again after it returned `None`
- **THEN** it returns `None` and raises nothing

#### Scenario: Read after close
- **WHEN** a result is closed before its stream ended and `read_next_batch()` is called
- **THEN** the call raises `QueryCancelledError` with `LBJ-processor-execution-cancelled`

#### Scenario: Interrupt during a batch read
- **WHEN** SIGINT arrives while the main thread waits in `read_next_batch()` for the next batch
- **THEN** `KeyboardInterrupt` is raised within the bound and the stream is released, as for the other reads

### Requirement: Database memory status
`Database.memory_status()` SHALL return the database's memory-status table as a `pyarrow.Table` with the columns `section`, `name`, `pool`, `metric`, and `value`, holding the budget, per-pool, and per-holder rows of the engine. The table SHALL stay valid after the database is closed. A closed database SHALL raise `LBJ-python-database-closed`.

#### Scenario: Budget and pools
- **WHEN** `memory_status()` is called on a database opened with a known data budget
- **THEN** the table has one `BUDGET` row with metric `budget_bytes` equal to that budget, and one `POOL` row with metric `current_bytes` for `CLIENT_RESULTS`

#### Scenario: An unread result is visible
- **WHEN** a multi-batch result is executed and not read, and `memory_status()` is called
- **THEN** the table lists a `HOLDER` row of pool `CLIENT_RESULTS` for that result, and after the result is closed a new table lists none

#### Scenario: Closed database
- **WHEN** `memory_status()` is called after the database was closed
- **THEN** it raises `LBJ-python-database-closed`

## MODIFIED Requirements

### Requirement: Locked Python dependencies
The package's runtime, optional and test dependencies SHALL be pinned to exact versions in committed lockfiles that carry the hash of every distribution, and installation from them SHALL use hash checking. Runtime dependencies SHALL be JPype1 and pyarrow; pandas, polars, and Textual (the `tui` extra) SHALL be optional extras.

#### Scenario: Hash-checked install
- **WHEN** the standard Python test command creates its environment
- **THEN** every package is installed from the committed lockfile with hash checking enabled, and an install of a distribution whose hash is not listed fails

#### Scenario: Optional dependency absent
- **WHEN** `get_as_df()` or `get_as_pl()` is called in an environment without pandas or polars respectively
- **THEN** the call fails with error code `LBJ-python-optional-dependency` naming the missing package and the extra that installs it, and the result stays readable

#### Scenario: Library use without the TUI extra
- **WHEN** the package is installed without the `tui` extra
- **THEN** importing `ladybug4j` and running queries works, and Textual is not installed

### Requirement: Upstream-shaped public API
The package SHALL offer `Database(path, *, threads=None, codegen=None)` with `memory_status()`, `Connection(database)` with `execute(query, parameters=None)` returning a `QueryResult` and `interrupt()`, and on `QueryResult` the methods `get_column_names()`, `get_as_arrow(chunk_size=None)`, `get_as_df()`, `get_as_pl()`, `read_next_batch()`, and `close()`. `Database`, `Connection`, and `QueryResult` SHALL be context managers whose exit closes them, and close SHALL be idempotent.

#### Scenario: Query to Arrow
- **WHEN** a supported query is executed on a committed fixture database and read with `get_as_arrow()`
- **THEN** the returned `pyarrow.Table` has the result's column names and types under the Arrow export mapping and the hand-checked rows

#### Scenario: Context managers close in order
- **WHEN** a database, a connection, and a result are opened in nested `with` blocks and the blocks exit
- **THEN** the result, connection, and database are closed, the session's `CLIENT_RESULTS` holders are gone, and a table read inside the blocks stays readable

#### Scenario: Parameters
- **WHEN** `execute` is called with a non-empty `parameters` mapping
- **THEN** it fails with the client-session parameter diagnostic `LBJ-main-client-parameters` and nothing is prepared, while `None` and an empty mapping run the query

### Requirement: Results are forward-only streams
A `QueryResult` SHALL hold the query's exported stream from `execute` until it is read to its end or closed. It SHALL be read at most once, either whole by `get_as_arrow`, `get_as_df`, or `get_as_pl`, or batch by batch by `read_next_batch`. A whole read after any read, and `read_next_batch` after a whole read, SHALL fail with `LBJ-python-result-consumed`. Closing an unread or partly read result SHALL cancel its query and release its stream.

#### Scenario: Second read
- **WHEN** `get_as_arrow()` is called twice on the same result
- **THEN** the second call fails with `LBJ-python-result-consumed`, and the first table is unaffected

#### Scenario: Mixed reads
- **WHEN** `read_next_batch()` returned one batch and `get_as_arrow()` is called, or `get_as_arrow()` returned and `read_next_batch()` is called
- **THEN** the second call fails with `LBJ-python-result-consumed`, and what was read is unaffected

#### Scenario: Close an unread result
- **WHEN** a result of a multi-batch query is closed before it is read
- **THEN** its query is cancelled, and `CLIENT_RESULTS` current bytes return to their value before the query

#### Scenario: Read after database close
- **WHEN** the result's database is closed before the result is read
- **THEN** reading fails with a package error carrying `LBJ-processor-execution-cancelled`
