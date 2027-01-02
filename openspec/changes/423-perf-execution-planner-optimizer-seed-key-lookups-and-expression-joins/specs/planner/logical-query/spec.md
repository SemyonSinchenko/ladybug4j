## ADDED Requirements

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

## MODIFIED Requirements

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
