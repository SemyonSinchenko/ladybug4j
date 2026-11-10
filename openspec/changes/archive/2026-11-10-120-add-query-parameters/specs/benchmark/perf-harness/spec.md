# Spec Delta

## MODIFIED Requirements

### Requirement: Query file
A query file SHALL list named queries; each entry has a unique name, its Cypher text either inline or as a path relative to the query file, and optional parameter values: a JSON integer is an `INT64`, a string a `STRING`, a Boolean a `BOOL`, `null` an untyped null, and an object `{"date": "YYYY-MM-DD"}` a `DATE`. A malformed file, a duplicate or empty name, an entry with both or neither text form, or an unreadable query path SHALL fail before any JVM is forked, naming the entry.

#### Scenario: Inline and file queries
- **WHEN** a query file lists one entry with inline Cypher and one with a path to a `.cypher` file next to it
- **THEN** both queries run, and the result names them with their entry names in file order

#### Scenario: Duplicate name
- **WHEN** two entries of a query file have the same name
- **THEN** the runner exits with code 2 naming the duplicate, and no JVM is forked

#### Scenario: Missing query path
- **WHEN** an entry's query path does not exist
- **THEN** the runner exits with code 2 naming the entry and the path, and no JVM is forked

#### Scenario: Typed parameter values
- **WHEN** an entry carries `{"id": 42, "name": "Ann", "flag": true, "none": null, "since": {"date": "2011-01-01"}}`
- **THEN** the query runs with `id` as `INT64`, `name` as `STRING`, `flag` as `BOOL`, `none` as an untyped null and `since` as `DATE`

### Requirement: Unsupported and failing queries
A query whose preparation or execution fails with an unsupported-feature diagnostic SHALL be reported as `unsupported` with that diagnostic ID and no timing. A parameter value of a type the query file cannot map SHALL be reported as `unsupported` with the parameter-type diagnostic, without forking. Any other failure SHALL be reported as `failed` with its message. Neither SHALL stop the remaining queries.

#### Scenario: Unsupported query
- **WHEN** a query file holds a query that fails with `LBJ-processor-intersect` followed by a supported query
- **THEN** the first is reported as `unsupported` with `LBJ-processor-intersect` and no timing, the second is measured, and the runner exits with code 0

#### Scenario: Parameterized query
- **WHEN** a query entry carries parameter values of supported types
- **THEN** every cold and measured execution runs the prepared statement with those values, and the query is measured like any other

#### Scenario: Unmappable parameter value
- **WHEN** a query entry carries a fractional number, an array, or an object other than the date form as a parameter value
- **THEN** it is reported as `unsupported` with the parameter-type diagnostic naming the parameter, and no JVM is forked for it

#### Scenario: Failing query
- **WHEN** a query fails with an error that is not an unsupported-feature diagnostic
- **THEN** it is reported as `failed` with the error's message, the remaining queries still run, and the runner exits with code 1
