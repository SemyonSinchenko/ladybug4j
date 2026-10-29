# Spec Delta

## ADDED Requirements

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
- **THEN** a filter for it is placed directly above that part's projection and below the next part's operators

### Requirement: Correlated matches join on shared node IDs
When a reading clause is planned over a non-empty previous plan, predicates that depend only on the new clause's variables SHALL be pushed into the new query graph, and the others pulled up as filters after the join. If the new graph binds node internal IDs that the previous plan already projects, the graph SHALL be planned in a new context and joined with the previous plan by an inner hash join on those IDs. Otherwise it SHALL be joined by a cross product.

#### Scenario: Correlated node
- **WHEN** a hand-built two-part query projects node `a` in its first part and matches `(a)-[:knows]->(c:Person)` in its second
- **THEN** the second part's graph is planned in a new context and joined to the previous plan by an inner hash join on `a`'s internal ID

#### Scenario: Pulled-up predicate
- **WHEN** a second-part predicate references a variable that only the previous plan projects
- **THEN** it is evaluated by a filter above the join, not inside the new graph's plan

### Requirement: Planning context isolation
Planning a query-graph collection in a new context SHALL save the current join-order enumeration context, plan with an empty one, and restore the saved context afterwards, as native `planQueryGraphCollectionInNewContext` does. Planning in a new context MUST NOT add or remove subgraph plans of the enclosing context.

#### Scenario: Enclosing context restored
- **WHEN** a part is planned in a new context while the enclosing context holds subgraph plans
- **THEN** after the nested planning the enclosing context holds exactly the plans it held before

### Requirement: Regular queries plan as a list of single queries
The planner SHALL plan every single query of a regular query. A regular query with more than one single query SHALL then fail with the unsupported-plan diagnostic naming `UNION`, before any plan is returned.

#### Scenario: Hand-built union
- **WHEN** a bound regular query with two single-part single queries is planned
- **THEN** planning fails with `LBJ-planner-unsupported-plans` naming `UNION`, and no plan is observable
