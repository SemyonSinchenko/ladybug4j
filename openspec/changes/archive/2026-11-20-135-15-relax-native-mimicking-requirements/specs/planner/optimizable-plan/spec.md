## MODIFIED Requirements

### Requirement: Cost-aware join-order retention
Join-order enumeration SHALL accept a cost-aware retention policy driven by a supplied cost model. As native `SubgraphPlans::addPlan` does, it SHALL keep one plan per factorization key, which is the flatness of each selected node's group. A later plan SHALL replace the kept one only when it is strictly cheaper. Once more than 16 keys are kept, every offered plan with a key that is not kept SHALL be rejected and counted as truncation for its level, as native `addPlan` does; a strictly cheaper plan for an already kept key SHALL still replace the kept plan. This is a recorded divergence from native `v0.22.1`, whose `addPlan` rejects that cheaper plan as well, so the plan it keeps depends on the order in which plans were offered.

#### Scenario: Strictly cheaper replaces
- **WHEN** a test cost model scores two plans with the same factorization key, and the later one is strictly cheaper
- **THEN** retention keeps the later plan

#### Scenario: Ties keep the incumbent
- **WHEN** two plans with the same factorization key have equal cost
- **THEN** retention keeps the first offered plan, so the outcome is deterministic

#### Scenario: Cheapest complete plan
- **WHEN** benchmark query 2 is enumerated with a test cost model that scores plans starting from a scan of `post` lower
- **THEN** the retained complete plan starts from a scan of `post`, passes the plan validator, and its bindings match the naive evaluator

#### Scenario: Key cap is reported
- **WHEN** a subgraph's retention already holds 17 factorization keys and a plan with a new key is offered
- **THEN** the plan is rejected and counted as truncation for its level

#### Scenario: Cheaper plan for a kept key after the cap
- **WHEN** a subgraph's retention already holds 17 factorization keys and a strictly cheaper plan for one of the kept keys is offered
- **THEN** it replaces the kept plan for that key, the number of kept keys stays 17, and no truncation is counted for it

#### Scenario: Equal or costlier plan for a kept key after the cap
- **WHEN** a subgraph's retention already holds 17 factorization keys and a plan for a kept key that is not strictly cheaper is offered
- **THEN** the kept plan stays
