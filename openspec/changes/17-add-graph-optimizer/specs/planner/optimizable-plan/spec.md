# Spec Delta

## ADDED Requirements

### Requirement: Distinct skip and limit
A distinct SHALL carry an optional skip and an optional limit row count, as native `LogicalDistinct` does. Explain SHALL print them on a separate line only when set, so unchanged plans print byte-identically. Planner output MUST NOT carry them. The interpreter SHALL treat them as a cap on the distinct groups it emits.

#### Scenario: Limit on distinct
- **WHEN** a test sets limit 10 on the distinct of benchmark query 5 and keeps its `LIMIT 10`
- **THEN** the plan passes every checkpoint that admits rewrite shapes, explain prints the limit on the distinct, and the interpreter returns a result that the naive evaluator accepts

#### Scenario: Planner output rejects it
- **WHEN** a plan whose distinct carries a limit is validated at the planner-output checkpoint
- **THEN** validation fails with a planner invariant error

### Requirement: Relationship count operator
The plan SHALL support native `COUNT_REL_TABLE` as a leaf. It holds the relationship table IDs, the bound node table IDs, the bound node, a direction other than `BOTH`, and the count expression. Its schema has one single-state group holding the count expression. Planner output MUST NOT contain it. Explain SHALL print the count expression as native does.

#### Scenario: Count operator in a plan
- **WHEN** a test replaces the input of a keyless `COUNT(*)` aggregate's consumer with a `COUNT_REL_TABLE` over `knows`
- **THEN** the plan passes the before-physical-mapping checkpoint and the interpreter returns the number of `knows` edges

#### Scenario: Both-direction count rejected
- **WHEN** a `COUNT_REL_TABLE` is constructed with direction `BOTH`
- **THEN** construction fails with a planner invariant error

### Requirement: Named extension targets of semi maskers
A semi masker that targets neighbour-node extensions SHALL name its target extensions by relationship unique name, and that list SHALL be non-empty exactly for that target type. Targets are resolved structurally among the named extensions only, so a rewrite can leave an extension of the key node untargeted. Explain output is unchanged.

#### Scenario: Unnamed extension is not targeted
- **WHEN** a semi masker names one of two extensions whose neighbour is its key node
- **THEN** only the named extension is resolved as a target

#### Scenario: Inconsistent names rejected
- **WHEN** a semi masker targeting extensions is constructed without target names, or a node-scan semi masker with target names
- **THEN** construction fails with a planner invariant error
