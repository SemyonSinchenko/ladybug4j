## MODIFIED Requirements

### Requirement: Scan predicates that keep most rows are sampled
A worker's node scan SHALL stop applying its scan predicates once the rows its sampled batches kept exceed half of their input, decode the whole projection for the other batches, and still sample every sixteenth batch; the filters above apply every predicate either way. An extend's owned predicates (requirement "Extend owns its error-free predicates") SHALL be applied to every batch, because no filter applies them again.

#### Scenario: Unselective predicate
- **WHEN** a node scan predicate keeps nine of every ten rows
- **THEN** after the first batch the scan applies it to one batch in sixteen, and the query's result is unchanged

#### Scenario: Unselective owned predicate
- **WHEN** an extend's owned predicate keeps nine of every ten relationships
- **THEN** the extend applies it to every batch, and the query's result equals the unfused plan's

### Requirement: Scan predicates never change errors
Only conjuncts that read the scan's own output and cannot raise an error SHALL become scan predicates, taken from the filters directly above the scan in application order up to the first filter whose conjunct may raise. Every filter above a node scan SHALL remain in the plan and apply its conjunct; above an extend, the filters whose conjuncts the extend owns SHALL be removed and every other filter SHALL remain. `EXPLAIN` SHALL list the scan predicates on the scan in evaluation order.

#### Scenario: Filter that may raise blocks later predicates
- **WHEN** a filter whose conjunct may raise sits between the scan and a filter with an error-free conjunct
- **THEN** the later conjunct is not a scan predicate, and the query reports the same first error as without scan predicates

## ADDED Requirements

### Requirement: Extend owns its error-free predicates
The physical mapper SHALL make the scan predicates it takes for an extend the extend's owned predicates: the extend evaluates them on every batch, the filters that applied those conjuncts are not mapped, and `EXPLAIN` lists them on the extend as `predicates=[...]`. A conjunct the extend's scan does not take (a slot of a nested or ID layout) SHALL stay in its filter. Results, row counts after the extend and errors SHALL equal the unfused plan's.

#### Scenario: Filter over an extend disappears
- **WHEN** `MATCH (a:F)-[e:E]->(b:G) WHERE e.weight < 100 RETURN count(*)` is mapped
- **THEN** the physical plan has no filter between the extend and the aggregate, the extend lists `predicates=[...]` with the comparison, and the count equals the count with the filter applied above the extend

#### Scenario: A filter that may raise stays
- **WHEN** the filter applied nearest an extend has the conjunct `s.classYear / 0 > 1` and the filter above it `s.classYear > 2000`
- **THEN** both filters stay, the extend owns no predicate, and the query reports the same error as the unfused plan
