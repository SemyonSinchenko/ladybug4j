## MODIFIED Requirements

### Requirement: Optimizer rule interface
An optimizer rule SHALL have a unique name, a placement and a rewrite from plan root to plan root that reads only the plan and a read-only context (the statistics snapshot, the bound statement and the trace's reason lines; nothing reaching storage, native memory, execution state or another rule's state), and MUST NOT mutate its input. Built-in opt-in rules (listed by the scenario below) and user rules use it; default-sequence passes are not rules.

#### Scenario: Opt-in rules are listed
- **WHEN** the built-in opt-in rules are listed
- **THEN** the list is `TimeRespectingOrderedSteps`, then `GeneratedTopK`, then `AggregateKeysByNodeId`, then `CountExtendTrees`, each with its placement, and no pass of the default sequence appears in it

#### Scenario: A rule cannot reach storage
- **WHEN** the rule context type is inspected by the architecture test
- **THEN** it exposes no storage, memory, governor or execution type

## ADDED Requirements

### Requirement: Aggregate keys by node ID rule
The built-in opt-in rule `AggregateKeysByNodeId`, placed before `RemoveUnnecessaryJoinOptimizer`, SHALL rewrite a grouped aggregate without payloads over a projection whose keys include `STRING` properties of a single-table node that is never null and that no primary-key lookup join supplies: it groups by the node's internal ID instead and joins the node table once per group for those keys. Rows SHALL equal those without the rule; the trace SHALL name the nodes.

#### Scenario: A repeated name is regrouped
- **WHEN** `MATCH (p:Person)-[:Likes]->(m:Post) RETURN p.name, count(*), count(m.score), sum(m.score), min(m.score), max(m.id)` runs with the rule enabled over people whose names repeat and are sometimes null, at 1 and 4 workers
- **THEN** the trace lists the rule as changed with a reason line beginning `grouped by the internal IDs of`, and the rows equal those without the rule

#### Scenario: Other keys and aggregates are left alone
- **WHEN** a query is grouped by an `INT64` property, or by a `STRING` property that is not a primary key with a distinct count or a floating sum
- **THEN** the trace lists the rule as unchanged

### Requirement: Aggregate keys by node ID merges
When every key the rule replaces is its node's primary key, the aggregates SHALL stay as they are. Otherwise the rule SHALL apply only when every aggregate is `COUNT_STAR`, a non-distinct `COUNT`, a non-distinct integer `SUM`, `MIN` or `MAX`, and SHALL aggregate again by the original keys: counts and sums summed, minima and maxima merged, counts cast back to `INT64`.

#### Scenario: A primary key keeps its groups
- **WHEN** a query grouped by a `STRING` primary key with a distinct count and a floating sum runs with the rule enabled
- **THEN** the reason line says the rule read the primary keys, and the rows equal those without the rule

### Requirement: Count extend trees rule
The built-in opt-in rule `CountExtendTrees`, placed before `ForeignJoinPushDownOptimizer`, SHALL rewrite a keyless non-distinct `COUNT(*)` over the extend-chain inputs of `CountRelTableOptimizer` and left joins of one-relationship `OPTIONAL MATCH`es, whose single-label one-direction extensions form a tree with a node of three or more extensions, into a `COUNT_EXTEND_CHAIN` of tree hops rooted at the first node with the most. The trace SHALL name the tree or the declining condition.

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
