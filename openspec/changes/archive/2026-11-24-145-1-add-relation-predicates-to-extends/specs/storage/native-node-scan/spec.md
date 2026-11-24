## MODIFIED Requirements

### Requirement: Extend owns its predicates behind their guards
An extend SHALL own every conjunct of the filters directly above it that reads at least one of its relationship properties and otherwise only literals, parameters and bound-side values, `CASE` expressions over them included, except one over a slot or value of a nested or ID layout, which stays in its filter. A bound-side value is a property in scope of the extend in a group other than its own that is flat or single-state there: one value per served parent, such as a property of the bound node or of an earlier relationship or node flattened on the bound side. A conjunct that reads a property of an unflat group other than the extend's own, such as a sibling extend's relationships, stays in its filter. The extend evaluates its owned predicates on every batch, their filters are not mapped, and `EXPLAIN` lists them on the extend as `predicates=[...]`.

#### Scenario: Filter over an extend disappears
- **WHEN** `MATCH (a:F)-[e:E]->(b:G) WHERE e.weight < 100 RETURN count(*)` is mapped
- **THEN** the physical plan has no filter between the extend and the aggregate, the extend lists `predicates=[...]` with the comparison, and the count equals the count with the filter applied above the extend

#### Scenario: A CASE score is owned
- **WHEN** temporal `a08_window_case_score_filter` is mapped
- **THEN** the extend owns the two timestamp comparisons and the `CASE ... END >= 2` conjunct, and the result equals native's

#### Scenario: A relation predicate over the bound node is owned
- **WHEN** temporal `a05_velocity_7d` (`t.ts - a.createdAt < INTERVAL('7 days')`) is mapped
- **THEN** no filter stays above the extend, the extend lists the comparison in `predicates=[...]`, and the counts equal those of the filter applied above the extend

#### Scenario: A flat earlier relationship is a bound-side value
- **WHEN** a chain `(a)-[t1]->(b)-[t2]->(c)` is planned with `t1`'s group flattened before `t2` extends from `b`, under `t2.w > t1.w`
- **THEN** the extend of `t2` owns the conjunct, and the rows equal the unfused plan's

#### Scenario: A sibling extend's list is not a bound-side value
- **WHEN** temporal `b01_relay_pair` is mapped, whose plan extends `t1` and `t2` from the same bound node
- **THEN** the conjuncts that relate `t1` and `t2` stay in filters, and the result is unchanged

### Requirement: Extend predicates that may raise stay behind their guards
A conjunct that may raise SHALL be owned by an extend only when every conjunct of its filter chain that precedes it in application order is owned, and SHALL be evaluated after them, on the rows they kept (requirement "Scan predicates keep conjuncts that may raise behind their guards"). Results, row counts after the extend and errors SHALL equal the unfused plan's, except that the reported row is a position of the extend's decoded window.

#### Scenario: A guard and the division it guards are both owned
- **WHEN** `MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE s.classYear > 2000 AND s.classYear / 0 > 1 RETURN a.ID` is mapped
- **THEN** no filter stays, the extend lists `predicates=[GREATER_THAN(s.classYear,2000), GREATER_THAN(/(s.classYear,0),1)]` in that order, and the division is evaluated only at relationships whose `classYear` exceeds 2000

#### Scenario: A false or null guard keeps a failing conjunct from raising
- **WHEN** an extend owns `e.x > 0.0` and then `1000 / e.w > 1`, and every relationship with `e.w = 0` has `e.x` null or negative
- **THEN** the query returns the rows of the filters alone and raises no error

#### Scenario: A failure at a kept row raises the unfused error
- **WHEN** an extend owns `e.x IS NULL` and then `e.w * 1000000000000000 > 5`, and a relationship with a null `e.x` has `e.w = 10000000`
- **THEN** the query fails with the overflow message the unfused filters raise, and no batch of the extend is published

#### Scenario: A guard the extend cannot take keeps the conjunct that may raise in its filter
- **WHEN** the chain above an extend applies `CASE WHEN id(e) <> id(a) THEN e.w ELSE 0 END > 0`, which reads values of an ID layout that the extend cannot own, before `1000 / e.w > 1` and then the error-free `e.x > 10.0`
- **THEN** both that conjunct and the division stay in their filters, the extend owns `e.x > 10.0`, and the rows equal the filters' alone

#### Scenario: A bound-side guard is owned with the division it guards
- **WHEN** the chain above an extend applies `e.w > a.id`, which reads the bound node, before `1000 / e.w > 1`
- **THEN** the extend owns both in that order, the division is evaluated only at relationships whose `w` exceeds their bound node's `id`, so no relationship with `w = 0` raises, and the rows equal the filters' alone

### Requirement: Generated evaluation of owned extend predicates
In the eager, tiered and adaptive code generation modes, each owned predicate stage of an extend SHALL be lowered by the kernel emitter to one fused stage and bound once per worker; interpreted mode SHALL evaluate the build-time kernels. A stage that reads bound-side values SHALL take them as flat inputs and be evaluated over the rows of one served parent at a time, with that parent's values, in both modes, without copying a bound-side value per row. A stage the emitter cannot generate SHALL fall back to its interpreted evaluator with its reason in the code generation report. Both paths SHALL keep the same rows, validity, counters and errors, and the extend SHALL stay a visible operator.

#### Scenario: Generated and interpreted extend predicates agree
- **WHEN** an extend owns error-free and raising predicate stages over a graph with hubs at and around the batch capacity, null properties and failing rows behind false and null guards
- **THEN** the interpreted, eager and adaptive modes return the same rows and, where a kept row fails, the same error at the same node and row

#### Scenario: Bound-side stages agree across modes
- **WHEN** an extend owns stages that read bound-node properties, with null bound values, bound nodes without relationships, hubs above the batch capacity whose relationships span windows, and windows shared by many low-degree parents, in both directions
- **THEN** the interpreted, eager and adaptive modes return the rows of the unfused plan and, where a kept row fails, the same error at the same node and row

#### Scenario: Eager mode binds one kernel per owned stage
- **WHEN** a query whose extend owns two predicate stages is prepared in eager mode
- **THEN** the code generation report lists both stages under the extend as generated, and interpreted mode binds none

#### Scenario: No allocation per window
- **WHEN** a warm eager or interpreted execution evaluates owned predicates, bound-side stages included
- **THEN** its worker allocates at most the batch shell budget per operator per served bound node and no native buffer per batch
