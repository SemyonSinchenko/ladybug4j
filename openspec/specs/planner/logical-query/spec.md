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
Logical operators SHALL use native `v0.22.1` `LogicalOperatorType` names and codes. Each operator SHALL expose its children in native order, its output schema, and a stable operator ID. The plan root's output expressions SHALL match the bound statement's result columns in order.

#### Scenario: Operator type codes
- **WHEN** the logical operator type list is compared with the tag's `LogicalOperatorType` enumeration
- **THEN** every name and ordinal code matches, including `GROUPED_REACHABLE_COUNT` after `FLATTEN` and the shifted codes of every later type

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

A statement without a reading clause SHALL start from a dummy scan. The aggregate SHALL compute each aggregate unique name once, however often the projection repeats it.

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

#### Scenario: Repeated aggregate
- **WHEN** `MATCH (p:Person) RETURN count(p.ID), count(p.ID), count(*), count(*) AS c` is planned
- **THEN** the aggregate computes `COUNT(p.ID)` and `COUNT_STAR()` once each, and the final projection reads each of them for two columns

### Requirement: Factorization schemas
Every operator SHALL publish a schema of factorization groups. Each group records its expressions and whether it is flat or single-state. An operator MUST consume only expressions in its input scope. An operator MUST explicitly flatten every group that its native rule requires flat before consuming it. Ties that native leaves implementation-defined SHALL resolve by lowest group position. Operators derive their schema without enforcing scope or flatness. The validation checkpoints enforce both. Construction fails only for a structurally malformed operator.

#### Scenario: Extension creates a group
- **WHEN** an extension binds a neighbor node
- **THEN** the neighbor's internal ID and relationship expressions are in a new unflat group, and the bound node's group is flat

#### Scenario: Distinct flattens its inputs
- **WHEN** benchmark query 5 plans its distinct
- **THEN** every group the distinct keys depend on is flat at the distinct's input

#### Scenario: Undeclared domain rejected
- **WHEN** a test constructs an operator over an expression outside its input scope and validates the plan at any checkpoint
- **THEN** validation fails with a planner invariant error

#### Scenario: Unflat input is constructible
- **WHEN** a test constructs a distinct directly over an extension, without a flatten
- **THEN** construction succeeds and the distinct's schema follows the native rule, but every checkpoint except flatten-free validation rejects the plan

#### Scenario: Malformed operator rejected at construction
- **WHEN** a test constructs a flatten of a missing group position, a distinct without keys, or an extension whose endpoints do not match its relationship
- **THEN** construction fails with a planner invariant error

### Requirement: Physical alternatives are annotations
The plan SHALL record, without choosing, which physical access forms are legal:
- node scan, or primary-key index lookup for a single-table primary-key equality with a literal or a query parameter;
- extension, or packed CSR extension;
- hash join, or intersection for cycle closure;
- semi-mask eligibility;
- direct count or existence for eligible aggregates.

AST and bound nodes MUST NOT carry these choices. The planner never chooses a form. When a later rewrite chooses one, the chosen operator or field replaces its candidate, and the candidate MUST NOT remain on that operator.

#### Scenario: Primary-key lookup candidate
- **WHEN** benchmark query 3 is planned
- **THEN** the scan of `post` is a node scan annotated with a primary-key lookup candidate for `post.ID = 962077547172`

#### Scenario: Non-key equality is not a lookup candidate
- **WHEN** benchmark query 6 is planned
- **THEN** `o.name = "Nova_Air"` produces no primary-key lookup candidate

#### Scenario: Existence candidate
- **WHEN** benchmark queries 21 through 30 are planned
- **THEN** each aggregate whose only consumer compares it with `> 0` is annotated as an existence candidate, and the plan still computes the full aggregate

#### Scenario: Chosen form replaces its candidate
- **WHEN** a test turns the `post` scan of benchmark query 3 into a chosen primary-key scan and keeps the lookup candidate on it
- **THEN** every checkpoint rejects the plan

#### Scenario: Parameter lookup candidate
- **WHEN** `MATCH (p:Post) WHERE p.ID = $id RETURN p.ID` is planned with `id` as an `INT64`
- **THEN** the scan of `p` is annotated with a primary-key lookup candidate whose key is the parameter, and the plan is the same for every `INT64` value of `id`

#### Scenario: Untyped null parameter lookup
- **WHEN** the same query is planned and executed with `id` as an untyped null
- **THEN** the parameter takes the key's type, the scan is annotated with the same lookup candidate, and the query returns no rows

### Requirement: Join-order alternatives
The planner SHALL enumerate legal plans for each query graph from start scans, extensions, multi-key hash joins, intersections, and primary-key lookup joins, within the native limits. By default it SHALL extend only as `isNodeSequentialOnPlan` allows; a transition beyond native's SHALL follow "Native join-order transitions" of the `optimizer/graph-aware` capability, which keeps the recorded native workload plans as its regression guards. Every plan SHALL satisfy the reference plan's schema and coverage rules. Only statistics-free enumeration seeds the reference plan. Truncation SHALL be reported. Intersection candidates SHALL count a selected relationship's endpoints as connected, as native does.

#### Scenario: Alternatives include the reference plan
- **WHEN** the alternatives of each benchmark query graph are enumerated without statistics
- **THEN** the reference plan's join order is among them, and every alternative passes the plan validator

#### Scenario: Unfiltered extension chains are not continued
- **WHEN** a two-hop path `(a)-[]->(b)-[]->(c)` without predicates is enumerated with a cost model and the default transitions
- **THEN** no complete plan scans `a` and extends to `b` and then to `c`; the second relationship joins through a hash join or a plan that scans `b`

#### Scenario: A filter inside the chain allows continuing it
- **WHEN** a plan scans `a`, extends to `b`, and filters, and then extends to `c`
- **THEN** the enumerator may extend from `b` and from `c` on top of it; a filter on the scan of `a` allows it as well, and a filter above the outermost extension does not

#### Scenario: Different start nodes
- **WHEN** the alternatives of benchmark query 2 are enumerated
- **THEN** plans starting from a scan of `p` and from a scan of `post` are both present

#### Scenario: Cycle alternatives
- **WHEN** the alternatives of benchmark query 30 are enumerated
- **THEN** both a multi-key hash-join closure and an intersection closure are present

#### Scenario: Lookup-join alternative
- **WHEN** a query graph meets the lookup-join conditions of the `optimizer/graph-aware` capability
- **THEN** its alternatives include a primary-key lookup over the outer plan that binds the join node's remaining properties, encoded as native `LKP(...)`, and it passes the plan validator

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: the optional-match primary-key lookup leg, grouped reachable counts, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

#### Scenario: Optional match placeholder
- **WHEN** the planner is given a bound statement whose optional leg native would plan as a primary-key lookup
- **THEN** planning fails with the unsupported-plan diagnostic naming the optional-match primary-key lookup, and any other optional leg produces a plan

#### Scenario: Subqueries are planned
- **WHEN** the planner is given a bound statement with an `EXISTS` or `COUNT` subquery
- **THEN** it produces a plan, where it previously failed through the unsupported-plan entry

#### Scenario: Placeholder audit
- **WHEN** the proposal placeholder audit runs
- **THEN** the planner placeholder resolves to one support entry and every listed construct fails through `UnsupportedFeatureException`

### Requirement: Deterministic explain and serialization
Every plan SHALL render deterministic explain text. The text lists each operator's ID, its native type name, and its native-style printed expressions, in tree order. Expressions are identified by their binder unique names. Operator IDs SHALL be assigned by plan structure, never by object identity. A compact join encoding in the native test form SHALL also be available. Explain SHALL print SIP information, a chosen scan type, pushed predicates, and estimates only when set, so unchanged operators print byte-identically.

#### Scenario: Golden plans
- **WHEN** the explain text of each benchmark plan is compared with its reviewed golden
- **THEN** all 30 match, and a perturbed golden fails the test

#### Scenario: Join encoding
- **WHEN** the compact encoding of benchmark query 2's reference plan is rendered
- **THEN** it uses the native `HJ`/`E`/`S`/`Filter`/`CP`/`I` encoding forms

#### Scenario: Index scan encoding
- **WHEN** a plan containing a primary-key scan is encoded
- **THEN** that scan is encoded as native `IndexScan(var)` instead of `S(var)`

### Requirement: Semantic equivalence before optimization
On deterministic small in-memory graphs, a test row interpreter SHALL agree with a naive evaluation of the bound statement. Each reference plan SHALL return the same statement result, with bags compared as bags and ordered results as sequences. Each enumerated alternative is a query-graph plan, so it SHALL return the same multiset of pattern bindings.

#### Scenario: Reference and alternatives agree
- **WHEN** each benchmark query runs on seeded small graphs (including empty tables, nulls, and cycles) through its reference plan, its alternatives, and the naive evaluator
- **THEN** the reference plan's statement result and every alternative's bindings agree with the naive evaluator

#### Scenario: Self-reply cycle
- **WHEN** query 30 runs on a graph with and without a comment that replies to its creator's own post
- **THEN** the plans return `true` and `false` respectively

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

### Requirement: Hash-join and intersection SIP information
Hash joins and intersections SHALL carry native `SIPInfo`: a `SemiMaskPosition` (`NONE`, `ON_BUILD`, `ON_PROBE`, `PROHIBIT_PROBE_TO_BUILD`, `PROHIBIT`), an `SIPDependency`, and an `SIPDirection`, with native names and codes. Validation SHALL require that every position other than `NONE` or a prohibition matches a semi masker on the side native places it, keyed on a join node ID. Flattens that factorization appends between the join and that side's maskers or accumulate are allowed. An intersection marked `PROHIBIT_PROBE_TO_BUILD` MAY carry build-to-probe semi maskers on its probe side, as `v0.22.1` places them.

#### Scenario: Native codes
- **WHEN** the SIP enumerations are compared with the tag's `side_way_info_passing.h`
- **THEN** every name and code matches

#### Scenario: Build-to-probe SIP
- **WHEN** a test sets `ON_BUILD`, `BUILD_DEPENDS_ON_PROBE`, `BUILD_TO_PROBE` on a hash join and places a semi masker on the build root keyed on the join node ID
- **THEN** the plan passes the before-physical-mapping checkpoint and explain prints the SIP information on the join

#### Scenario: SIP without its masker
- **WHEN** a hash join has position `ON_BUILD` but no semi masker on its build side
- **THEN** every checkpoint rejects the plan

#### Scenario: Intersection with probe-side masks
- **WHEN** a test builds an intersection marked `PROHIBIT_PROBE_TO_BUILD` whose probe-side node scans are masked by semi maskers on its builds
- **THEN** the plan passes every checkpoint

### Requirement: Semi masker operator
The plan SHALL support native `SemiMasker` with key type `NODE`, a target type, a node internal-ID key, and its node table IDs. Its schema SHALL equal its child's. Its targets SHALL be derived from structure: for `SCAN_NODE`, the scans of the key node in the opposite subtree of the owning join; for `EXTEND_NBR_NODE`, the extensions binding that node there; for `RECURSIVE_EXTEND_INPUT_NODE` and `RECURSIVE_EXTEND_OUTPUT_NODE`, the recursive extends there whose bound or neighbour node is the key node; for `RECURSIVE_EXTEND_PATH_NODE`, the recursive extend that owns the masker. Validation MUST reject a masker without a target.

#### Scenario: Targets are resolved
- **WHEN** a build-side semi masker keyed on `b._ID` targets `SCAN_NODE` and the probe side scans `b`
- **THEN** target resolution returns exactly that scan

#### Scenario: Recursive targets are resolved
- **WHEN** a build-side semi masker keyed on `a._ID` targets `RECURSIVE_EXTEND_INPUT_NODE` and the probe side is a recursive extend from `a`
- **THEN** target resolution returns exactly that recursive extend

#### Scenario: Unsupported key kinds
- **WHEN** a semi masker uses key type `PATH` or `NODE_ID_LIST`, or a GDS target type
- **THEN** validation fails through the unsupported-plan entry, naming the key or target kind

#### Scenario: Masker without target
- **WHEN** a semi masker's key node is not scanned or extended in the opposite subtree
- **THEN** every checkpoint rejects the plan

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

### Requirement: Order-by skip and limit for top-k
An order-by SHALL carry an optional skip and an optional limit row count. A limit makes it a native top-k. A skip without a limit MUST be rejected, since native `TopKOptimizer` never folds one. Explain SHALL print them as native `LogicalOrderBy::getExpressionsForPrinting` does. The interpreter SHALL return the ordered rows after skipping and up to the limit.

#### Scenario: Native printing
- **WHEN** an order-by with limit 1 and no skip is printed
- **THEN** its expressions print as the rendered keys, one space, and `LIMIT 1`, as native does

#### Scenario: Top-k matches order plus limit
- **WHEN** benchmark query 11 runs with its reference plan and with a variant whose order-by carries limit 1 and whose multiplicity reducer and limit are removed
- **THEN** both return the same sequence on every seeded graph

### Requirement: Chosen primary-key scan
A node scan SHALL support native scan type `PRIMARY_KEY_SCAN` with a primary-key equality key, a constant. The key replaces the equality conjunct, which no filter applies. It records the index mode it was costed with, `NATIVE` or `REBUILT`. Its group is single-state. A node scan SHALL also support `SECONDARY_INDEX_SCAN` of one table, with an index name and an equality key, a constant, on a non-primary-key property that index covers; the key replaces its equality conjunct, and the scan's group is unflat. Range keys are not representable.

#### Scenario: Valid primary-key scan
- **WHEN** a test turns the `post` scan of benchmark query 3 into a primary-key scan on `962077547172`, removes the `post.ID` filter and the lookup candidate
- **THEN** the plan passes every checkpoint that admits rewrite shapes (its stripped form at flatten-free validation), the conjunct is counted as applied once, and the interpreter returns the reference result

#### Scenario: Key on a non-primary-key property
- **WHEN** a primary-key scan uses a non-key property, a multi-table node, or a non-constant value
- **THEN** every checkpoint rejects the plan

#### Scenario: Duplicate application
- **WHEN** a primary-key scan's equality is also applied by a filter
- **THEN** every checkpoint rejects the plan because the conjunct is applied twice

#### Scenario: Valid secondary index scan
- **WHEN** a test turns the `p` scan of a person-by-first-name query into a secondary index scan on `Person_firstName_art` with key `"Justine"` and removes that equality filter
- **THEN** every checkpoint admits the plan and the conjunct is counted as applied once

### Requirement: Pushed property predicates
Node scans and extensions SHALL carry pushed property predicates: each pairs one of the operator's own properties with comparisons against constants and `IS NULL`/`IS NOT NULL` tests, the forms native `ColumnPredicateUtil::tryConvert` accepts. Pushed predicates are zone-map hints and never replace a filter. Every pushed predicate MUST also be applied by a filter.

#### Scenario: Valid pushed predicate
- **WHEN** a test pushes `l.name = "Tallinn"` onto the scan of `l` in benchmark query 9 and keeps its filter
- **THEN** the plan passes every checkpoint that admits rewrite shapes (its stripped form at flatten-free validation), explain prints the predicate on the scan, and the interpreter returns the reference result

#### Scenario: Pushed predicate without a filter
- **WHEN** a pushed predicate's conjunct is not applied by any filter
- **THEN** every checkpoint rejects the plan

#### Scenario: Unconvertible predicate
- **WHEN** a pushed predicate compares two properties, or references a property the operator does not scan
- **THEN** every checkpoint rejects the plan

### Requirement: Reference plan rule
Each connected query graph SHALL be planned for the reference plan by: scanning the first node with its collected properties; repeatedly extending the first relationship with exactly one bound endpoint (`FWD` from the source, `BWD` from the destination, `BOTH` if undirected); joining each remaining relationship as its single-relationship scan, closing a cycle with a two-key node-ID hash join; and joining each other node that has collected properties through its own scan.

#### Scenario: Property node joined by scan
- **WHEN** `MATCH (p:Person)<-[:postHasCreator]-(post:Post) WHERE p.firstName = "Lei" AND p.lastName = "Zhang" AND post.content CONTAINS "Zulu" RETURN post.ID` is planned
- **THEN** its join encoding is `HJ(post._ID){E(post)Filter()Filter()S(p)}{Filter()S(post)}`

#### Scenario: Cross-graph conjunct
- **WHEN** `MATCH (a:Person), (t:Tag) WHERE a.ID = t.ID RETURN a.ID` is planned
- **THEN** its join encoding is `Filter()CP(){S(a)}{S(t)}`

### Requirement: Recorded planner divergences
Where native relies on hash-container order, the planner SHALL use conjunct order, ascending group positions, and first-use order. Every flat transition SHALL be an explicit `Flatten` operator. Nodes without collected properties MUST NOT be joined. Undirected extensions MUST NOT materialize `_DIRECTION`. A recursive extend MUST NOT have a `PATH_PROPERTY_PROBE` above it while no path value is materialized, because native's projection push-down switches the probe to path tracking off and maps it to nothing in exactly that case.

#### Scenario: No empty node join
- **WHEN** a pattern node has no collected properties
- **THEN** the reference plan contains no scan or join for it beyond its binding extension

#### Scenario: No path-property probe
- **WHEN** a variable-length pattern whose path and recursive relationship variables are used only through `length`, or not at all, is planned
- **THEN** the plan contains no `PATH_PROPERTY_PROBE`, and its results equal the reference interpreter's

### Requirement: Native enumeration limits
Join-order enumeration SHALL plan levels up to 7 exactly and use left-deep approximation above; canonical retention SHALL keep at most 17 plans per root join kind (native `MAX_NUM_PLANS = 16` with a `>` check); a level SHALL stop accepting subgraphs above 128 (`MAX_NUM_SUBGRAPH`). Every rejected candidate SHALL be counted in the truncation counters.

#### Scenario: Cap reported
- **WHEN** a level exceeds 128 subgraphs
- **THEN** further subgraphs are rejected and counted as truncation

### Requirement: Planner error classes
`PlannerInvariantException` SHALL signal only planner defects and MUST NOT be used as a user diagnostic; `PlannerException` SHALL carry native planning messages with their prefix.

#### Scenario: Defect is not user-facing
- **WHEN** an operator consumes an out-of-scope expression
- **THEN** a `PlannerInvariantException` is raised, never a `PlannerException`

### Requirement: Query-part planning over a previous plan
The planner SHALL plan a normalized single query by planning its parts in order into one plan, as native `planSingleQuery` and `planQueryPart` do. Each part plans its reading clauses on top of the previous plan, then its projection body, then a filter for its projection-body predicate. A single-part query SHALL produce the same plan as before.

#### Scenario: Benchmark plans unchanged
- **WHEN** the 30 benchmark queries are planned
- **THEN** every logical-plan golden and every reference plan is unchanged

#### Scenario: Two parts thread the previous plan
- **WHEN** a hand-built single query with two parts is planned, where the first part matches `(a:Person)` and projects `a`, and the second matches `(b:Person)` and returns `b.ID`
- **THEN** the second part's graph is planned in a new context and combined with the first part's projection by a cross product, and the first part's projection precedes it in the plan

#### Scenario: Projection-body predicate
- **WHEN** a part carries a projection-body predicate
- **THEN** a filter for it is placed directly above that part's projection body and below the next part's operators; the body's last operator is its `LIMIT` when the body has `SKIP` or `LIMIT`, else its `DISTINCT` when it is `DISTINCT` without `ORDER BY`, else its projection

#### Scenario: Predicate after SKIP or LIMIT
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID LIMIT 10 WHERE a.ID > 5 RETURN a.ID` is planned with and without optimization, and run over people with the IDs 1 to 20
- **THEN** the filter reads the `LIMIT` in both plans, and the result is the IDs 6 to 10

#### Scenario: Predicate after DISTINCT
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b WHERE b.ID > 2 RETURN b.ID` is planned
- **THEN** the filter reads the `DISTINCT`, and the plan validates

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

### Requirement: Planning context isolation
Planning a query-graph collection in a new context SHALL save the current join-order enumeration context, plan with an empty one, and restore the saved context afterwards, as native `planQueryGraphCollectionInNewContext` does. Planning in a new context MUST NOT add or remove subgraph plans of the enclosing context.

#### Scenario: Enclosing context restored
- **WHEN** a part is planned in a new context while the enclosing context holds subgraph plans
- **THEN** after the nested planning the enclosing context holds exactly the plans it held before

### Requirement: Regular queries plan as a list of single queries
The planner SHALL plan every single query of a regular query. Several single queries SHALL be joined by a union under the first single query's columns, as native `createUnionPlan` does, with a distinct over the columns for `UNION`. Each arm SHALL be validated against its own single query.

#### Scenario: Hand-built union
- **WHEN** a bound regular query with two single-part single queries joined by `UNION` is planned
- **THEN** the plan is a distinct over a union of both single queries' plans

### Requirement: Reference interpreter key ordering
The logical plan interpreter SHALL order an order-by's rows with the key ordering and null placement of the `processor/order-by` capability: nulls after every value for an ascending key and before every value for a descending key, as native `v0.22.1` does. Tied rows SHALL keep their input order.

#### Scenario: Interpreter null placement
- **WHEN** the interpreter runs an order-by over rows with null and non-null keys, once ascending and once descending
- **THEN** the null rows come last in the ascending result and first in the descending result

#### Scenario: Interpreter ties are stable
- **WHEN** the interpreter runs an order-by over rows with equal keys
- **THEN** the tied rows keep their input order

### Requirement: Recursive extend plan shape
By default, a recursive relationship SHALL be planned as native `appendRecursiveExtend` plans it, without a path-property probe: an inner hash join on the bound node's internal ID whose probe side is a recursive extend and whose build side is the plan that binds the bound node. In this shape the recursive extend SHALL have no child except an optional node-predicate semi-mask plan. A change MAY plan another shape, such as a recursive extend driven directly by the plan that binds the bound node, when its design justifies the shape with the reason and a measurement. Any other shape SHALL produce the same rows with the same multiplicities as the default shape for every query, including empty sources, null-extended optional legs, limits pushed into the recursive extend, and node and relationship predicates, and SHALL keep "Recursive extend carries its bound pattern".

#### Scenario: Recursive plan
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID` is planned with the default shape
- **THEN** the plan holds a hash join keyed on `a._ID` whose probe side is a `RECURSIVE_EXTEND` from `a` to `b` and whose build side scans and filters `a`

#### Scenario: Node predicate plan
- **WHEN** a recursive comprehension with a node predicate is planned with the default shape
- **THEN** the recursive extend's only child is a scan of the recursive node's tables, a filter on the node predicate, and a semi masker with target type `RECURSIVE_EXTEND_PATH_NODE`

#### Scenario: Another shape keeps rows and multiplicities
- **WHEN** a change plans recursive relationships in a shape other than the default and runs the recursive planner and runtime test queries, including duplicate source rows, sources without paths, and a limit
- **THEN** every query returns the same rows with the same multiplicities as with the default shape, and the change's design records why the shape was chosen

### Requirement: Recursive extend carries its bound pattern
A recursive extend SHALL carry its bound and neighbour nodes, the relationship tables, the extend direction, the bounds, the path semantic, the relationship predicate, whether it has a node predicate, an optional row limit, and its output columns: the bound node ID, the neighbour node ID and the INT64 length. `EXPLAIN` SHALL show all of them.

#### Scenario: Explain shows the pattern
- **WHEN** `EXPLAIN` runs for a trail pattern `-[:knows* TRAIL 2..3 (r, n | WHERE r.w > 1)]->`
- **THEN** the recursive extend's line names `knows`, the direction, the bounds 2..3, the trail semantic and the relationship predicate

### Requirement: Recursive relationships in join enumeration
By default, the join-order enumerator SHALL place a recursive relationship only through relationship scans and index-nested-loop extensions, as native does; a shape allowed under "Recursive extend plan shape" MAY place it otherwise, under that requirement's rule on rows and multiplicities. A recursive relationship MUST NOT become an intersection, a packed extension, a primary-key lookup join, or a direct relationship count.

#### Scenario: Recursive relationship in a longer pattern
- **WHEN** `MATCH (x:Person)-[:knows]->(a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)` is planned with the default recursive shape
- **THEN** every candidate plan places the recursive relationship as a recursive extend under a hash join, and none uses it in an intersection or packed extension

### Requirement: Recursive extension rate
The cardinality of a recursive extension SHALL follow native `getExtensionRate`: the one-hop rate times the upper bound (at least 1), capped at the relationship count, times the recursive pattern factor 100. The recursive probe plan's cost SHALL be the build-side cardinality times native `RECURSIVE_EXTEND_SOURCE_COST`, 1000.

#### Scenario: Estimate of a recursive extension
- **WHEN** a recursive pattern over `knows` with bounds 1..3 is estimated against the fixture database
- **THEN** its estimate equals the native formula computed from the fixture statistics

### Requirement: Whole-value property collection
A node or relationship value used anywhere in a statement SHALL make its binding operator produce every child of the value: the node's internal ID and all its properties from the node scan, and the relationship's internal ID and all its properties from the extension. A node whose value is used SHALL not be planned as a trivial node. A property used both directly and inside a value SHALL be scanned once.

#### Scenario: Node value scan
- **WHEN** `MATCH (n:P) RETURN n` is planned
- **THEN** the node scan of `n` produces `_ID` and every property of `P`, and the final projection assembles `n` from them

#### Scenario: Relationship value extension
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r` is planned
- **THEN** the extension produces `b`'s internal ID, `r._ID` and every property of `KNOWS`, and no property of `a` or `b` is scanned for `r`

### Requirement: Graph value keys carry the value as payload
An aggregate or distinct whose keys include a node or relationship value SHALL key on the value's internal ID and carry the value as a payload of that key, the first value seen per group, in key order. Its output schema SHALL contain both the internal ID and the value. No other key SHALL become a payload.

#### Scenario: Distinct over a value
- **WHEN** `MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b` is planned
- **THEN** the distinct has the single key `b._ID` and the payload `b`, and EXPLAIN shows both

#### Scenario: Grouping by a value
- **WHEN** `MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)` is planned
- **THEN** the aggregate keys are `b._ID` only, `b` is its payload, and `count(*)` is the only aggregate

### Requirement: Path tracking plans
When a query uses a recursive relationship's value, directly or through a named path or path function, the planner SHALL plan its recursive extend with path tracking and a `PATH_PROPERTY_PROBE` above it, as native `appendRecursiveExtend` with `TRACK_PATH`. The probe SHALL output the recursive relationship's RECURSIVE_REL value; the extend SHALL also output the path length.

#### Scenario: Tracked path plan
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p` is planned
- **THEN** EXPLAIN shows a `PATH_PROPERTY_PROBE` directly above a path-tracking `RECURSIVE_EXTEND`, and the plan serialization records the probe's output and its build children

#### Scenario: Length only
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN length(p)` is planned
- **THEN** the plan has no path-property probe, and its recursive extend does not track paths

### Requirement: Path-property probe build sides
A `PATH_PROPERTY_PROBE` SHALL have a node build side, a scan of the intermediate node tables keyed by node `_ID` with the node value's properties, only when the node value has a property field, and a relationship build side, a scan and extension keyed by relationship `_ID` with the relationship value's properties, only when the relationship value has a field beyond its base fields, as native maps them.

#### Scenario: Property-less elements
- **WHEN** a path is planned whose comprehension projection lists are `| {}, {}`
- **THEN** its probe has no build side and the path elements carry only their base fields

#### Scenario: Both build sides
- **WHEN** `MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN e` is planned over a `KNOWS` with properties
- **THEN** the probe has a node build side over `P` and a relationship build side over `KNOWS`, each projecting exactly the value's properties

### Requirement: WITH boundaries add no operator of their own
A `WITH` part SHALL be planned with the projection-body operators of a `RETURN`, followed by a filter for its predicate, and nothing else: no accumulate, result collector, or flatten beyond those the operators' native factorization rules require, as native `planQueryPart` does at `v0.22.1`.

#### Scenario: Plain carried projection
- **WHEN** `MATCH (a:Person) WITH a RETURN a.ID` is planned
- **THEN** the plan is the node scan, a projection of `a._ID` and `a.ID`, and the final projection, with no accumulate

#### Scenario: Aggregating WITH with predicate
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c` is planned without optimization
- **THEN** the first part is a projection of the aggregate inputs and keys, an aggregate keyed on `a._ID` and the carried properties of `a`, a projection of the items, and a filter `c > 1` directly above it

#### Scenario: Ordered and limited WITH
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID LIMIT 3 MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is planned without optimization
- **THEN** the first part is a projection, an order-by on `a.ID`, a projection, a multiplicity reducer and a limit of 3, and the second part joins on top of it

#### Scenario: Distinct WITH
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b RETURN b.ID` is planned
- **THEN** the first part is a projection and a distinct keyed on `b._ID` and the carried properties of `b`

### Requirement: Correlated scan of a carried node
When a later part's query graph contains a node whose internal ID the previous plan projects, that node SHALL be planned by an ID-only scan whose cardinality is capped at the previous plan's cardinality, unless the node has a predicate over constants, as native `planBaseTableScans` does. A query graph whose nodes are all carried and that has no relationship SHALL add no join.

#### Scenario: Carried node rescanned by ID
- **WHEN** `MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is planned
- **THEN** the hash join's build side starts with an ID-only scan of `a` followed by the extension to `b`, the probe side ends with the first part's projection, and the join key is `a._ID`

#### Scenario: Re-matching only the carried node
- **WHEN** `MATCH (a:Person) WITH a MATCH (a) RETURN a.ID` is planned
- **THEN** the plan has no hash join and no cross product

### Requirement: Multi-part plan validation
Plan validation SHALL check every part of a multi-part plan: each operator consumes only expressions in its input scope, each part's projection-body predicate is applied exactly once above that part's projection body, and a later part reads a carried property only from the projection that carried it.

#### Scenario: Out-of-scope carried property
- **WHEN** a hand-built multi-part plan's second part reads a property that the first part's projection does not carry
- **THEN** validation fails with a `PlannerInvariantException`, never a user diagnostic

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

### Requirement: Mixed exact comparisons are no key equalities
An equality bound as an exact comparison of mismatched exact types (binder/query-binding requirement "Exact comparisons of mismatched exact types") SHALL NOT be a primary-key lookup candidate, a primary-key lookup of an optional leg, the key of a secondary index scan, or a pushed column predicate, because its operands are not of the key's type. The filter SHALL apply it.

#### Scenario: No primary-key lookup for a mixed equality
- **WHEN** `MATCH (n:P) WHERE n.k = -1 RETURN n.x` and `MATCH (n:P) WHERE n.k = 340282366920938463463374607431768211455 RETURN n.x` are planned with `k` a `UINT128` primary key
- **THEN** the first plan has no primary-key lookup candidate and a filter applies the equality, and the second, whose constant is a `UINT128`, has the lookup candidate

### Requirement: Shortest-path recursive extends
A shortest-path relationship SHALL plan as a recursive extend whose bound pattern carries its search kind, and a weighted one its weight; explain SHALL print the kind, and the weight property in parentheses, in place of the path semantic. A weighted extend's schema SHALL hold the cost after the length and the tracked path's element IDs.

#### Scenario: Explain shows the kind
- **WHEN** `MATCH (a)-[e:E* ALL WSHORTEST(w) 1..3]->(b) RETURN b` is explained
- **THEN** the recursive extend prints `*1..3 ALL_WEIGHTED_SHORTEST(w)` and its schema holds the cost of `e`

### Requirement: UNWIND plans
An unwind clause SHALL plan as native `planUnwindClause`: over a dummy scan when it opens the query, otherwise over the plan before it, with every group its list depends on flattened first, and its alias in a new unflat group. Optimizer passes SHALL treat it as native does: filters, limits and distinct removal do not pass it, projection push-down keeps the properties its list reads, and its cardinality is its child's.

#### Scenario: Unwind over a match
- **WHEN** `MATCH (a:N) UNWIND [a.id, a.id * 10] AS x RETURN a.name, x` is planned
- **THEN** the unwind's child flattens the group of `a`, and the alias `x` is the only expression of a new unflat group

### Requirement: Table function call plan
A bound call clause SHALL plan as a `TABLE_FUNCTION_CALL` leaf holding the bound rows, with one unflat group of its output variables in column order. A call after earlier reading clauses SHALL join their plan by a cross product, and the clause's predicate SHALL apply as filters of its conjuncts above it.

#### Scenario: Call after a match
- **WHEN** `MATCH (p:Person) CALL show_tables() RETURN count(*)` is planned
- **THEN** the plan crosses the match plan with the table function call, and over an empty `Person` table the count is 0, as natively
