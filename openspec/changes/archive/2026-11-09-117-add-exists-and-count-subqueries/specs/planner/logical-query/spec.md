# Spec Delta

## MODIFIED Requirements

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: the optional-match primary-key lookup leg, shortest paths, `UNWIND`, `UNION`, table functions, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

#### Scenario: Optional match placeholder
- **WHEN** the planner is given a bound statement whose optional leg native would plan as a primary-key lookup
- **THEN** planning fails with the unsupported-plan diagnostic naming the optional-match primary-key lookup, and any other optional leg produces a plan

#### Scenario: Subqueries are planned
- **WHEN** the planner is given a bound statement with an `EXISTS` or `COUNT` subquery
- **THEN** it produces a plan, where it previously failed through the unsupported-plan entry

#### Scenario: Placeholder audit
- **WHEN** the proposal placeholder audit runs
- **THEN** the planner placeholder resolves to one support entry and every listed construct fails through `UnsupportedFeatureException`

### Requirement: Optimizer-only shape absent from planner output
Planner output SHALL contain no SIP information other than the prohibitions native's planner sets (`PROHIBIT_PROBE_TO_BUILD` on a hash join, `PROHIBIT` on an intersection), and no semi masker, chosen index scan, pushed predicate, top-k order-by, or estimate. It SHALL contain an accumulate only where an optional match or a subquery plans one: an `OPTIONAL_` accumulate over an empty previous plan, or the `REGULAR` accumulate probe child of a correlated left, mark or count join. These other forms exist only for rewrites. The planner-output checkpoint MUST reject a plan that contains any of them.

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

#### Scenario: Subquery accumulates are planner output
- **WHEN** a correlated expressions-scan `EXISTS` subquery and a correlated expressions-scan `COUNT` subquery are planned
- **THEN** the planner-output checkpoint accepts both plans

### Requirement: Accumulate for probe-to-build SIP
The plan SHALL support native `Accumulate` of type `REGULAR` without a mark. It materializes its child for probe-to-build SIP or as the outer side of a correlated optional leg or correlated subquery, and keeps its child's expressions in scope. An `ON_PROBE` hash join or intersection SHALL have an accumulate as its probe child, with the semi masker below it. An `OPTIONAL_` accumulate without a mark SHALL be supported for an optional match over an empty previous plan, and its child's expressions SHALL be nullable. A logical accumulate SHALL carry no mark: native marks come from MERGE and from marked optional matches, which this project does not plan, so a marked accumulate is unrepresentable rather than rejected.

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
A hash join SHALL accept every native `JoinType` (`INNER`, `LEFT`, `MARK`, `COUNT`) and be printable. All four are supported. A `MARK` join SHALL carry its mark expression, and every other join SHALL carry none.

#### Scenario: Left join is printable and valid
- **WHEN** a test constructs a `LEFT` hash join with flat probe keys and validates it at every checkpoint
- **THEN** explain renders it with its join type, and validation succeeds

#### Scenario: Mark join is printable and valid
- **WHEN** a test constructs a `MARK` hash join with its mark expression and validates it at every checkpoint
- **THEN** explain renders its join type and mark, and validation succeeds

#### Scenario: Non-inner join is printable but unsupported
- **WHEN** a test constructs a `MARK` hash join keyed on a property value, as a property-correlated subquery plans it, and validates it at every checkpoint
- **THEN** explain renders it and validation succeeds, and only physical mapping rejects its value key

#### Scenario: Mark expression only on a mark join
- **WHEN** a test constructs a `MARK` join without a mark, or another join type with one
- **THEN** construction fails with a planner invariant error

## ADDED Requirements

### Requirement: Subqueries are planned where they are evaluated
Before a filter or projection is appended, every subquery expression it contains that is not yet in the plan's scope SHALL be planned over that plan, as native `planSubqueryIfNecessary` does from `appendFilter` and `appendProjection`. This SHALL hold for filters appended during join enumeration, so a subquery predicate is planned on each candidate plan where its outer variables are first all matched. A subquery's own variables SHALL not count as outer variables when the predicate is placed.

#### Scenario: Subquery predicate in a match
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` is planned
- **THEN** a filter `NOT` over the subquery's mark lies above the mark join with only flattens between them, and the mark join's probe side binds both `a._ID` and `b._ID`

#### Scenario: Subquery in a projection
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) }` is planned
- **THEN** the count join lies below the projection, and the projection reads the subquery's column

#### Scenario: Subquery inside an aggregate
- **WHEN** `MATCH (a:Person) RETURN SUM(COUNT { MATCH (a)-[:knows]->(b:Person) })` is planned
- **THEN** the count join lies below the aggregate

### Requirement: Correlated expressions of a subquery
A subquery's correlated expressions SHALL be, as native `getDependentExprs` computes them, the expressions in the outer plan's scope that the subquery depends on: the internal IDs of its nodes that the outer plan already projects, and the outer expressions its predicate reads.

#### Scenario: Shared nodes
- **WHEN** the subquery of `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` is analysed
- **THEN** its correlated expressions are the internal IDs of `a` and `b`

#### Scenario: Outer property
- **WHEN** the subquery of `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` is analysed
- **THEN** its correlated expressions include `a.ID` and `a._ID`

### Requirement: Subquery strategy
A subquery without correlated expressions SHALL be planned standalone, followed by a keyless aggregate of its `COUNT_STAR` (and, for `EXISTS`, a projection of `COUNT_STAR() > 0`), and joined to the outer plan by a `REGULAR` cross product. A correlated subquery whose predicates pass the native predicate pull-up analysis SHALL be unnested. Every other correlated subquery SHALL be planned as a correlated expressions-scan leg.

#### Scenario: Uncorrelated subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (b:Person) WHERE b.ID = 3 } RETURN a.ID` is planned
- **THEN** the outer plan and the aggregate over the filtered scan of `b` are joined by a cross product, the outer plan first

#### Scenario: Node-correlated subquery unnests
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` is planned
- **THEN** the subquery is unnested

#### Scenario: Non-equality outer property is correlated
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` is planned
- **THEN** the subquery uses the correlated expressions-scan strategy, and its join is keyed on `a.ID` and `a._ID`

### Requirement: Unnested subquery
An unnested subquery SHALL be planned in a new context with the analysis's non-correlated predicates, its graphs in the reference join order. A correlated node SHALL be an ID-only scan unless it has a constant predicate. The subquery SHALL be the build side of its join on the analysis's join conditions, with the outer plan as the probe side.

#### Scenario: Unnested mark join
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` is planned
- **THEN** a `MARK` join keyed on `a._ID` and `b._ID` has the outer plan as probe and, as build, an ID-only scan of one endpoint extended to the other

### Requirement: Correlated expressions-scan subquery
A correlated expressions-scan subquery SHALL wrap the outer plan in a `REGULAR` accumulate of the correlated expressions. Its build side SHALL be planned in a new context with all subquery predicates, where correlated nodes are not scanned. They come from an expressions scan of the correlated expressions, filtered by the predicates over only those expressions, then a distinct on them. The join SHALL be keyed on each correlated expression with itself.

#### Scenario: Expressions-scan build side
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` is planned
- **THEN** the probe side is an accumulate of the correlated expressions over the scan of `a`, and the build side extends from a distinct over an expressions scan of them to `b`, filtered on `b.ID > a.ID`

### Requirement: Exists subqueries plan a mark join
An `EXISTS` subquery SHALL be the build side of a `MARK` hash join whose mark is the subquery expression itself, with the outer plan as probe. The mark SHALL be a non-nullable `BOOL` column, placed in the group of the first probe key. Probe keys SHALL be flat when there is more than one key, and otherwise as native `requireFlatProbeKeys` decides from the build key's uniqueness. The build side SHALL add no other column to the probe's scope.

#### Scenario: Mark schema
- **WHEN** the plan of `MATCH (a:Person) WHERE (a)-[:knows]->(:Person) RETURN a.ID` is inspected
- **THEN** the mark join's schema is the probe's schema plus the `BOOL` mark in `a._ID`'s group, and no build-side expression

#### Scenario: Two keys need flat probe keys
- **WHEN** a mark join has two keys in an unflat group
- **THEN** the factorized plan flattens them below the join, and validation without the flatten fails

### Requirement: Count subqueries plan a count join
A `COUNT` subquery SHALL be planned as its graph followed by an aggregate grouped by the build-side join keys with the subquery's `COUNT_STAR` as its aggregate, under the subquery's unique name. That aggregate SHALL be the build side of a `COUNT` hash join with the outer plan as probe. The count SHALL be a non-nullable `INT64` column, and the probe keys SHALL be flat.

#### Scenario: Count join shape
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) }` is planned
- **THEN** the build side is an aggregate grouped by the build key with one `COUNT_STAR`, the join is `COUNT`, and its probe key group is flat

### Requirement: Nested subqueries plan inside their enclosing subquery
A subquery inside another subquery's WHERE SHALL be planned over the enclosing subquery's plan, with that plan as its outer plan, by the same rules.

#### Scenario: Nested exists
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH (b)-[:knows]->(c:Person) } } RETURN a.ID` is planned
- **THEN** the inner mark join lies in the build side of the outer mark join, with the outer subquery's plan of `b` as its probe
