# Spec Delta

## ADDED Requirements

### Requirement: Parameter sets
A session SHALL create parameter sets as handles validated like result handles. Typed setters SHALL store a value under a non-empty name: untyped null, `BOOL`, `INT64`, `DATE` as days since the epoch, or `STRING`. Setting a name again replaces its value. Prepare SHALL take a parameter set handle, or zero for none, and SHALL consume a non-zero set whether preparation succeeds or fails.

#### Scenario: Prepare with a parameter set
- **WHEN** a set holds `id` as an `INT64`, and `MATCH (p:Person) WHERE p.ID = $id RETURN p.ID` is prepared with it and run
- **THEN** the result holds the rows for the supplied value, and the set handle is stale afterwards

#### Scenario: Failed prepare consumes the set
- **WHEN** a query with a syntax error is prepared with a parameter set
- **THEN** preparation fails with the native parser error, no result handle is created, and the set handle is stale

#### Scenario: Zero means no parameters
- **WHEN** a query without parameters is prepared with zero
- **THEN** preparation succeeds as before, and a query with a parameter fails with the missing-parameter binder error

#### Scenario: Invalid setter arguments
- **WHEN** a setter is called with an empty or null name, or a string value that is not valid UTF-16
- **THEN** the call fails with the invalid-argument client error and the set is unchanged

#### Scenario: Wrong handle kind
- **WHEN** a result handle is passed where a parameter set is expected, or a parameter set where a result handle is expected
- **THEN** the call fails with the invalid-handle client error and neither handle changes

### Requirement: Closing a parameter set
Closing a parameter set that no prepare consumed SHALL remove it from the table. Closing the session SHALL drop every open set.

#### Scenario: Close an unused set
- **WHEN** a parameter set is created, filled and closed without a prepare
- **THEN** later calls with its handle fail with the stale-handle client error

### Requirement: Java connection parameters
`Connection` SHALL prepare, execute and query with an immutable typed parameter-value object that maps names to untyped null, `BOOL`, `INT64`, `DATE` or `STRING` values. Values given at prepare SHALL bind the statement and be its defaults. Values given at execute SHALL override the defaults for that execution only.

#### Scenario: One statement, many values
- **WHEN** `MATCH (p:Person) WHERE p.ID = $id RETURN p.ID` is prepared with `id` = 1 and executed with `id` = 1, 2 and 3
- **THEN** each execution returns the row for its own value, and all executions use the plan built at prepare

#### Scenario: Prepare-time values are defaults
- **WHEN** a statement prepared with `id` = 1 is executed without values after an execution with `id` = 2
- **THEN** it returns the row for `id` = 1

#### Scenario: Prepare without values
- **WHEN** a statement with a parameter is prepared without a value for it and executed with one
- **THEN** preparation succeeds without a plan, the execution binds and plans for the supplied value, and explaining the statement before then fails with the missing-parameter binder error

### Requirement: Plans follow parameter types
A prepared statement SHALL reuse its plan for every execution whose parameter types equal those it was planned for. An execution with other types SHALL bind and plan again, with the same errors a fresh prepare would raise, and the statement SHALL keep the newest plan. A statement with a parameter `SKIP` or `LIMIT` SHALL bind and plan for every execution.

#### Scenario: Type change plans again
- **WHEN** `RETURN $x` prepared with an `INT64` `x` is executed with a `STRING` `x`
- **THEN** the execution plans again and returns a `STRING` column, and the next `STRING` execution reuses that plan

#### Scenario: Type change that cannot bind
- **WHEN** a statement prepared with `id` as an `INT64` in `p.ID = $id` is executed with a `BOOL` `id`
- **THEN** the execution fails with native's binder message, and the statement still runs with `INT64` values

#### Scenario: Parameter limit plans per execution
- **WHEN** a statement with `LIMIT $n` runs with `n` = 2 and then `n` = 5
- **THEN** the executions return 2 and 5 rows, each from its own plan

#### Scenario: Reuse does no planning
- **WHEN** a prepared statement runs again with values of the same types
- **THEN** no binding, planning, optimization or mapping happens for that execution

## REMOVED Requirements

### Requirement: Parameters are unsupported until they can be bound
**Reason**: Parameters bind now; the prepare argument is a parameter set handle, not an Arrow stream address.
**Migration**: None; callers pass a parameter set handle as stated in "Parameter sets".
