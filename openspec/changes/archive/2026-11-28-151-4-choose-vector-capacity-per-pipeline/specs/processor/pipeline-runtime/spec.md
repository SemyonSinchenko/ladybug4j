## ADDED Requirements

### Requirement: Vector capacity per pipeline
A pipeline that contains an extend (`SCAN_REL_TABLE`) or a point lookup (`QUERY_PRIMARY_KEY_LOOKUP`, `INDEX_LOOKUP`), and no extend that owns scan predicates, SHALL create its chunks with the smaller of 1,024 rows and the execution vector capacity; every other pipeline SHALL use the execution vector capacity. The choice is a plan fact decided at mapping, never an estimate, and `EXPLAIN` SHALL show `capacity=1024` on such a pipeline's line.

#### Scenario: Extend pipelines use 1,024 rows
- **WHEN** a plan with an extend pipeline and a scan-only pipeline runs at the default execution capacity of 2,048
- **THEN** the extend pipeline's `EXPLAIN` line shows `capacity=1024`, the scan-only pipeline's line shows none, and the results equal those of a fixed capacity

#### Scenario: Predicate-owning extends keep the execution capacity
- **WHEN** an extend owns a predicate over a relationship property
- **THEN** its pipeline uses the execution vector capacity

### Requirement: Capacities across pipeline boundaries
A source that hands out ranges sized by the execution capacity SHALL copy a range longer than its pipeline's chunk in several batches, and no operator SHALL assume that its input pipeline's capacity equals its own.

#### Scenario: Mixed capacities
- **WHEN** the test suites run at an execution capacity of 4,096, so that extend and lookup pipelines run at 1,024 next to pipelines at 4,096
- **THEN** every result equals the result at a fixed capacity
