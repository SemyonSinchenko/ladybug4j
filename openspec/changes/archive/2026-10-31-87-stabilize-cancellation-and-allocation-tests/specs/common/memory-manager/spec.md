# Spec Delta

## ADDED Requirements

### Requirement: Waiting reservations see their query's minimum
While a reservation of a query waits for the database budget, memory that the same query releases back into its minimum SHALL be available to that waiting reservation. The wait SHALL end as soon as the query's unused minimum plus the free budget cover the request, and MUST NOT time out or be denied while they do.

#### Scenario: Sibling worker returns memory during a wait
- **WHEN** one worker of a query waits for budget beyond the query's minimum, the rest of the budget is held by another query, and a sibling worker of the same query releases enough memory into the minimum to cover the request
- **THEN** the waiting reservation succeeds within one wait poll interval and no managed memory error is raised

#### Scenario: Minimum not enough
- **WHEN** a reservation waits and the memory its query releases into the minimum covers only part of the request, and the free budget never covers the rest
- **THEN** the reservation fails with the managed memory error after the wait timeout, and the query's minimum and the budget return to their values before the reservation
