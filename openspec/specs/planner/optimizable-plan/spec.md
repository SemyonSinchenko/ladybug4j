# optimizable-plan Specification

## Purpose

Makes stage-13 logical plans usable by a native-ordered optimizer. It adds checkpoint validation, cheap immutable rewrites, operator identity with cost and cardinality side tables, cost-aware join-order retention, public plan assembly, and interpreter work counters. The optimizer can then strip, rewrite, cost, and rebuild plans without duplicating planner code.

## Requirements

### Requirement: Named validation checkpoints
Plan validation SHALL run at three named checkpoints: planner output, after factorization reconstruction, and before physical mapping. Each checkpoint SHALL check scope, required flatness, arity, coverage, conjunct placement, and result columns over the whole plan. A violation MUST throw a planner invariant error naming the checkpoint and the offending operator ID.

#### Scenario: Planner output is checked
- **WHEN** any benchmark query is planned
- **THEN** the returned plan has passed the planner-output checkpoint

#### Scenario: Invalid rewrite caught at a checkpoint
- **WHEN** a test removes the flatten below a benchmark plan's distinct and validates the result at the after-factorization checkpoint
- **THEN** validation fails with a planner invariant error that names the checkpoint and the distinct's operator ID

#### Scenario: Out-of-scope expression caught at a checkpoint
- **WHEN** a test builds a filter over an expression that its child does not produce and validates the plan at any checkpoint
- **THEN** validation fails with a planner invariant error

### Requirement: Flatten-free plans are constructible
A plan with every `FLATTEN` removed SHALL be constructible, printable, and interpretable. It SHALL pass a flatten-free validation that checks scope, arity, coverage, conjunct placement, and result columns, but not flatness. A flatten-free plan MUST still fail the after-factorization and before-physical-mapping checkpoints whenever an operator needs a flat group that is unflat.

#### Scenario: Strip every flatten
- **WHEN** every `FLATTEN` is stripped from each of the 30 benchmark reference plans
- **THEN** each result constructs, prints explain text, and passes flatten-free validation

#### Scenario: Flatten-free plan is not executable
- **WHEN** the stripped plan of benchmark query 5 is validated before physical mapping
- **THEN** validation fails because the distinct consumes an unflat group

### Requirement: Factorization strip and reconstruction round-trip
The planner SHALL provide a strip operation and a reconstruction operation. Strip removes every `FLATTEN`. Reconstruction re-inserts them bottom-up with the planner's native flatten rules and tie-breaks. Applied to a planner-produced plan, strip and then reconstruction SHALL return a plan structurally equal to the input, with identical explain text.

#### Scenario: Reference plans round-trip
- **WHEN** each of the 30 benchmark reference plans is stripped and reconstructed
- **THEN** the result is structurally equal to the reference plan and has identical explain text

#### Scenario: Round-trip after a rewrite preserves results
- **WHEN** a benchmark plan is stripped, rewritten by a test rewrite that swaps the probe and build children of an inner hash join, and reconstructed
- **THEN** the reconstructed plan passes the after-factorization checkpoint, and the interpreter returns the same statement result as the reference plan on every seeded graph

#### Scenario: Correlated accumulate keeps its flattens
- **WHEN** a plan whose outer accumulate of a correlated optional leg or subquery flattens the groups of the correlated expressions is stripped and reconstructed
- **THEN** the reconstruction flattens those groups below the accumulate again, as native `FactorizationRewriter::visitAccumulate` does over the accumulate's flat expressions, so the accumulate stores every correlated expression as a flat payload

### Requirement: Copy-on-write rewrites
Plans SHALL stay immutable. Rewrite helpers SHALL replace one child of an operator, or the subtree at one operator ID of a plan, and return a new root. Only the operators on the path from the replaced position to the root are rebuilt, and their schemas are re-derived. Every other subtree MUST be reused as the same object.

#### Scenario: Unchanged subtrees are shared
- **WHEN** a test replaces the build-side scan of the top hash join in benchmark query 3 by its operator ID
- **THEN** the new plan's probe subtree is the same object as in the original plan, and only the join and its ancestors are new objects

#### Scenario: Shared object replaced at one position only
- **WHEN** one operator object occurs at two positions of a plan and the subtree at one of those operator IDs is replaced
- **THEN** the other position still holds the original object

#### Scenario: Original plan is untouched
- **WHEN** a rewrite helper returns a new plan
- **THEN** the original plan's explain text and structural equality are unchanged

### Requirement: Stable operator IDs
Every operator position in a plan SHALL have a plan-local operator ID equal to its pre-order position (root = 0, probe before build). IDs SHALL depend only on plan structure and are reassigned for each new plan a rewrite produces. A plan SHALL resolve every ID to its operator. It SHALL resolve an operator object to its ID when that object occurs exactly once, and otherwise MUST fail naming every position it occupies.

#### Scenario: ID lookup round-trips
- **WHEN** every operator that occurs once in a benchmark plan is resolved to its ID and back
- **THEN** each lookup returns the same operator object, and the IDs match the `#id` prefixes in explain

#### Scenario: Ambiguous or foreign operator
- **WHEN** an operator object that occurs twice in a plan, or not at all, is resolved against that plan
- **THEN** the lookup fails with a planner invariant error

### Requirement: Cardinality and cost side table
A plan SHALL own an optional side table holding an estimated cardinality and cost per operator ID. Both are non-negative integers, as in native `cardinality_t` and plan cost. The side table MUST NOT affect structural equality or hash code. Explain SHALL print an estimate line for an operator only when it has one, so planner output explain text is unchanged.

#### Scenario: Estimates do not change equality
- **WHEN** two structurally equal plans carry different estimate tables
- **THEN** they are equal and have equal hash codes

#### Scenario: Estimates in explain
- **WHEN** a test attaches estimates to some operators of a benchmark plan
- **THEN** explain prints an estimate line under exactly those operators and is otherwise identical to the plan's golden

#### Scenario: Rejecting unknown IDs and negative values
- **WHEN** an estimate is attached for an operator ID outside the plan, or with a negative cardinality or cost
- **THEN** attaching fails with a planner invariant error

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

### Requirement: Retention avoids repeated structural comparison
Retention SHALL detect duplicate candidates through a fingerprint computed once per candidate. A full structural comparison is allowed only when fingerprints are equal. Enumeration results SHALL be identical to those produced with structural comparison alone.

#### Scenario: Canonical retention unchanged
- **WHEN** every benchmark query graph is enumerated with canonical retention
- **THEN** the plan lists and truncation counts equal the results of retention by structural comparison alone

### Requirement: Public plan assembly
The planner SHALL provide a public entry point that completes a bound statement from one chosen plan per query graph. It combines them in collection order with cross products, applies the leftover conjuncts, plans the native projection body, and validates the result at the planner-output checkpoint. A graph plan that does not cover its query graph, or that applies the wrong conjuncts, MUST be rejected. An empty result SHALL stand only for the whole plan of a query graph that binds no table.

#### Scenario: Reference join orders reassemble
- **WHEN** each benchmark statement is assembled from the reference planner's own query-graph plans
- **THEN** the assembled plan is structurally equal to `Planner.plan` for that statement

#### Scenario: Alternative assembles into a complete plan
- **WHEN** benchmark query 2 is assembled from its enumerated alternative that starts with a scan of `post`
- **THEN** the result is a complete plan with the same projection body, and the interpreter returns the same statement result as the reference plan

#### Scenario: Wrong graph plan rejected
- **WHEN** assembly receives a plan of a different query graph, or the wrong number of graph plans
- **THEN** assembly fails with a planner invariant error and returns no plan

#### Scenario: Empty result only for an empty graph
- **WHEN** assembly receives an empty result for a query graph that binds tables, or a plan validates with an empty result in place of such a graph
- **THEN** assembly and every checkpoint fail with a planner invariant error, while a graph that binds no table assembles from its empty result

### Requirement: Interpreter work counters
The test row interpreter SHALL count, per run, the rows produced by each operator ID, the property values read, the relationship edges expanded, and the rows passed through flattens. A property value is read once per produced row and scanned or extended property. Counters SHALL be deterministic for a given plan and graph. They are reference measurements of logical work, not physical-execution claims.

#### Scenario: Deterministic counters
- **WHEN** a benchmark reference plan runs twice on the same seeded graph
- **THEN** both runs report identical counters

#### Scenario: Primary-key scan reads fewer values
- **WHEN** benchmark query 3 runs with the reference plan and with a variant whose `post` scan is a chosen primary-key scan
- **THEN** both return the same result, and the variant reads fewer property values and produces fewer scan rows

#### Scenario: Semi mask reduces work
- **WHEN** a plan with a build-to-probe semi mask runs against the same plan without the mask
- **THEN** both return the same result, and the masked plan produces no more probe-scan rows, and strictly fewer on a graph where the build side filters keys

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
