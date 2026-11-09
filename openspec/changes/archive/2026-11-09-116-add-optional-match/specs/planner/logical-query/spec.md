# Spec Delta

## ADDED Requirements

### Requirement: Optional match planning
An `OPTIONAL_MATCH` clause SHALL be planned as native `planOptionalMatch` plans it without a mark or hint. Over an empty previous plan, its graph SHALL be planned with all its predicates, followed by an `OPTIONAL_` accumulate. Over a previous plan with no correlated expressions, its graph SHALL be planned standalone with its predicates and joined by an `OPTIONAL_` cross product, the previous plan first. Otherwise it SHALL be planned as a correlated leg.

#### Scenario: Optional match as the first clause
- **WHEN** `OPTIONAL MATCH (a:Person) WHERE a.ID < 0 RETURN COUNT(*)` is planned
- **THEN** the aggregate reads an `OPTIONAL_` accumulate over the filtered scan of `a`, and there is no hash join

#### Scenario: Uncorrelated optional leg
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (b:Organisation) WHERE b.ID = 1 RETURN a.ID, b.ID` is planned
- **THEN** the previous plan and the leg's filtered scan of `b` are joined by an `OPTIONAL_` cross product, the previous plan first

#### Scenario: Optional clauses plan in order
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN COUNT(*)` is planned
- **THEN** the second optional leg's left join has the first optional leg's left join in its probe side

### Requirement: Correlated expressions of an optional leg
The correlated expressions of an optional leg SHALL be, as native `getCorrelatedExprs` computes them, every expression in the previous plan's scope that a leg predicate depends on, followed by the internal ID of every leg node the previous plan already projects, each once. A leg predicate that references only an outer property therefore makes the leg correlated.

#### Scenario: Shared node
- **WHEN** the leg of `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is analysed
- **THEN** its correlated expressions are `a._ID`

#### Scenario: Outer property in the WHERE
- **WHEN** the leg of `MATCH (a:Person) OPTIONAL MATCH (b:Person) WHERE b.ID = a.ID RETURN b.ID` is analysed
- **THEN** its correlated expressions are `a.ID`, and the leg is correlated although it shares no node

### Requirement: Correlated optional leg strategy
A correlated leg SHALL choose its strategy as native `CorrelatedOptionalLegDecision` decides it from the native predicate pull-up analysis. A leg eligible for the primary-key lookup strategy SHALL fail through the unsupported-plan entry naming the optional-match primary-key lookup. A leg that can be unnested and has every correlated node constant-filtered, or a join condition between different variables, SHALL be an unnested leg. Every other leg SHALL be a correlated expressions-scan leg.

#### Scenario: Common shape is correlated
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID` is planned
- **THEN** the leg uses the correlated expressions-scan strategy

#### Scenario: Constant-filtered correlated node unnests
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN b.ID` is planned
- **THEN** the leg is unnested

#### Scenario: Primary-key lookup leg
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (b:Person) WHERE b.ID = a.ID RETURN b.ID` is planned
- **THEN** planning fails with the unsupported-plan diagnostic naming the optional-match primary-key lookup, before a plan is produced

### Requirement: Unnested optional leg
An unnested leg SHALL be planned in a new context with the analysis's non-correlated predicates. A correlated node SHALL be an ID-only scan with its cardinality capped at the previous plan's, unless it has a constant predicate. The leg SHALL be the build side of a `LEFT` hash join on the analysis's join conditions, with the previous plan as the probe side. No leg predicate SHALL be evaluated above the join.

#### Scenario: Unnested left join
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN b.ID` is planned
- **THEN** a `LEFT` hash join keyed on `a._ID` has the previous plan as probe and, as build, a filtered scan of `a` extended to `b`, and no filter above the join references the leg

### Requirement: Correlated expressions-scan optional leg
A correlated expressions-scan leg SHALL wrap the previous plan in a `REGULAR` accumulate of the correlated expressions. Its build side SHALL be planned in a new context with all leg predicates, where correlated nodes are not scanned. They come from an expressions scan of the correlated expressions, filtered by the predicates over only those expressions, then a distinct on them. The leg SHALL be the build side of a `LEFT` hash join keyed on each correlated expression with itself.

#### Scenario: Expressions-scan build side
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID` is planned
- **THEN** the probe side is an accumulate of `a._ID` over the scan of `a`, the build side extends from a distinct over an expressions scan of `a._ID` to `b`, and the join is `LEFT` on `a._ID`

#### Scenario: WHERE stays in the leg
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID, b.ID` is planned
- **THEN** the filter on `b.ID` lies in the build side, and no filter above the left join references `b`

#### Scenario: Non-equality correlation keys on a property
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.birthday > a.birthday RETURN b.ID` is planned
- **THEN** the leg uses the correlated strategy, and the left join is keyed on `a.birthday` and `a._ID`

### Requirement: Left hash join schema
A `LEFT` hash join SHALL derive its schema as native `LogicalHashJoin` does for every join type, and SHALL require every probe key group flat. Factorization SHALL flatten every probe key group, and every build group except one key group. Every build expression a `LEFT` join adds to the probe's scope SHALL be nullable.

#### Scenario: Flat probe keys
- **WHEN** a `LEFT` hash join's probe key lies in an unflat group
- **THEN** the factorized plan flattens that group below the join, and validation without the flatten fails

## MODIFIED Requirements

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: the optional-match primary-key lookup leg, shortest paths, subqueries, `UNWIND`, `UNION`, table functions, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

#### Scenario: Optional match placeholder
- **WHEN** the planner is given a bound statement whose optional leg native would plan as a primary-key lookup
- **THEN** planning fails with the unsupported-plan diagnostic naming the optional-match primary-key lookup, and any other optional leg produces a plan

#### Scenario: Placeholder audit
- **WHEN** the proposal placeholder audit runs
- **THEN** the planner placeholder resolves to one support entry and every listed construct fails through `UnsupportedFeatureException`

### Requirement: Accumulate for probe-to-build SIP
The plan SHALL support native `Accumulate` of type `REGULAR` without a mark. It materializes its child for probe-to-build SIP or as the outer side of a correlated optional leg, and keeps its child's expressions in scope. An `ON_PROBE` hash join or intersection SHALL have an accumulate as its probe child, with the semi masker below it. An `OPTIONAL_` accumulate without a mark SHALL be supported for an optional match over an empty previous plan, and its child's expressions SHALL be nullable. A logical accumulate SHALL carry no mark: native marks come from MERGE and from marked subqueries, which this change does not plan, so a marked accumulate is unrepresentable rather than rejected.

#### Scenario: Probe-to-build SIP shape
- **WHEN** a test sets `ON_PROBE`, `PROBE_DEPENDS_ON_BUILD`, `PROBE_TO_BUILD` on a hash join whose probe child is an accumulate over a semi masker keyed on the join node ID
- **THEN** the plan passes the before-physical-mapping checkpoint, and the masker's targets are scans of that node on the build side

#### Scenario: Factorized intersection SIP
- **WHEN** a flatten-free intersection with `ON_PROBE` SIP over an accumulated semi masker is reconstructed, so a flatten sits above the accumulate
- **THEN** the plan passes the before-physical-mapping checkpoint and the masker targets the key node's scan in its build

#### Scenario: Optional accumulate
- **WHEN** a test validates an `OPTIONAL_` accumulate without a mark
- **THEN** every checkpoint accepts it

#### Scenario: Optional accumulate expressions are nullable
- **WHEN** `OPTIONAL MATCH (a:Person) RETURN a.ID` is planned
- **THEN** every expression in the `OPTIONAL_` accumulate's schema is nullable

#### Scenario: Accumulate carries no mark
- **WHEN** a logical accumulate is built
- **THEN** it holds only its accumulate type, child and schema, so no marked accumulate reaches validation or mapping

### Requirement: Native join kinds
A hash join SHALL accept every native `JoinType` (`INNER`, `LEFT`, `MARK`, `COUNT`) and be printable. `INNER` and `LEFT` joins are supported. Validation of a plan containing a `MARK` or `COUNT` join MUST fail through the unsupported-plan entry, naming the join kind.

#### Scenario: Left join is printable and valid
- **WHEN** a test constructs a `LEFT` hash join with flat probe keys and validates it at every checkpoint
- **THEN** explain renders it with its join type, and validation succeeds

#### Scenario: Non-inner join is printable but unsupported
- **WHEN** a test constructs a `MARK` hash join and validates it at any checkpoint
- **THEN** explain renders it, and validation fails with `UnsupportedFeatureException` naming the mark join

### Requirement: Optimizer-only shape absent from planner output
Planner output SHALL contain no SIP information other than the prohibitions native's planner sets (`PROHIBIT_PROBE_TO_BUILD` on a hash join, `PROHIBIT` on an intersection), and no semi masker, chosen index scan, pushed predicate, top-k order-by, or estimate. It SHALL contain an accumulate only where an optional match plans one: an `OPTIONAL_` accumulate over an empty previous plan, or the `REGULAR` accumulate probe child of a correlated left join. These other forms exist only for rewrites. The planner-output checkpoint MUST reject a plan that contains any of them.

#### Scenario: Benchmark plans carry no optimizer-only shape
- **WHEN** the 30 benchmark queries are planned
- **THEN** every hash join and intersection has SIP position `NONE`, every scan has type `SCAN` with no pushed predicate, no order-by has a skip or limit, and no accumulate is present

#### Scenario: Planner-output checkpoint rejects rewrite shape
- **WHEN** a test validates a plan containing a semi masker at the planner-output checkpoint
- **THEN** validation fails with a planner invariant error

#### Scenario: Native planner prohibitions are planner output
- **WHEN** a hash join carries `PROHIBIT_PROBE_TO_BUILD`, or an intersection carries `PROHIBIT`, with dependency and direction `NONE`
- **THEN** the planner-output checkpoint accepts the plan, and a hash join carrying `PROHIBIT` is still rejected

#### Scenario: Optional match accumulates are planner output
- **WHEN** an optional match over an empty previous plan, and a correlated expressions-scan optional leg, are planned
- **THEN** the planner-output checkpoint accepts both plans, and rejects a `REGULAR` accumulate anywhere else

### Requirement: Correlated matches join on shared node IDs
When a `MATCH` reading clause is planned over a non-empty previous plan, predicates that depend only on the new clause's variables SHALL be pushed into the new query graph, and the others pulled up as filters after the join. If the new graph binds node internal IDs that the previous plan already projects, the graph SHALL be planned in a new context and joined with the previous plan by an inner hash join on those IDs. Otherwise it SHALL be joined by a cross product. An `OPTIONAL_MATCH` clause SHALL follow the optional match planning requirements instead.

#### Scenario: Correlated node
- **WHEN** a hand-built two-part query projects node `a` in its first part and matches `(a)-[:knows]->(c:Person)` in its second
- **THEN** the second part's graph is planned in a new context and joined to the previous plan by an inner hash join on `a`'s internal ID

#### Scenario: Pulled-up predicate
- **WHEN** a second-part predicate references a variable that only the previous plan projects
- **THEN** it is evaluated by a filter above the join, not inside the new graph's plan

#### Scenario: Match after an optional match
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is planned
- **THEN** the third clause joins by an inner hash join on `b._ID` above the left join
