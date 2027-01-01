# rules Specification

## Purpose

Turns a validated planner-output plan into an optimized logical plan through a deterministic sequence of rewrite passes (by default the native Ladybug `v0.22.1` pass order) plus configured opt-in and user rules: pushdowns, access paths, factorization, sideways information passing, top-k and specialized count and existence plans, all bound by the result guarantee.

## Requirements

### Requirement: Optimizer entry point
The optimizer SHALL turn one bound statement and one statistics snapshot into one optimized logical plan, or throw. It MUST NOT mutate the bound statement, statistics or any input plan, access storage or allocate native memory. The returned plan SHALL have passed the before-physical-mapping checkpoint and carry estimates when statistics were usable. A pass whose plan fails a checkpoint SHALL fail optimization naming that pass and the checkpoint, keeping the cause.

#### Scenario: Golden queries optimize
- **WHEN** each golden query is optimized with statistics of the benchmark fixture database
- **THEN** each result passes the before-physical-mapping checkpoint and carries a cardinality and cost estimate for every operator

#### Scenario: Failure returns nothing
- **WHEN** a pass produces a plan that fails a checkpoint
- **THEN** optimization throws a planner invariant error naming the last pass that changed the plan and the checkpoint, keeping the original failure as its cause, and no partial plan is returned

### Requirement: Default pass sequence
The default pass sequence SHALL be the native `v0.22.1` `Optimizer::optimize` passes in native order, each implemented, partial or a placeholder, with optimizer-specific steps at fixed positions; the optimizer fixture manifest records every departure from native order. Every sequence SHALL be fixed and deterministic, strip every flatten before the rewrites, reconstruct factorization after every pass that adds, removes or replaces an operator, keep the checkpoint positions, and preserve results.

#### Scenario: Pass list matches the recorded order
- **WHEN** the optimizer's pass list is compared with the native pass order recorded in the optimizer fixture manifest
- **THEN** every native pass appears once, in native order, with its native name and status, except where the manifest records a departure

#### Scenario: Factorization follows distinct removal
- **WHEN** the pass list is read
- **THEN** the factorization rewrite runs after the aggregate-key-dependency pass and the unnecessary-distinct removal, so no flatten is placed for a removed distinct, and before the unnecessary-order-by removal

#### Scenario: A reordered sequence keeps results
- **WHEN** a test optimizes the golden queries with a sequence that repeats a pass or moves one later, keeping the ordering constraints
- **THEN** every optimized plan passes the checkpoints, returns the reference result, and has the same explain text and trace on every run

#### Scenario: No extra flattens
- **WHEN** an optimized plan is stripped and reconstructed again
- **THEN** the result is structurally equal to the optimized plan, flattens appearing only where an operator's flatten rule requires them or above SIP roots

### Requirement: Validation checkpoint positions
Validation SHALL run at the flatten-free checkpoint right before factorization reconstruction, at the after-factorization checkpoint after it, and before physical mapping at the end (planner/logical-query "Named validation checkpoints"). Checkpoints belong to positions, not to passes: a replaced pass keeps its position's checkpoint, and a pass inserted after a checkpointed position runs before that checkpoint.

#### Scenario: Checkpoints run
- **WHEN** a test pass inserted after factorization reconstruction removes a flatten-required operator's input flatness, and one inserted before it leaves a flatten in the plan
- **THEN** the after-factorization and flatten-free checkpoints reject the plans, each naming the pass

### Requirement: Pass trace
Each optimization SHALL produce a deterministic trace listing every pass and configured rule in order with its status (implemented, partial, placeholder; built-in opt-in or user rule), whether it changed the plan (it returned a different root), and one reason line per decision taken or declined. A placeholder returns its input unchanged, is used only where skipping preserves results, and is listed by native name in the optimizer support output.

#### Scenario: Unchanged pass
- **WHEN** a pass whose rules match nothing runs
- **THEN** it returns the same root object and the trace reports it as unchanged

#### Scenario: Decision reasons
- **WHEN** a query with a primary-key equality and hash joins is optimized
- **THEN** the trace records the primary-key scan choice with its index mode, and each SIP decision with its direction or the rule that declined it

#### Scenario: Deterministic trace
- **WHEN** a query is optimized repeatedly and concurrently with equal statistics
- **THEN** every result has identical explain text, estimates and trace

#### Scenario: Placeholders listed
- **WHEN** the optimizer support entries are read
- **THEN** each native pass has exactly one entry, marked implemented, partial or placeholder as the trace reports it, a partial entry lists its placeholder sub-rules, the placeholders include the unwind, foreign-join and order-by pushdown passes, and the group-key predicate, correlated-subquery and aggregate-key dependency passes are implemented

#### Scenario: Placeholder preserves results and user rules are listed
- **WHEN** a plan is optimized with every placeholder pass, and a query with one user rule registered
- **THEN** the interpreter returns the reference result, and the trace lists the user rule at its placement with its reason lines

### Requirement: Optimization preserves results
Every optimized plan SHALL return the reference plan's statement result on the seeded in-memory graphs, bags as bags and ordered results as sequences, for every pass prefix completed by factorization. Every built-in pass and opt-in rule SHALL preserve results; user rules are not bound by it, but every checkpoint SHALL still apply to their plans.

#### Scenario: Golden equivalence
- **WHEN** each golden query runs with its reference plan and its optimized plan on seeded graphs, including empty tables, nulls and cycles
- **THEN** every pair returns the same statement result

#### Scenario: Every pass preserves subquery results
- **WHEN** every prefix of the default pass sequence, completed by factorization, runs over unnested, correlated, nested, negated and count subquery plans on seeded graphs with and without statistics
- **THEN** each result equals the unoptimized plan's interpreter result

#### Scenario: Opt-in built-in rules preserve results
- **WHEN** the golden queries and the time-respecting differential queries run with every opt-in built-in rule enabled
- **THEN** every result equals the reference result

### Requirement: Only error-free conjuncts move
Every filter chain SHALL have a reference order: the order the unoptimized plan applies its conjuncts, lowest first (bound order within one `WHERE` at one operator). A conjunct whose functions are all declared error-free, counting an integer division by a constant that cannot fail (expression/scalar-engine "Constant divisors that cannot fail"), MAY be reordered, pushed, fused and moved through deterministic projections freely. A conjunct that may raise SHALL raise only at rows where every preceding conjunct evaluable in its scope holds. Estimates and tie-breaks order only the free conjuncts.

#### Scenario: A guard written first applies first
- **WHEN** `MATCH (a:F) WHERE a.y <> 0 AND a.x / a.y = 2 RETURN a.x` is optimized with statistics or without them, over rows that include `a.y = 0`
- **THEN** the division applies after `a.y <> 0`, although it is an equality, and the query returns its rows without an error

#### Scenario: An error-free conjunct moves ahead of one that may raise
- **WHEN** `MATCH (a:F) WHERE a.x / a.y = 2 AND a.id = 7 RETURN a.x` is optimized with statistics that estimate `a.id = 7` to keep fewer rows
- **THEN** `a.id = 7` applies first, the division is evaluated only at the rows it keeps, and the rows equal those of the reference order

#### Scenario: Conjuncts that may raise keep their written order
- **WHEN** `MATCH (a:F) WHERE 10 / a.x > 1 AND 10 / a.y > 1 RETURN a.x` is optimized with statistics that estimate the second conjunct to keep fewer rows
- **THEN** `10 / a.x > 1` applies first and `10 / a.y > 1` is evaluated only at the rows it keeps

#### Scenario: Short-circuit guards
- **WHEN** `WHERE t.x <> 0 AND 10 / t.x > 1` and `WHERE t.x = 0 OR 10 / t.x > 1` run over rows with `t.x = 0`
- **THEN** both succeed

#### Scenario: A remainder by a safe constant is error-free
- **WHEN** a scan or an adaptive filter orders the conjuncts `c.length > 10` and `c.id % 2 = 0`
- **THEN** it may apply the remainder first, and the rows equal those of the reference order

### Requirement: Boolean folding
The optimizer SHALL constant-fold `NOT`, `AND` and `OR` over literal Boolean and null operands with three-valued logic. A filter that folds to `true` SHALL be removed; one that folds to `false` or null SHALL replace its subtree with an empty result keeping the subtree's schema. A part's `WITH` predicate that folds so SHALL thus replace that part and every earlier part, also when they read no table.

#### Scenario: Contradiction
- **WHEN** a plan filters on `p.lastName = "A" AND false`
- **THEN** the filtered subtree becomes an empty result and the interpreter returns an empty result

#### Scenario: Tautology
- **WHEN** a plan filters on `true OR p.lastName = "A"`
- **THEN** the filter is removed and results are unchanged

#### Scenario: A constant gate closes its parts
- **WHEN** `WITH 1 AS gate WHERE gate >= 2 RETURN gate`, `WITH 1 AS gate WHERE gate >= 2 RETURN count(*)`, `MATCH (a:A) WITH a WHERE 1 > 2 RETURN a.id` and `MATCH (w:A) WITH w WHERE false MATCH (w)-[:E]->(b:A) RETURN b.id` run in every execution mode with 1 and 4 workers
- **THEN** they return no row, one row `0`, no row and no row, every plan passes its checkpoints, and the third plan holds an empty result and no node scan

### Requirement: Limit-zero folding
The Ladybug4j step `EmptyLimitFolding`, part of the default sequence directly after `BoolFoldingOptimizer`, SHALL replace the input of the projection or distinct that ends a `LIMIT 0` part's projection body (with or without `SKIP`; a limit parameter is a number at bind) with an empty result of that input's schema and drop the limit, so nothing of the part or an earlier part runs, beyond native `v0.22.1`, which runs the whole plan below the limit. The trace SHALL give a reason line per folded limit. A plan that still carries a limit of 0 (from a sequence without the step) SHALL keep returning no row.

#### Scenario: A limit of zero runs nothing below it
- **WHEN** `RETURN 1 AS v LIMIT 0`, `MATCH (w:A) RETURN w.id LIMIT 0`, the same ordered, `MATCH (w:A) RETURN DISTINCT w.x SKIP 1 LIMIT 0`, `MATCH (w:A) RETURN count(*) AS c LIMIT 0`, the same under an `EXISTS` subquery, and `MATCH (w:A) RETURN w.id LIMIT $n` with `n` 0 run in every execution mode with 1 and 4 workers
- **THEN** each returns no row and its physical plan holds an empty result, no node scan and no limit

#### Scenario: A later part over a zero limit
- **WHEN** `MATCH (w:A) WITH w LIMIT 0 RETURN count(*) AS c` and `MATCH (w:A) WITH w LIMIT 0 MATCH (w)-[:E]->(b:A) RETURN b.id` run
- **THEN** the first returns one row `0` and the second no row

### Requirement: Filter pushdown
The optimizer SHALL push each filter down through filters, cross products and extensions to the lowest operator whose scope evaluates it. Re-applied filters SHALL be applied one at a time, each next the free conjunct with the lowest estimated output cardinality; ties, and every choice without statistics, keep equalities first, then the others, each in top-down plan order, the first applied lowest. A recursive extend and an `OPTIONAL_` cross product are barriers. At a `REGULAR` cross product, each remaining conjunct that equates a key of the probe side, not evaluable on the build side, with a key of the build side, both of one key type among the booleans, integers (including `SERIAL`, `INT128` and `UINT128`), dates, timestamps, `STRING`, `BLOB` and `UUID`, SHALL become a value condition, in plan order, of an `INNER` hash join that replaces the cross product; the other remaining conjuncts are re-applied above it. A key SHALL be a property its side evaluates, or a value its side has already computed (in its scope, such as a carried `WITH` column or aggregate). Floating, `DECIMAL`, `INTERVAL`, nested and graph keys, and expressions neither a property nor in scope, stay filters above the cross product.

#### Scenario: Filter reaches its scan
- **WHEN** a plan applies a filter on `pl.name` above an extension
- **THEN** after pushdown the filter sits directly above the scan of `pl`

#### Scenario: Tied filters keep plan order
- **WHEN** two non-equality filters on `c` (`c.length > 1000` above a `CONTAINS`) are re-applied, with statistics or without them
- **THEN** `c.length > 1000`, the upper filter of the planner's chain, is applied first, below the `CONTAINS` filter, and results are unchanged

#### Scenario: Filter order by selectivity
- **WHEN** two equality filters on `p2.firstName` and `p2.lastName` are re-applied with statistics where `lastName` has more distinct values
- **THEN** the `lastName` filter is applied first, and results are unchanged

#### Scenario: Optional cross product is a barrier
- **WHEN** a plan with a filter on the build side's variable directly above an `OPTIONAL_` cross product is optimized
- **THEN** the filter stays above the cross product, which keeps its `OPTIONAL_` type and is not replaced by a hash join, while a `REGULAR` cross product keeps its push-down and replacement

#### Scenario: Property equality between disconnected patterns
- **WHEN** `MATCH (a:P), (b:Q) WHERE a.x = b.x RETURN a.id, b.id` runs over INT64 and STRING keys with nulls on both sides, in either operand order, with another conjunct over both sides, in every execution tier with one and four workers
- **THEN** the plan has an `INNER` hash join on `(a.x, b.x)` and no cross product, null keys match nothing, the other conjunct is a filter above the join, the rows equal those of the cross product with the filter, and a `DOUBLE` equality stays a filter above the cross product

#### Scenario: Carried value equals a property
- **WHEN** `MATCH (a:P) WITH min(a.x) AS m MATCH (b:Q) WHERE b.x = m RETURN m, b.id`, and a match on `(b:Q {x: v})` with `v` a carried column holding nulls, run in every execution tier with one and four workers
- **THEN** each plan has an `INNER` hash join on the carried value and `b.x` and no cross product, the rows equal those of the cross product with the filter, and `b.x = a.id * 10` across two disconnected patterns stays a filter above the cross product

### Requirement: Filters stay above a WITH projection
By default filter pushdown MUST NOT move a filter from above a projection to below it; a pass-through `WITH` predicate the planner already planned with its match (planner requirement "Query-part planning over a previous plan") is not above the projection. A pass MAY move a conjunct below a projection by substituting each alias it reads with the projected expression when every substituted expression is deterministic, side-effect free and calls no random function, never past a skip, limit, top-k order-by, distinct or aggregate, under "Only error-free conjuncts move". The trace records each move.

#### Scenario: Predicate over a computed carried value
- **WHEN** `MATCH (a:Person) WITH a.ID * 2 AS id WHERE id = 2 RETURN id` is optimized with the default passes
- **THEN** the filter `id = 2` stays directly above the first part's projection, and the scan of `a` carries no pushed predicate from it

#### Scenario: Predicate the planner gave the match
- **WHEN** `MATCH (a:Person) WITH a.ID AS id WHERE id = 1 RETURN id` is optimized with the default passes
- **THEN** the planner has planned `id = 1` with the match under "Query-part planning over a previous plan", so no filter sits above the projection and the scan of `a` carries the pushed predicate; no optimizer pass moved it

#### Scenario: Substitution through a deterministic projection
- **WHEN** the same query is optimized with a pass that substitutes projected expressions
- **THEN** the conjunct `a.ID = 1` may apply below the projection, the trace records the move, and the result equals the default plan's

#### Scenario: Non-deterministic projected expression
- **WHEN** a `WITH` projects an expression whose function is non-deterministic or calls a random function, and its `WHERE` reads that alias
- **THEN** the conjunct stays above the projection

#### Scenario: Operators that keep rows by position or group
- **WHEN** `MATCH (a:Person) WITH a.ID AS id ORDER BY id LIMIT 3 WHERE id > 1 RETURN id` and `MATCH (a:Person) WITH DISTINCT a.firstName AS name WHERE name <> 'Jan' RETURN name` are optimized with a substituting pass
- **THEN** the first filter stays above the limit, the second above the distinct, and both results equal the default plans'

#### Scenario: Fallible conjunct stays behind an earlier filter
- **WHEN** `MATCH (a:Person) WHERE a.ID <> 0 WITH a.ID AS id WHERE 100 / id > 1 RETURN id` is optimized with a substituting pass over a table holding a person with `ID` 0
- **THEN** a moved `100 / a.ID > 1` is applied only to rows that passed `a.ID <> 0`, no division-by-zero error is raised, and the result equals the default plan's

### Requirement: Group-key predicate pushdown
For a filter above zero or more projections above an aggregate with grouping keys, the optimizer SHALL move every conjunct that reads only grouping keys and calls no random function below the aggregate, keeping the others above. A keyless aggregate MUST NOT receive a conjunct.

#### Scenario: Key conjunct moves below the aggregate
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a.firstName AS name, COUNT(*) AS c WHERE name = 'Jan' AND c > 1 RETURN name, c` is optimized
- **THEN** a filter `a.firstName = 'Jan'` applies below the aggregate and pushdown moves it to the scan of `a`, the filter `c > 1` stays above the projection, and results are unchanged

#### Scenario: Keyless aggregate keeps its filter
- **WHEN** `MATCH (a:Person) WITH COUNT(*) AS c WHERE c > 100 RETURN c` is optimized over a table of fewer than 100 rows
- **THEN** the filter stays above the aggregate and the result is empty, not one row

### Requirement: Index scan selection
A single-table node scan with a primary-key equality to a constant SHALL become a primary-key scan when statistics report the index mode `NATIVE` or `REBUILT`, recording the mode and removing the equality filter and lookup candidate. A scan still plain SHALL become a secondary index scan on the first equality conjunct, in written order, of a non-primary-key property with a `NATIVE` or `REBUILT` ART index, removing that conjunct only. Otherwise scan and filter stay and the trace says why.

#### Scenario: Native primary-key scan
- **WHEN** a query filtering `post.ID = 962077547172` is optimized with a `NATIVE` primary-key index for `Post`
- **THEN** the `post` scan is a primary-key scan with mode `NATIVE`, no filter applies `post.ID`, and the interpreter reads fewer property values than for the reference plan

#### Scenario: Scan fallback
- **WHEN** the same query is optimized with mode `SCAN`
- **THEN** the scan and its filter stay, and the trace reports the scan fallback

#### Scenario: Secondary index on a first name
- **WHEN** a query matching `Person {firstName: "Justine"}` and filtering `lastName` is optimized with a native `Person_firstName_art` index
- **THEN** the `p` scan is a secondary index scan on that index with key `"Justine"`, `lastName` stays a filter, and the estimate is unchanged

#### Scenario: No index on the property
- **WHEN** a scan's equality property has no ART index, or the statistics report mode `SCAN`
- **THEN** the scan and its filter stay, and the trace says why

### Requirement: Projection pushdown
After the other pushdowns, the optimizer SHALL remove from scans and extensions every property no operator above uses, keeping internal IDs needed by joins, masks or results and what an expressions scan reads in its accumulate. A projection below the plan's result projection (the first projection on each path from the root, and each branch of a union), and a hash join's build payload, SHALL drop each listed property other than a node's internal ID, the internal ID of a relationship an extension binds included, that no operator above it reads, so a `WITH *` or a `WITH` of whole nodes carries only what later clauses read, as a `WITH` listing them would.

#### Scenario: Key property no longer read
- **WHEN** a query is optimized with a primary-key scan of `post`
- **THEN** the `post` scan no longer reads `post.ID`, and the interpreter reads fewer property values

#### Scenario: WITH * carries only what later clauses read
- **WHEN** each of the 30 benchmark queries is optimized with a `WITH *` before its `RETURN`, with the statistics of a seeded graph
- **THEN** its join encoding and the properties its scans and extensions read equal the original's, no projection lists a property or relationship ID the original's projections do not, and it returns the original's rows

### Requirement: Limit pushdown
When a literal limit sits above a distinct through projections, multiplicity reducers and accumulates only, the skip and limit SHALL be recorded on the distinct; when it sits above an inner hash join whose probe is a recursive extend and every source matches exactly one build row (build-to-probe SIP masks the input node, or the join was removed), skip plus limit SHALL be recorded on the extend. A lower limit caps at the upper skip plus limit. Limit operators remain; overflow records nothing.

#### Scenario: Distinct cap
- **WHEN** `RETURN DISTINCT p.firstName, p.lastName LIMIT 10` is optimized
- **THEN** its distinct carries limit 10, the `LIMIT 10` operator remains, and the interpreter returns a result the naive evaluator accepts

#### Scenario: Limit reaches the recursive extend
- **WHEN** `MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 RETURN b.ID LIMIT 5` is optimized, and then with SIP prohibited for that join
- **THEN** the first recursive extend carries limit 5 with the `LIMIT 5` remaining and 5 accepted rows, and the second carries no limit and the trace states why

#### Scenario: Nested limits
- **WHEN** `MATCH (a:Person) WITH DISTINCT a.firstName AS name LIMIT 10 RETURN name LIMIT 3` is optimized
- **THEN** the distinct carries limit 3, both limit operators remain, and the result has 3 rows

#### Scenario: Overflowing limits
- **WHEN** skip plus limit overflows
- **THEN** nothing is recorded and the trace states the overflow

### Requirement: Top-k rewrite
The optimizer SHALL fold a literal `LIMIT` above a multiplicity reducer above an optional projection above an order-by into that order-by as its skip and limit. A limit without a count SHALL stay.

#### Scenario: Top-1 queries
- **WHEN** queries ending in `ORDER BY … LIMIT 1` are optimized
- **THEN** each order-by carries limit 1, no `LIMIT` or multiplicity reducer remains above it, and the interpreter returns the reference sequence

### Requirement: Semi-mask SIP selection
For each hash join not marked `PROHIBIT` whose probe child is not an accumulate, the optimizer SHALL apply build-to-probe SIP to an inner join when the build side has a filter or index scan or the probe cardinality exceeds the SIP ratio times the build's; otherwise, unless `PROHIBIT_PROBE_TO_BUILD`, probe-to-build SIP (also over a probe side holding a recursive extend) to an inner, left, mark or count join when probe qualification holds and the probe is the smaller side. Probe qualification SHALL hold when the probe child is not an accumulate and holds a filter, an index scan, an extension or a constant limit, or is a node scan.

#### Scenario: Filtered build masks the probe
- **WHEN** a query whose hash-join build sides filter on names is optimized with fixture statistics
- **THEN** each such join has build-to-probe SIP with a semi masker keyed on the join node, targeting scans of that node on the probe side

#### Scenario: SIP reduces work
- **WHEN** plans with SIP and the same plans without SIP run on seeded graphs where the build side filters keys
- **THEN** both return the reference result, and the SIP plans produce strictly fewer probe-scan rows or expanded edges

#### Scenario: Prohibited join
- **WHEN** a hash join is marked `PROHIBIT`
- **THEN** no semi masker is added for it and the trace names the prohibition

#### Scenario: Left, mark and count joins
- **WHEN** unnested optional legs and `EXISTS` subqueries whose build sides filter, and unnested optional legs, `EXISTS` and `COUNT` subqueries whose probe sides are smaller, are optimized with statistics
- **THEN** the first get no probe-side masker, the second get probe-to-build SIP, and every result equals the plan without SIP for 1 and 3 workers

#### Scenario: Correlated leg keeps the solver's SIP
- **WHEN** a correlated expressions-scan optional leg or subquery is optimized
- **THEN** the SIP pass adds no semi masker for its join

#### Scenario: Probe-to-build over a recursive extend
- **WHEN** a recursive pattern's join qualifies for probe-to-build SIP and not for build-to-probe SIP, with and without a tracked path
- **THEN** the probe side's accumulate holds the recursive extend, a semi masker below it masks the build side's scan, and the results equal those of the plan without SIP for 1 and 4 workers in every execution tier

#### Scenario: A top-k probe masks a recursive build
- **WHEN** a bare `ORDER BY … LIMIT 2` over a node scan is the probe side of a join whose build side holds a recursive extend from that node
- **THEN** the join takes probe-to-build SIP with a `RECURSIVE_EXTEND_INPUT_NODE` masker, and the results equal those of the plan without SIP for 1 and 4 workers in every execution tier

### Requirement: Semi-mask targets
Targets SHALL be, in the owning join's opposite subtree and for build-to-probe and probe-to-build SIP alike: recursive extends whose bound node is the key node (`RECURSIVE_EXTEND_INPUT_NODE`), else whose neighbour is (`RECURSIVE_EXTEND_OUTPUT_NODE`); then plain key-node scans and extensions to it, never primary-key scans. A masker's tables SHALL be its targets' tables as the plan validator reads them: a scan's tables, an extension's or recursive extend's node entries (not every table an unlabeled node's internal ID lists). For probe-to-build SIP, extensions below the minimum extend output (default 10,000) are dropped and untargeted. Intersections get probe-to-build node-scan masks, or build-to-probe probe-side masks when `PROHIBIT_PROBE_TO_BUILD`.

#### Scenario: Index scan is not a target
- **WHEN** the only scan of the key node in the opposite subtree is a primary-key scan
- **THEN** no semi masker is added and the trace reports that no target exists

#### Scenario: Small extension is not a target
- **WHEN** probe-to-build SIP applies and the build side extends to the key node once above and once below the threshold
- **THEN** the semi masker targets only the extension above the threshold, and results are unchanged

#### Scenario: Recursive input and output nodes are masked
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID` is optimized with fixture statistics, and a recursive extend's neighbour is the key of a join whose other side filters it
- **THEN** the first build side has a masker keyed on `a._ID` with target `RECURSIVE_EXTEND_INPUT_NODE` and the extend runs one source, and the second masker has target `RECURSIVE_EXTEND_OUTPUT_NODE`

#### Scenario: Unlabeled neighbour of an extension
- **WHEN** `MATCH (p:Person {id: 5}) WITH p MATCH (p)-[:KNOWS]-(f)-[:IS_LOCATED_IN]->(c) RETURN count(*)`, and the same with `KNOWS*1..2`, run over a catalog with several node tables
- **THEN** a semi masker keyed on `f._ID` covers only `Person`, the extension's neighbour table, and the counts equal the hand-checked ones

#### Scenario: Intersection build-to-probe masks
- **WHEN** a cyclic query's chosen plan has an intersection marked `PROHIBIT_PROBE_TO_BUILD`, one of whose probe-side scans another masker already targets
- **THEN** its probe-side node scans carry the build-to-probe maskers the optimizer fixture manifest records, the doubly targeted key gets no masker with the trace naming the declined mask, and results equal the plan without SIP

#### Scenario: Probe-to-build masks a recursive extend's sources
- **WHEN** `MATCH (a:P) WHERE a.id = 5 WITH a, a.name AS name MATCH (a)-[:K*1..2]->(b:P) RETURN name, b.id` is optimized over 2,000 nodes on a ring with steps of 1 and 7, so the one-row probe side takes probe-to-build SIP over the recursive build
- **THEN** the probe side's masker has target `RECURSIVE_EXTEND_INPUT_NODE`, the extend is input-masked and starts from one node, and the rows equal those of the plan without SIP for 1 and 4 workers in every execution tier

### Requirement: Semi masks stay above operators that keep rows by position
The semi-mask pass MUST NOT place a mask on a scan or extension below a limit, a skip, a top-k order-by, or a distinct capped at a number of groups, because filtering their input changes which rows they keep.

#### Scenario: Top-k of a WITH followed by a join
- **WHEN** `MATCH (a:P) WITH a ORDER BY a.id LIMIT 30 MATCH (a)-[:LIKES]->(q:Q) RETURN a.id, q.id` runs on the graph-values fixture database
- **THEN** it returns the likes of the first 30 persons (6 rows)

#### Scenario: Skip and limit of a WITH followed by a join
- **WHEN** `MATCH (a:P) WITH a ORDER BY a.id SKIP 5 LIMIT 10 MATCH (a)-[:L]->(o:O) RETURN a.id` runs over an in-memory graph where only every fifth person has an `L` edge, with statistics that choose a build-to-probe semi mask
- **THEN** the result is the persons 5 and 10, with 1 and 3 workers

### Requirement: Path-property build masks
The SIP pass SHALL give a path-property probe a path mask when one of its build sides holds a plain scan of the recursive node, as native `visitPathPropertyProbe` does, without a cost check. The mask holds every intermediate node ID of every path the recursive extend emits, plus each path's bound and neighbour node IDs, and it is complete before any build pipeline of the probe starts. Its targets are the build sides' plain scans of the recursive node, which it filters by node, and the relationship build side's extensions from the recursive node, which it filters by neighbour, so the relationship build reads only relationships whose both endpoints are in the mask; it covers the recursive node's tables only. A probe without such a scan gets no mask, and the trace names the reason and otherwise counts the masked build scans and extensions.

#### Scenario: Build scans read the path nodes only
- **WHEN** a query returns a named variable-length path with node and relationship properties, anchored on one node, over a graph where most nodes are on no path
- **THEN** the probe has a path mask over the recursive node's tables, both build scans read only nodes on emitted paths or their endpoints, and the result equals the plan without the mask for 1 and 4 workers in every execution tier

#### Scenario: The relationship build reads relationships between path nodes only
- **WHEN** a query returns a named variable-length path with relationship properties, anchored on one node, over a graph where most relationships join nodes on no emitted path
- **THEN** the relationship build side's extension is a target of the path mask, it reads only relationships whose both endpoints are path nodes or their endpoints, and the result equals the plan without the mask for 1 and 4 workers in every execution tier

#### Scenario: Every path shape keeps its values
- **WHEN** undirected, zero-length, empty-result and multi-table-node path queries run with and without the mask
- **THEN** the results are equal for 1 and 4 workers in every execution tier

#### Scenario: No build scan, no mask
- **WHEN** a path value has no node or relationship property, so the probe has no build side
- **THEN** the probe has no path mask and the trace says why

### Requirement: Redundant work removal
The optimizer SHALL drop the side of an inner hash join that is a bare node scan with no properties, unless the kept side's join key may be null, and SHALL remove an order-by under a keyless aggregate of only `COUNT(*)` aggregates with no filter between them, keeping any top-k limit as a limit above a multiplicity reducer.

#### Scenario: Bare join side dropped
- **WHEN** a hash join's build side is a plain scan of a node with no properties
- **THEN** that side is dropped and the interpreter returns the reference result

#### Scenario: Bare side over an optional key kept
- **WHEN** a plan whose inner hash join has a bare scan of `b` as one side and a left join adding `b._ID` as a build column as the other is optimized
- **THEN** the inner join is not removed, and the result equals the unoptimized plan's

#### Scenario: Order-by under a keyless aggregate
- **WHEN** an order-by sits under a keyless aggregate of only `COUNT(*)` aggregates, with no filter in between, and then with another aggregate or a filter between them
- **THEN** in the first case the order-by is removed with any top-k limit kept as a limit above a multiplicity reducer, and in the second it remains

### Requirement: Unnecessary distinct removal
The optimizer SHALL remove a distinct whose keys are internal IDs, or primary keys of a single-table scan, over a non-multiplying chain to a plain scan, running on the unfactorized plan before the factorization rewrite. A distinct over a primary key of a multi-table scan stays, since a primary key is unique only within its table.

#### Scenario: Unnecessary distinct removed
- **WHEN** a statement returns `DISTINCT p.ID` directly from a scan of `p`
- **THEN** the distinct is removed, no flatten that only it required remains, and the interpreter returns the same bag

#### Scenario: Distinct kept
- **WHEN** a distinct over a multiplying chain, or `DISTINCT n.ID` from a scan of an unlabeled `n`, is optimized
- **THEN** the distinct remains and the interpreter returns the reference result, also on graphs where tables share ID values

### Requirement: Direct relationship count
A keyless aggregate with one non-distinct `COUNT(*)` or count of the relationship ID, over a filter-free one-direction extension of a single-label relationship from a node scan with no properties, SHALL become `COUNT_REL_TABLE`, and one non-distinct `SUM` of a non-null integer literal of at most 64 bits or a floating literal over that shape SHALL become `COUNT_REL_TABLE` of an `INT64` row count under a projection of `CASE WHEN count = 0 THEN NULL ELSE CAST(count AS T) * CAST(c AS T) END` with the sum's name and type `T`; a keyless `COUNT(*)` over a filter-free linear chain of single-label extensions `COUNT_EXTEND_CHAIN`; and the two-hop negated-closing-edge shape `COUNT_ANTI_EDGE_CHAIN`, matched on the pattern its inner node-ID hash joins, extensions and plain node scans compute in any join order: the mark join's keys `n0` and `n2`, the negated extension over a node scan on one mark side, the edges `n0 - n1 - n2` of the negated relationship and a suffix path from `n2` that touches neither `n0` nor `n1`, not native's one join-tree shape. Recursive extends never qualify; the trace names a declining condition.

#### Scenario: Direct count
- **WHEN** `MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)` is optimized, and the same with a filter on `a`
- **THEN** the first plan root's input is a `COUNT_REL_TABLE` for `knows` returning the edge count, and the second has none

#### Scenario: Constant sum
- **WHEN** `sum(3)`, `sum(1)`, `sum(-4)`, `sum(2.5)` and `sum(CAST(7 AS INT8))` over a one-hop pattern of a table with deleted and repeated edges, and `sum(3)` over a relationship table without edges, run with the native order at 1 and 4 workers, and then `sum(DISTINCT 3)`, `sum(b.id)`, `sum(3)` beside `count(*)`, `sum(3)` with a filter on the bound node and `sum(3)` per key
- **THEN** the first group plans `COUNT_REL_TABLE` and returns the live edge count times the constant as `INT128` or `DOUBLE`, null over no edges, and the second group plans no `COUNT_REL_TABLE`; every result equals the plan that enumerates the edges

#### Scenario: Extend chain
- **WHEN** a `COUNT(*)` over a chain of seven single-label hops without filters is optimized, and the same with a filter on an intermediate node
- **THEN** the first root's input is a `COUNT_EXTEND_CHAIN` with the hand count and no path enumeration, and the second has none, the trace naming the filter

#### Scenario: Anti-edge chain
- **WHEN** a two-hop chain with a negated closing edge, an internal-ID inequality and a further hop under `COUNT(*)` is optimized, over a graph with a self-loop closing both ends, and then with a filter on the further hop's node
- **THEN** the first root's input is a `COUNT_ANTI_EDGE_CHAIN` whose count equals the plan without the rewrite, and the second keeps its mark join and `NOT` filter with the trace naming the filter

#### Scenario: Anti-edge chain in any join order
- **WHEN** the anti-edge chain count is optimized under ten sets of planning statistics that give ten join orders, six with the mark join above every inner join, and run with 1 and 3 workers
- **THEN** every plan is a `COUNT_ANTI_EDGE_CHAIN` and counts the rows of the plan without the rewrite

#### Scenario: Anti-edge declines in any join order
- **WHEN** the anti-edge chain with a property filter, with a second negated edge, and with an extension off the chain is optimized under the same ten sets of statistics
- **THEN** none is a `COUNT_ANTI_EDGE_CHAIN` and each counts the rows of the plan without the rewrite

#### Scenario: Count over a recursive pattern
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)` is optimized
- **THEN** no `COUNT_REL_TABLE` is created and the interpreter returns the reference count

### Requirement: Existence rewrite
For a keyless aggregate with one `COUNT` or `COUNT(DISTINCT)` consumed only as `> 0`, whose counted expression is `*` or provably non-null, the optimizer SHALL insert a limit of one row below the aggregate and remove the existence candidate. It MUST NOT apply when the counted expression may be null, including anything an optional match introduces, nor over a recursive extend.

#### Scenario: Early exit
- **WHEN** the self-reply existence query is optimized, and run on seeded graphs with and without a match and with many self-replies
- **THEN** its aggregate reads from a `LIMIT 1` over the cycle-closing plan with the candidate gone and the rewrite in the trace, it returns the reference result, and it expands strictly fewer edges than the reference plan

#### Scenario: Nullable count
- **WHEN** an aggregate counting a nullable property, and `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN COUNT(b) > 0`, are optimized
- **THEN** no limit is inserted, and the trace states that the counted expression may be null

### Requirement: Null-extending, mark and count joins in rewrites
Every rewrite SHALL treat a `LEFT` join's build columns and the columns of an `OPTIONAL_` accumulate or cross product as possibly null. Limit and group-key pushdown SHALL stop at `LEFT`, `MARK` and `COUNT` joins; filters over a mark or count stay above their join; mark and count joins are never removed. Projection pushdown prunes unused `LEFT` build properties but not node IDs, projects no mark-join payload, and leaves `OPTIONAL_` accumulates unchanged.

#### Scenario: Limit stops at a left or mark join
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID LIMIT 3` and `MATCH (a:Person) WHERE NOT (a)-[:knows]->(:Person) RETURN a.ID LIMIT 3` are optimized
- **THEN** no limit is pushed below either join, and the second returns three people without a `knows` edge

#### Scenario: Unused optional payload pruned
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID` is optimized
- **THEN** the left join carries no build property payload, its node internal IDs stay, and the result holds one row per match and one per unmatched person

#### Scenario: Mark join kept and its filter stays above
- **WHEN** `MATCH (a:Person) WHERE (a)-[:knows]->(:Person) RETURN a.ID`, and a plan filtering on `NOT` of a mark, are optimized
- **THEN** the mark join remains, the filter stays above it, and the result equals the unoptimized plan's

### Requirement: Correlated subquery unnest solver
The `CorrelatedSubqueryUnnestSolver` pass SHALL, for each hash join (left, mark or count) whose probe child is an accumulate, set the dependency to `BUILD_DEPENDS_ON_PROBE` and the direction to `PROBE_TO_BUILD`, link every expressions scan in the build side to that accumulate, then solve the accumulate's child with the enclosing accumulate. An expressions scan left without an accumulate SHALL fail as a planner invariant violation.

#### Scenario: Correlated optional leg is linked
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID` is optimized
- **THEN** the left join carries `BUILD_DEPENDS_ON_PROBE` and `PROBE_TO_BUILD`, its build side's expressions scan reads the probe side's accumulate, and the trace reports the pass as implemented

#### Scenario: Chained and nested correlation
- **WHEN** two chained correlated optional legs, correlated `EXISTS` and `COUNT` subqueries, and a correlated subquery nested in another are optimized
- **THEN** each expressions scan is linked to the accumulate of its own join, never to another's

#### Scenario: Unlinked expressions scan
- **WHEN** a hand-built plan has an expressions scan outside the build side of a hash join over an accumulate
- **THEN** the pass fails with a planner invariant error, never a user diagnostic

### Requirement: Windowed extend access path
With temporal adjacency `AUTO` or `EAGER`, an extend that owns a range conjunct on a supported relationship property SHALL plan the temporal adjacency when the conjunct's estimated pass fraction is at most the configured threshold, or when a bound is a parameter. The choice SHALL change no row, and `EXPLAIN` SHALL show it on the extend as `adjacency=REBUILT(<property>)`.

#### Scenario: Narrow window
- **WHEN** an extend owns `t.ts >= timestamp('2024-10-01') AND t.ts < timestamp('2024-10-03')` on a timestamp property and temporal adjacency is `AUTO`
- **THEN** its `EXPLAIN` line shows `adjacency=REBUILT(ts)` and the query returns the rows of the plain extend

#### Scenario: Whole-range window
- **WHEN** the estimated pass fraction of the owned range is above the threshold, such as a window over the whole year of the data
- **THEN** the extend reads every edge and its `EXPLAIN` line shows no adjacency

#### Scenario: Predicate not owned
- **WHEN** the range conjunct stays in a filter above the extend, because it reads a sibling list or may raise before it
- **THEN** no temporal adjacency is planned for that extend

### Requirement: Time-respecting path rewrite
Before planning, each recognized, error-free time-respecting conjunct (graph/time-respecting-expansion) of a `MATCH` predicate SHALL move onto its recursive relationship's extend, so a path read only by those conjuncts is not tracked. The bound statement and every other conjunct stay unchanged.

#### Scenario: The path-property probe disappears
- **WHEN** a time-respecting path query with an increasing order and a window is planned
- **THEN** the plan has no `PATH_PROPERTY_PROBE`, no path build sides and no `FILTER` over the path, and its `RECURSIVE_EXTEND` carries the condition

#### Scenario: Endpoint filters stay
- **WHEN** the same query with `a.id < 1000` is planned
- **THEN** the `a.id` conjunct is still applied to the scan of `a`, and the extend carries the time-respecting condition

### Requirement: Result form of a time-respecting extend
A rewritten extend SHALL be marked only when every consumer is insensitive to multiplicity (a distinct projection, or an aggregate of only `DISTINCT`, `min` or `max` functions), looking only through filters, projections, node property reads, flattens and inner and optional hash joins: distinct-sources when nothing above reads its neighbour or length, else distinct-endpoints. Anything else, `LIMIT` and `SKIP` included, leaves it unmarked.

#### Scenario: Forms are marked
- **WHEN** a time-respecting query counting distinct sources, one returning a row-counting aggregate, and one returning distinct endpoints are explained
- **THEN** their `RECURSIVE_EXTEND` lines show `form=distinct-sources`, no form, and `form=distinct-endpoints`

#### Scenario: Row-counting consumers keep the walks
- **WHEN** a marked form is changed to `count(*)`, to `sum(b.id)`, or to a `LIMIT` below its `DISTINCT`
- **THEN** the extend is unmarked and the result equals enumerate-then-filter

#### Scenario: Endpoint property read through a filter
- **WHEN** the distinct-endpoints query with an added `WHERE b.id > 5` is explained
- **THEN** its extend shows `form=distinct-endpoints` and the result equals enumerate-then-filter

#### Scenario: An unknown operator blocks the mark
- **WHEN** a `SKIP` or an `ORDER BY ... LIMIT` sits between a time-respecting extend and its `DISTINCT`
- **THEN** the extend is unmarked

### Requirement: Optimizer rule interface
Every optimizer step SHALL implement the one public rule interface of the `optimizer.spi` package: the passes of the default sequence, the built-in rules (listed by the scenario below, each on or off by default) and plugin rules. A rule SHALL have a unique name, an optional placement (required for a configured rule; a default-sequence pass runs where the sequence declares it) and a rewrite from plan root to plan root that reads only the plan and a read-only context (the bound statement, the statistics snapshot with its state, the optimization's planning cardinality estimator and the trace's reason lines; nothing reaching storage, native memory, execution state or another rule's state), and MUST NOT mutate its input. Whether a step is a native pass and its status SHALL be declared by the sequence, not by the rule. A rule that rewrites the bound statement before planning (`MergePassThroughMatches`, then `UnrollShortWalks`) SHALL do so through the planner's statement rewrite, applied by the optimizer when the configured sequence holds the rule, with the reference plan re-planned from the rewritten statement.

#### Scenario: Built-in rules are listed
- **WHEN** the built-in rules are listed
- **THEN** the list is `TimeRespectingOrderedSteps`, then `GeneratedTopK`, then `AggregateKeysByNodeId`, then `AggregateOptionalMatches`, then `CountExtendTrees`, then `AdaptiveConjunctOrder`, then `BatchFlatMatches`, then `DistinctRecursiveWalks`, then `WeightedRecursiveWalks`, then `DegreeCounts`, then `TopKBoundaryFlatten`, then `SpreadFanOut`, then `BatchAndByteJoinCost`, then `SemiMaskedJoinCost`, then `NotNullAndInequalityShares`, then `SeedDegreeEstimates`, then `DegreeMomentEstimates`, then `ClosureSampleEstimates`, then `NegatedEdgeDensity`, then `GreedyJoinOrderBound`, then `UncappedCorrelatedDomains`, then `MaskedCorrelatedDomains`, then `MaskedClosingBuilds`, then `ToOneExtensions`, then `ToOneExtensionCosts`, then `MergePassThroughMatches`, then `UnrollShortWalks`, then `CorrelatedKeyMasks`, then `MultiTableRelCounts`, each with its placement; `AggregateOptionalMatches`, `WeightedRecursiveWalks`, `TopKBoundaryFlatten`, `MaskedCorrelatedDomains`, `MaskedClosingBuilds`, `MergePassThroughMatches`, `UnrollShortWalks`, `CorrelatedKeyMasks` and `MultiTableRelCounts` are on by default and the others off; and no pass of the default sequence appears in it

#### Scenario: A rule cannot reach storage
- **WHEN** the rule context type is inspected by the architecture test
- **THEN** it exposes no storage, memory, governor or execution type

#### Scenario: Default-sequence passes are rules
- **WHEN** the steps of the default sequence are listed
- **THEN** each holds an implementation of the public rule interface, with its native-or-Ladybug4j kind and status declared by the sequence, and the native pass list, statuses and trace equal those before the change

### Requirement: Rule configuration per database
The database options SHALL run the built-in rules that are on by default unless switched off by name, run the other built-in rules only when switched on by name, and register plugin rule objects explicitly through the public database options, then, only when the `discover_plugins` option is on, every rule provider `ServiceLoader` finds, each placed before or after a named pass of the default sequence (its anchor), rules at one anchor in registration order, never between a validation checkpoint and the pass it follows. An unknown rule name or anchor, a name switched on twice, switched off twice, or both switched on and off, a configured rule without a placement, or a name equal to a default-sequence pass, SHALL fail the open naming it, before any query runs. Switching on a rule that is on by default changes nothing.

#### Scenario: Opt-in by name
- **WHEN** a database is opened with the opt-in rule `TimeRespectingOrderedSteps` enabled
- **THEN** the trace of a time-respecting path query lists that rule as changed, and the extend's `EXPLAIN` line shows `orderedSteps`

#### Scenario: A rule name clashes
- **WHEN** a user rule is named `FilterPushDownOptimizer`, or two user rules share a name
- **THEN** the open fails naming the clashing name

#### Scenario: Two rules at one anchor
- **WHEN** two user rules are registered after the anchor of the top-k rewrite, first `x` then `y`
- **THEN** the trace lists the top-k rewrite, then `x`, then `y`

#### Scenario: Unknown anchor
- **WHEN** a rule names an anchor the sequence does not have
- **THEN** the database open fails naming the rule and the anchor, before any query runs

#### Scenario: Rules on by default switch off by name
- **WHEN** a database is opened with default options, one with `TopKBoundaryFlatten` switched off, and one with every rule on by default switched off
- **THEN** the first's configured rule set is `AggregateOptionalMatches;WeightedRecursiveWalks;TopKBoundaryFlatten;MaskedCorrelatedDomains;MaskedClosingBuilds;MergePassThroughMatches;UnrollShortWalks;CorrelatedKeyMasks;MultiTableRelCounts`, the second's the same without `TopKBoundaryFlatten`, and the third's pass list equals the default sequence

#### Scenario: A rule switched on and off
- **WHEN** a database is opened with `TopKBoundaryFlatten` both switched on and switched off, or with an unknown name switched off
- **THEN** the open fails naming the rule, before any query runs

#### Scenario: Plugin rule through the public API
- **WHEN** a database is opened through the public API with one plugin rule that keeps every plan, with one that throws, and with one named `FilterPushDownOptimizer`
- **THEN** the first runs queries normally, the second fails the query naming the rule as a user rule, and the third fails the open with `INVALID_ARGUMENT`

#### Scenario: Discovery is off by default
- **WHEN** the class path declares a rule provider and a database is opened with default options, then with `discover_plugins` set to `true`
- **THEN** the first never runs the provider's rule, and the second runs it after the explicitly registered rules

### Requirement: A failing rule fails the query
A rule that throws, or returns a plan that fails a validation checkpoint, SHALL fail the query with a planner error naming the rule, keeping the original failure as its cause; no partial plan SHALL be executed.

#### Scenario: Throwing user rule
- **WHEN** a user rule throws an unchecked exception for one query
- **THEN** that query fails with the planner error naming the rule, and the next query that the rule leaves unchanged succeeds

### Requirement: Configured sequences are deterministic
For one database configuration the rule sequence SHALL be fixed, a statement's plan SHALL depend only on the statement, the statistics and that sequence, and no cached plan or generated stage SHALL be shared between databases with different rule sets. The configured rule set SHALL have an identity that discloses it, and removing the configured rules gives the default sequence in order.

#### Scenario: Different rule sets do not share plans
- **WHEN** one statement is prepared on two databases over the same files, one with an opt-in rule enabled
- **THEN** the two plans differ where the rule applies, each database keeps planning with its own rules whichever prepared first, and both return equal results

#### Scenario: A configured sequence keeps the default order
- **WHEN** the pass list of a database with one opt-in rule and one user rule enabled is compared with the default sequence
- **THEN** removing the two rules from it gives the default sequence in its order

### Requirement: Generated top-k rule
The built-in opt-in rule `GeneratedTopK`, placed after `TimeRespectingResultForm`, SHALL mark every top-k order-by, and the physical top-k sink of a marked order-by SHALL show `generatedStage` on its `EXPLAIN` line in every compilation mode. The mark SHALL choose only whether code generation builds the top-k stage (codegen/fused-stages), never the rows.

#### Scenario: Top-k marked
- **WHEN** `MATCH (t:T) RETURN t.id ORDER BY t.d DESC, t.id LIMIT 25` is optimized with `GeneratedTopK` enabled
- **THEN** the trace lists the rule as changed with a reason line for the order-by, the sink's explain line ends with `generatedStage`, and the rows equal those without the rule

### Requirement: Aggregate keys by node ID rule
The built-in opt-in rule `AggregateKeysByNodeId`, placed before `RemoveUnnecessaryJoinOptimizer`, SHALL rewrite a grouped aggregate without payloads over a projection whose keys include `STRING` properties of a single-table node that is never null and that no primary-key lookup join supplies: it groups by the node's internal ID instead and joins the node table once per group for those keys. Rows SHALL equal those without the rule; the trace SHALL name the nodes. With the rule enabled, the join-order step SHALL enumerate every query graph without the keys the rule replaces that the query reads only as keys of that aggregate (no predicate, other expression, other part or whole node value reads them), join their node tables for them above the chosen graph plan, and list them in its trace with a reason line beginning `aggregate keys withheld from join order`; the rule then moves that fetch above the aggregate.

#### Scenario: A repeated name is regrouped
- **WHEN** `MATCH (p:Person)-[:Likes]->(m:Post) RETURN p.name, count(*), count(m.score), sum(m.score), min(m.score), max(m.id)` runs with the rule enabled over people whose names repeat and are sometimes null, at 1 and 4 workers
- **THEN** the trace lists the rule as changed with a reason line beginning `grouped by the internal IDs of`, and the rows equal those without the rule

#### Scenario: Other keys and aggregates are left alone
- **WHEN** a query is grouped by an `INT64` property, or by a `STRING` property that is not a primary key with a distinct count or a floating sum
- **THEN** the trace lists the rule as unchanged

#### Scenario: Keys read only by the aggregate are withheld from join order
- **WHEN** a query grouped by a non-key name, by a name and a primary-key name of two nodes with an ordered limit, or by a primary-key name in the second part of a multi-part query runs with the rule enabled, at 1 and 4 workers
- **THEN** the join-order trace has the withheld reason line, the rule is listed as changed, and the rows equal those without the rule

#### Scenario: Keys read elsewhere stay in the scans
- **WHEN** the key is also filtered on, its node is projected whole into a later part, an aggregate cannot be merged, or the node is bound by an `OPTIONAL MATCH`
- **THEN** the join-order trace has no withheld reason line, and the rows equal those without the rule

### Requirement: Aggregate keys by node ID merges
When every key the rule replaces is its node's primary key, the aggregates SHALL stay as they are. Otherwise the rule SHALL apply only when every aggregate is `COUNT_STAR`, a non-distinct `COUNT`, a non-distinct integer `SUM`, `MIN` or `MAX`, and SHALL aggregate again by the original keys: counts and sums summed, minima and maxima merged, counts cast back to `INT64`.

#### Scenario: A primary key keeps its groups
- **WHEN** a query grouped by a `STRING` primary key with a distinct count and a floating sum runs with the rule enabled
- **THEN** the reason line says the rule read the primary keys, and the rows equal those without the rule

### Requirement: Aggregate optional matches rule
The built-in rule `AggregateOptionalMatches`, on by default, switched off by name, placed before `ProjectionPushDownOptimizer`, SHALL rewrite an aggregate whose input is a projection over a `LEFT` hash join on node IDs only, without value conditions and without a weighted build, when every key and payload of the aggregate is evaluable over the join's probe side, and every aggregate is a non-distinct `COUNT_STAR`, a non-distinct `COUNT`, `MIN` or `MAX` with a merge overload for its type, or a non-distinct `SUM` of a 128-bit integer type, whose arguments are properties (or internal IDs) in scope on the build side of variables that the probe side does not bind. The rewrite SHALL aggregate the build side by the join keys, computing each aggregate as a partial result, left-join the probe side with that one row per key, and aggregate again by the original keys and payloads: `COUNT_STAR` as the `SUM` of its partial or 1 where the partial is null, `COUNT` as the `SUM` of its partial or 0 where the partial is null, both cast back to `INT64` under their original names, `SUM` as the `SUM`, `MIN` as the `MIN` and `MAX` as the `MAX` of their partials. A partial `COUNT` of the internal ID of a node that a scan or extension of the build side binds SHALL be a `COUNT_STAR` when the build side holds no `LEFT` hash join and no accumulate or cross product other than `REGULAR`. An aggregate whose aggregates are all `COUNT_STAR`, and a join whose build side is already an aggregate keyed by exactly its join keys, SHALL be left alone. Rows SHALL equal those without the rule; the trace SHALL give a reason line per rewritten aggregate containing `aggregated the optional side by`. The rule is switched off through the engine option `optimizer.disabledRules`, the Python `disabled_optimizer_rules` list and the session's switched-off rule names.

#### Scenario: Messages of friends counted per person before the left join
- **WHEN** `MATCH (p:Person) OPTIONAL MATCH (p)-[:Knows]-(:Person)<-[:HasCreator]-(m:Post) WITH p, count(m) AS n RETURN n, count(*)` runs with the rule enabled over people who know nobody, people whose friends post nothing and repeated friendships, at 1 and 4 workers
- **THEN** the trace lists the rule as changed with a reason line containing `aggregated the optional side by`, a count of zero appears, and the rows equal the default sequence's

#### Scenario: Counts, sums, minima and maxima merge over repeated outer keys
- **WHEN** `count(*)`, `count(m)`, `count` of a nullable property, an integer `sum`, `min` and `max` of the optional side are grouped by an outer property, an optional count is grouped by the other end of an outer relationship so that outer rows repeat the join key, and a two-hop optional match filtered by `a <> c` is counted, with the rule enabled at 1 and 4 workers
- **THEN** the trace lists the rule as changed for each, and the rows equal the default sequence's

#### Scenario: Aggregates and arguments the rule cannot merge are left alone
- **WHEN** a distinct count, a floating sum or an average of the optional side, a count of `coalesce` of an optional property, a count of the outer node, a `COUNT(*)` alone without keys or per outer key, or a key of the optional side is planned with the rule enabled
- **THEN** the trace lists the rule as unchanged

#### Scenario: A second optional match keeps its null-extended rows
- **WHEN** two chained optional matches are counted per outer node with the rule enabled at 1 and 4 workers
- **THEN** the rows equal the default sequence's

### Requirement: Count extend trees rule
The built-in opt-in rule `CountExtendTrees`, placed before `ForeignJoinPushDownOptimizer`, SHALL rewrite a keyless non-distinct `COUNT(*)` over the extend-chain inputs of `CountRelTableOptimizer` and left joins of one-relationship `OPTIONAL MATCH`es, whose single-label one-direction extensions form a tree with a node of three or more extensions, into a `COUNT_EXTEND_CHAIN` of tree hops rooted at the first node with the most, or at another node as the requirement "Count-chain rewrites read stored directions only" states. The trace SHALL name the tree or the declining condition.

#### Scenario: Chains and filtered trees are left alone
- **WHEN** a linear chain, a tree with a filter, or a tree counted per key runs with the rule enabled
- **THEN** the trace lists the rule as unchanged

### Requirement: Count extend trees arithmetic
A `COUNT_EXTEND_CHAIN` of tree hops SHALL count the sum over the root's offsets of the product, over the hops leaving a node, of the sums of the hops' target products. A hop into a leaf SHALL contribute its from-node's visible degree, read from CSR list lengths without decoding neighbours where no row of the list is hidden. An optional hop SHALL end at a leaf and contribute at least one per from-node. The count SHALL equal the enumerated count.

#### Scenario: A star is counted from its centre
- **WHEN** a keyless `COUNT(*)` over a message with its tag, creator, likers and replies runs with the rule enabled over a graph with deleted edges, multi-edges and messages without some relationships, at 1 and 4 workers
- **THEN** the trace lists the rule as changed with a reason line naming a tree of 4 hops from the message, and the count equals the default sequence's

#### Scenario: Inner nodes multiply their own hops
- **WHEN** a counted tree has nodes below the root with hops of their own, one or two of them leaving the root
- **THEN** the count equals the default sequence's

#### Scenario: Optional relationships count at least one row
- **WHEN** a message with its tag and creator, and `OPTIONAL MATCH`es of its likers and of its replies, is counted with the rule enabled
- **THEN** the trace lists the rule as changed, and the count equals the default sequence's

#### Scenario: Longer or filtered optional matches are left alone
- **WHEN** the optional match holds two relationships or a `WHERE`
- **THEN** the trace lists the rule as unchanged, and the count equals the default sequence's

#### Scenario: Degrees read list lengths only
- **WHEN** the degrees of every bound node of a fixture's clean relationship direction are read from a cold cache
- **THEN** each equals its header length and only the header pages are read

### Requirement: Adaptive conjunct order rule
The built-in opt-in rule `AdaptiveConjunctOrder`, placed after `TimeRespectingResultForm`, SHALL mark every error-free filter directly above or below another error-free filter, so the physical mapper evaluates each run of marked filters that no scan or extend takes as one adaptive filter. A filter whose predicate may raise SHALL stay unmarked, so errors keep their order. The explain output SHALL show the mark, and the trace SHALL give a reason line per marked filter.

#### Scenario: Stacked cross-group filters are marked
- **WHEN** a two-hop path with four error-free comparisons between properties of its two relationships is optimized with the rule enabled
- **THEN** the trace lists the rule as changed with an "adaptive conjunct order" reason, the explain output shows `adaptiveOrder`, and the rows equal the default sequence's at 1 and 4 workers in the default and eager compilation modes

#### Scenario: A conjunct that may raise is left alone
- **WHEN** one of the stacked conjuncts is an integer addition that may overflow
- **THEN** the trace lists the rule as unchanged and the rows equal the default sequence's

#### Scenario: Conjuncts an extend owns keep their operator
- **WHEN** both conjuncts of a one-hop filter are owned by the extend
- **THEN** the explain output shows the extend's predicates and no `adaptiveOrder`, and the rows equal the default sequence's

### Requirement: Batch flat matches rule
The built-in opt-in rule `BatchFlatMatches`, placed before `FactorizationRewriter`, SHALL mark every inner hash join whose build keys may repeat. A marked join with flat probe keys whose new build expressions all lie in build key groups or flat build groups SHALL put them in one new unflat group instead of the probe key group. Join order SHALL NOT change; the trace SHALL give a reason line per marked join.

#### Scenario: A repeated build key is batched
- **WHEN** a comment's creator is known by several persons, the comment side is the build side keyed by the repeating comment, and the query runs with the rule enabled at 1 and 4 workers
- **THEN** the explain output shows the probe as `batched`, the rows equal the default sequence's, and the probe counts the same matches and no flattened row

#### Scenario: A left join keeps native factorization
- **WHEN** an `OPTIONAL MATCH` of a person's comments is optimized with the rule enabled
- **THEN** the left join's probe is not `batched` and the rows equal the default sequence's

### Requirement: Distinct recursive walks rule
The built-in opt-in rule `DistinctRecursiveWalks`, placed before `FactorizationRewriter`, SHALL mark a plain walk extend (no node predicate, path, shortest search or time-respecting condition) whose every consumer depends on its rows' set only (a distinct projection, or an aggregate of only `DISTINCT`, `min` or `max`), looking only through filters, projections, flattens, semi maskers, plain extends, both sides of inner and left joins and other joins' probe side.

#### Scenario: A distinct count over joins is marked
- **WHEN** members of the forums of persons within two `knows` hops are counted distinct per forum with the rule enabled, at 1 and 4 workers
- **THEN** the explain output shows the extend as `distinct-walks`, it emits fewer rows than the walks the default sequence emits, and the rows equal the default sequence's

#### Scenario: Row-counting consumers keep every walk
- **WHEN** the same pattern returns `count(*)` per forum, `sum(f.id)`, the plain rows, or a distinct count behind a `LIMIT`, or uses a `TRAIL` pattern
- **THEN** the extend is not marked and emits as many rows as the default sequence's

### Requirement: Unique keys by multiplicity rule
The Ladybug4j step `UniqueKeysByMultiplicity`, part of the default sequence directly before `FactorizationRewriter` and therefore before `BatchFlatMatches`, SHALL mark every non-`MARK` hash join whose single node-ID build key the native uniqueness analysis cannot prove unique but which is the neighbour of an extension over one relationship table, in one direction, whose declared multiplicity is `ONE` on the extension's bound side (a `MANY_ONE` table extended from its destination, a `ONE_MANY` table from its source), out of bound nodes that are themselves unique by the same analysis. A marked join's build key SHALL count as unique: its probe keys may stay unflat and every build expression it adds SHALL lie in the probe key group. Join order SHALL NOT change; the trace SHALL give a reason line per marked join. The build SHALL verify the unique-key claim against the data, and data that breaks the declared multiplicity SHALL fail the query with the hash join's duplicate-key error rather than return different rows.

#### Scenario: A creator's comments are joined as unique keys
- **WHEN** persons filtered by name are joined to the comments they created over a `MANY_ONE` relationship, the comment side filtered by content, at 1 and 4 workers
- **THEN** the trace lists the step as changed with the reason line `HASH_JOIN[c._ID]: build key unique by multiplicity`, the plan's hash joins have the keys and sides of the default sequence with the step replaced by a no-op, and the rows equal that sequence's

#### Scenario: Data that breaks the declaration fails
- **WHEN** the same query runs over data in which one comment has two creators of the filtered name
- **THEN** the default sequence with the step replaced by a no-op returns both rows, and the default sequence fails the query with the diagnostic `LBJ-processor-hash-join-duplicate-key` at 1 and 4 workers

#### Scenario: Benchmark fragments keep their results
- **WHEN** every fragment of the 30 optimized benchmark plans runs with the default sequence and `BatchFlatMatches` enabled, at 1 and 4 workers in every execution mode
- **THEN** each result equals the reference interpreter's, and at least one fragment has a marked join

### Requirement: Weighted recursive walks rule
The built-in rule `WeightedRecursiveWalks`, on by default, placed before `FactorizationRewriter`, SHALL mark a plain walk extend (no node predicate, path, shortest search, time-respecting condition or limit) that is not already marked distinct as weighted when every operator between it and the root honours batch multiplicity, looking only through filters, projections, flattens, semi maskers, extends, aggregates, distincts, order-bys, hash joins (both sides), intersects, node label filters and accumulates. `LIMIT`, `SKIP`, cross products, unions and every other operator kind SHALL stop the look. `DistinctRecursiveWalks` SHALL mark a weighted extend distinct when its consumers depend on the set of its rows only.

#### Scenario: Row-counting and ordering consumers are marked
- **WHEN** the comments of persons within two `knows` hops are returned under `ORDER BY ... LIMIT`, counted per friend, aggregated with `count`, `sum`, `avg` and `min`, returned as plain rows, or sorted with `SKIP` and `LIMIT`, with the rule enabled at 1 and 4 workers
- **THEN** the explain output shows the extend as `weighted-walks`, it emits fewer rows than the walks the default sequence emits, and the rows equal the default sequence's, in the same order where the query orders them

#### Scenario: A limit on the way keeps every walk
- **WHEN** the same pattern passes a `WITH ... LIMIT` or `WITH ... SKIP` before a count, or uses a `TRAIL` pattern
- **THEN** the extend is not marked and emits as many rows as the default sequence's

#### Scenario: A distinct consumer stays distinct
- **WHEN** a distinct count over the pattern is optimized with both `DistinctRecursiveWalks` and `WeightedRecursiveWalks` enabled
- **THEN** the extend is shown as `distinct-walks`, not `weighted-walks`, and the rows equal the default sequence's

### Requirement: Degree counts rule
The built-in opt-in rule `DegreeCounts`, placed before `FactorizationRewriter`, SHALL attach the `DegreeCount` physical alternative to an extension (no properties, no pushed predicates) below an aggregate when the operators between them are projections and filters only and neither the extension's neighbour nor its relationship is read by any of them or by the aggregate's keys, payloads and aggregate arguments. Every other operator between the aggregate and the extension SHALL stop the look, and an extension with no aggregate above it SHALL stay unmarked. When such an aggregate has at least one key and every aggregate is a non-distinct `count(*)`, the rule SHALL instead attach the `DegreeColumn` alternative with an `INT64` degree variable placed in the extension's bound group, which the extension then reads unflat, pass the variable through every projection on the way, replace each `count(*)` by a non-distinct `SUM` of the variable, and cast each sum back to `INT64` under the count's name in a projection above the aggregate. When every aggregate of such an aggregate is distinct, with keys or without, the rule SHALL attach the `DegreeColumn` alternative in the same way and keep the aggregates unchanged, so the extension passes each bound node with a neighbour once.

#### Scenario: A neighbour count per bound node reads degrees
- **WHEN** comments are counted per creator under `ORDER BY ... LIMIT`, aggregated with `count`, `sum`, `avg`, `min`, `max` and `count(DISTINCT ...)` over bound-side values, filtered on bound-side properties, or counted over an undirected extension, with the rule enabled at 1 and 4 workers
- **THEN** the explain output shows the extension's scan with `degrees`, and the rows equal the default sequence's, in the same order where the query orders them

#### Scenario: A read neighbour or relationship keeps the decoding extension
- **WHEN** the aggregate or a filter on the way reads a neighbour property or a relationship property, or no aggregate is above the extension
- **THEN** the scan is not shown with `degrees` and the rows equal the default sequence's

#### Scenario: Grouped row counts take the degree column
- **WHEN** comments are counted per creator under `ORDER BY ... LIMIT`, per bound-side property with two counts, per bound node after a bound-side filter, over an undirected extension, and per a `WITH` expression of a bound-side property, with the rule enabled at 1 and 4 workers
- **THEN** the explain output shows the extension's scan with `degrees=` and a chunk and slot, and the rows equal the default sequence's, in the same order where the query orders them

#### Scenario: Other aggregates and ungrouped counts keep the multiplicity form
- **WHEN** a count without keys, a count beside a `sum`, a `count` of a bound-side value, or a `count(DISTINCT ...)` beside a `count(*)` is planned with the rule enabled, or every bound node of a grouped count has degree zero
- **THEN** the first four show `degrees` without `=`, every result equals the default sequence's, and the grouped count over degree-zero nodes returns no row

#### Scenario: Distinct aggregates keep the bound nodes with a neighbour
- **WHEN** `count(DISTINCT p.age)` over a one-hop pattern written from either end, two distinct aggregates without keys, a distinct count per key, and a distinct count over bound nodes without neighbours are planned with the rule enabled at 1 and 4 workers
- **THEN** each explain output shows the extension's scan with `degrees=`, the rows equal the native order's, and the count over bound nodes without neighbours is zero

### Requirement: Top-k boundary flatten rule
The built-in rule `TopKBoundaryFlatten`, on by default, placed after `TimeRespectingResultForm`, SHALL mark, for every top-k (an order-by with a limit) whose first key is a property expression, the first flatten of the group holding that property that a walk down the top-k's pipeline reaches through projections, filters, flattens, extends, semi maskers, node label filters and the probe side of hash joins and intersections. Any other operator SHALL stop the walk, and a top-k whose first key is not a property SHALL mark nothing.

#### Scenario: The most recent rows of a row-multiplying join keep their order
- **WHEN** the most recent comments of friends within two hops are returned under `ORDER BY` a comment property and an id with `LIMIT`, descending and ascending, with `SKIP`, with ties and null keys, with the rule enabled at 1 and 4 workers
- **THEN** the explain output shows a flatten with `topKBoundary`, the flatten rejects rows at one worker, and the rows equal the default sequence's in order

#### Scenario: Other first keys and aggregates leave the flatten unmarked
- **WHEN** the top-k's first key is an arithmetic expression, or an aggregate lies between the top-k and the flatten
- **THEN** no flatten shows `topKBoundary` and the rows equal the default sequence's

### Requirement: Spread fan-out rule
The built-in opt-in rule `SpreadFanOut`, placed before `FactorizationRewriter`, SHALL wrap an extension in a regular accumulate with the spread-rows flag, with the extension's neighbour ID as its flat expression, when the extension's child reaches, through filters, projections and node label filters only, a primary-key scan of one node table, and another extension or an intersection lies above it in the same pipeline, reached through filters, projections, node label filters, extensions and the probe side of hash joins and intersections. Inside a subtree a join's semi masks may target (the probe side of a join or intersection whose semi maskers sit on its build side, and the build side of one whose maskers sit on its probe side), the rule SHALL wrap the extension only when no semi masker of the plan could target the extension itself (its neighbour is the masker's key and its relationship one the masker names), so every mask keeps its targets above the cut, in the pipeline that scans the spread rows, scheduled after the masker's pipeline. Every other operator between the two extensions SHALL stop the look, and a primary-key seed whose first extension nothing extends further SHALL stay unwrapped.

#### Scenario: One seed fanning out through several extensions
- **WHEN** the comments of the friends of one person, found by its primary key in the pattern or by an equality on its key in `WHERE`, are returned as rows, counted per friend under `ORDER BY ... LIMIT`, or extended once more and aggregated, with the rule enabled at 1, 2, 3 and 4 workers
- **THEN** the explain output shows one accumulated-table scan with `spread rows`, and the rows equal the default sequence's, in the same order where the query orders them

#### Scenario: Empty fan-out and limit
- **WHEN** the seed has no friends, the key matches no node, or the rows are returned under `LIMIT` without `ORDER BY`, with the rule enabled at 1 to 4 workers
- **THEN** the first two return no rows, and the third as many rows as the default sequence's

#### Scenario: The cut lands above the first hop
- **WHEN** the comments of one person's friends are counted per friend with the rule enabled
- **THEN** the pipeline of the accumulate's collector holds the primary-key scan and the first extension, the neighbour's group flat in its own chunk, and the second extension reads the spread rows in another pipeline

#### Scenario: A chain whose later hop a mask targets is spread
- **WHEN** the LDBC-shaped ic12 pattern (one person's friends, their comments, the replied posts, their tags and the tags' classes, filtered on the class name) is run over an in-memory graph with the rule enabled at 1, 3 and 8 workers, returning counts per friend under `ORDER BY ... LIMIT`, plain rows, or counts
- **THEN** the explain output shows one accumulated-table scan with `spread rows`; the class name's semi mask still targets the extension to the tag class, which reads the spread rows in a pipeline that depends on the masker's pipeline; and the rows equal the default sequence's, in the same order where the query orders them

#### Scenario: A first hop a mask could target stays unwrapped
- **WHEN** one person's friends' comments are counted with `WHERE f.id = 152`, or per friend joined to one comment's creator, so that a semi mask on the friend targets the first extension, with the rule enabled at 1, 3 and 8 workers
- **THEN** no scan is shown with `spread rows`, the first extension keeps its mask, and the rows equal the default sequence's

#### Scenario: Other seeds and single hops stay unwrapped
- **WHEN** the seed is filtered on a property that is not its primary key, or nothing extends the first hop's neighbour
- **THEN** no scan is shown with `spread rows` and the rows equal the default sequence's

### Requirement: Zone-map predicate hints through widening casts
The optimizer SHALL attach pushed predicates to node scans and extensions for every filter conjunct the column-predicate conversion accepts: a comparison of an operator's own property with a constant of its type in either operand order, a comparison of the property under a widening cast with a constant of the cast's type in either operand order, and `IS NULL`/`IS NOT NULL`. A constant of a type is a literal (timestamp constants folded from `timestamp('…')` or string casts included) or a cast of a literal to that type that the binder left unfolded, such as `CAST(1000, INT128)` or `CAST(1000, DOUBLE)`; the physical mapper evaluates the cast through the cast definitions. A widening cast is a cast to a different type that keeps every value's order and never fails, over a property whose statistics a zone map reads exactly: a signed integer of at most 64 bits to a wider signed integer, an unsigned integer of at most 32 bits to a wider unsigned or a wider signed integer, and a `DECIMAL` to a `DECIMAL` with no fewer fraction and no fewer integer digits; a cast to the property's own type, from `UINT64` or `UINT128`, or to a floating type is none. For a widening cast the physical mapper SHALL push the comparison over the uncast property with the constant cast back to the property's type: an exact cast keeps the operator; a decimal constant with more fraction digits than the property's scale rounds up for `<` and `>=` and down for `<=` and `>`; an `=` or `<>` with a constant that does not cast back exactly, and any comparison with a constant outside the property type's range, push nothing. Column predicates cover `INT64`, `DATE`, timestamp, `FLOAT`, `DOUBLE`, `INT128` and `DECIMAL` properties compared with a constant of their exact type, the widening casts above, and `STRING` equality; `INTERVAL` and `UINT128` properties get none. The filter applying each conjunct SHALL remain, and a pushed predicate SHALL never skip a zone that holds a row the conjunct keeps.

#### Scenario: Hint attached
- **WHEN** a query filtering `c.length > 100` is optimized
- **THEN** the scan of `c` carries the pushed predicate `c.length > 100`, and a filter still applies it

#### Scenario: Timestamp window on an extension
- **WHEN** `MATCH (a:Account)-[t:Transfer]->(:Account) WHERE t.ts >= timestamp('2024-06-01 00:00:00') AND t.ts < timestamp('2024-06-02 00:00:00') RETURN count(*)` is optimized
- **THEN** the extension carries both pushed predicates over `t.ts`, and filters still apply them

#### Scenario: No hint
- **WHEN** a filter compares two properties, uses `CONTAINS`, compares a `DATE` property with a `TIMESTAMP` constant, or compares `t.i > interval('1 day')` over an `INTERVAL` property
- **THEN** no pushed predicate is attached for it, and the filter applies the comparison

#### Scenario: A cast literal of the property's type
- **WHEN** `a.seq < 2000` over an `INT128` property, `a.seen < 1000` over a `DOUBLE` property, or `a.level < CAST(2000 AS DECIMAL(38, 3))` over a `DECIMAL(38, 3)` property is mapped
- **THEN** the scan carries one pushed predicate for it, and a filter still applies the comparison

#### Scenario: A widening cast of the property pushes the constant cast back
- **WHEN** `n.risk < 5` and `5 > n.risk` over an `INT32` property, `n.small <> 7` over `INT16`, `n.tiny < 200` over `UINT8`, `n.count > 5` over `UINT32`, `n.id < CAST(5 AS INT128)` over `INT64`, `n.balance > 100` over `DECIMAL(18, 2)` and `n.short > 12` over `DECIMAL(4, 1)` are mapped
- **THEN** each scan carries one integer-domain column predicate over the uncast property with the same operator and the constant at the property's scale (`< 5`, `< 5`, `<> 7`, `< 200`, `> 5`, `< 5`, `> 10000`, `> 120`), and a filter still applies each comparison

#### Scenario: A decimal constant with more fraction digits rounds toward the operator
- **WHEN** `n.balance` over `DECIMAL(18, 2)` is compared with `CAST(100.125 AS DECIMAL(10, 3))` by `>`, `<=`, `<` and `>=`, and `n.short` over `DECIMAL(4, 1)` by `>` with `CAST(-1.25 AS DECIMAL(5, 2))`
- **THEN** the column predicates are `> 10012`, `<= 10012`, `< 10013`, `>= 10013` and `> -13`

#### Scenario: A constant that does not cast back pushes nothing
- **WHEN** `n.risk < 5000000000` over `INT32`, `n.tiny < 300` and `n.tiny > -1` over `UINT8`, `n.id < 200000000000000000000000` over `INT64`, `n.short = CAST(1.25 AS DECIMAL(5, 2))` and `n.short <> CAST(1.25 AS DECIMAL(5, 2))` over `DECIMAL(4, 1)`, `n.huge > 5` over `UINT64` and `n.risk < 5.5` are mapped
- **THEN** no column predicate is pushed for them, and the filter applies each comparison

#### Scenario: A pushed widening hint never skips a qualifying zone
- **WHEN** every widening of `INT8`, `INT16`, `INT32`, `INT64`, `UINT8`, `UINT16` and `UINT32` to a wider integer and of one- and two-word decimals to more fraction and integer digits is compared by each operator with constants at, beside and beyond the property type's bounds, small values and random values, and the pushed predicate is checked against random zones and zones at the bounds
- **THEN** every zone the predicate skips holds no sampled value whose cast compares true with the constant

### Requirement: Chain count with unequal nodes
A keyless `COUNT(*)` over a linear chain that `COUNT_EXTEND_CHAIN` accepts, filtered only by the internal-ID inequality of one end node and the node two or three hops from it, both of one table, SHALL become `COUNT_EXTEND_CHAIN`: the chain's paths minus those in which the two nodes are the same row. Any other filter keeps the row plan.

#### Scenario: Chain with unequal ends
- **WHEN** `COUNT(*)` over `(t1:T)<-[:I]-(m:P)<-[:K]-(c:P)-[:I]->(t2:T)` with `id(t1) <> id(t2)` (also reversed, and as `t1 <> t2`), and over two hops with `t1 <> t2`, is optimized over a graph with parallel rows and a self-loop
- **THEN** each plan's input is a `COUNT_EXTEND_CHAIN` whose trace names the unequal ends and whose count at one and three workers equals the plan without the rewrite and the hand count

#### Scenario: Inequality of an end and an inner node
- **WHEN** `COUNT(*)` over `(p1:P)-[:K]->(p2:P)-[:K]->(p3:P)-[:I]->(t:T)` with `id(p1) <> id(p3)`, written from either end, and longer chains whose inequality spans two or three hops from an end, are optimized
- **THEN** each becomes a `COUNT_EXTEND_CHAIN` whose count equals the plan without the rewrite

#### Scenario: Other filters keep the row plan
- **WHEN** the same chain is optimized with `id(t1) = id(t2)`, an inequality of two inner nodes, nodes four hops apart, nodes of different tables, or an added property filter
- **THEN** no `COUNT_EXTEND_CHAIN` is created and the trace names the declining filter

### Requirement: Weighted join builds over weighted walks
`WeightedRecursiveWalks` SHALL mark a hash join that lies on a path it weights, and whose build side holds a weighted walk extend, as a weighted build. Physical mapping SHALL weigh such a build only when its probe key is flat, it is not an intersection and it has no unique keys; otherwise the build stores each tuple once per unit of multiplicity.

#### Scenario: A join over weighted walks builds weights
- **WHEN** the comments of persons within two `knows` hops are joined on the build side of a flat-key hash join and returned under `ORDER BY ... LIMIT` with ties, counted and summed, or returned as plain rows, with only `WeightedRecursiveWalks` enabled, interpreted and eager, at 1 and 4 workers
- **THEN** the explain output shows the join's build as `weighted`, and the rows equal the default sequence's without the rule, in the same order where the query orders them

#### Scenario: A limit above the join keeps copies
- **WHEN** the same join is consumed under `WITH ... LIMIT` before a count
- **THEN** no build is shown as `weighted` and the rows equal the default sequence's

### Requirement: Batch and byte join cost rule
The built-in opt-in rule `BatchAndByteJoinCost`, placed before `JoinOrder` and off by default, SHALL make the join-order step cost every candidate plan, the hash-join candidate gate and the primary-key lookup-join candidate by estimated nanoseconds instead of native's sum of cardinalities, and SHALL change no plan itself. The estimate SHALL be the sum over extensions, hash joins, intersections, cross products and lookup joins of per-batch, per-row and per-byte terms (extension 605 ns per batch and 31 ns per neighbour read and per neighbour emitted, three bound tuples per batch below two neighbours each, two below eight, one otherwise, plus one batch per 2,048 neighbours; probe or intersection 423 ns per batch and 41 ns per key, per match and per eight payload bytes; build 2.5 ns per byte of an entry of 48 bytes, 16 per key and the payload widths, 24 for a variable-width value), over row estimates in which every extension multiplies its rate, a recursive extension keeps the planning estimate, `IS NOT NULL` keeps 0.9 and `<>` keeps one minus one over the distinct count. Below an inner join whose build the semi-mask optimizer would let mask its probe, a probe side whose pipeline starts with a scan of the key's node, or with a shortest-path recursive extend whose neighbour (output) node is the key, SHALL cost the build's share of that node table: the probe pipeline's operators and the probe work of joins in it SHALL be scaled by the share, while the builds of joins inside that pipeline, and the join that runs a recursive extend as its probe (the search, which an output mask does not shorten), SHALL keep their full cost, and the hash-join candidate gate SHALL credit the same share. The cardinalities and costs attached to the final plan SHALL stay native's. The option is selected through the engine option `optimizer.rules` (`BatchAndByteJoinCost`), the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: Hand-checked extension, probe and build costs
- **WHEN** the costs of `MATCH (p:Person)-[:knows]->(q:Person)` returning `p.firstName`, returning both first names, and of the four-node comment-person-person-post plan whose person probe a filtered person build masks, are evaluated with fixed statistics
- **THEN** each extension, join and masked probe term equals the formula evaluated by hand

#### Scenario: The profile changes a cycle plan and the default keeps native's
- **WHEN** the tag-person-person-tag cycle `MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t) RETURN count(*)` is optimized with fixed statistics with and without the rule
- **THEN** the default plan is the intersection `I(q._ID){E(p)S(t)}{E(q)S(p)}{E(q)S(t)}`, the rule's plan is the two-key hash join `HJ(q._ID,t._ID){E(t)E(q)S(p)}{E(q)S(t)}`, and the rule's trace says join order was costed by estimated batches and bytes

#### Scenario: Same rows under both profiles
- **WHEN** a cycle, a two-hop count with an inequality and a primary-key seed fan-out run over an in-memory graph with and without the rule
- **THEN** the rows are equal

#### Scenario: A mask reaches only its probe pipeline
- **WHEN** the costs of a plan whose filtered place build masks a place scan whose pipeline probes a join with a person-comment build, and the hash-join candidate cost of a masked comment probe, are evaluated with fixed statistics
- **THEN** the plan costs more than the inner build alone, which is not scaled by the mask, and the candidate cost equals the joined plan's cost

#### Scenario: A destination mask on a shortest path is credited above the search
- **WHEN** a single-pair shortest path between two persons that each keep one row (`a.firstName = "A"`, `b.firstName = "B"`, 1,000 distinct first names, 5,000 `knows` rows) is costed with fixed statistics, and optimized with the rule
- **THEN** the plan that masks the search's output node with `b`'s build costs the search from `a` whole (605 + 31 × 10,000 ns and `a`'s one-entry table) and the probe above it at 1/1000 (423 × 10 + 41 × (10 + 10 + 30) ns), less than the plan that joins `b` after the search, and the rule's plan is `HJ(b._ID){HJ(a._ID){}{Filter()S(a)}}{Filter()S(b)}` with the recursive extend's input and output nodes masked

#### Scenario: A walk's destination mask is not credited
- **WHEN** the same pair is joined over a plain walk (`(a)-[:knows*1..2]-(b)`) and the plan that masks the walk's output node with `b`'s build is costed
- **THEN** the probe above the walk costs every walk the planning estimate emits (423 ns and 41 ns per walk, 41 ns per match and per eight payload bytes), as without a mask

#### Scenario: Same rows for a shortest path with both endpoints bound
- **WHEN** a shortest path between two persons bound by their ids runs over an in-memory graph with and without the rule
- **THEN** the rows are equal

### Requirement: Count-chain rewrites read stored directions only
The rewrites to `COUNT_EXTEND_CHAIN` (linear chains, chains with unequal nodes, and the trees of `CountExtendTrees`) and to `COUNT_ANTI_EDGE_CHAIN` SHALL produce only hops that read a direction their relationship's tables store, the direction keyed by the hop's from-node. A chain SHALL be walked from the other end, and a tree rooted at another node (most extensions first), when the first orientation reads an unstored direction and the other one reads stored directions only; an unequal-nodes inequality naming one end fixes the walk. When no orientation qualifies, or the anti-edge chain's negated table does not store both directions or a suffix hop reads an unstored direction, the aggregate SHALL keep the row plan, and the trace SHALL name the hop, its direction and the relationship. Plans over tables storing both directions SHALL be unchanged.

#### Scenario: A backward chain over a forward-only table is counted forward
- **WHEN** `MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P)<-[:K]-(d:P) WHERE id(a) <> id(d) RETURN count(*)` and plain backward chains are optimized over `K` stored forward only
- **THEN** each root's input is a `COUNT_EXTEND_CHAIN` (the first with unequal ends) and its count equals the row plan's at 1 and 3 workers

#### Scenario: A chain with no stored orientation keeps the row plan
- **WHEN** `MATCH (a:P)<-[:K]-(b:P)-[:K]->(c:P) RETURN count(*)`, and a backward four-hop chain whose inequality names only its first end, are optimized over `K` stored forward only
- **THEN** no `COUNT_EXTEND_CHAIN` is created, the trace says the hop reads a direction `K` does not store, and the count equals the row plan's

#### Scenario: A tree is rooted where every hop is stored
- **WHEN** a counted star around a message whose liker relationship is stored only from person to message is optimized with `CountExtendTrees`, and the same star with a second forward-only relationship into the message from another side
- **THEN** the first is rewritten as a tree rooted at the liker, the second keeps the row plan with the trace naming an unstored hop, and both counts equal the default sequence's at 1 and 3 workers

#### Scenario: An anti-edge suffix against its stored direction keeps the row plan
- **WHEN** the anti-edge chain's suffix hop reads a forward-only relationship backward from the negated edge's far node
- **THEN** no `COUNT_ANTI_EDGE_CHAIN` is created, the trace names the unstored hop, and the count equals the row plan's

### Requirement: Semi-masked join cost rule
The built-in opt-in rule `SemiMaskedJoinCost`, placed before `JoinOrder` and off by default, SHALL make the join-order step cost every candidate plan and the hash-join candidate gate by native's sum of cardinalities with probe pipelines scaled by their masked share, and SHALL change no plan itself. Below an inner join whose build the semi-mask optimizer would let mask its probe (the build has a filter or an index scan, or the probe's rows exceed the build's key tuples times the SIP ratio), and whose probe pipeline starts with a scan of the key's node or with a shortest-path recursive extend whose neighbour (output) node is the key, the probe pipeline SHALL cost the build's key tuples over that node's domain times its native cost: the join's probe cardinality and output, and the operators and join probe work of the pipeline, scaled; the join's build penalty and build, and the builds of joins inside the pipeline, whole. Cross products and joins over a recursive probe SHALL cost natively, whatever share reaches them. Without a mask the costs SHALL equal native's. `BatchAndByteJoinCost` SHALL take precedence when both are switched on. The cardinalities and costs attached to the final plan SHALL stay native's. The option is selected through the engine option `optimizer.rules` (`SemiMaskedJoinCost`), the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: Hand-checked masked costs
- **WHEN** the comments-with-content probe masked by the comments of Berlin's persons, and a plan whose Berlin build masks a place pipeline that probes a person-comment join, are costed with fixed statistics
- **THEN** the first costs 49 against native's 548 and the second 8,372 against native's 11,655, each the formula evaluated by hand, and the hash-join candidate cost of the first equals its cost

#### Scenario: Unmasked plans keep native's costs
- **WHEN** every enumerated plan of a person-knows-person-interest-tag pattern without a filter is costed with and without the share
- **THEN** every cost is equal

#### Scenario: The profile changes a plan and the default keeps native's
- **WHEN** `MATCH (c:Comment)-[:commentHasCreator]->(p:Person)-[:personIsLocatedIn]->(l:Place) WHERE l.name = "Berlin" RETURN c.ID, p.firstName` is optimized with fixed statistics with and without the rule
- **THEN** the default plan is `LKP(p._ID)LKP(c._ID)E(c)E(p)Filter()S(l)`, the rule's plan is `LKP(c._ID)HJ(p._ID){S(p)}{E(c)E(p)Filter()S(l)}`, and the rule's trace says join order was costed with semi-masked probe pipelines at their masked share

#### Scenario: Same rows with and without the share
- **WHEN** a cycle, a two-hop pattern with a filter and a filtered tag fan-out run over an in-memory graph with and without the rule
- **THEN** the rows are equal

#### Scenario: A destination mask on a shortest path is counted above the search
- **WHEN** the single-pair shortest-path plan that masks the search's output node with `b`'s one-row build is costed with fixed statistics (1,000 persons, 1,000 distinct first names)
- **THEN** it costs 31,014 natively and 21,024 with the share: the outer probe's 10,000 paths count 10, the join over the recursive extend stays whole

### Requirement: Join-order estimate correction rules
The built-in opt-in rules `NotNullAndInequalityShares` and `SeedDegreeEstimates`, each placed before `JoinOrder` and off by default, SHALL change no plan themselves and SHALL make the join-order step cost its candidate plans, under whichever join-order cost profile runs, through an estimator that shares the planning estimator's statistics, node domains and outer cardinalities and differs only as follows. With `NotNullAndInequalityShares`, `IS NOT NULL` SHALL keep 0.9 of its input and `<>` one minus one over the property's distinct count (0.99 without a distinct count) instead of native's 0.1. With `SeedDegreeEstimates`, an extension whose bound group is estimated under two rows SHALL use, per direction, the larger of the average degree and `sqrt(average * maxDegree)` of that direction's relationship tables instead of the average; other extensions keep the average. Correlated-domain rectification and the cardinalities and costs attached to the final plan SHALL stay native's. The rules are selected through the engine option `optimizer.rules`, the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: Hand-checked shares
- **WHEN** `p.firstName <> "Ann"` and `p.gender IS NOT NULL` over 1,000 persons with 40 distinct first names are estimated with and without `NotNullAndInequalityShares`
- **THEN** the inequality keeps 100 natively and 975 corrected, and the null test 100 and 900

#### Scenario: Hand-checked seed degrees
- **WHEN** the forward, two-hop and both-direction `knows` extensions from a primary-key seed, with 5,000 `knows` rows over 1,000 persons and maximum degrees 40 forward and 30 backward, and a unique-key extension from it, are estimated with and without `SeedDegreeEstimates`
- **THEN** the forward hop is 5 natively and 14 corrected, the second hop 25 and 70, both directions 10 and 26, the unique-key hop 1, and the first hop's native cost 6 and 15

#### Scenario: The planner's estimator stays native
- **WHEN** a corrected estimator is derived from the planning estimator and both estimate the same seed chain
- **THEN** the corrected estimate differs and the planning estimator's estimate is unchanged

#### Scenario: Each rule changes a plan and the default keeps native's
- **WHEN** `MATCH (p:Person)-[:knows]->(f:Person)<-[:commentHasCreator]-(c:Comment) WHERE p.firstName <> "Ann" AND f.gender = "x" RETURN c.ID` is optimized with fixed statistics with and without `NotNullAndInequalityShares`, and benchmark query 18 with and without `SeedDegreeEstimates`
- **THEN** the first plans are `HJ(c._ID){S(c)}{HJ(f._ID){Filter()S(f)}{E(c)E(f)Filter()S(p)}}` and `HJ(c._ID){HJ(p._ID){E(c)E(p)Filter()S(f)}{Filter()S(p)}}{S(c)}`, the second `HJ(o._ID){Filter()S(o)}{E(o)E(p)Filter()S(t)}` and `HJ(t._ID){E(t)E(p)Filter()S(o)}{Filter()S(t)}`, and each rule's trace names its correction

#### Scenario: Same rows with and without the corrections
- **WHEN** a primary-key seed fan-out, a two-hop pattern with an inequality and a pattern with a null test run over an in-memory graph with and without each rule
- **THEN** the rows are equal

### Requirement: Degree-moment join-order estimates
The built-in opt-in rule `DegreeMomentEstimates`, placed before `JoinOrder` and off by default, SHALL change no plan itself, SHALL make statistics collection add the degree moments of every node table a statement binds and the seed degrees of every pattern node of one node table that its match clause filters by equality conjuncts of a property and a literal (a string column with a string literal, or an `INT64` or `SERIAL` column with an integer literal), when that table has at most 2^20 rows and the conjuncts match between 1 and 64 visible nodes: their count and their summed degree per stored direction of each relationship group of the table. It SHALL also make the join-order step cost its candidate plans, under whichever join-order cost profile runs, through an estimator that shares the planning estimator's statistics, node domains and outer cardinalities and differs only as follows, where the correlation of two sets of slots of one node table is `nodes * sum of products / (sum of the first's degrees * sum of the second's)`. An extension whose bound node was reached by an extension in its input plan, or otherwise left by one there, SHALL multiply its rate by the correlation of that earlier extension's slots with its own departure slots. A hash join on one node key SHALL multiply native's output, and its candidate cost, by the correlation of the key's slots on the build and the probe side. Planning SHALL keep the flatten of an extension's bound group, so the extension starts from, and is charged, the rows of every group flattened below it, and a flat bound group carries no multiplier of its own. An extension from a seeded node below filters that apply all of the seed's conjuncts SHALL take the seed's summed degree of its slots over its node count as its rate, without the arrival correlation. A filter directly over a full node scan SHALL add the scan's domain, the rows the filter reads, to the cost, unless one of its conjuncts equates a property of the scanned node to a literal or parameter and that property is the primary key with a usable index or has a usable secondary index, so that filter pushdown turns the scan into an index seek; an inner hash join whose build holds a filter or an index scan, or whose probe cardinality over `SIP_RATIO` exceeds the build's, SHALL deduct from each such filtered scan of a key node on its probe side what exceeds the build's flat key tuples, the rows a build-to-probe mask leaves it. The cardinalities the lookup-join gate compares SHALL be estimated without the kept flattens. A recursive extension between one node table SHALL estimate walks: per length `k` within its bounds the one-hop rate (the seed rate when `SeedDegreeEstimates` applies) times `r^(k - 1)`, `r` the arrival-weighted departure degree from the moments less one for both directions, plus one when the lower bound is 0, at most native's cap of the relationship count times the recursive pattern factor. Each correction SHALL be one when the node table has no moments, the key spans several node tables or a slot has no moments. Correlated-domain rectification and the cardinalities and costs attached to the final plan SHALL stay native's. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: Hand-checked corrections
- **WHEN** a two-hop `knows` chain, every enumerated plan of `MATCH (p:Person)-[:knows]->(q:Person)<-[:commentHasCreator]-(c:Comment)` and `knows` recursive extensions from 1,000 scanned persons are estimated with fixed statistics (5,000 `knows` rows over 1,000 persons, slot sums 5,000, `knows` backward-forward correlation 2, backward-creator correlation 3) with and without the correction
- **THEN** the chain is 25,000 natively and 50,000 corrected; every plan of the pattern is 25,000 natively and 75,000 corrected, the hash join on `q` three times native's; and the walks are 1,000,000 natively and 55,000 corrected for `*1..2` forward, 200,000 for `*1..2` both ways, 201,000 for `*0..2` both ways and 500,000,000, the cap, for `*1..10` forward

#### Scenario: Native estimates without moments
- **WHEN** the plans of a pattern are estimated by a corrected estimator over statistics without moments, and by an estimator with moments and the correction off
- **THEN** every estimate equals the planning estimator's

#### Scenario: The rule changes a plan and the default keeps native's
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) WHERE a.firstName = "Bo" AND c.lastName = "Ann" RETURN a.ID, c.ID` is optimized with fixed statistics whose `knows` backward-forward correlation is 20, with and without the rule
- **THEN** the default plan is `HJ(a._ID){E(a)E(b)Filter()S(c)}{Filter()S(a)}`, the rule's plan is `HJ(b._ID){E(b)Filter()S(a)}{E(b)Filter()S(c)}`, and the rule's trace says join-order estimates weight nodes reached through relationships by degree

#### Scenario: Same rows with and without the correction
- **WHEN** two-hop patterns with filters, a tag fan-out and seeded and filtered recursive extensions run over an in-memory graph with and without the rule, the rule reading the graph's exact moments
- **THEN** the rows are equal

#### Scenario: Planning charges an extension the rows of its flattened bound group
- **WHEN** the chain `E(c)E(q)S(p)` of `MATCH (p:Person)-[:knows]->(q:Person)<-[:commentHasCreator]-(c:Comment)` is estimated with the fixed statistics natively and corrected, and its cardinality is read through the native and the batch-and-byte cost models over the corrected estimator
- **THEN** it costs 12,000 natively, each extension kept at the 1,000 scanned persons, and 86,000 corrected (6,000 for the first extension, then 5,000 plus 5,000 friends times 5 times the backward-creator correlation 3), its cardinality is 1,000 and 5,000, and both cost models give the lookup-join gate 1,000

#### Scenario: A filtered scan costs its table unless a build masks it
- **WHEN** the plans of `MATCH (p:Person)-[:hasInterest]->(t:Tag) WHERE p.firstName = 'Ann' AND t.name = 'x' RETURN p.ID` that build and that probe the filtered person scan are costed natively and corrected over 1,000 persons, 300 tags and 2,000 interests
- **THEN** the corrected cost of the plan building the person scan is native's plus 1,300, both scanned tables, and that of the plan probing it is native's plus 306, the tag table and the build's 6 key tuples, and with `p.ID = 7` instead of the first-name filter the plan building the persons costs native's plus 300, the primary-key seek uncharged

#### Scenario: Seed degrees of an equality filter
- **WHEN** a statement filtering persons by their most common first name and extending them by `knows` is prepared over the optimizer fixture database with and without the rule
- **THEN** with the rule its statistics hold one seed, for that pattern node, whose node count and summed forward `knows` degree equal the counts the database returns for that name, and without the rule they hold none

### Requirement: Closure-sample join-order estimates
The built-in opt-in rule `ClosureSampleEstimates`, placed before `JoinOrder` and off by default, SHALL change no plan itself, SHALL make statistics collection add a sampled count for every cycle shape of a statement (a simple cycle of at most six directed, non-recursive relationships of one relationship group each over nodes of one table each, keyed by its node tables, relationship groups and directions up to rotation and reflection), and SHALL make the join-order step cost its candidate plans, under whichever join-order cost profile runs, through an estimator that shares the planning estimator's statistics and differs only as follows, where a cycle's closure ratio is its count over its independence estimate (the product of its relationship row counts over the product of its node cardinalities). A hash join on several node keys SHALL multiply native's output, and its candidate cost, by the closure ratio of each cycle it closes, the cycle of key `j` being the shortest path from the first key to key `j` through the probe side's extensions and back through the build side's; a cycle without a count contributes one. An intersect whose closing cycles all have counts SHALL estimate the probe times the product of its build rates, a build's rate being its rows over the domain of its key, where under planning estimates a build's rows are its cardinality times the multiplier of the intersected node's group (an extension keeps its input cardinality there and carries its rate in that multiplier), over the intersected node's domain to the power of the build count less one, times their closure ratios, at most the probe times its smallest build rate; otherwise it SHALL keep native's estimate. The cardinalities and costs attached to the final plan SHALL stay native's. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: One key per cycle
- **WHEN** the own-post reply cycle `(c:Comment)-[:commentHasCreator]->(p:Person), (c)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(p)` is written from three nodes, and the `knows` triangle forwards, backwards and with one relationship reversed
- **THEN** the three reply patterns have one key, the forward and backward triangles one key, and the reversed triangle another

#### Scenario: Cycles with and without a shape
- **WHEN** the cycles of a `knows` square with one diagonal, of two `knows` between two persons, of an open two-hop chain, of seven and of six `knows` around persons, and of triangles with an undirected, a recursive or an unlabeled node are listed
- **THEN** there are three, one, zero, zero and one, and the last three have no shape

#### Scenario: Hand-checked closure estimates
- **WHEN** every enumerated plan of the own-post reply cycle and of the `knows` triangle is estimated with fixed statistics (5,000 comments with one creator and one post each, 2,000 posts with one creator, 5,000 `knows` over 1,000 persons) and a sampled count of 2,000, natively and corrected
- **THEN** the reply cycle's plans are 5 and 500 natively and 2,000 corrected, the triangle's 125 and 500 natively and 2,000 corrected, and with a count of 1,000,000 the reply cycle's plans are 5,000 (the intersect's cap) and 1,000,000

#### Scenario: Planning estimates count the builds' multipliers
- **WHEN** the intersect plans of the `knows` triangle are estimated with planning estimates, the fixed statistics and a sampled count of 2,000, corrected with degree moments on, once without moment statistics and once with uniform `knows` moments (five forward and five backward per person)
- **THEN** every intersect plan is 2,000, not the 80 that rates of one per build would give

#### Scenario: Native estimates without a count
- **WHEN** the plans of a cycle are estimated by a corrected estimator over statistics without its count, and by an estimator with the count and the correction off
- **THEN** every estimate equals the planning estimator's

#### Scenario: The rule changes a plan and the default keeps native's
- **WHEN** `MATCH (c:Comment)-[:commentHasCreator]->(p:Person), (c)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(p), (p)-[:hasInterest]->(t:Tag) WHERE t.name = "x" RETURN c.ID` is optimized with the fixed statistics and a reply-cycle count of 2,000, with and without the rule
- **THEN** the default plan is `HJ(c._ID){S(c)}{HJ(m._ID,p._ID){E(m)S(p)}{E(m)E(c)E(p)Filter()S(t)}}`, the rule's plan is `HJ(m._ID,p._ID){E(m)S(p)}{HJ(c._ID){S(c)}{E(m)E(c)E(p)Filter()S(t)}}`, and the rule's trace says join-order estimates scale joins closing cycles by sampled cycle counts

#### Scenario: Same rows with and without the correction
- **WHEN** triangles with and without filters and a tag join, a `knows` square and a shared-interest `knows` cycle run over an in-memory graph without the rule and with it at cycle counts 1 and 1e9
- **THEN** the rows are equal

### Requirement: Negated edge density
The built-in opt-in rule `NegatedEdgeDensity`, placed before `JoinOrder` and off by default, SHALL change no plan itself and SHALL make the join-order step's estimates give a filter `NOT(mark)` whose mark join's build is one extension without pushed predicates between the join's two key nodes over a node scan (below projections and flattens) the share `1 - extensionRate / n`, clamped to `[0, 1]`, of its input, with `extensionRate` native's rate of that extension and `n` the summed cardinality of its neighbour node's tables, instead of native's 0.1 for a predicate without statistics. Every other filter, the costs, and the estimates attached to the final plan SHALL stay native's. The join-order trace SHALL say that join-order estimates keep one minus a negated edge's pair density. Rows SHALL be unchanged. The rule is selected through the engine option `optimizer.rules` (`NegatedEdgeDensity`), the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: A negated edge keeps one minus its pair density
- **WHEN** the planning cardinalities of every enumerated plan of two-hop `knows` paths filtered by `NOT (a)-[:knows]->(c)` are computed over 1,000 persons with 5,000 `knows`, natively and with the correction
- **THEN** native's are 500 and 2,500 and the corrected ones 4,975 and 24,875

#### Scenario: A negated pattern of several edges keeps native's estimate
- **WHEN** the same paths filtered by a negated two-hop pattern are estimated natively and with the correction
- **THEN** the estimates are equal

#### Scenario: The rule changes the plan of the LSQB q8 shape
- **WHEN** replies tagged with a tag of their parent post that they do not have are optimized over 100 tags, 10,000 posts with three tags each and 10,000 comments with one tag each, with and without the rule
- **THEN** without the rule the filtered side joins the replies' other tags as a build, with it the mark join is on top, as the test records, and the trace names the correction

#### Scenario: Same rows with and without the rule
- **WHEN** negated edges between friends of friends, between a friend's and a person's interests, and between filtered friends run over an in-memory graph without the rule, with it, and with it and `DegreeMomentEstimates`, with 1 and 4 workers
- **THEN** the rows are equal and not empty

### Requirement: Empty-list extension costs
The built-in opt-in rule `EmptyListCosts`, placed before `JoinOrder` and off by default, SHALL change no plan itself and, together with `DegreeMomentEstimates`, SHALL make the join-order step charge an extension's input and output term only at the share of its input rows that reach it. That share SHALL be the product, over every earlier extension of the same bound node in the chain of extensions and flattens below it whose neighbour's group is still unflat in its input, of the share of the bound node's tables' rows with a relationship in that extension's directions: the relationship statistics' active bound nodes summed over its groups and stored directions, over the bound tables' summed cardinality, at most one, and one where a statistic is missing. Cardinalities and the estimates attached to the final plan SHALL stay unchanged; without `DegreeMomentEstimates` the rule SHALL change no cost. The join-order trace SHALL say that join order costs extensions by the rows whose earlier lists are not empty. Rows SHALL be unchanged. The rule is selected through the engine option `optimizer.rules` (`EmptyListCosts`), the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: An extension after an often empty list is charged for the live rows
- **WHEN** both orders of a person's friends and comments are costed over 1,000 persons with 5,000 `knows` (every person with a friend) and 5,000 comments by 100 persons, with degree moments, with and without the rule
- **THEN** without the rule both cost 12,000; with it friends after comments cost 6,600 and comments after friends 12,000, and the cardinalities are equal

#### Scenario: Without moments costs stay native
- **WHEN** the same plan is costed natively with and without the rule, and the query is optimized with the default rules with and without the rule
- **THEN** the costs are equal and the plans are equal

#### Scenario: The extension that most often finds nothing goes first
- **WHEN** a person's friends and comments grouped by the person's name are optimized over the same statistics with `DegreeMomentEstimates`, and with it and `EmptyListCosts`
- **THEN** the first plan extends to friends before comments, the second to comments before friends, and its trace names the rule

#### Scenario: Same rows with and without the rule
- **WHEN** star patterns over an in-memory graph run with native passes and with `DegreeMomentEstimates` and `EmptyListCosts`, with 2 workers
- **THEN** the rows are equal and not empty

### Requirement: Greedy join-order bound rule
The built-in opt-in rule `GreedyJoinOrderBound`, placed before `JoinOrder` and off by default, SHALL change no plan itself and SHALL make the join-order step bound the enumeration of each query graph that has at least seven variables (nodes plus relationships) and no recursive relationship, under native's cost model only. A greedy pass SHALL first plan the graph with the same transitions, retention and gates, keeping only the subgraph with the cheapest retained plan at each level from 2 on; the lowest cost of its complete plans is the bound. The exact pass SHALL then drop every candidate whose cost exceeds the bound and SHALL not build a join or extension whose inputs together already cost more than the bound; a subgraph that lost a candidate this way SHALL have its maximum-cost gate opened (it compares with the largest cost), so the gate rejects no candidate the unbounded gate could pass. A bounded pass that leaves no complete plan SHALL be rerun without the bound, and a greedy pass without a complete plan SHALL bound nothing. Pruned candidates SHALL not count as truncation. Under `BatchAndByteJoinCost` or `SemiMaskedJoinCost`, whose costs credit masked shares, the bound SHALL be skipped and the trace SHALL say so. The option is selected through the engine option `optimizer.rules` (`GreedyJoinOrderBound`), the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: The cheapest plan is kept
- **WHEN** every query graph of LDBC benchmark queries 1 to 30 and of three acyclic shapes of seven to nine variables is enumerated under the benchmark fixture statistics with and without the bound
- **THEN** the cheapest complete plan of each graph has the same join encoding and cost

#### Scenario: Wide graphs are pruned and small ones are not bounded
- **WHEN** the three wide shapes and a two-hop pattern of five variables are enumerated with the bound
- **THEN** some candidate of the wide shapes is pruned, and the two-hop pattern prunes nothing and builds exactly the candidates of the unbounded enumeration

#### Scenario: The rule keeps the plan and reports the bound
- **WHEN** a four-hop path is optimized with fixed statistics with and without the rule, and with the rule and `SemiMaskedJoinCost`
- **THEN** both plans explain the same, the rule's trace says join-order enumeration was bounded by a greedy plan's cost, and with `SemiMaskedJoinCost` the trace says the bound was skipped

### Requirement: Uncapped correlated domains rule
The built-in opt-in rule `UncappedCorrelatedDomains`, placed before `JoinOrder` and off by default, SHALL change no plan itself and SHALL make the join-order step keep, for each match clause after the first of a single query, the table domains of the nodes the clause shares with the plan before it, instead of capping them at that plan's cardinality as native `rectifyCardinality` does. A correlated optional leg's expressions scan SHALL keep its native estimate (the plan before's cardinality). The join-order trace SHALL say, for each clause with shared nodes, that their domains are not capped. Rows SHALL be unchanged. The option is selected through the engine option `optimizer.rules` (`UncappedCorrelatedDomains`), the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: The rule changes a correlated clause's plan
- **WHEN** a match clause that shares a node with a filtered plan before it and filters its own other node is optimized with fixed statistics with and without the rule
- **THEN** the plans differ as the test records, the rule's trace says join order keeps the table domains of correlated clauses' nodes and that clause 1's correlated node domains are not capped, and the default trace says clause 1's domains are capped

#### Scenario: A clause without shared nodes keeps its plan
- **WHEN** a statement whose second match clause shares no node with the plan before it is optimized with and without the rule
- **THEN** both plans explain the same

#### Scenario: Same rows with and without the rule
- **WHEN** correlated match clauses after `WITH DISTINCT`, after a recursive pattern, after a plain `WITH` into an `OPTIONAL MATCH`, and after a second `MATCH` run over an in-memory graph with and without the rule
- **THEN** the rows are equal and not empty

### Requirement: Masked correlated domains rule
The built-in rule `MaskedCorrelatedDomains`, placed before `JoinOrder`, on by default and switched off by name, SHALL change no plan itself and SHALL make the join-order step keep native's cap on the domains of the nodes a match clause after the first shares with the plan before it only where the plan before masks the clause. For each such clause the step SHALL plan the clause with capped domains on a copy of its estimator and run `PlannerSipProhibitions`, `RemoveFactorizationRewriter` and `HashJoinSipOptimizer` on a copy of the plan through the clause; the cap SHALL stay when the clause's join with the plan before takes probe-to-build SIP. Otherwise the step SHALL plan the clause uncapped in the same way, and drop the cap when that join takes no probe-to-build SIP either; when it takes probe-to-build SIP for the uncapped plan alone, the cap SHALL go only when the plan before's cardinality times `SIP_RATIO` is below the smallest domain of the clause's correlated nodes. A correlated optional leg SHALL keep the cap. The step SHALL take the clause's candidates from the trial whose domains it keeps instead of enumerating the clause again. The trace SHALL say, per clause, which of these held. `UncappedCorrelatedDomains`, switched on, SHALL take precedence over the rule. Rows SHALL be unchanged. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` and `disabled_optimizer_rules` lists and the session's rule names.

#### Scenario: A clause the plan before masks keeps native's cap
- **WHEN** a person found by key, then two hops of `knows` from that person, is optimized with LDBC SNB SF0.1 table sizes under the rule, under `UncappedCorrelatedDomains` and with the rule switched off
- **THEN** the rule's plan equals the plan with the rule switched off and differs from the uncapped one, and the trace says the plan before masks clause 1's capped plan

#### Scenario: A clause the plan before masks neither way drops the cap
- **WHEN** the same query is optimized with few friendships, and the query of filtered persons' friends followed by a clause that filters their tags is optimized with SF0.1 sizes
- **THEN** each rule plan equals the uncapped plan and differs from the plan with the rule switched off, and for the two-hop query the trace says the plan before masks neither clause 1's capped nor its uncapped plan

#### Scenario: A mask of the uncapped plan alone decides by its selectivity
- **WHEN** the tags of the 50 latest posts and the persons interested in them are optimized with SF0.1 sizes, and the forums of a person's friends of friends with few friendships
- **THEN** the first plan equals the uncapped plan, its trace naming 50 of a domain of 135701 and domains not capped, and the second equals the plan with the rule switched off, its trace naming 392 of a domain of 1528 and domains capped

#### Scenario: A correlated leg keeps its cap
- **WHEN** an optional match continuing from filtered persons is optimized under the rule
- **THEN** the plan equals the plan with the rule switched off and the trace says the correlated leg's domains stay capped

#### Scenario: The rule is on by default
- **WHEN** the two-hop query is optimized with SF0.1 sizes and default options
- **THEN** the trace says the plan before masks clause 1's capped plan

#### Scenario: Uncapped domains switched on take precedence
- **WHEN** the two-hop query is optimized with SF0.1 sizes with `UncappedCorrelatedDomains` switched on and the rule left on
- **THEN** the plan equals the plan under `UncappedCorrelatedDomains` with the rule switched off

#### Scenario: Same rows with and without the rule
- **WHEN** correlated match clauses after `WITH DISTINCT`, after a recursive pattern from a key lookup, after a key lookup into two hops, after a plain `WITH` into an `OPTIONAL MATCH`, and after a second `MATCH` run over an in-memory graph with and without the rule, with 1 and 4 workers
- **THEN** the rows are equal and not empty

### Requirement: Aggregate key dependency
The native pass `AggKeyDependencyOptimizer` SHALL, bottom-up, carry as payloads the keys of an aggregate or distinct that its other keys determine: a property, node or relationship value of a variable whose internal ID, or whose primary key of a single-table property, is a key; and a `COLLECT` result whose building aggregate's remaining keys are all keys that stay keys or properties of such variables. A key SHALL move only when it shares its factorization group with a key determining it. Identifying keys, keys of a distinct whose keys are the result columns, and every other key SHALL stay keys. Rows SHALL equal those without the pass; the trace SHALL name the carried keys. Divergence from native: the primary key of a property bound to several tables does not identify its variable, since tables may share key values.

#### Scenario: Dependent keys carried
- **WHEN** `RETURN a.id, a.name, a.age, count(*)`, `WITH DISTINCT a.name AS n, a.id AS i`, `WITH DISTINCT b`, and a collect `bs` grouped by `a` followed by an optional match deduplicating its outer rows, run over names that repeat across nodes, in every execution tier with one and four workers
- **THEN** each plan carries the dependent keys as payloads, and the rows equal those of the plan without the pass

#### Scenario: Keys that do not determine stay keys
- **WHEN** `MATCH (n) RETURN n.id, n.name, count(*)` runs over two tables sharing `id` values, and `RETURN a.name, b.name, count(*)` and `RETURN DISTINCT a.name, a.id` run
- **THEN** no key becomes a payload and the rows equal those of the plan without the pass

### Requirement: Masked closing builds rule
The built-in rule `MaskedClosingBuilds`, on by default and switched off by name, placed before `JoinOrder`, SHALL change no plan itself and SHALL make the join-order step's native costs, and the hash-join candidate gate, count the build of a qualifying join at its masked share. A join qualifies when it is an inner hash join on two node keys without SIP yet, its build is flattens and extensions over a plain scan of one key node, its probe is not a recursive extend, holds no expressions scan of an earlier query part and is selective as the SIP optimizer's probe-to-build rule requires, and the SIP optimizer's direction test picks probe-to-build (the probe cardinality is below the build's and not above it by the SIP ratio). Its cost SHALL subtract `max(0, (1 - s) * (C + 2 * B) - P)`, where `C` is the build's cost, `B` its flat key tuples, `P` the probe's flat key tuples and `s = min(1, P / D)` with `D` the domain of the scanned key node. Every other cost, the cardinalities, and the estimates attached to the final plan SHALL stay native's; `BatchAndByteJoinCost` and `SemiMaskedJoinCost` SHALL take precedence when switched on. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` and `disabled_optimizer_rules` lists and the session's rule names.

#### Scenario: Hand-checked credit
- **WHEN** the closing join of `MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t) WHERE p.firstName = "Ann" RETURN count(*)` probed by the filtered `p` side, with the build scanning the 1,000 persons `q` (cost 3,000, 2,000 key tuples) or the 300 tags `t` (cost 2,300), is costed with fixed statistics and a probe of 250 key tuples
- **THEN** native's cost 7,476 drops by `0.75 * 7,000 - 250` for the person build and by `(1/6) * 6,300 - 250` for the tag build, and the gate's credit equals the joined plan's credit

#### Scenario: A probe reading an earlier part keeps native's plan
- **WHEN** `MATCH (p:Person)-[:knows]->(q:Person) WHERE p.firstName = "Ann" OPTIONAL MATCH (p)<-[:commentHasCreator]-(c:Comment)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(q) RETURN count(*)` is optimized with fixed statistics with the rule on and off
- **THEN** the plan reads the first part through an expressions scan and both plans are equal

#### Scenario: One-key joins keep native's costs
- **WHEN** every enumerated plan of a filtered person-knows-person-interest-tag path is costed with and without the credit
- **THEN** every cost is equal

#### Scenario: The rule moves the selective side to the probe
- **WHEN** the tag cycle above is optimized with fixed statistics with the rule on and off
- **THEN** the plan without the rule is `HJ(p._ID,t._ID){E(p)S(t)}{E(t)E(q)Filter()S(p)}`, the rule's plan is `HJ(p._ID,t._ID){E(t)E(q)Filter()S(p)}{E(p)S(t)}`, and the rule's trace says join order counts probe-masked closing builds at their masked share

#### Scenario: Same rows with and without the rule
- **WHEN** a tag cycle, a filtered tag cycle and a filtered knows triangle run over an in-memory graph with the rule on and off
- **THEN** the rows are equal and not empty

### Requirement: To-one extensions rule
The built-in opt-in rule `ToOneExtensions`, placed before `FactorizationRewriter` and off by default, SHALL mark with the physical alternative `ToOne` a directed extension without pushed relationship predicates and without a degree form, whose read relationship properties are fixed-width, Boolean or internal IDs, and for which every scanned relationship table reaches at most one neighbour per bound node: the table declares `ONE` on the neighbour side, or the statement's planner statistics give its group in that direction a maximum degree of at most one (exact, from the CSR headers). At most one scanned table SHALL hold neighbours of one bound node table. A marked extension SHALL put the neighbour's internal ID and its relationship's properties in the bound group, add no flatten for the bound group, and print `toOne` in its `EXPLAIN` line. The rule SHALL not change the join order. Rows SHALL be unchanged. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: Foreign-key extensions are marked
- **WHEN** a creator extension over `postHasCreator|commentHasCreator` (degrees 0 and 1, declared `MANY_MANY`), a declared `MANY_ONE` extension and a `knows` extension are optimized with the rule
- **THEN** the first two print `toOne` and have no flatten of their bound group, and the `knows` extension keeps its flatten

#### Scenario: Same rows with and without the rule
- **WHEN** the queries of the relationship scan's to-one scenarios run with and without the rule at 1 and 4 workers
- **THEN** the rows are equal as multisets

### Requirement: To-one extension costs rule
The built-in opt-in rule `ToOneExtensionCosts`, placed before `JoinOrder` and off by default, SHALL change no plan itself and SHALL make the join-order step's native cost of an extension that `ToOneExtensions` would mark exclude its input cardinality (`child.cost + output` instead of `child.cost + child.card + output`): such an extension does not flatten per bound node. Cardinalities and the estimates attached to the final plan SHALL stay native's. The trace SHALL say that join order costs to-one extensions by their output. Rows SHALL be unchanged. The rule is selected like `ToOneExtensions`, and is separate from it because the cost change alone moves plans (the gate's measurements are recorded in the history).

#### Scenario: The forward creator plan wins
- **WHEN** `MATCH (c:Comment)-[:commentHasCreator]->(p:Person) RETURN min(c.length), max(c.length), min(p.age), max(p.age), count(*)` is optimized with fixed statistics with both rules
- **THEN** the plan scans `Comment` and extends forward to-one, and its rows equal the native plan's

### Requirement: Pass-through match merging rule
The built-in rule `MergePassThroughMatches`, placed before `JoinOrder`, on by default and switched off by name, SHALL rewrite the bound statement before planning, after the pass-through filter move and before short walk unrolling, so that two plain `MATCH` clauses become one clause holding both patterns (graphs merged as the binder merges consecutive clauses) and the `AND` of both predicates, the earlier first, when either (a) they are adjacent reading clauses of one query part, or (b) the first is the last reading clause of a part and the second the first reading clause of the next part, and the first part's `WITH` has no `DISTINCT`, aggregate, `ORDER BY`, `SKIP` or `LIMIT`, no predicate left, and projects only node and relationship variables and their properties; the merged part then takes the later part's projection. A pair SHALL stay apart when the later clause's predicate can raise an error (a function not declared error-free), and `OPTIONAL MATCH` clauses SHALL never merge. Merging repeats until no pair qualifies. Rows SHALL be equal as multisets; their order may differ. The trace SHALL say that plain `MATCH` clauses separated only by a `WITH` that passes rows and variables through are planned as one pattern. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` and `disabled_optimizer_rules` lists and the session's rule names.

#### Scenario: A split query plans as its one-clause form
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH * MATCH (b)-[:knows]->(c:Person) WHERE a.age > 30 AND c.age < 10 RETURN a.id, b.id, c.id`, a split whose `WITH *` predicate moves to the match, a chain split twice by `WITH a, b` and `WITH a, c`, and `MATCH (a:Person) WHERE a.age = 7 MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH (b)-[:livesIn]->(x:City) RETURN a.id, b.id, x.id` run over an in-memory graph with the rule at 1 and 4 workers
- **THEN** each plan equals the plan of the query written with one comma `MATCH` (up to the binder's unique-name counters), differs from the plan without the rule, and returns the rows of the plan without the rule as multisets

#### Scenario: A WITH that changes rows or values keeps the split
- **WHEN** a split through `WITH DISTINCT b`, `WITH b LIMIT 5`, `WITH b, a.age + 1 AS age` and `WITH b, count(*) AS n`, a later `WHERE 100 / b.age > 3`, and splits around `OPTIONAL MATCH` clauses run with and without the rule
- **THEN** each keeps the plan and the rows of the plan without the rule

#### Scenario: A variable the WITH dropped stays apart
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person)-[:livesIn]->(c:City) WITH a, b MATCH (b)-[:knows]->(c:Person) RETURN a.id, c.id` runs with and without the rule at 1 and 4 workers
- **THEN** the rows are equal as multisets

### Requirement: Short walk unrolling rule
The built-in rule `UnrollShortWalks`, placed before `JoinOrder`, on by default and switched off by name, SHALL rewrite, before join order, every recursive relationship of a `MATCH` clause that is a directed variable-length walk (not trail, acyclic, shortest, weighted or time-respecting) with equal lower and upper bounds between 1 and 4, without a node predicate, whose relationship predicate reads only the step relationship's properties, literals, parameters and scalar functions, and whose path and relationship nothing else reads, into a chain of that many plain relationships with the relationship's labels, joined by fresh intermediate nodes with the recursive node labels, each step's predicate pushed as the clause's predicate. Every other recursive relationship, ranges included, SHALL stay recursive. Rows SHALL be equal as multisets; their order may differ. The trace SHALL say that walks of 1 to 4 steps whose path is not read are planned as extension chains. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` and `disabled_optimizer_rules` lists and the session's rule names.

#### Scenario: Fixed-length walks become extension chains
- **WHEN** `MATCH p = (a:Account)-[:Transfer*2..2 (r, _ | WHERE r.amount >= 50)]->(b:Account) RETURN count(DISTINCT a)`, the same with `count(*)`, walks of every length 1 to 4, a backward walk with a null-tolerant predicate, walks over self loops and parallel edges, and an empty input run over an in-memory graph with the rule at 1 and 4 workers
- **THEN** no plan has a recursive extend, and each returns the rows of the recursive plan as multisets

#### Scenario: Other recursive forms stay recursive
- **WHEN** walks reading `length(p)`, `nodes(p)` or the relationship, `TRAIL` and `ACYCLIC` walks, `*2..3`, `*5..5`, a walk with a node predicate, an undirected walk and an `OPTIONAL MATCH` walk run with the rule
- **THEN** each plan keeps its recursive extend and returns the rows of the plan without the rule

### Requirement: Correlated key masks rule
The built-in rule `CorrelatedKeyMasks`, placed after `HashJoinSIPOptimizer`, on by default and switched off by name, SHALL give an inner hash join without SIP whose probe, below flattens and distincts, is an expressions scan of correlated keys, and whose every join key has a mask target on the build side, a probe-to-build mask with an accumulate of the probe, so the build's scan of the correlated node reads only the keyed nodes. It SHALL give an intersection without SIP whose probe, below flattens and distincts, is an expressions scan of correlated keys, and whose builds scan at least one of its key nodes, probe-to-build node-scan masks on those scans in the same way, as a selective probe would under `HashJoinSIPOptimizer`. It SHALL change no other join or intersection, and SHALL decline with a reason when no planning estimator exists. The trace SHALL say that the join or intersection masks probe-to-build from the correlated keys. Rows SHALL be unchanged. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` and `disabled_optimizer_rules` lists and the session's rule names.

#### Scenario: The keys of both legs mask their scans
- **WHEN** a tag's messages with their creators and two optional legs (likes and replies per message), counted per creator, run over an in-memory graph with and without the rule at 1 and 4 workers
- **THEN** the ruled plan has more node-scan mask targets than the plan without the rule, and the rows are equal

#### Scenario: A triangle leg masks its intersection's builds
- **WHEN** replies of a message found by key, with their creators, and an optional leg closing the triangle from the message's creator through `knows` to each reply's creator, are planned with an intersection and run with and without the rule at 1 and 4 workers
- **THEN** the native plan's intersection has no node-scan mask, the ruled plan's has one per key node, and the rows are equal

#### Scenario: A leg without matches keeps its outer rows
- **WHEN** an optional reply leg whose correlated messages have no replies runs with and without the rule
- **THEN** both return every outer message with a count of zero

### Requirement: Multi-table relationship counts rule
The built-in rule `MultiTableRelCounts`, on by default, switched off by name, placed before `ForeignJoinPushDownOptimizer`, SHALL rewrite the keyless aggregate that the "Direct relationship count" requirement turns into `COUNT_REL_TABLE`, a row count or a constant `SUM`, when its relationship spans several tables and every other condition of that requirement holds, into one `COUNT_REL_TABLE` over every table whose ends belong to the pattern's node tables, so the count is the sum of their edge counts. A relationship of one table SHALL be left to the native pass.

#### Scenario: Untyped and multi-label counts
- **WHEN** `count(*)` over `(s)-[p]->(o)`, `count(p)` over `(o)<-[p]-(s)`, `count(*)` over `(a:A)-[p]->(x)` and over `(x)-[:AB|BB]->(b:B)`, and `sum(2)` over `(s)-[p]->(o)` run with default options at 1 and 4 workers
- **THEN** each plans `COUNT_REL_TABLE` and returns the sum of the matching tables' live edge counts, times the constant for the sum, equal to the plan that enumerates the edges

#### Scenario: Other multi-table counts enumerate
- **WHEN** an undirected count, a count with a filter, a `count(DISTINCT o)` and a count per key over `(s)-[p]->(o)` run with default options, and `count(*)` over `(s)-[p]->(o)` with the rule switched off
- **THEN** none plans `COUNT_REL_TABLE` and every result equals the plan that enumerates the edges
