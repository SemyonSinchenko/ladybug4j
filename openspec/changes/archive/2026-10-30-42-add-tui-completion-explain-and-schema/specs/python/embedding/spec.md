# Spec Delta

## MODIFIED Requirements

### Requirement: Upstream-shaped public API
The package SHALL offer `Database(path, *, threads=None, codegen=None)` with `memory_status()`, `catalog()`, and `completions(text, cursor)`, `Connection(database)` with `execute(query, parameters=None, *, profile=False)` returning a `QueryResult`, `explain(query, codegen=False)`, and `interrupt()`, and on `QueryResult` the methods `get_column_names()`, `get_as_arrow(chunk_size=None)`, `get_as_df()`, `get_as_pl()`, `read_next_batch()`, `get_profile()`, and `close()`. `Database`, `Connection`, and `QueryResult` SHALL be context managers whose exit closes them, and close SHALL be idempotent.

#### Scenario: Query to Arrow
- **WHEN** a supported query is executed on a committed fixture database and read with `get_as_arrow()`
- **THEN** the returned `pyarrow.Table` has the result's column names and types under the Arrow export mapping and the hand-checked rows

#### Scenario: Context managers close in order
- **WHEN** a database, a connection, and a result are opened in nested `with` blocks and the blocks exit
- **THEN** the result, connection, and database are closed, the session's `CLIENT_RESULTS` holders are gone, and a table read inside the blocks stays readable

#### Scenario: Parameters
- **WHEN** `execute` is called with a non-empty `parameters` mapping
- **THEN** it fails with the client-session parameter diagnostic `LBJ-main-client-parameters` and nothing is prepared, while `None` and an empty mapping run the query

## ADDED Requirements

### Requirement: Database catalog
`Database.catalog()` SHALL return the engine's catalog table as a `pyarrow.Table` with the columns `table`, `kind`, `property`, `type`, `support`, `primary_key`, and `index_mode`, one row per property of every node and relationship table. The table SHALL stay valid after the database is closed. A closed database SHALL raise `LBJ-python-database-closed`.

#### Scenario: Node table with its primary key
- **WHEN** `catalog()` is called on the committed benchmark fixture database
- **THEN** the table has rows of kind `NODE` for table `Person`, exactly one of them has `primary_key` true, and its `index_mode` is one of `NATIVE`, `REBUILT`, and `SCAN`

#### Scenario: Relationship tables
- **WHEN** `catalog()` is called on the committed benchmark fixture database
- **THEN** every relationship table of the fixture appears with kind `REL`

#### Scenario: Closed database
- **WHEN** `catalog()` is called after the database was closed
- **THEN** it raises `LBJ-python-database-closed`

### Requirement: Completions
`Database.completions(text, cursor)` SHALL return the engine's completion candidates for the word that ends at `cursor`, a code-point offset into `text` equal to a Python `str` index, as a `pyarrow.Table` with the columns `candidate`, `kind`, and `replace_start`. Malformed or incomplete text SHALL NOT raise. A `text` that is not a `str`, or a `cursor` that is not an `int` in `0..len(text)`, SHALL raise `LBJ-python-invalid-argument` before any Java call.

#### Scenario: Label after a colon
- **WHEN** `completions("MATCH (n:Per", 12)` is called on the committed benchmark fixture database
- **THEN** the table has a row with candidate `Person`, kind `LABEL`, and replace start 9

#### Scenario: Keyword
- **WHEN** `completions("MATCH (n) RET", 13)` is called
- **THEN** the table has a row with candidate `RETURN`, kind `KEYWORD`, and replace start 10

#### Scenario: Non-ASCII text before the cursor
- **WHEN** completions are requested for a text with a non-ASCII string literal before the word at the cursor
- **THEN** `text[replace_start:cursor]` is exactly the partial word

#### Scenario: Malformed text
- **WHEN** `completions("MATCH (n:)) WHERE", 17)` is called
- **THEN** it returns a table, possibly empty, and raises nothing

#### Scenario: Cursor outside the text
- **WHEN** `completions("RETURN", 7)` or `completions("RETURN", -1)` is called
- **THEN** it raises `LBJ-python-invalid-argument`

### Requirement: Explain
`Connection.explain(query, codegen=False)` SHALL prepare `query` without executing it and return its physical plan explanation as a `str`, or with `codegen=True` its code generation report, with the engine's lines joined by line breaks. A failure to prepare SHALL raise the same error that `execute` raises for that query. A closed connection SHALL raise `LBJ-python-connection-closed`.

#### Scenario: Physical plan
- **WHEN** `explain` is called for a supported query on a committed fixture database
- **THEN** it returns the engine's physical explanation of that query, no `CLIENT_RESULTS` holder remains, and no query result exists

#### Scenario: Code generation report
- **WHEN** `explain(query, codegen=True)` is called for a supported query
- **THEN** it returns the engine's code generation report of that query, different from the physical explanation

#### Scenario: Syntax error
- **WHEN** `explain` is called with a statement that has a syntax error
- **THEN** it raises `QueryError` with `LBJ-client-parser`

### Requirement: Query profile
`execute(query, profile=True)` SHALL keep the query's execution profile once its result is read to its end, and `QueryResult.get_profile()` SHALL then return it as a `pyarrow.Table` with the columns `pipeline`, `operator`, `operator_name`, `metric`, and `value`, also after the result closed. Without `profile=True`, or when the result was not read to its end, `get_profile()` SHALL raise `LBJ-python-profile-unavailable`.

#### Scenario: Profile after a whole read
- **WHEN** a supported query is executed with `profile=True` and read with `get_as_arrow()`
- **THEN** `get_profile()` has a `time_nanos` row and an `output_rows` row for every operator of the query and a `wall_nanos` row for every pipeline

#### Scenario: Profile after batch reads
- **WHEN** a multi-batch query is executed with `profile=True` and read with `read_next_batch()` until it returns `None`
- **THEN** `get_profile()` returns the profile, and its `output_rows` row of the result collector equals the number of rows read

#### Scenario: Profile not requested
- **WHEN** a query is executed without `profile=True`, read to its end, and `get_profile()` is called
- **THEN** it raises `LBJ-python-profile-unavailable`

#### Scenario: Result closed before its end
- **WHEN** a multi-batch query is executed with `profile=True`, one batch is read, and the result is closed
- **THEN** `get_profile()` raises `LBJ-python-profile-unavailable`

#### Scenario: Profile memory is released
- **WHEN** a profiled query is read to its end and the result and every table read from it are released
- **THEN** `CLIENT_RESULTS` current bytes return to their value before the query
