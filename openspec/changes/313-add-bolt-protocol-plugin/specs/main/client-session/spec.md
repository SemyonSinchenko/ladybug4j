## ADDED Requirements

### Requirement: Starting an execution without waiting
The public `Connection` SHALL start an execution of a prepared statement and return its result without waiting for the first unit; the first `nextUnit` then waits as for any result. The public `QueryResult` SHALL answer, without waiting, whether its production ended successfully and every unit was taken.

#### Scenario: A started result reports its end only when known
- **WHEN** a query is started, then read unit by unit
- **THEN** the start returns before production ends, the result is not exhausted while units remain, and it is exhausted once `nextUnit` returned the end

### Requirement: Cause codes of client errors
A `ClientException` SHALL carry a cause code: for an execution failure, `LBJ-client-value-overflow` for an aggregate overflow or an overflowing function value, `LBJ-client-value-conversion` or `LBJ-client-value-runtime` for the other function value errors, `LBJ-client-unsupported` when an unsupported-feature exception is anywhere in its cause chain, and otherwise the engine's diagnostic id; for every other error, its own error code. An unsupported feature reported before execution SHALL also carry `LBJ-client-unsupported`.

#### Scenario: A division by zero keeps its value-error identity
- **WHEN** a query divides an integer by zero while it runs
- **THEN** the client error's code is the execution failure and its cause code is a `LBJ-client-value-` code
