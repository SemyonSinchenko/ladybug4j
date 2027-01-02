# logical-query Specification

## Purpose

Turns bound read-only statements into deterministic, unoptimized logical plans with operator types named after the native logical operators: query graphs, logical operators, factorization schemas and annotated physical alternatives. It also defines the plan model the optimizer rewrites: validation checkpoints, flatten strip and reconstruction, copy-on-write rewrites, operator IDs, estimate side tables and plan assembly.

## Requirements

### Requirement: Planning entry point and determinism
The planner SHALL plan one bound statement into one immutable logical plan or throw, leaving no partial plan, and MUST NOT mutate the bound statement, catalog or registry, access storage, allocate native memory or read statistics. Repeated or concurrent planning SHALL give structurally equal plans with equal IDs, schemas, alternatives and explain text, never depending on hash order, identity or scheduling: free orders follow conjunct order, ascending group positions and first use.

#### Scenario: Supported query plans
- **WHEN** a supported query is parsed, bound against a catalog snapshot and planned
- **THEN** planning returns a complete logical plan and the bound statement is unchanged

#### Scenario: Failure returns nothing
- **WHEN** planning fails at any point
- **THEN** an exception is thrown and no partial plan is observable

#### Scenario: Repeated and concurrent planning
- **WHEN** each golden query is planned repeatedly and concurrently on a bounded executor
- **THEN** every plan for one query has identical explain text and is structurally equal

### Requirement: Logical operators
Logical operators SHALL use the native `LogicalOperatorType` names and codes of the pinned tag for explain and serialization, expose children in native order, an output schema and a stable operator ID. The plan root's output expressions SHALL match the bound statement's result columns in order.

#### Scenario: Operator type codes
- **WHEN** the logical operator type list is compared with the tag's `LogicalOperatorType` enumeration
- **THEN** every name and ordinal code matches, including `GROUPED_REACHABLE_COUNT` after `FLATTEN` and the shifted codes of every later type

#### Scenario: Result columns
- **WHEN** a query returning `p.firstName, p.lastName` is planned
- **THEN** the root's output expressions are `p.firstName` and `p.lastName` in that order, with the bound result's column names

### Requirement: Query graph planning
Each connected query graph SHALL be planned as a node-table scan followed by relationship extensions covering every node and relationship exactly once, each extension in the direction implied by its bound endpoint. A relationship whose endpoints are both bound SHALL close the cycle through an explicit join on both endpoint internal IDs, never implicitly or by rebinding a node variable. Disconnected graphs SHALL be combined by cross product in collection order.

#### Scenario: Connected branch
- **WHEN** a pattern where `p` has two outgoing relationships to `pl` and `t` is planned
- **THEN** the plan scans one node table, extends both relationships from `p`, and binds `pl` and `t` once each

#### Scenario: Reverse direction
- **WHEN** `(p)<-[:postHasCreator]-(post)` is planned from `p`
- **THEN** the extension is backward from `p` over `postHasCreator`

#### Scenario: Disconnected graphs
- **WHEN** a statement binds two query graphs that share no variable
- **THEN** the plan joins their subplans with a cross product, left graph first

#### Scenario: Cyclic pattern
- **WHEN** a pattern where a comment replies to a post whose creator also created the comment is planned
- **THEN** the plan contains a join keyed on the internal IDs of both endpoints of the closing relationship, and `creator` is bound by one node expression only

#### Scenario: Tree-shaped pattern
- **WHEN** a tree-shaped pattern is planned
- **THEN** the plan contains no multi-key cycle join

### Requirement: Predicate placement
The bound predicate SHALL be split on `AND` into conjuncts in bound order. Each conjunct SHALL be applied once by a filter at the first point where all its variables are bound; conjuncts without variables and conjuncts spanning disconnected graphs SHALL be applied above the cross product.

#### Scenario: Filter after binding
- **WHEN** a query filtering `l.name = "Tallinn"` and `p.lastName = "Johansson"` is planned
- **THEN** each conjunct is filtered only after its variable is bound

#### Scenario: Every conjunct once
- **WHEN** any golden plan is inspected
- **THEN** the conjuncts of its filters equal the bound predicate's conjuncts as a multiset

### Requirement: Property collection
Every node property used anywhere SHALL be scanned by the operator that binds the node, and every relationship property by the extension that binds the relationship; a used node or relationship value makes its binding operator produce its internal ID and every property, except a node value narrowed by requirement "Collected node values and carried properties", whose binding operator produces its internal ID and the properties the narrowed value carries. A property used directly and inside a value is scanned once, and no plan references a property before its producer.

#### Scenario: Properties available before use
- **WHEN** any golden plan is checked operator by operator
- **THEN** every expression an operator consumes is in its input schema scope

#### Scenario: Node value scan
- **WHEN** `MATCH (n:P) RETURN n` is planned
- **THEN** the node scan of `n` produces `_ID` and every property of `P`, and the final projection assembles `n` from them

#### Scenario: Relationship value extension
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r` is planned
- **THEN** the extension produces `b`'s internal ID, `r._ID` and every property of `KNOWS`, and no property of `a` or `b` is scanned for `r`

### Requirement: Projection body operators
The projection body SHALL be planned in order: aggregate-input projection then aggregate when it aggregates; projection and distinct for `DISTINCT`; projection and order-by for `ORDER BY`; a final projection; multiplicity reducer and limit for `SKIP`/`LIMIT`. A statement without a reading clause SHALL start from a dummy scan. The aggregate SHALL compute each aggregate unique name once.

#### Scenario: Implicit grouping with order and limit
- **WHEN** `RETURN o.name, COUNT(DISTINCT p.ID) AS num_e ORDER BY num_e DESC LIMIT 1` is planned
- **THEN** the plan aggregates `COUNT(DISTINCT p.ID)` grouped by exactly `o.name`, then orders by `num_e` descending, projects, and applies limit 1

#### Scenario: Result distinct with limit
- **WHEN** `RETURN DISTINCT p.firstName, p.lastName LIMIT 10` is planned
- **THEN** the plan applies distinct over `p.firstName, p.lastName`, then a multiplicity reducer and limit 10

#### Scenario: Boolean aggregate comparison
- **WHEN** `RETURN COUNT(DISTINCT c.ID) > 0 AS has_self_reply` is planned
- **THEN** an aggregate computes `COUNT(DISTINCT c.ID)` without grouping keys and a projection above it computes `GREATER_THAN(COUNT(DISTINCT c.ID), 0)` as `has_self_reply`

#### Scenario: No reading clause
- **WHEN** `RETURN 1 < 2` is planned
- **THEN** the plan is a projection over a dummy scan

#### Scenario: Repeated aggregate
- **WHEN** `MATCH (p:Person) RETURN count(p.ID), count(p.ID), count(*), count(*) AS c` is planned
- **THEN** the aggregate computes `COUNT(p.ID)` and `COUNT_STAR()` once each, and the final projection reads each of them for two columns

### Requirement: Factorization schemas
Every operator SHALL publish a schema of factorization groups, each with its expressions and whether it is flat or single-state, and SHALL consume only expressions in its input scope. Every group an operator's flatten rule requires flat SHALL be flattened by an explicit `Flatten` before it is consumed; ties resolve by lowest group position. Operators derive schemas without enforcing scope or flatness; the checkpoints enforce both, and construction fails only for a malformed operator.

#### Scenario: Extension creates a group
- **WHEN** an extension binds a neighbor node
- **THEN** the neighbor's internal ID and relationship expressions are in a new unflat group, and the bound node's group is flat

#### Scenario: Distinct flattens its inputs
- **WHEN** a distinct is planned over extended groups
- **THEN** every group the distinct keys depend on is flat at the distinct's input

#### Scenario: Undeclared domain rejected
- **WHEN** a test constructs an operator over an expression outside its input scope and validates the plan at any checkpoint
- **THEN** validation fails with a planner invariant error

#### Scenario: Unflat input is constructible
- **WHEN** a test constructs a distinct directly over an extension, without a flatten
- **THEN** construction succeeds and the distinct's schema follows the flatten rule, but every checkpoint except flatten-free validation rejects the plan

#### Scenario: Malformed operator rejected at construction
- **WHEN** a test constructs a flatten of a missing group position, a distinct without keys, or an extension whose endpoints do not match its relationship
- **THEN** construction fails with a planner invariant error

### Requirement: Physical alternatives are annotations
The plan SHALL record, without choosing, the legal access forms: node scan or primary-key lookup (single-table primary-key equality with a literal or parameter); extension or packed CSR extension; hash join or intersection for cycle closure; semi-mask eligibility; direct count or existence for eligible aggregates. AST and bound nodes MUST NOT carry them. An operator SHALL list each candidate once. When a rewrite chooses a form, the chosen operator replaces its candidate, which MUST NOT remain.

#### Scenario: Primary-key lookup candidate
- **WHEN** a query filtering `post.ID = 962077547172` is planned
- **THEN** the scan of `post` is a node scan annotated with a primary-key lookup candidate for that equality

#### Scenario: Non-key equality is not a lookup candidate
- **WHEN** a query filtering `o.name = "Nova_Air"` is planned
- **THEN** it produces no primary-key lookup candidate

#### Scenario: Existence candidate
- **WHEN** queries whose aggregate's only consumer compares it with `> 0` are planned
- **THEN** each such aggregate is annotated as an existence candidate, and the plan still computes the full aggregate

#### Scenario: Chosen form replaces its candidate
- **WHEN** a test turns a scan into a chosen primary-key scan and keeps the lookup candidate on it
- **THEN** every checkpoint rejects the plan

#### Scenario: Parameter lookup candidate
- **WHEN** `MATCH (p:Post) WHERE p.ID = $id RETURN p.ID` is planned with `id` as an `INT64`, and executed with `id` as an untyped null
- **THEN** the scan is annotated with a lookup candidate keyed on the parameter, the plan is the same for every value, and the null returns no rows

#### Scenario: A rebound node's repeated key equality is one candidate
- **WHEN** `MATCH (a:Person {ID: 10}), (b:Person {ID: 13}) MATCH p = (a)-[:knows* SHORTEST 1..10]-(b) RETURN length(p)` and its spellings with the map on the second `MATCH`'s endpoint or in a `WHERE` are planned and run at 1 and 4 workers
- **THEN** both scans are primary-key scans, every checkpoint accepts the plan, and each returns the shortest length

### Requirement: Join-order alternatives
The planner SHALL enumerate legal plans per query graph from start scans, extensions, multi-key hash joins, intersections and primary-key lookup joins, under optimizer/cost-model "Join-order transitions" and "Enumeration limits and retention", each meeting the reference plan's schema and coverage rules; statistics-free enumeration seeds the reference plan; truncation is reported. By default a recursive relationship SHALL be placed only through relationship scans and index-nested-loop extends.

#### Scenario: Alternatives include the reference plan
- **WHEN** the alternatives of each golden query graph are enumerated without statistics
- **THEN** the reference plan's join order is among them, and every alternative passes the plan validator

#### Scenario: Different start nodes
- **WHEN** the alternatives of `(p)<-[:postHasCreator]-(post)` are enumerated
- **THEN** plans starting from a scan of `p` and from a scan of `post` are both present

#### Scenario: Cycle alternatives
- **WHEN** the alternatives of a cyclic pattern are enumerated
- **THEN** both a multi-key hash-join closure and an intersection closure are present

#### Scenario: Lookup-join alternative
- **WHEN** a query graph meets the lookup-join conditions of optimizer/cost-model "Cost-based join order"
- **THEN** its alternatives include a primary-key lookup over the outer plan that binds the join node's remaining properties, encoded as `LKP(...)`, and it passes the plan validator

#### Scenario: Lookup join over a pruned unlabeled node
- **WHEN** `MATCH (n:Person {id: 0})-[:KNOWS]->(friend) RETURN friend.id, friend.name` is planned over a catalog where `id` and `name` belong to several node tables and `KNOWS` prunes `friend` to `Person`
- **THEN** a lookup join may fetch `friend.id` and `friend.name` from `Person`: a property qualifies when the lookup's own table stores it, whatever other tables its per-table information lists from before label pruning, and the plan validator accepts it

#### Scenario: Recursive relationship in a longer pattern
- **WHEN** `MATCH (x:Person)-[:knows]->(a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)` is planned with the default recursive shape
- **THEN** every candidate plan places the recursive relationship as a recursive extend under a hash join, and none uses it in an intersection or packed extension

### Requirement: Enumeration work counts
Join-order enumeration SHALL report per query graph the candidate plans it built and offered to the DP table, over every pass it ran, and the candidates the greedy join-order bound pruned (zero without the bound). The candidate counts of regression shapes under fixed statistics SHALL stay within pinned budgets; work, not time, is pinned. A change that raises a count past its budget SHALL state the new count and its reason in its design.

#### Scenario: Benchmark and wide shapes within budget
- **WHEN** LDBC benchmark queries 7, 9, 10, 22, 27, 28 and 30 and three acyclic shapes of seven to nine variables are enumerated with cost-based retention under the benchmark fixture statistics
- **THEN** each builds at most its pinned number of candidates (q07 1,419; q09 and q10 270; q22 212; q27 249; q28 222; q30 131; the wide shapes 219, 205 and 1,058)

### Requirement: Unsupported constructs and planner errors
The planner SHALL have one unsupported-plan support entry, through which constructs without a plan (currently the optional-match primary-key lookup leg, grouped reachable counts, DDL, DML and write plans) SHALL fail with `UnsupportedFeatureException` naming the construct, before a plan is produced. `PlannerInvariantException` SHALL signal only planner defects, never a user diagnostic; `PlannerException` carries user-facing planning errors.

#### Scenario: Optional match placeholder
- **WHEN** the planner is given a bound statement whose optional leg would plan as a primary-key lookup
- **THEN** planning fails with the unsupported-plan diagnostic naming the optional-match primary-key lookup, and any other optional leg produces a plan

#### Scenario: Placeholder audit
- **WHEN** the placeholder audit runs
- **THEN** the planner placeholder resolves to one support entry and every listed construct fails through `UnsupportedFeatureException`

#### Scenario: Defect is not user-facing
- **WHEN** an operator consumes an out-of-scope expression
- **THEN** a `PlannerInvariantException` is raised, never a `PlannerException`

### Requirement: Deterministic explain and serialization
Every plan SHALL render deterministic explain text listing each operator's ID, type name and printed expressions in tree order, expressions identified by binder unique names, IDs assigned by plan structure. A compact join encoding in the native test form (`HJ`/`E`/`S`/`Filter`/`CP`/`I`, `IndexScan(var)`, `LKP(...)`) SHALL be available. SIP information, chosen scan types, pushed predicates and estimates print only when set.

#### Scenario: Golden plans
- **WHEN** the explain text of each golden query's plan is compared with its reviewed golden
- **THEN** all match, and a perturbed golden fails the test

#### Scenario: Join encoding
- **WHEN** the compact encoding of a reference plan with joins, extensions, scans, filters and a cross product is rendered
- **THEN** it uses the `HJ`/`E`/`S`/`Filter`/`CP`/`I` encoding forms

#### Scenario: Index scan encoding
- **WHEN** a plan containing a primary-key scan is encoded
- **THEN** that scan is encoded as `IndexScan(var)` instead of `S(var)`

### Requirement: Reference plans match the naive evaluator
On deterministic small in-memory graphs, a test row interpreter running each reference plan SHALL return the naive evaluation's statement result (bags as bags, ordered results as sequences), and each enumerated query-graph alternative SHALL return the same multiset of pattern bindings.

#### Scenario: Reference and alternatives agree
- **WHEN** each golden query runs on seeded small graphs (including empty tables, nulls and cycles) through its reference plan, its alternatives and the naive evaluator
- **THEN** the reference plan's statement result and every alternative's bindings agree with the naive evaluator

#### Scenario: Self-reply cycle
- **WHEN** the self-reply existence query runs on a graph with and without a comment that replies to its creator's own post
- **THEN** the plans return `true` and `false` respectively

### Requirement: Reference plan rule
The reference plan of a connected query graph SHALL scan the first node with its collected properties; repeatedly extend the first relationship with one bound endpoint (`FWD`, `BWD`, or `BOTH` if undirected); join each remaining relationship as its own scan, closing a cycle with a two-key node-ID hash join; and join each other node with collected properties through its own scan. Nodes without collected properties are not joined; undirected extensions do not materialize `_DIRECTION`.

#### Scenario: Property node joined by scan
- **WHEN** `MATCH (p:Person)<-[:postHasCreator]-(post:Post) WHERE p.firstName = "Lei" AND p.lastName = "Zhang" AND post.content CONTAINS "Zulu" RETURN post.ID` is planned
- **THEN** its join encoding is `HJ(post._ID){E(post)Filter()Filter()S(p)}{Filter()S(post)}`

#### Scenario: Cross-graph conjunct
- **WHEN** `MATCH (a:Person), (t:Tag) WHERE a.ID = t.ID RETURN a.ID` is planned
- **THEN** its join encoding is `Filter()CP(){S(a)}{S(t)}`

#### Scenario: No empty node join
- **WHEN** a pattern node has no collected properties
- **THEN** the reference plan contains no scan or join for it beyond its binding extension

### Requirement: Optimizer-only shape absent from planner output
Planner output SHALL contain no SIP information other than `PROHIBIT_PROBE_TO_BUILD` on a hash join and `PROHIBIT` on an intersection, and no semi masker, chosen index scan, pushed predicate, top-k order-by, distinct limit, relationship count or estimate. An accumulate appears only as an `OPTIONAL_` accumulate over an empty previous plan, the `REGULAR` accumulate probe child of a correlated left, mark or count join, or the `REGULAR` accumulate probe child of a seeded chain's inner join, whose build side reads it through an expressions scan (requirement "Seeded key lookups and chains"). The planner-output checkpoint MUST reject anything else.

#### Scenario: Plans carry no optimizer-only shape
- **WHEN** the golden queries are planned
- **THEN** every hash join and intersection has SIP position `NONE`, every scan has type `SCAN` with no pushed predicate, no order-by has a skip or limit, and no accumulate is present

#### Scenario: Planner-output checkpoint rejects rewrite shape
- **WHEN** a test validates a plan containing a semi masker, or a distinct carrying a limit, at the planner-output checkpoint
- **THEN** validation fails with a planner invariant error

#### Scenario: Planner prohibitions are planner output
- **WHEN** a hash join carries `PROHIBIT_PROBE_TO_BUILD`, or an intersection carries `PROHIBIT`, with dependency and direction `NONE`
- **THEN** the planner-output checkpoint accepts the plan, and a hash join carrying `PROHIBIT` is still rejected

#### Scenario: Optional and subquery accumulates are planner output
- **WHEN** an optional match over an empty previous plan, a correlated expressions-scan optional leg, and correlated expressions-scan `EXISTS` and `COUNT` subqueries are planned
- **THEN** the planner-output checkpoint accepts each plan, and rejects a `REGULAR` accumulate anywhere else

#### Scenario: Seeded-chain accumulate is planner output
- **WHEN** a plain `MATCH` planned as a seeded chain is validated at the planner-output checkpoint
- **THEN** the checkpoint accepts the `REGULAR` accumulate under its inner join, and still rejects a `REGULAR` accumulate under an inner join whose build side has no expressions scan

### Requirement: Hash-join and intersection SIP information
Hash joins and intersections SHALL carry `SIPInfo` with the native names and codes: a `SemiMaskPosition` (`NONE`, `ON_BUILD`, `ON_PROBE`, `PROHIBIT_PROBE_TO_BUILD`, `PROHIBIT`), an `SIPDependency` and an `SIPDirection`. A position other than `NONE` or a prohibition SHALL match a semi masker on the corresponding side keyed on a join node ID, factorization flattens between them allowed. A `PROHIBIT_PROBE_TO_BUILD` intersection MAY carry build-to-probe maskers on its probe side.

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
The plan SHALL support `SemiMasker` with key type `NODE`, a target type, a node internal-ID key and its node table IDs; its schema equals its child's. Targets derive from the owning join's opposite subtree: `SCAN_NODE` key-node scans; `EXTEND_NBR_NODE` extensions binding it, named by relationship unique name; `RECURSIVE_EXTEND_INPUT_NODE`/`OUTPUT_NODE` recursive extends from or to it; `RECURSIVE_EXTEND_PATH_NODE` its owning extend. A masker without a target is invalid.

#### Scenario: Targets are resolved
- **WHEN** a build-side semi masker keyed on `b._ID` targets `SCAN_NODE` and the probe side scans `b`, and one keyed on `a._ID` targets `RECURSIVE_EXTEND_INPUT_NODE` over a recursive extend from `a`
- **THEN** target resolution returns exactly that scan and exactly that recursive extend

#### Scenario: Named extension targets
- **WHEN** a semi masker names one of two extensions whose neighbour is its key node, and maskers are constructed with inconsistent names
- **THEN** only the named extension is resolved as a target, and construction without target names for extensions, or with names for scans, fails with a planner invariant error

#### Scenario: Unsupported key kinds
- **WHEN** a semi masker uses key type `PATH` or `NODE_ID_LIST`, or a GDS target type
- **THEN** validation fails through the unsupported-plan entry, naming the key or target kind

#### Scenario: Masker without target
- **WHEN** a semi masker's key node is not scanned or extended in the opposite subtree
- **THEN** every checkpoint rejects the plan

### Requirement: Accumulate
The plan SHALL support `Accumulate` of type `REGULAR` without a mark, materializing its child for probe-to-build SIP or as the outer side of a correlated leg or subquery and keeping its child's expressions in scope; an `ON_PROBE` join SHALL have one as its probe child with the semi masker below it. An `OPTIONAL_` accumulate without a mark SHALL serve an optional match over an empty previous plan, its expressions nullable. A `REGULAR` accumulate MAY carry the spread-rows flag that the optimizer rule `SpreadFanOut` sets (requirement "Spread fan-out rule"); the flag is not a mark, and a logical accumulate carries no mark.

#### Scenario: Probe-to-build SIP shape
- **WHEN** a test sets `ON_PROBE`, `PROBE_DEPENDS_ON_BUILD`, `PROBE_TO_BUILD` on a hash join whose probe child is an accumulate over a semi masker keyed on the join node ID
- **THEN** the plan passes the before-physical-mapping checkpoint, and the masker's targets are scans of that node on the build side

#### Scenario: Factorized intersection SIP
- **WHEN** a flatten-free intersection with `ON_PROBE` SIP over an accumulated semi masker is reconstructed, so a flatten sits above the accumulate
- **THEN** the plan passes the before-physical-mapping checkpoint and the masker targets the key node's scan in its build

#### Scenario: Optional accumulate
- **WHEN** `OPTIONAL MATCH (a:Person) RETURN a.ID` is planned
- **THEN** every checkpoint accepts its `OPTIONAL_` accumulate, and every expression in its schema is nullable

#### Scenario: Accumulate carries no mark
- **WHEN** a logical accumulate is built
- **THEN** it holds only its accumulate type, its flat expressions, child, its spread-rows flag, and schema

### Requirement: Join kinds
A hash join SHALL accept every `JoinType` (`INNER`, `LEFT`, `MARK`, `COUNT`), all printable; only a `MARK` join carries a mark expression. A `LEFT`, `MARK` or `COUNT` join keyed on a property value is valid in the plan, and physical mapping decides which value keys it executes (processor/id-hash-join "Supported hash join shape"); an `INNER` join with a value condition is valid only without node-ID keys (the optimizer's replacement of a cross product, optimizer/rules). A `LEFT` join's value condition from an unnested optional leg, and an `INNER` join's value condition, SHALL count as the applied equality conjunct of its two keys, in either operand order. A `LEFT` join SHALL require flat probe key groups (factorization flattens them and every build group but one key group), and every build expression it adds to the probe's scope SHALL be nullable.

#### Scenario: Left and mark joins are printable and valid
- **WHEN** a test constructs a `LEFT` hash join with flat probe keys, and a `MARK` hash join with its mark, and validates them at every checkpoint
- **THEN** explain renders the join type (and mark), and validation succeeds

#### Scenario: Value-keyed mark join
- **WHEN** a test constructs a `MARK` hash join keyed on a property value and validates it at every checkpoint
- **THEN** explain renders it and validation succeeds

#### Scenario: Unnested equality counts as applied
- **WHEN** `MATCH (a:P) OPTIONAL MATCH (b:P) WHERE b.grp = a.grp AND b.id < 8 RETURN a.id, b.id` is planned
- **THEN** the equality becomes the `LEFT` join's value condition, the plan passes every checkpoint, and it returns the reference rows

#### Scenario: Mark expression only on a mark join
- **WHEN** a test constructs a `MARK` join without a mark, or another join type with one
- **THEN** construction fails with a planner invariant error

#### Scenario: Flat probe keys
- **WHEN** a `LEFT` hash join's probe key lies in an unflat group
- **THEN** the factorized plan flattens that group below the join, and validation without the flatten fails

### Requirement: Order-by and distinct skip and limit
An order-by and a distinct SHALL carry an optional skip and an optional limit row count; planner output MUST NOT carry them on a distinct. A limit makes an order-by a top-k, and a skip without a limit MUST be rejected there; explain prints them after the order-by's keys as `LIMIT n` (with the skip when set) and on a separate distinct line only when set. The interpreter SHALL return the ordered rows after the skip up to the limit, and cap the distinct groups it emits.

#### Scenario: Printing
- **WHEN** an order-by with limit 1 and no skip is printed
- **THEN** its expressions print as the rendered keys, one space, and `LIMIT 1`

#### Scenario: Top-k matches order plus limit
- **WHEN** an ordered top-1 query runs with its reference plan and with a variant whose order-by carries limit 1 and whose multiplicity reducer and limit are removed
- **THEN** both return the same sequence on every seeded graph

#### Scenario: Limit on distinct
- **WHEN** a test sets limit 10 on the distinct of a `RETURN DISTINCT … LIMIT 10` plan and keeps its `LIMIT 10`
- **THEN** the plan passes every checkpoint that admits rewrite shapes, explain prints the limit on the distinct, and the interpreter returns a result the naive evaluator accepts

### Requirement: Chosen index scans
A node scan SHALL support `PRIMARY_KEY_SCAN` with a constant primary-key equality key that replaces its conjunct (no filter applies it), recording the costed index mode `NATIVE` or `REBUILT`, its group single-state; and `SECONDARY_INDEX_SCAN` of one table with an index name and a constant equality key on a non-primary-key property the index covers, replacing its conjunct, its group unflat. Range keys are not representable.

#### Scenario: Valid primary-key scan
- **WHEN** a test turns a `post` scan into a primary-key scan on `962077547172` and removes the `post.ID` filter and the lookup candidate
- **THEN** the plan passes every checkpoint that admits rewrite shapes (its stripped form at flatten-free validation), the conjunct is counted as applied once, and the interpreter returns the reference result

#### Scenario: Invalid key
- **WHEN** a primary-key scan uses a non-key property, a multi-table node or a non-constant value, or its equality is also applied by a filter
- **THEN** every checkpoint rejects the plan

#### Scenario: Valid secondary index scan
- **WHEN** a test turns the `p` scan of a person-by-first-name query into a secondary index scan on `Person_firstName_art` with key `"Justine"` and removes that equality filter
- **THEN** every checkpoint admits the plan and the conjunct is counted as applied once

### Requirement: Primary-key windows over several tables
A full scan of a node over several tables SHALL carry a primary-key lookup candidate for an equality between a property that is the primary key of every scanned table and a non-null literal or a parameter. When a filter directly above the scan applies that equality and every table's primary-key index has the same costed access mode, the optimizer SHALL replace the candidate with `PrimaryKeyWindows` and keep the filter; each execution then looks the key up in every table's index and scans only the aligned 2,048-row window holding each found node (one morsel per found table, none for a null key). A candidate whose tables' modes differ, or whose index has no mode, SHALL keep the full scan. Native v0.22.1 scans every table instead.

#### Scenario: Message lookup
- **WHEN** `MATCH (n:A:B {id: $k}) RETURN label(n), n.id, n.x, n.y` runs over two tables of 10,000 nodes whose primary key `id` overlaps on [5000, 10000), with `k` 7000, 100, 14999, 20000, 2047, 2048 and NULL, in every execution tier with one and four workers
- **THEN** the plan scans with `keyWindows` under its filter, a key in both tables reads two morsels, and the rows equal the full scan's: both nodes, one node of A, one of B, none, and none for NULL

#### Scenario: Not every table's key
- **WHEN** `MATCH (n:A:B {x: 3}) RETURN n.id` is planned and `x` is no primary key
- **THEN** the scan keeps no key windows

### Requirement: Pushed property predicates
Node scans and extensions SHALL carry pushed property predicates pairing one of the operator's own properties with comparisons against constants or `IS NULL`/`IS NOT NULL`; they are zone-map hints that MUST also be applied by a filter. An equality bound as a mixed exact comparison (function/numeric "Exact comparisons of mismatched exact types") SHALL NOT be pushed, nor be a primary-key lookup candidate, optional-leg lookup or secondary index key; its filter applies it.

#### Scenario: Valid pushed predicate
- **WHEN** a test pushes `l.name = "Tallinn"` onto the scan of `l` and keeps its filter
- **THEN** the plan passes every checkpoint that admits rewrite shapes, explain prints the predicate on the scan, and the interpreter returns the reference result

#### Scenario: Invalid pushed predicate
- **WHEN** a pushed predicate's conjunct is not applied by any filter, compares two properties, or references a property the operator does not scan
- **THEN** every checkpoint rejects the plan

#### Scenario: No primary-key lookup for a mixed equality
- **WHEN** `MATCH (n:P) WHERE n.k = -1 RETURN n.x` and `MATCH (n:P) WHERE n.k = 340282366920938463463374607431768211455 RETURN n.x` are planned with `k` a `UINT128` primary key
- **THEN** the first plan has no primary-key lookup candidate and a filter applies the equality, and the second, whose constant is a `UINT128`, has the lookup candidate

### Requirement: Relationship count operator
The plan SHALL support `COUNT_REL_TABLE` as a leaf holding the relationship table IDs, bound node table IDs, bound node, a direction other than `BOTH` and the count expression, with one single-state group holding the count. Planner output MUST NOT contain it.

#### Scenario: Count operator in a plan
- **WHEN** a test replaces the input of a keyless `COUNT(*)` aggregate's consumer with a `COUNT_REL_TABLE` over `knows`
- **THEN** the plan passes the before-physical-mapping checkpoint and the interpreter returns the number of `knows` edges

#### Scenario: Both-direction count rejected
- **WHEN** a `COUNT_REL_TABLE` is constructed with direction `BOTH`
- **THEN** construction fails with a planner invariant error

### Requirement: Named validation checkpoints
Plan validation SHALL run at named checkpoints (planner output, flatten-free, after factorization reconstruction, before physical mapping), each checking scope, required flatness (not at flatten-free), arity, coverage, conjunct placement and result columns over every part: each part's predicate applied once above its body, carried properties read only from their projection. A parameter SHALL be in scope everywhere, a lambda body included, and a `WITH` predicate SHALL count as applied above its body when only subquery joins (with their accumulates) and flattens lie between it and the projection. A violation MUST throw a planner invariant error naming the checkpoint and operator ID.

#### Scenario: Planner output is checked
- **WHEN** any golden query is planned
- **THEN** the returned plan has passed the planner-output checkpoint

#### Scenario: Parameters in lambdas and subqueries under a WITH predicate
- **WHEN** `RETURN list_filter([1, 2], x -> x = $n)` with `n = 2`, and `MATCH (a:A) WITH a WHERE COUNT { MATCH (a)-[:E]->(b:A) WHERE b.flag = 20 } > 0 RETURN a.id` are planned and run
- **THEN** both pass every checkpoint, and return `[2]` and the nodes with an `E` edge to a node of flag 20

#### Scenario: Invalid rewrite caught at a checkpoint
- **WHEN** a test removes the flatten below a plan's distinct and validates the result at the after-factorization checkpoint
- **THEN** validation fails with a planner invariant error naming the checkpoint and the distinct's operator ID

#### Scenario: Out-of-scope expressions caught
- **WHEN** a test builds a filter over an expression its child does not produce, or a multi-part plan whose second part reads a property the first part's projection does not carry
- **THEN** validation fails with a `PlannerInvariantException`

### Requirement: Flatten strip and reconstruction
A plan with every `FLATTEN` stripped SHALL be constructible, printable, interpretable and pass flatten-free validation, while failing the later checkpoints wherever an operator needs a flat group. Reconstruction SHALL re-insert flattens bottom-up with the planner's rules and tie-breaks, flattening below a correlated accumulate the groups of its correlated expressions. Strip then reconstruction of a planner-produced plan SHALL return a structurally equal plan with identical explain text.

#### Scenario: Strip every flatten
- **WHEN** every `FLATTEN` is stripped from each golden reference plan
- **THEN** each result constructs, prints explain text and passes flatten-free validation

#### Scenario: Flatten-free plan is not executable
- **WHEN** the stripped plan of a `RETURN DISTINCT` query is validated before physical mapping
- **THEN** validation fails because the distinct consumes an unflat group

#### Scenario: Reference plans round-trip
- **WHEN** each golden reference plan is stripped and reconstructed
- **THEN** the result is structurally equal to the reference plan and has identical explain text

#### Scenario: Round-trip after a rewrite preserves results
- **WHEN** a plan is stripped, rewritten by a test rewrite that swaps the probe and build children of an inner hash join, and reconstructed
- **THEN** the reconstructed plan passes the after-factorization checkpoint, and the interpreter returns the reference result on every seeded graph

#### Scenario: Correlated accumulate keeps its flattens
- **WHEN** a plan whose outer accumulate of a correlated optional leg or subquery flattens the groups of the correlated expressions is stripped and reconstructed
- **THEN** the reconstruction flattens those groups below the accumulate again

### Requirement: Copy-on-write rewrites and operator IDs
Plans SHALL stay immutable: rewrite helpers replace one child, or the subtree at one operator ID, and return a new root, rebuilding only the path to the root with re-derived schemas and sharing every other subtree. Every operator position SHALL have a plan-local ID equal to its pre-order position (root 0, probe before build); a plan SHALL resolve each ID to its operator and an operator occurring exactly once to its ID, any other resolution failing with a planner invariant error.

#### Scenario: Unchanged subtrees are shared
- **WHEN** a test replaces the build-side scan of a plan's top hash join by its operator ID
- **THEN** the new plan's probe subtree is the same object as in the original plan, and only the join and its ancestors are new objects

#### Scenario: Shared object replaced at one position only
- **WHEN** one operator object occurs at two positions of a plan and the subtree at one of those operator IDs is replaced
- **THEN** the other position still holds the original object

#### Scenario: Original plan is untouched
- **WHEN** a rewrite helper returns a new plan
- **THEN** the original plan's explain text and structural equality are unchanged

#### Scenario: ID lookup round-trips
- **WHEN** every operator that occurs once in a plan is resolved to its ID and back
- **THEN** each lookup returns the same operator object, and the IDs match the `#id` prefixes in explain

#### Scenario: Ambiguous or foreign operator
- **WHEN** an operator object that occurs twice in a plan, or not at all, is resolved against that plan
- **THEN** the lookup fails with a planner invariant error

### Requirement: Cardinality and cost side table
A plan SHALL own an optional side table of non-negative integer cardinality and cost per operator ID. It MUST NOT affect structural equality or hash code. Explain SHALL print an estimate line only for operators that have one. Attaching an estimate for an unknown ID or a negative value SHALL fail with a planner invariant error.

#### Scenario: Estimates do not change equality
- **WHEN** two structurally equal plans carry different estimate tables
- **THEN** they are equal and have equal hash codes

#### Scenario: Estimates in explain
- **WHEN** a test attaches estimates to some operators of a plan
- **THEN** explain prints an estimate line under exactly those operators and is otherwise identical to the plan's golden

#### Scenario: Rejecting unknown IDs and negative values
- **WHEN** an estimate is attached for an operator ID outside the plan, or with a negative cardinality or cost
- **THEN** attaching fails with a planner invariant error

### Requirement: Public plan assembly
A public entry point SHALL complete a bound statement from one chosen plan per query graph: cross products in collection order, leftover conjuncts, the projection body, and validation at the planner-output checkpoint. A graph plan that does not cover its graph or applies the wrong conjuncts MUST be rejected. An empty result SHALL stand only for a query graph that binds no table; at the rewrite checkpoints it may also stand for a query graph whose clause conjuncts fold to false or null, and one empty result for every part up to the last part whose projection-body predicate folds to false or null or whose limit is 0, whose graphs and conjuncts it replaces. A query graph of a later part that shares such an empty result's scope through a carried node is planned over it, not replaced by it.

#### Scenario: Reference join orders reassemble
- **WHEN** each golden statement is assembled from the reference planner's own query-graph plans
- **THEN** the assembled plan is structurally equal to `Planner.plan` for that statement

#### Scenario: Alternative assembles into a complete plan
- **WHEN** a statement is assembled from an enumerated alternative that starts from another node's scan
- **THEN** the result is a complete plan with the same projection body, and the interpreter returns the reference result

#### Scenario: Wrong graph plan rejected
- **WHEN** assembly receives a plan of a different query graph, or the wrong number of graph plans
- **THEN** assembly fails with a planner invariant error and returns no plan

#### Scenario: Empty result only for an empty graph
- **WHEN** assembly receives an empty result for a query graph that binds tables, or a plan validates with an empty result in place of such a graph
- **THEN** assembly and every checkpoint fail with a planner invariant error, while a graph that binds no table assembles from its empty result

#### Scenario: An empty result for folded parts
- **WHEN** `MATCH (a:A) WITH a WHERE 1 > 2 RETURN a.id`, `MATCH (w:A) WHERE false WITH w MATCH (w)-[:E]->(b:A) RETURN b.id` and `MATCH (w:A) WITH w LIMIT 0 MATCH (w)-[:E]->(b:A) RETURN b.id` are optimized
- **THEN** each optimized plan passes the flatten-free, after-factorization and before-physical-mapping checkpoints

### Requirement: Query-part planning over a previous plan
A normalized single query SHALL be planned part by part into one plan: each part plans its reading clauses over the previous plan, then its projection body with the `RETURN` operators, then a filter for its projection-body predicate, and no other operator (no accumulate, collector or extra flatten). The filter SHALL sit above the body's last operator: its `LIMIT` when it has `SKIP`/`LIMIT`, else its `DISTINCT` without `ORDER BY`, else its projection. A part that is not the last, whose projection keeps every row (no `DISTINCT`, aggregate, `ORDER BY`, `SKIP` or `LIMIT`) and whose last reading clause is a plain (not optional) `MATCH` SHALL first hand to that match's predicate each conjunct of its projection-body predicate that cannot raise an error (references, constants, functions declared error-free, `CASE` and subqueries over such) and reads no projected item other than a variable, property, literal or parameter; the filter then holds only the remaining conjuncts and is omitted when none remain. `MATCH … WITH * WHERE c` is so join-ordered with `c` as `MATCH … WHERE c` is.

#### Scenario: Two parts thread the previous plan
- **WHEN** a single query with two parts is planned, where the first matches `(a:Person)` and projects `a`, and the second matches `(b:Person)` and returns `b.ID`
- **THEN** the second part's graph is planned in a new context and combined with the first part's projection by a cross product

#### Scenario: Plain carried projection
- **WHEN** `MATCH (a:Person) WITH a RETURN a.ID` is planned
- **THEN** the plan is the node scan, a projection of `a._ID` and `a.ID`, and the final projection, with no accumulate

#### Scenario: Aggregating WITH with predicate
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c` is planned without optimization
- **THEN** the first part is a projection of the aggregate inputs and keys, an aggregate keyed on `a._ID` and the carried properties of `a`, a projection of the items, and a filter `c > 1` directly above it

#### Scenario: Ordered, limited and distinct WITH
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID LIMIT 3 MATCH (a)-[:knows]->(b:Person) RETURN b.ID` and `MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b RETURN b.ID` are planned without optimization
- **THEN** the first part of the first is a projection, an order-by on `a.ID`, a projection, a multiplicity reducer and a limit of 3, and that of the second a projection and a distinct keyed on `b._ID` and the carried properties of `b`

#### Scenario: Predicate after SKIP, LIMIT or DISTINCT
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID LIMIT 10 WHERE a.ID > 5 RETURN a.ID` runs over IDs 1 to 20, and `MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b WHERE b.ID > 2 RETURN b.ID` is planned
- **THEN** the first filter reads the `LIMIT` with and without optimization and returns IDs 6 to 10, and the second filter reads the `DISTINCT` and the plan validates

#### Scenario: Pass-through WITH predicate joins the match
- **WHEN** each of the 30 benchmark queries with a `WHERE` on its first `MATCH` is optimized with that `WHERE` written after a `WITH *`
- **THEN** its join encoding equals the original's, no filter sits above a projection, and it returns the original's rows

#### Scenario: Only safe conjuncts of a pass-through WITH move
- **WHEN** `MATCH (p:Person)-[:knows]->(f:Person) WITH * WHERE f.firstName = 'Ann' AND p.ID / f.ID > 1 RETURN f.ID` is planned, and the same match followed by `WITH * WHERE p.ID / f.ID > 1`, `WITH p, f, p.ID + f.ID AS s WHERE s > 1`, `WITH DISTINCT p, f WHERE …`, `WITH p, count(*) AS c WHERE c > 1` or `WITH * LIMIT 5 WHERE …`, or an `OPTIONAL MATCH` closing the part
- **THEN** the first plans `f.firstName = 'Ann'` with the match and keeps the division on the filter above the projection, and every other keeps its whole predicate on the filter above the body's last operator

### Requirement: Correlated matches join on shared node IDs
A `MATCH` over a non-empty previous plan that requirement "Seeded key lookups and chains" does not plan as a seeded chain, and after its seeded lookups, SHALL push into its graph the predicates over only its own variables that read no expression the previous plan has in scope (native `getDependentExprs`), and pull the others up as filters above the join; a predicate on a property of a carried node is therefore pulled up, whatever its comparison. If its graph binds node IDs the previous plan projects, it SHALL be planned in a new context and inner-hash-joined on them, a carried node planned by an ID-only scan capped at the previous plan's cardinality unless a pushed predicate equates it with a constant; otherwise it is cross-joined. A graph of only carried nodes and no relationship adds no join, and neither does a single-node graph whose node a seeded lookup binds; a conjunct reading a seeded node is pulled up.
The previous plan of a `MATCH` includes every earlier part's projection body, and exists for the first `MATCH` too when an `UNWIND` or a part without a `MATCH` precedes it. A variable that neither an operator's schema nor an enclosing list lambda binds is not evaluable at that operator, so no filter push-down moves a predicate reading an `UNWIND` variable or a `WITH` alias below the operator that produces it.

#### Scenario: Correlated node
- **WHEN** `MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is planned
- **THEN** the hash join's build side starts with an ID-only scan of `a` followed by the extension to `b`, the probe side ends with the first part's projection, and the join key is `a._ID`

#### Scenario: Pulled-up predicate
- **WHEN** a second-part predicate references a variable that only the previous plan projects
- **THEN** it is evaluated by a filter above the join, not inside the new graph's plan

#### Scenario: Predicate on a carried node's property
- **WHEN** `MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) WHERE a.ID < 3 RETURN b.ID` is planned, and the same with `a.ID = 3`
- **THEN** each predicate is a filter directly above the join (flattens aside), the build side scans `a` by ID only and has no filter, and over a graph the rows equal those of the predicate applied in the first part (`<`, `>=`, `<>`, `=`, `IN`, `STARTS WITH`, and a comparison with a new node's property)

#### Scenario: Predicate on an UNWIND variable or a WITH alias
- **WHEN** `UNWIND [933, 2, 7] AS x MATCH (r:Person) WHERE r.id = x RETURN x, r.name`, `UNWIND [[933, 5], [5, 933]] AS pair WITH pair[1] AS x MATCH (r:Person) WHERE r.id = x RETURN x`, and `WITH [933, 7] AS ids UNWIND [[ids[1], ids[2]]] AS pair WITH ids, pair[1] AS a, pair[2] AS b MATCH (r:Person), (s:Person) WHERE r.id = a AND s.id = b RETURN r.name, s.name` run in every tier with 1 and 4 workers
- **THEN** each primary-key equality (`r.id`, `s.id` are the primary keys) binds its node by a primary-key lookup over the `UNWIND` side (requirement "Seeded key lookups and chains") with no scan of `r` or `s` and no cross product, a predicate that does not seed a lookup is a filter above the cross product with the `UNWIND` side, the rows are those of the predicate applied row by row, and a conjunct over only the new graph's variables (`r.id > 5`) still filters the scan

#### Scenario: Re-matching only the carried node
- **WHEN** `MATCH (a:Person) WITH a MATCH (a) RETURN a.ID` is planned
- **THEN** the plan has no hash join and no cross product

#### Scenario: Match after an optional match
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is planned
- **THEN** the third clause joins by an inner hash join on `b._ID` above the left join

### Requirement: UNION and table function call plans
The planner SHALL plan every single query of a regular query, each validated against its own, joining several by a union under the first one's columns, with a distinct over them for `UNION`. A bound call clause SHALL plan as a `TABLE_FUNCTION_CALL` leaf holding the bound rows, one unflat group of its outputs in column order, crossed with the plan of earlier reading clauses, its predicate applied as filters of its conjuncts above it.

#### Scenario: Union
- **WHEN** a bound regular query with two single-part single queries joined by `UNION` is planned
- **THEN** the plan is a distinct over a union of both single queries' plans

#### Scenario: Call after a match
- **WHEN** `MATCH (p:Person) CALL show_tables() RETURN count(*)` is planned
- **THEN** the plan crosses the match plan with the table function call, and over an empty `Person` table the count is 0

### Requirement: Recursive extend plan shape
By default a recursive relationship SHALL be planned as an inner hash join on the bound node's internal ID whose probe side is a recursive extend, with no child except an optional node-predicate semi-mask plan, and whose build side is the plan that binds the bound node. Any other shape SHALL return the same rows and multiplicities, including for empty sources, null-extended optional legs, pushed limits and node and relationship predicates.

#### Scenario: Recursive plan
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID` is planned with the default shape
- **THEN** the plan holds a hash join keyed on `a._ID` whose probe side is a `RECURSIVE_EXTEND` from `a` to `b` and whose build side scans and filters `a`

#### Scenario: Node predicate plan
- **WHEN** a recursive comprehension with a node predicate is planned with the default shape
- **THEN** the recursive extend's only child is a scan of the recursive node's tables, a filter on the node predicate, and a semi masker with target type `RECURSIVE_EXTEND_PATH_NODE`

#### Scenario: Another shape keeps rows and multiplicities
- **WHEN** recursive relationships are planned in another shape and the recursive planner and runtime test queries run, including duplicate source rows, sources without paths and a limit
- **THEN** every query returns the same rows with the same multiplicities as with the default shape

### Requirement: Recursive extend carries its bound pattern
A recursive extend SHALL carry its bound and neighbour nodes, relationship tables, extend direction, bounds, path semantic or shortest-path kind (with the weight for weighted kinds), relationship predicate, whether it has a node predicate, an optional row limit, and outputs: bound node ID, neighbour node ID and INT64 length, plus the cost and the tracked path's element IDs for a weighted kind. `EXPLAIN` SHALL show them.

#### Scenario: Explain shows the pattern
- **WHEN** `EXPLAIN` runs for a trail pattern `-[:knows* TRAIL 2..3 (r, n | WHERE r.w > 1)]->`
- **THEN** the recursive extend's line names `knows`, the direction, the bounds 2..3, the trail semantic and the relationship predicate

#### Scenario: Explain shows the shortest kind
- **WHEN** `MATCH (a)-[e:E* ALL WSHORTEST(w) 1..3]->(b) RETURN b` is explained
- **THEN** the recursive extend prints `*1..3 ALL_WEIGHTED_SHORTEST(w)` and its schema holds the cost of `e`

### Requirement: Path tracking plans
When a query uses a recursive relationship's value, directly or through a named path or path function, its recursive extend SHALL track paths with a `PATH_PROPERTY_PROBE` above it outputting the RECURSIVE_REL value; otherwise it SHALL have no probe. A `WITH` that neither deduplicates nor aggregates and only carries the value, which neither its own predicate or order nor any later clause reads, is not a use: the `WITH` SHALL leave the value out. The probe SHALL have a node build side (intermediate node tables keyed by `_ID`) only when the node value has a property field, and a relationship build side only when the relationship value has a field beyond its base fields or the pattern is undirected. When the recursive pattern's relationship predicate is built only from `AND`, `OR`, `XOR`, `NOT`, comparisons and null tests over the relationship's own properties, literals and parameters, the relationship build side SHALL keep only relationships that pass it; any other predicate leaves the build side unfiltered, because the build evaluates it on relationships the extend never visits.

#### Scenario: Tracked path plan
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p` is planned
- **THEN** EXPLAIN shows a `PATH_PROPERTY_PROBE` directly above a path-tracking `RECURSIVE_EXTEND`, and the plan serialization records the probe's output and build children

#### Scenario: Length only
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN length(p)` is planned, or a pattern whose path is not used
- **THEN** the plan has no path-property probe, its recursive extend does not track paths, and results equal the reference interpreter's

#### Scenario: Carried path read only by length
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH * RETURN length(p)` and the same with `WITH * WITH *` are planned, and `… WITH * RETURN p`, `… WITH * RETURN nodes(p)` and `… WITH * WHERE is_trail(p) RETURN b.id`
- **THEN** the first two have no path-property probe and their recursive extends do not track paths, and each of the others tracks

#### Scenario: Build sides
- **WHEN** a path whose comprehension projection lists are `| {}, {}` is planned, and `MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN e` over a `KNOWS` with properties
- **THEN** the first probe has no build side, and the second has a node build side over `P` and a relationship build side over `KNOWS`, each projecting exactly the value's properties

#### Scenario: Filtered relationship build side
- **WHEN** a path whose comprehension is `(r, _ | WHERE r.w > 1 AND r.since IS NOT NULL)` is planned, and one whose comprehension is `(r, _ | WHERE 10 / r.w > 1)`, both reading `properties(rels(p), 'w')`
- **THEN** the first relationship build side filters by the predicate, the second has no filter, and a query with a filtered build side returns the same rows as one that reads the whole path

### Requirement: Graph value keys carry the value as payload
An aggregate or distinct whose keys include a node or relationship value SHALL key on the value's internal ID and carry the value as a payload of that key, the first value seen per group, in key order. Its output schema SHALL contain both the internal ID and the value. No other key SHALL become a payload.

#### Scenario: Distinct over a value
- **WHEN** `MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b` is planned
- **THEN** the distinct has the single key `b._ID` and the payload `b`, and EXPLAIN shows both

#### Scenario: Grouping by a value
- **WHEN** `MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)` is planned
- **THEN** the aggregate keys are `b._ID` only, `b` is its payload, and `count(*)` is the only aggregate

### Requirement: Optional match planning
An `OPTIONAL_MATCH` SHALL be planned without a mark or hint: over an empty previous plan, its graph with all predicates followed by an `OPTIONAL_` accumulate; over a previous plan with no correlated expressions, standalone with its predicates joined by an `OPTIONAL_` cross product, the previous plan first; otherwise as a correlated leg under "Decorrelation strategy".

#### Scenario: Optional match as the first clause
- **WHEN** `OPTIONAL MATCH (a:Person) WHERE a.ID < 0 RETURN COUNT(*)` is planned
- **THEN** the aggregate reads an `OPTIONAL_` accumulate over the filtered scan of `a`, and there is no hash join

#### Scenario: Uncorrelated optional leg
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (b:Organisation) WHERE b.ID = 1 RETURN a.ID, b.ID` is planned
- **THEN** the previous plan and the leg's filtered scan of `b` are joined by an `OPTIONAL_` cross product, the previous plan first

#### Scenario: Optional clauses plan in order
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN COUNT(*)` is planned
- **THEN** the second optional leg's left join has the first optional leg's left join in its probe side

### Requirement: Correlated expressions
The correlated expressions of an optional leg or subquery SHALL be every expression in the outer plan's scope that its predicates depend on, followed by the internal ID of every one of its nodes the outer plan already projects, each once. A predicate that reads only an outer property makes it correlated. A parameter or literal SHALL NOT be a correlated expression, nor make a conjunct of a later match depend on the plan before it, even when an earlier `WITH` projected it into scope: it is the same for every row of an execution.

#### Scenario: Shared nodes
- **WHEN** the leg of `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN b.ID` and the subquery of `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` are analysed
- **THEN** their correlated expressions are `a._ID`, and the internal IDs of `a` and `b`

#### Scenario: Outer properties
- **WHEN** the leg of `MATCH (a:Person) OPTIONAL MATCH (b:Person) WHERE b.ID = a.ID RETURN b.ID` and the subquery of `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` are analysed
- **THEN** the first's correlated expressions are `a.ID`, correlated although it shares no node, and the second's include `a.ID` and `a._ID`

#### Scenario: A projected parameter is not correlated
- **WHEN** `WITH $k AS k MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > k RETURN a.ID, b.ID` is planned with an `INT64` `k`
- **THEN** the leg's expressions scan and left join carry only `a._ID`, the left join has no value condition, and the filter on `k` stays in the leg

### Requirement: Decorrelation strategy
A subquery without correlated expressions SHALL be planned standalone, followed by a keyless aggregate of its `COUNT_STAR` (and for `EXISTS` a projection `COUNT_STAR() > 0`), joined by a `REGULAR` cross product. A correlated one SHALL be unnested when the predicate pull-up analysis allows it (an optional leg also needs every correlated node constant-filtered or a join condition between variables; a side that reads an `UNWIND` variable or a `WITH` alias is not constant); a leg eligible for a primary-key lookup is unsupported; others use an expressions scan.

#### Scenario: Common optional shape is correlated
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID` is planned
- **THEN** the leg uses the correlated expressions-scan strategy

#### Scenario: Constant-filtered correlated node unnests
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN b.ID` is planned
- **THEN** the leg is unnested

#### Scenario: Equality with an UNWIND variable is not constant
- **WHEN** `UNWIND [933, 7] AS x MATCH (r:Person {id: x}) OPTIONAL MATCH (r)-[:KNOWS]->(f:Person) RETURN r.name, count(f)` runs, whose leg repeats the inline equality `r.id = x`
- **THEN** the leg is not unnested on it as a constant filter, and the query returns each matched person with its friend count

#### Scenario: Primary-key lookup leg
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (b:Person) WHERE b.ID = a.ID RETURN b.ID` is planned
- **THEN** planning fails with the unsupported-plan diagnostic naming the optional-match primary-key lookup, before a plan is produced

#### Scenario: Subquery strategies
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (b:Person) WHERE b.ID = 3 } RETURN a.ID`, `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` and `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` are planned
- **THEN** the first crosses the outer plan with the aggregate over the filtered scan of `b`, the second is unnested, and the third uses an expressions scan keyed on `a.ID` and `a._ID`

### Requirement: Unnested legs and subqueries
An unnested optional leg or subquery SHALL be planned in a new context with the analysis's non-correlated predicates, its graphs in the reference join order, a correlated node an ID-only scan (capped at the outer plan's cardinality) unless it has a constant predicate. It SHALL be the build side of its join (`LEFT` for a leg) on the analysis's join conditions, the outer plan the probe side, with no leg predicate evaluated above the join.

#### Scenario: Unnested left join
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN b.ID` is planned
- **THEN** a `LEFT` hash join keyed on `a._ID` has the previous plan as probe and, as build, a filtered scan of `a` extended to `b`, and no filter above the join references the leg

#### Scenario: Unnested mark join
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` is planned
- **THEN** a `MARK` join keyed on `a._ID` and `b._ID` has the outer plan as probe and, as build, an ID-only scan of one endpoint extended to the other

### Requirement: Expressions-scan legs and subqueries
An expressions-scan leg or subquery SHALL wrap the outer plan in a `REGULAR` accumulate of the correlated expressions. Its build side SHALL be planned in a new context with all its predicates, correlated nodes not scanned but taken from an expressions scan of the correlated expressions, filtered by the predicates over only them, then a distinct. A predicate conjunct that reads a correlated computed value (not a node's internal ID) and no node the build side scans SHALL be applied directly above that expressions scan, never inside a graph that has no such column. The join (`LEFT` for a leg) SHALL be keyed on each correlated expression with itself.

#### Scenario: Expressions-scan build side
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID` is planned
- **THEN** the probe side is an accumulate of `a._ID` over the scan of `a`, the build side extends from a distinct over an expressions scan of `a._ID` to `b`, and the join is `LEFT` on `a._ID`

#### Scenario: WHERE stays in the leg
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID, b.ID` is planned
- **THEN** the filter on `b.ID` lies in the build side, and no filter above the left join references `b`

#### Scenario: Correlated computed value
- **WHEN** `UNWIND [1, 3] AS x MATCH (a:A) WHERE a.id = x RETURN a.id, COUNT { MATCH (a)-[:S]->(b:A) WHERE b.id = x + 1 }` and `UNWIND [10, 12] AS x RETURN sum(COUNT { MATCH (b:B) WHERE b.id = coalesce(x, 11) })` run
- **THEN** each conjunct over `x` is evaluated where `x` is in scope, and the results are each `a` with its matching `S` edges counted, and the number of `B` nodes whose id equals some `x`

#### Scenario: Non-equality correlation keys on a property
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.birthday > a.birthday RETURN b.ID` and `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` are planned
- **THEN** the left join is keyed on `a.birthday` and `a._ID`, and the subquery's build side extends from a distinct over an expressions scan to `b`, filtered on `b.ID > a.ID`

### Requirement: Subqueries are planned where they are evaluated
Before a filter or projection is appended, including filters appended during join enumeration, every subquery expression it contains that is not yet in scope SHALL be planned over that plan, so a subquery predicate is planned where its outer variables are first all matched; its own variables do not count. The search SHALL NOT descend into an expression the plan already has in scope: a subquery under a `WITH` alias or inside a computed aggregate is read through that column and never planned again (native plans it again, uncorrelated; `upstream-defects.md`). A subquery nested in another subquery's WHERE SHALL be planned over the enclosing subquery's plan.

#### Scenario: Subquery predicate in a match
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` is planned
- **THEN** a filter `NOT` over the subquery's mark lies above the mark join with only flattens between them, and the mark join's probe side binds both `a._ID` and `b._ID`

#### Scenario: Subquery in a projection or aggregate
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) }` and `MATCH (a:Person) RETURN SUM(COUNT { MATCH (a)-[:knows]->(b:Person) })` are planned
- **THEN** the count join lies below the projection, which reads the subquery's column, and below the aggregate, and the second plan has no cross product

#### Scenario: Subquery under a WITH alias
- **WHEN** `MATCH (p:Person) WITH p, CASE WHEN EXISTS { MATCH (p)-[:LIKES]->(:Tag) } THEN 1 ELSE 0 END AS c RETURN sum(c)` and `MATCH (p:Person) WITH p, EXISTS { MATCH (p)-[:LIKES]->(:Tag) } AS c RETURN count(c)` run
- **THEN** each plan has one mark join and no cross product, and the results count the persons with a liked tag and all persons

#### Scenario: Nested exists
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH (b)-[:knows]->(c:Person) } } RETURN a.ID` is planned
- **THEN** the inner mark join lies in the build side of the outer mark join, with the outer subquery's plan of `b` as its probe

### Requirement: Subquery joins
An `EXISTS` subquery SHALL be the build side of a `MARK` join whose mark, the subquery expression, is a non-nullable `BOOL` in the first probe key's group, adding no other build column; probe keys are flat with more than one key, otherwise as the build key's uniqueness decides. A `COUNT` subquery SHALL be its graph under an aggregate grouped by the build keys with its `COUNT_STAR`, the build side of a `COUNT` join whose non-nullable `INT64` count needs flat probe keys.

#### Scenario: Mark schema
- **WHEN** the plan of `MATCH (a:Person) WHERE (a)-[:knows]->(:Person) RETURN a.ID` is inspected
- **THEN** the mark join's schema is the probe's schema plus the `BOOL` mark in `a._ID`'s group, and no build-side expression

#### Scenario: Two keys need flat probe keys
- **WHEN** a mark join has two keys in an unflat group
- **THEN** the factorized plan flattens them below the join, and validation without the flatten fails

#### Scenario: Count join shape
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) }` is planned
- **THEN** the build side is an aggregate grouped by the build key with one `COUNT_STAR`, the join is `COUNT`, and its probe key group is flat

### Requirement: UNWIND plans
An unwind clause SHALL plan over a dummy scan when it opens the query, otherwise over the plan before it with every group its list depends on flattened first, its alias in a new unflat group. Filters, limits and distinct removal SHALL NOT pass it, projection push-down keeps the properties its list reads, and its cardinality is its child's.

#### Scenario: Unwind over a match
- **WHEN** `MATCH (a:N) UNWIND [a.id, a.id * 10] AS x RETURN a.name, x` is planned
- **THEN** the unwind's child flattens the group of `a`, and the alias `x` is the only expression of a new unflat group

### Requirement: Seeded key lookups and chains
A plain `MATCH` over a non-empty previous plan SHALL be planned as a seeded chain (native `tryPlanScalarSeededChain`) when: it has one query graph with at least one relationship, none recursive and none a self-loop; no conjunct is a `list_contains`/`list_has` call or holds a subquery or lambda; exactly one conjunct side is a seed, that is `n.k = e` where `n` is a node of the clause with one table whose internal ID the previous plan does not bind, `k` is that table's primary key, `e` has `k`'s type, is evaluable over the previous plan and reads at least one of its expressions, and every collected property of `n` is a flat value; `e` is itself an expression the previous plan has in scope; every other conjunct reads only the graph's variables and expressions the previous plan has in scope; a walk from `n` that takes, per step, the first unused relationship with exactly one bound endpoint, preferring one whose other endpoint the previous plan binds, reaches every relationship in a stored direction without binding both endpoints of one; and the previous plan binds at least one of the graph's nodes. The chain's build side SHALL be an expressions scan of `e`, a distinct on `e`, a primary-key lookup of `n` keyed by `e` fetching `n`'s collected properties, one extension per walk step, and a filter per other conjunct it can evaluate; its probe side SHALL be a `REGULAR` accumulate of the previous plan flattening `e`'s groups; they SHALL join by an inner hash join on the graph's nodes' IDs the previous plan binds and on `e`; each graph node with collected properties neither side binds SHALL then be joined with a scan of those properties on its ID, that join carrying `PROHIBIT_PROBE_TO_BUILD`; and the remaining conjuncts SHALL be filters above.
Otherwise each seed whose node is a query graph of its own without relationships (native `tryPlanQueryPrimaryKeyLookup`, for every such graph of the clause) SHALL bind its node by a primary-key lookup keyed by `e` over the previous plan, with only `e`'s groups flattened below it; its graph is not planned and its conjunct is consumed. A primary-key lookup keyed by a value SHALL write the node's internal ID and the requested properties into the key's group, resolve the key through the node table's primary-key index in every index mode (`NATIVE`, `REBUILT`, `SCAN`) and report that mode in the profile, drop a row whose key is null or names no visible node, allocate no heap object per looked-up row, and explain as `key=<expression> id-><position>`.

#### Scenario: A keyed leg is planned from the distinct keys
- **WHEN** `MATCH (p:Person) WHERE p.id <= 2 UNWIND [100, 100] AS k WITH k AS knownTagId, collect(DISTINCT p) AS people UNWIND people AS f MATCH (f)<-[:HAS_CREATOR]-(post:Post), (post)-[:HAS_TAG]->(t:Tag {id: knownTagId}), (post)-[:HAS_TAG]->(tag:Tag) WHERE NOT t = tag RETURN knownTagId, tag.name, count(post)` is planned and run in every tier with 1 and 4 workers over three people, four posts and three tags
- **THEN** the plan has one expressions scan, one accumulate and a value-keyed lookup of `t`, scans neither `t` nor `post`, scans `tag` for its name, and the rows equal the hand-checked ones and those of the same query keyed by `knownTagId + 0`, which seeds nothing

#### Scenario: Null, missing and several keys
- **WHEN** the same query runs with keys `[NULL]`, `[999]`, `[NULL, 101]` and `[100, 101]`
- **THEN** a null or missing key matches nothing, and every distinct key joins exactly its own rows

#### Scenario: A second seed plans the leg from scans
- **WHEN** a leg has two primary-key equalities with values of the previous plan, on two nodes
- **THEN** the plan has no expressions scan and the rows are those of the conjuncts applied as filters

#### Scenario: Single-node graphs are looked up per row
- **WHEN** `UNWIND [[1, 2], [3, 1], [2, 9], [NULL, 1]] AS r WITH r[1] AS s, r[2] AS d MATCH (a:Person {id: s}), (b:Person {id: d}) RETURN a.name, b.name` is planned and run (upstream #1349)
- **THEN** the plan has two primary-key lookups, no cross product and no scan of `a` or `b`, and returns only the rows whose two keys name people

#### Scenario: Conjuncts of a looked-up node
- **WHEN** `UNWIND [1, 2, 3] AS s MATCH (a:Person {id: s}) WHERE a.name <> 'bob' RETURN a.name`, a second graph joined through `b.id = a.id + 1`, and an `INT32` key against an `INT64` primary key run
- **THEN** each returns the rows of the conjuncts applied row by row

#### Scenario: A looked-up row allocates nothing
- **WHEN** a warmed `MATCH (x:Q) WITH x.ref AS s MATCH (a:P {id: s}) RETURN count(a.v)` runs over 2,000 and 20,000 keys, one in ten naming no node, with one worker
- **THEN** the worker heap grows by less than one object per extra looked-up row

### Requirement: Collected node values and carried properties
Before planning, a `COLLECT` aggregate of a non-final part whose only argument is a node `n` SHALL carry, in each element, only `_ID`, `_LABEL` and the properties that the nodes an `UNWIND` of the list binds read, when: no expression reads `n` other than that aggregate or an item of a non-final `WITH` carrying it; every later occurrence of the list is the input of an `UNWIND` binding a node whose whole value is not read, the first argument of `PROPERTIES(list, '_ID')` (the binder's form of `x IN list`), or an item of a later non-final `WITH`, each enclosed only by scalar functions; and no later part has a `CALL` clause or a subquery. The value keeps its type; every field it does not carry is null, and nothing reads it. A non-final part that does not aggregate SHALL leave out every property item of a node whose internal ID is also an item when no later clause, projection, order or predicate, and neither the part's own order nor its predicate, reads that property as a property or as a field of a node value; a later part with a `CALL` clause, a subquery, a path value or a relationship value keeps every item. Rows SHALL equal those of the full values.

#### Scenario: An unwound list carries only the read properties
- **WHEN** `MATCH (a:Person {id: 1})-[:KNOWS]->(f:Person) WITH a.id AS k, collect(DISTINCT f) AS fs UNWIND fs AS g MATCH (g)<-[:HAS_CREATOR]-(p:Post) RETURN k, g.name, p.id` is planned and run in every tier with 1 and 4 workers
- **THEN** the scan of `f` reads only `name`, and the rows are the hand-checked ones

#### Scenario: A membership test carries no property
- **WHEN** `... WITH DISTINCT f MATCH (f)<-[:HAS_CREATOR]-(p:Post) WITH p, collect(f) AS fs MATCH (p)-[:HAS_CREATOR]->(c:Person) WHERE c IN fs RETURN p.id, c.name` is planned and run
- **THEN** the scan of `f` reads no property, and the rows are the hand-checked ones

#### Scenario: A returned, measured or wholly unwound list keeps every property
- **WHEN** the list is returned through an `UNWIND` reading two properties, passed to `size`, or unwound into a node returned whole
- **THEN** the scan of `f` reads every property the query reads, or every property of the table for the `size` and whole-value forms

#### Scenario: A carried node keeps only its later reads
- **WHEN** `MATCH (f:Person) WHERE f.age > 35 WITH DISTINCT f MATCH (f)<-[:HAS_CREATOR]-(p:Post) RETURN p.id` is planned, and the same returning `f.name`, and a `WITH f ORDER BY f.name DESC LIMIT 2` carry, run in every tier
- **THEN** the scan of `f` reads only `age`, or `age` and `name`, and every form returns the hand-checked rows
