# logical-query Specification

## Purpose

Turns bound read-only statements into deterministic, native-shaped unoptimized logical plans. Each plan holds query graphs, logical operators, factorization schemas, and annotated physical alternatives. The graph optimizer and physical mapper then consume these plans without re-binding anything or guessing semantics.

## Requirements

### Requirement: Planning entry point
The planner SHALL plan one bound statement into one immutable logical plan, or SHALL throw. Planning MUST NOT mutate the bound statement, catalog, or function registry. It MUST NOT access storage, allocate native memory, or read statistics.

#### Scenario: Benchmark query plans
- **WHEN** any of the 30 benchmark queries is parsed, bound against the benchmark catalog snapshot, and planned
- **THEN** planning returns a complete logical plan and the bound statement is unchanged

#### Scenario: Failure returns nothing
- **WHEN** planning fails at any point
- **THEN** an exception is thrown and no partial plan is observable

### Requirement: Deterministic plans
Planning the same bound statement repeatedly or concurrently SHALL produce structurally equal plans. The plans MUST have equal operator IDs, schemas, alternatives, and explain text. No planner output may depend on hash iteration order, object identity, or thread scheduling.

#### Scenario: Repeated and concurrent planning
- **WHEN** every benchmark query is planned repeatedly and concurrently on a bounded executor
- **THEN** every plan for one query has identical explain text and is structurally equal

### Requirement: Native-shaped logical operators
Logical operators SHALL use native `v0.21.1` `LogicalOperatorType` names and codes. Each operator SHALL expose its children in native order, its output schema, and a stable operator ID. The plan root's output expressions SHALL match the bound statement's result columns in order.

#### Scenario: Operator type codes
- **WHEN** the logical operator type list is compared with the tag's `LogicalOperatorType` enumeration
- **THEN** every name and ordinal code matches

#### Scenario: Result columns
- **WHEN** benchmark query 1 is planned
- **THEN** the root's output expressions are `p.firstName` and `p.lastName` in that order, with the bound result's column names

### Requirement: Query graph planning
Each connected query graph SHALL be planned as a node-table scan followed by relationship extensions. The extensions MUST cover every node and relationship of the graph exactly once, and each extension MUST use the direction implied by its bound endpoint. Disconnected graphs SHALL be combined by cross product in collection order.

#### Scenario: Connected branch
- **WHEN** benchmark query 1 (`p` with two outgoing relationships) is planned
- **THEN** the plan scans one node table, extends both relationships from `p`, and binds `pl` and `t` once each

#### Scenario: Reverse direction
- **WHEN** benchmark query 2 extends from `p` along `(p)<-[:postHasCreator]-(post)`
- **THEN** the extension is backward from `p` over `postHasCreator`

#### Scenario: Disconnected graphs
- **WHEN** a statement binds two query graphs that share no variable
- **THEN** the plan joins their subplans with a cross product, left graph first

### Requirement: Cycle closure is explicit
A relationship whose endpoints are both already bound SHALL close the cycle through an explicit join on both endpoint internal IDs. A cycle MUST NOT be closed implicitly, and MUST NOT be closed by rebinding a node variable.

#### Scenario: Benchmark query 30
- **WHEN** benchmark query 30 is planned
- **THEN** the plan contains a join whose keys are the internal IDs of both endpoints of the closing relationship, and `creator` is bound by one node expression only

#### Scenario: Tree-shaped pattern
- **WHEN** benchmark query 22 is planned
- **THEN** the plan contains no multi-key cycle join

### Requirement: Predicate placement
The bound predicate SHALL be split on `AND` into conjuncts in native order. Each conjunct SHALL be applied by a filter at the first point where all its variables are bound. Conjuncts without variables and conjuncts spanning disconnected graphs SHALL be applied above the cross product. A conjunct MUST be applied exactly once.

#### Scenario: Filter after binding
- **WHEN** benchmark query 9 is planned
- **THEN** `l.name = "Tallinn"` is filtered only after `l` is bound and `p.lastName = "Johansson"` only after `p` is bound

#### Scenario: Every conjunct once
- **WHEN** any benchmark plan is inspected
- **THEN** the conjuncts of its filters equal the bound predicate's conjuncts as a multiset

### Requirement: Property collection
Every node property used anywhere in the statement SHALL be scanned by the operator that binds that node. Every relationship property used SHALL be scanned by the extension that binds the relationship. A plan MUST NOT reference a property before the operator that produces it.

#### Scenario: Properties available before use
- **WHEN** any benchmark plan is checked operator by operator
- **THEN** every expression an operator consumes is in its input schema scope

### Requirement: Projection body operators
The projection body SHALL be planned with explicit native-ordered operators:
- aggregate-input projection, then aggregate, when the projection aggregates;
- projection and distinct for `DISTINCT`;
- projection and order-by for `ORDER BY`;
- a final projection;
- multiplicity reducer and limit for `SKIP`/`LIMIT`.

A statement without a reading clause SHALL start from a dummy scan.

#### Scenario: Implicit grouping with order and limit
- **WHEN** benchmark query 11 is planned
- **THEN** the plan aggregates `COUNT(DISTINCT p.ID)` grouped by exactly `o.name` (the binder adds internal-ID keys only for grouped node or relationship variables, and query 11 groups by neither), then orders by `num_e` descending, projects, and applies limit 1

#### Scenario: Result distinct with limit
- **WHEN** benchmark query 5 is planned
- **THEN** the plan applies distinct over `p.firstName, p.lastName`, then a multiplicity reducer and limit 10

#### Scenario: Boolean aggregate comparison
- **WHEN** benchmark query 30 is planned
- **THEN** an aggregate computes `COUNT(DISTINCT c.ID)` without grouping keys and a projection above it computes `GREATER_THAN(COUNT(DISTINCT c.ID), 0)` as `has_self_reply`

#### Scenario: No reading clause
- **WHEN** `RETURN 1 < 2` is planned
- **THEN** the plan is a projection over a dummy scan

### Requirement: Factorization schemas
Every operator SHALL publish a schema of factorization groups. Each group records its expressions and whether it is flat or single-state. An operator MUST consume only expressions in its input scope. An operator MUST explicitly flatten every group that its native rule requires flat before consuming it. Ties that native leaves implementation-defined SHALL resolve by lowest group position.

#### Scenario: Extension creates a group
- **WHEN** an extension binds a neighbor node
- **THEN** the neighbor's internal ID and relationship expressions are in a new unflat group, and the bound node's group is flat

#### Scenario: Distinct flattens its inputs
- **WHEN** benchmark query 5 plans its distinct
- **THEN** every group the distinct keys depend on is flat at the distinct's input

#### Scenario: Undeclared domain rejected
- **WHEN** a test constructs an operator over an expression outside its input scope
- **THEN** plan construction fails with a planner invariant error

### Requirement: Physical alternatives are annotations
The plan SHALL record, without choosing, which physical access forms are legal:
- node scan, or primary-key index lookup for a single-table primary-key equality with a constant;
- extension, or packed CSR extension;
- hash join, or intersection for cycle closure;
- semi-mask eligibility;
- direct count or existence for eligible aggregates.

AST and bound nodes MUST NOT carry these choices.

#### Scenario: Primary-key lookup candidate
- **WHEN** benchmark query 3 is planned
- **THEN** the scan of `post` is a node scan annotated with a primary-key lookup candidate for `post.ID = 962077547172`

#### Scenario: Non-key equality is not a lookup candidate
- **WHEN** benchmark query 6 is planned
- **THEN** `o.name = "Nova_Air"` produces no primary-key lookup candidate

#### Scenario: Existence candidate
- **WHEN** benchmark queries 21 through 30 are planned
- **THEN** each aggregate whose only consumer compares it with `> 0` is annotated as an existence candidate, and the plan still computes the full aggregate

### Requirement: Join-order alternatives
The planner SHALL enumerate legal plans for each query graph. Each plan uses a start scan, extensions, multi-key hash joins, and intersections, within the native enumeration limits. Every enumerated plan SHALL satisfy the same schema and coverage rules as the reference plan. Truncation at a limit SHALL be reported, never silent.

#### Scenario: Alternatives include the reference plan
- **WHEN** the alternatives of each benchmark query graph are enumerated
- **THEN** the reference plan's join order is among them, and every alternative passes the plan validator

#### Scenario: Different start nodes
- **WHEN** the alternatives of benchmark query 2 are enumerated
- **THEN** plans starting from a scan of `p` and from a scan of `post` are both present

#### Scenario: Cycle alternatives
- **WHEN** the alternatives of benchmark query 30 are enumerated
- **THEN** both a multi-key hash-join closure and an intersection closure are present

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: optional match, recursive and shortest paths, subqueries, `UNWIND`, `UNION`, table functions, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

#### Scenario: Optional match placeholder
- **WHEN** the planner is given a bound statement whose match clause is optional
- **THEN** planning fails with the unsupported-plan diagnostic naming optional match

#### Scenario: Placeholder audit
- **WHEN** the proposal placeholder audit runs
- **THEN** the planner placeholder resolves to one support entry and every listed construct fails through `UnsupportedFeatureException`

### Requirement: Deterministic explain and serialization
Every plan SHALL render deterministic explain text. The text lists each operator's ID, its native type name, and its native-style printed expressions, in tree order. Expressions are identified by their binder unique names. Operator IDs SHALL be assigned by plan structure, never by object identity. A compact join encoding in the native test form SHALL also be available.

#### Scenario: Golden plans
- **WHEN** the explain text of each benchmark plan is compared with its reviewed golden
- **THEN** all 30 match, and a perturbed golden fails the test

#### Scenario: Join encoding
- **WHEN** the compact encoding of benchmark query 2's reference plan is rendered
- **THEN** it uses the native `HJ`/`E`/`S`/`Filter`/`CP`/`I` encoding forms

### Requirement: Semantic equivalence before optimization
On deterministic small in-memory graphs, a test row interpreter SHALL agree with a naive evaluation of the bound statement. Each reference plan SHALL return the same statement result, with bags compared as bags and ordered results as sequences. Each enumerated alternative is a query-graph plan, so it SHALL return the same multiset of pattern bindings.

#### Scenario: Reference and alternatives agree
- **WHEN** each benchmark query runs on seeded small graphs (including empty tables, nulls, and cycles) through its reference plan, its alternatives, and the naive evaluator
- **THEN** the reference plan's statement result and every alternative's bindings agree with the naive evaluator

#### Scenario: Self-reply cycle
- **WHEN** query 30 runs on a graph with and without a comment that replies to its creator's own post
- **THEN** the plans return `true` and `false` respectively
