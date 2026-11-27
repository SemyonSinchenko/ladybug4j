## ADDED Requirements

### Requirement: Sparse edge-filter and AML queries
The class A workload SHALL also hold:
- edge filters on `Transfer.amount` keeping about 1 %, 0.1 % and 0.01 % of the edges at every scale;
- the 0.1 % filter on both edges of a two-hop `Transfer` chain;
- a `DECIMAL` fee and rate score above a threshold within a 7-day window.

Each SHALL have a control with the same pattern and no edge predicate. Its result shares SHALL be recorded in the dataset manifest.

#### Scenario: Shares match the plan
- **WHEN** the native results are captured at scale `small`
- **THEN** each sparse filter keeps between half and twice its planned share of the `Transfer` edges
