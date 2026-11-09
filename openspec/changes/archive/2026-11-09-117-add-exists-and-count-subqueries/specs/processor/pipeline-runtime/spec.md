# Spec Delta

## ADDED Requirements

### Requirement: Subquery plans execute
Plans with `EXISTS` and `COUNT` subqueries and pattern expressions SHALL execute end to end, with 1 and 3 workers, in interpreted, eager and adaptive execution. Unnested, correlated and nested subqueries, negated and plain pattern expressions, subqueries in `WHERE`, in `WITH ... WHERE` and in projections SHALL return the reference interpreter's result.

#### Scenario: Subquery queries execute
- **WHEN** the subquery queries of the unit suite run over in-memory sources with 1 and 3 workers, in interpreted, eager and adaptive execution
- **THEN** each result equals its hand-derived expectation

#### Scenario: Empty subquery
- **WHEN** `MATCH (a:Person) RETURN a.ID, EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID < 0 }, COUNT { MATCH (a)-[:knows]->(b:Person) WHERE b.ID < 0 }` runs
- **THEN** every person is returned once with `false` and `0`

#### Scenario: Negated pattern expression
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` runs
- **THEN** it counts exactly the `knows` edges without a reverse edge

#### Scenario: Correlated leg pipeline order
- **WHEN** a correlated expressions-scan subquery runs
- **THEN** the outer accumulate finishes before the build side's expressions scan starts, and the probe pipeline starts after the build finishes

### Requirement: Subquery exclusions fail before side effects
A subquery correlated through a property SHALL fail at mapping with the hash-join diagnostic, and an uncorrelated subquery with the cross-product diagnostic, before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Property-correlated subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` runs through `Connection`
- **THEN** it fails with `LBJ-processor-hash-join`, and memory and snapshot counters are at baseline

#### Scenario: Uncorrelated subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (b:Person) WHERE b.ID = 3 } RETURN a.ID` runs through `Connection`
- **THEN** it fails with `LBJ-processor-cross-product`, and memory and snapshot counters are at baseline

### Requirement: Cancellation and failure in subquery plans
Cancelling a subquery plan, or failing it with a memory denial or an evaluation error, in the outer accumulate, the expressions-scan build, the count aggregate or the probe, SHALL release every lease and pin and return no partial result.

#### Scenario: Cancel in a correlated subquery
- **WHEN** a correlated subquery query is cancelled while its build pipeline runs, with 1 and 3 workers
- **THEN** it fails with the cancellation error, and memory, lease and snapshot counters return to baseline

### Requirement: Subquery queries agree with native
Subquery queries outside the exclusions SHALL return the rows native `v0.22.1` returns for the same query over the graph-values fixture database, compared as multisets where the query's order is not total. The captures SHALL cover `EXISTS` and `COUNT` in `WHERE` and in projections, unnested and correlated strategies, a nested subquery, an empty subquery, negated and plain pattern expressions, a subquery over a node an optional match null-extended, and LSQB q8- and q9-shaped queries.

#### Scenario: Captured subquery queries
- **WHEN** every subquery capture runs through `Connection` with 1 and 3 workers
- **THEN** each result equals its capture, except the property-correlated capture, which fails with `LBJ-processor-hash-join`

#### Scenario: Null correlated node
- **WHEN** the capture whose subquery correlates on a node an optional match null-extended runs
- **THEN** each null-extended row gets `false` and `0`, as native returns
