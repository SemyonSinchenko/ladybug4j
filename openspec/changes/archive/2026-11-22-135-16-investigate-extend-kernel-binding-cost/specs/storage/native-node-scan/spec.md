## ADDED Requirements

### Requirement: Extend owns its predicates behind their guards
An extend SHALL own every conjunct of the filters directly above it that reads only its relationship properties, literals and parameters, `CASE` expressions over them included, except one over a slot of a nested or ID layout, which stays in its filter. The extend evaluates its owned predicates on every batch, their filters are not mapped, and `EXPLAIN` lists them on the extend as `predicates=[...]`.

#### Scenario: Filter over an extend disappears
- **WHEN** `MATCH (a:F)-[e:E]->(b:G) WHERE e.weight < 100 RETURN count(*)` is mapped
- **THEN** the physical plan has no filter between the extend and the aggregate, the extend lists `predicates=[...]` with the comparison, and the count equals the count with the filter applied above the extend

#### Scenario: A CASE score is owned
- **WHEN** temporal `a08_window_case_score_filter` is mapped
- **THEN** the extend owns the two timestamp comparisons and the `CASE ... END >= 2` conjunct, and the result equals native's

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
- **WHEN** the chain above an extend applies `e.w > a.id`, which reads the bound node, before `1000 / e.w > 1` and then the error-free `e.x > 10.0`
- **THEN** both `e.w > a.id` and the division stay in their filters, the extend owns `e.x > 10.0`, and the rows equal the filters' alone

### Requirement: Generated evaluation of owned extend predicates
In the eager, tiered and adaptive code generation modes, each owned predicate stage of an extend SHALL be lowered by the kernel emitter to one fused stage and bound once per worker; interpreted mode SHALL evaluate the build-time kernels. A stage the emitter cannot generate SHALL fall back to its interpreted evaluator with its reason in the code generation report. Both paths SHALL keep the same rows, validity, counters and errors, and the extend SHALL stay a visible operator.

#### Scenario: Generated and interpreted extend predicates agree
- **WHEN** an extend owns error-free and raising predicate stages over a graph with hubs at and around the batch capacity, null properties and failing rows behind false and null guards
- **THEN** the interpreted, eager and adaptive modes return the same rows and, where a kept row fails, the same error at the same node and row

#### Scenario: Eager mode binds one kernel per owned stage
- **WHEN** a query whose extend owns two predicate stages is prepared in eager mode
- **THEN** the code generation report lists both stages under the extend as generated, and interpreted mode binds none

#### Scenario: No allocation per window
- **WHEN** a warm eager execution evaluates owned predicates through generated kernels
- **THEN** its worker allocates at most the batch shell budget per operator per served bound node and no native buffer per batch

## REMOVED Requirements

### Requirement: Extend owns its error-free predicates
**Reason**: Change 135.16 lets an extend own conjuncts that may raise, behind their guards (change 135.15 design D2.3), so the scenario "A filter that may raise stays" no longer holds.
**Migration**: Replaced by the added requirements "Extend owns its predicates behind their guards" and "Extend predicates that may raise stay behind their guards".
