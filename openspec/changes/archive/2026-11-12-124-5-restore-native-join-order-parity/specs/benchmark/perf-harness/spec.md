# Spec Delta

## MODIFIED Requirements

### Requirement: Unsupported and failing queries
A query whose preparation or execution fails with an unsupported-feature diagnostic SHALL be reported as `unsupported` with that diagnostic ID and no timing. A parameter value of a type the query file cannot map SHALL be reported as `unsupported` with the parameter-type diagnostic, without forking. Any other failure SHALL be reported as `failed` with its message. Neither SHALL stop the remaining queries.

#### Scenario: Unsupported query
- **WHEN** a query file holds a query that fails with an unsupported-feature diagnostic, such as an `UNWIND` query failing with `LBJ-parser-unsupported-clauses`, followed by a supported query
- **THEN** the first is reported as `unsupported` with that diagnostic and no timing, the second is measured, and the runner exits with code 0

#### Scenario: Parameterized query
- **WHEN** a query entry carries parameter values of supported types
- **THEN** every cold and measured execution runs the prepared statement with those values, and the query is measured like any other

#### Scenario: Unmappable parameter value
- **WHEN** a query entry carries a fractional number, an array, or an object other than the date form as a parameter value
- **THEN** it is reported as `unsupported` with the parameter-type diagnostic naming the parameter, and no JVM is forked for it

#### Scenario: Failing query
- **WHEN** a query fails with an error that is not an unsupported-feature diagnostic
- **THEN** it is reported as `failed` with the error's message, the remaining queries still run, and the runner exits with code 1
