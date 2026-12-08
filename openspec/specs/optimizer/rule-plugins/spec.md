# rule-plugins Specification

## Purpose

Lets the optimizer's rewrite rules, built-in and user-written, share one public rule interface, so a database can switch opt-in rules on for its data and add its own rules without changing the engine.

## Requirements

### Requirement: One rule interface
An optimizer rule SHALL have a unique name, a placement, and a rewrite from a logical plan root to a logical plan root that reads only the plan and a read-only rule context. Built-in opt-in rules and user rules SHALL use this one interface. The built-in opt-in rules SHALL be exactly `TimeRespectingOrderedSteps` and `GeneratedTopK`, in that order.

#### Scenario: Opt-in rules are listed
- **WHEN** the built-in opt-in rules are listed
- **THEN** the list is `TimeRespectingOrderedSteps`, then `GeneratedTopK`, each with its placement, and no pass of the default sequence appears in it

### Requirement: Rule context is read-only
A rule's context SHALL offer the statistics snapshot, the bound statement and the trace's reason lines, and nothing that reaches storage, native memory, execution state or another rule's state. A rule MUST NOT mutate its input plan.

#### Scenario: A rule cannot reach storage
- **WHEN** the rule context type is inspected by the architecture test
- **THEN** it exposes no storage, memory, governor or execution type

### Requirement: Placement by anchors
A rule SHALL be placed before or after a named pass of the default sequence, its anchor. Rules placed at the same anchor SHALL run in the order of their registration. A rule SHALL NOT be placed between a validation checkpoint and the pass the checkpoint follows.

#### Scenario: Two rules at one anchor
- **WHEN** two user rules are registered after the anchor of the top-k rewrite, first `x` then `y`
- **THEN** the trace lists the top-k rewrite, then `x`, then `y`

#### Scenario: Unknown anchor
- **WHEN** a rule names an anchor the sequence does not have
- **THEN** the database open fails naming the rule and the anchor, before any query runs

### Requirement: Configuration per database
The database options SHALL enable opt-in built-in rules by name and register user rule objects explicitly. The engine SHALL NOT discover rules from the class path. An unknown rule name, or a name used twice or equal to a pass of the default sequence, SHALL fail the open before any query runs.

#### Scenario: Opt-in by name
- **WHEN** a database is opened with the opt-in rule `TimeRespectingOrderedSteps` enabled
- **THEN** the trace of a class C query lists that rule as changed, and the extend's `EXPLAIN` line shows `orderedSteps`

#### Scenario: A rule name clashes
- **WHEN** a user rule is named `FilterPushDownOptimizer`, or two user rules share a name
- **THEN** the open fails naming the clashing name

### Requirement: A failing rule fails the query
A rule that throws, or returns a plan that fails a validation checkpoint, SHALL fail the query with a planner error naming the rule, keeping the original failure as its cause; no partial plan SHALL be executed.

#### Scenario: Throwing user rule
- **WHEN** a user rule throws an unchecked exception for one query
- **THEN** that query fails with the planner error naming the rule, and the next query that the rule leaves unchanged succeeds

### Requirement: Configured sequences are deterministic
For one database configuration, the sequence of rules SHALL be fixed, the plan of a statement SHALL depend only on the statement, the statistics and that sequence, and no cached plan or generated stage SHALL be shared between databases with different rule sets. The configured rule set SHALL have an identity that discloses it.

#### Scenario: Different rule sets do not share plans
- **WHEN** one statement is prepared on two databases over the same files, one with an opt-in rule enabled
- **THEN** the two plans differ where the rule applies, each database keeps planning with its own rules whichever prepared the statement first, and both return equal results

### Requirement: Rules are disclosed
The pass trace SHALL list every configured rule at its position with its origin (built-in opt-in or user) and whether it changed the plan, next to the passes of the default sequence. The optimizer support output SHALL list every built-in opt-in rule.

#### Scenario: User rule in the trace
- **WHEN** a query is optimized with one user rule registered
- **THEN** its trace lists the rule as a user rule at its placement, with its reason lines

### Requirement: Built-in rules keep the result guarantee
Every built-in opt-in rule SHALL preserve results under "Optimization preserves results". User rules are not bound by it; the engine SHALL still apply every validation checkpoint to their plans.

#### Scenario: Opt-in built-in rules preserve results
- **WHEN** the 30 benchmark queries and the time-respecting differential queries run with every opt-in built-in rule enabled
- **THEN** every result equals the reference result

### Requirement: Generated top-k rule
The built-in opt-in rule `GeneratedTopK`, placed after `TimeRespectingResultForm`, SHALL mark every top-k order-by, and the physical top-k sink of a marked order-by SHALL show `generatedStage` on its `EXPLAIN` line in every compilation mode. The mark SHALL choose only whether code generation builds the top-k stage, never the rows.

#### Scenario: Top-k marked
- **WHEN** `MATCH (t:T) RETURN t.id ORDER BY t.d DESC, t.id LIMIT 25` is optimized with `GeneratedTopK` enabled
- **THEN** the trace lists the rule as changed with a reason line for the order-by, the sink's explain line ends with `generatedStage`, and the rows equal those without the rule
