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
- **WHEN** `execute("MATCH (p:Person) WHERE p.ID = $id RETURN p.ID", {"id": 42})` is called on a committed fixture database
- **THEN** the result holds the row for `ID` 42, while `None` and an empty mapping run a query without parameters as before

## ADDED Requirements

### Requirement: Parameter value mapping
`execute` SHALL map each parameter value by its Python type: `None` to an untyped null, `bool` to `BOOL`, `int` to `INT64`, `str` to `STRING`, and `datetime.date` that is not a `datetime.datetime` to `DATE`. Other types SHALL fail with the parameter-type unsupported-feature error before anything is prepared. Keys MUST be `str`.

#### Scenario: Supported values round-trip
- **WHEN** `RETURN $b, $i, $s, $d, $n` is executed with `True`, `-7`, `"Grüße"`, `date(2011, 1, 1)` and `None`
- **THEN** the Arrow table has columns `$b`, `$i`, `$s`, `$d` and `$n` holding those values as `bool`, `int64`, `large_utf8`, `date32` and a null

#### Scenario: Boolean is not an integer
- **WHEN** `True` is passed where an `INT64` comparison is needed
- **THEN** it is sent as `BOOL`, and binding fails with native's message for that comparison

#### Scenario: Integer out of range
- **WHEN** an `int` outside the `INT64` range is passed
- **THEN** `execute` raises a query error naming the parameter before anything is prepared

#### Scenario: Unsupported value type
- **WHEN** a `float`, `datetime.datetime`, `list`, `dict` or `Decimal` value is passed
- **THEN** `execute` raises `UnsupportedFeatureError` with the parameter-type diagnostic naming the parameter and the Python type, and nothing is prepared

#### Scenario: Non-string key
- **WHEN** a mapping with a non-`str` key is passed
- **THEN** `execute` raises `TypeError` before anything is prepared

#### Scenario: One parameter set per execute
- **WHEN** `execute` with parameters succeeds or fails at any step
- **THEN** the session holds no parameter set afterwards
