## MODIFIED Requirements

### Requirement: Optimizer rule interface
Every optimizer step SHALL implement the one public rule interface of the `optimizer.spi` package: the passes of the default sequence, the built-in rules (listed by the scenario below, each on or off by default) and plugin rules. A rule SHALL have a unique name, an optional placement (required for a configured rule; a default-sequence pass runs where the sequence declares it) and a rewrite from plan root to plan root that reads only the plan and a read-only context (the bound statement, the statistics snapshot with its state, the optimization's planning cardinality estimator and the trace's reason lines; nothing reaching storage, native memory, execution state or another rule's state), and MUST NOT mutate its input. Whether a step is a native pass and its status SHALL be declared by the sequence, not by the rule. A rule that rewrites the bound statement before planning (`MergePassThroughMatches`, then `UnrollShortWalks`) SHALL do so through the planner's statement rewrite, applied by the optimizer when the configured sequence holds the rule, with the reference plan re-planned from the rewritten statement.

#### Scenario: Built-in rules are listed
- **WHEN** the built-in rules are listed
- **THEN** the list is `TimeRespectingOrderedSteps`, then `GeneratedTopK`, then `AggregateKeysByNodeId`, then `AggregateOptionalMatches`, then `CountExtendTrees`, then `AdaptiveConjunctOrder`, then `BatchFlatMatches`, then `DistinctRecursiveWalks`, then `WeightedRecursiveWalks`, then `DegreeCounts`, then `TopKBoundaryFlatten`, then `SpreadFanOut`, then `BatchAndByteJoinCost`, then `SemiMaskedJoinCost`, then `NotNullAndInequalityShares`, then `SeedDegreeEstimates`, then `DegreeMomentEstimates`, then `ClosureSampleEstimates`, then `NegatedEdgeDensity`, then `GreedyJoinOrderBound`, then `UncappedCorrelatedDomains`, then `MaskedCorrelatedDomains`, then `MaskedClosingBuilds`, then `ToOneExtensions`, then `ToOneExtensionCosts`, then `MergePassThroughMatches`, then `UnrollShortWalks`, then `CorrelatedKeyMasks`, then `MultiTableRelCounts`, each with its placement; `AggregateOptionalMatches`, `WeightedRecursiveWalks`, `TopKBoundaryFlatten`, `DegreeMomentEstimates`, `ClosureSampleEstimates`, `NegatedEdgeDensity`, `MaskedCorrelatedDomains`, `MaskedClosingBuilds`, `MergePassThroughMatches`, `UnrollShortWalks`, `CorrelatedKeyMasks` and `MultiTableRelCounts` are on by default and the others off; and no pass of the default sequence appears in it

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
- **THEN** the first's configured rule set is `AggregateOptionalMatches;WeightedRecursiveWalks;TopKBoundaryFlatten;DegreeMomentEstimates;ClosureSampleEstimates;NegatedEdgeDensity;MaskedCorrelatedDomains;MaskedClosingBuilds;MergePassThroughMatches;UnrollShortWalks;CorrelatedKeyMasks;MultiTableRelCounts`, the second's the same without `TopKBoundaryFlatten`, and the third's pass list equals the default sequence

#### Scenario: A rule switched on and off
- **WHEN** a database is opened with `TopKBoundaryFlatten` both switched on and switched off, or with an unknown name switched off
- **THEN** the open fails naming the rule, before any query runs

#### Scenario: Plugin rule through the public API
- **WHEN** a database is opened through the public API with one plugin rule that keeps every plan, with one that throws, and with one named `FilterPushDownOptimizer`
- **THEN** the first runs queries normally, the second fails the query naming the rule as a user rule, and the third fails the open with `INVALID_ARGUMENT`

#### Scenario: Discovery is off by default
- **WHEN** the class path declares a rule provider and a database is opened with default options, then with `discover_plugins` set to `true`
- **THEN** the first never runs the provider's rule, and the second runs it after the explicitly registered rules

### Requirement: Degree-moment join-order estimates
The built-in rule `DegreeMomentEstimates`, placed before `JoinOrder`, on by default and switched off by name, SHALL change no plan itself, SHALL make statistics collection add the degree moments of every node table a statement binds and the seed degrees of every pattern node of one node table that its match clause filters by equality conjuncts of a property and a literal (a string column with a string literal, or an `INT64` or `SERIAL` column with an integer literal), when that table has at most 2^20 rows and the conjuncts match between 1 and 64 visible nodes: their count and their summed degree per stored direction of each relationship group of the table. It SHALL also make the join-order step cost its candidate plans, under whichever join-order cost profile runs, through an estimator that shares the planning estimator's statistics, node domains and outer cardinalities and differs only as follows, where the correlation of two sets of slots of one node table is `nodes * sum of products / (sum of the first's degrees * sum of the second's)`. An extension whose bound node was reached by an extension in its input plan, or otherwise left by one there, SHALL multiply its rate by the correlation of that earlier extension's slots with its own departure slots. A hash join on one node key SHALL multiply native's output, and its candidate cost, by the correlation of the key's slots on the build and the probe side. Planning SHALL keep the flatten of an extension's bound group, so the extension starts from, and is charged, the rows of every group flattened below it, and a flat bound group carries no multiplier of its own. An extension from a seeded node below filters that apply all of the seed's conjuncts SHALL take the seed's summed degree of its slots over its node count as its rate, without the arrival correlation. A filter directly over a full node scan SHALL add the scan's domain, the rows the filter reads, to the cost, unless one of its conjuncts equates a property of the scanned node to a literal or parameter and that property is the primary key with a usable index or has a usable secondary index, so that filter pushdown turns the scan into an index seek; an inner hash join whose build holds a filter or an index scan, or whose probe cardinality over `SIP_RATIO` exceeds the build's, SHALL deduct from each such filtered scan of a key node on its probe side what exceeds the build's flat key tuples, the rows a build-to-probe mask leaves it. The cardinalities the lookup-join gate compares SHALL be estimated without the kept flattens. A recursive extension between one node table SHALL estimate walks: per length `k` within its bounds the one-hop rate (the seed rate when `SeedDegreeEstimates` applies) times `r^(k - 1)`, `r` the arrival-weighted departure degree from the moments less one for both directions, plus one when the lower bound is 0, at most native's cap of the relationship count times the recursive pattern factor. Each correction SHALL be one when the node table has no moments, the key spans several node tables or a slot has no moments. Correlated-domain rectification and the cardinalities and costs attached to the final plan SHALL stay native's. A statement whose moment pass the memory budget or a governor limit denies SHALL be planned as over a node table without moments. The rule is switched off through the engine option `optimizer.disabledRules`, the Python `disabled_optimizer_rules` list and the session's switched-off rule names.

#### Scenario: Hand-checked corrections
- **WHEN** a two-hop `knows` chain, every enumerated plan of `MATCH (p:Person)-[:knows]->(q:Person)<-[:commentHasCreator]-(c:Comment)` and `knows` recursive extensions from 1,000 scanned persons are estimated with fixed statistics (5,000 `knows` rows over 1,000 persons, slot sums 5,000, `knows` backward-forward correlation 2, backward-creator correlation 3) with and without the correction
- **THEN** the chain is 25,000 natively and 50,000 corrected; every plan of the pattern is 25,000 natively and 75,000 corrected, the hash join on `q` three times native's; and the walks are 1,000,000 natively and 55,000 corrected for `*1..2` forward, 200,000 for `*1..2` both ways, 201,000 for `*0..2` both ways and 500,000,000, the cap, for `*1..10` forward

#### Scenario: Native estimates without moments
- **WHEN** the plans of a pattern are estimated by a corrected estimator over statistics without moments, and by an estimator with moments and the correction off
- **THEN** every estimate equals the planning estimator's

#### Scenario: The rule changes a plan and native estimates keep native's
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) WHERE a.firstName = "Bo" AND c.lastName = "Ann" RETURN a.ID, c.ID` is optimized with fixed statistics whose `knows` backward-forward correlation is 20, with and without the rule
- **THEN** the plan without it is `HJ(a._ID){E(a)E(b)Filter()S(c)}{Filter()S(a)}`, the rule's plan is `HJ(b._ID){E(b)Filter()S(a)}{E(b)Filter()S(c)}`, and the rule's trace says join-order estimates weight nodes reached through relationships by degree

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
The built-in rule `ClosureSampleEstimates`, placed before `JoinOrder`, on by default and switched off by name, SHALL change no plan itself, SHALL make statistics collection add a sampled count for every cycle shape of a statement (a simple cycle of at most six directed, non-recursive relationships of one relationship group each over nodes of one table each, keyed by its node tables, relationship groups and directions up to rotation and reflection), and SHALL make the join-order step cost its candidate plans, under whichever join-order cost profile runs, through an estimator that shares the planning estimator's statistics and differs only as follows, where a cycle's closure ratio is its count over its independence estimate (the product of its relationship row counts over the product of its node cardinalities). A hash join on several node keys SHALL multiply native's output, and its candidate cost, by the closure ratio of each cycle it closes, the cycle of key `j` being the shortest path from the first key to key `j` through the probe side's extensions and back through the build side's; a cycle without a count contributes one. An intersect whose closing cycles all have counts SHALL estimate the probe times the product of its build rates, a build's rate being its rows over the domain of its key, where under planning estimates a build's rows are its cardinality times the multiplier of the intersected node's group (an extension keeps its input cardinality there and carries its rate in that multiplier), over the intersected node's domain to the power of the build count less one, times their closure ratios, at most the probe times its smallest build rate; otherwise it SHALL keep native's estimate. The cardinalities and costs attached to the final plan SHALL stay native's. A cycle whose sample the memory budget or a governor limit denies SHALL contribute no count to that statement. The rule is switched off through the engine option `optimizer.disabledRules`, the Python `disabled_optimizer_rules` list and the session's switched-off rule names.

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

#### Scenario: The rule changes a plan and native estimates keep native's
- **WHEN** `MATCH (c:Comment)-[:commentHasCreator]->(p:Person), (c)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(p), (p)-[:hasInterest]->(t:Tag) WHERE t.name = "x" RETURN c.ID` is optimized with the fixed statistics and a reply-cycle count of 2,000, with and without the rule
- **THEN** the plan without it is `HJ(c._ID){S(c)}{HJ(m._ID,p._ID){E(m)S(p)}{E(m)E(c)E(p)Filter()S(t)}}`, the rule's plan is `HJ(m._ID,p._ID){E(m)S(p)}{HJ(c._ID){S(c)}{E(m)E(c)E(p)Filter()S(t)}}`, and the rule's trace says join-order estimates scale joins closing cycles by sampled cycle counts

#### Scenario: Same rows with and without the correction
- **WHEN** triangles with and without filters and a tag join, a `knows` square and a shared-interest `knows` cycle run over an in-memory graph without the rule and with it at cycle counts 1 and 1e9
- **THEN** the rows are equal

### Requirement: Negated edge density
The built-in rule `NegatedEdgeDensity`, placed before `JoinOrder`, on by default and switched off by name, SHALL change no plan itself and SHALL make the join-order step's estimates give a filter `NOT(mark)` whose mark join's build is one extension without pushed predicates between the join's two key nodes over a node scan (below projections and flattens) the share `1 - extensionRate / n`, clamped to `[0, 1]`, of its input, with `extensionRate` native's rate of that extension and `n` the summed cardinality of its neighbour node's tables, instead of native's 0.1 for a predicate without statistics. Every other filter, the costs, and the estimates attached to the final plan SHALL stay native's. The join-order trace SHALL say that join-order estimates keep one minus a negated edge's pair density. Rows SHALL be unchanged. The rule is switched off through the engine option `optimizer.disabledRules` (`NegatedEdgeDensity`), the Python `disabled_optimizer_rules` list and the session's switched-off rule names.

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
