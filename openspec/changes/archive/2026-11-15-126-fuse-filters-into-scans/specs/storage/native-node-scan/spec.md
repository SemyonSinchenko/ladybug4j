# Spec Delta

## ADDED Requirements

### Requirement: Scan predicates with late materialization
A sequential node scan SHALL evaluate its scan predicates inside the scan: per batch it SHALL decode only the columns the predicates read, evaluate the predicates in increasing cost class (fixed-width comparisons and null tests before string predicates), and decode the other projected columns only at the surviving rows. A batch with no surviving row SHALL read no page of the other columns. The emitted chunk SHALL hold exactly the rows a scan without scan predicates followed by the same filters would keep, densely in ascending offset order, and the rows dropped SHALL be counted.

#### Scenario: Selective string predicate
- **WHEN** a scan of `Comment` carries the scan predicates `c.length > 1000` and `c.content CONTAINS 'World War II'`
- **THEN** the length test runs first, `content` is decoded only for rows whose length passes, and the result equals the result without scan predicates

#### Scenario: No row survives
- **WHEN** no row of a batch passes the scan predicates
- **THEN** no other projected column of that batch is decoded and no batch is emitted for it

### Requirement: Scan predicates that keep most rows are sampled
A worker's scan SHALL stop applying its scan predicates once the rows its sampled batches kept exceed half of their input, decode the whole projection for the other batches, and still sample every sixteenth batch; the filters above apply every predicate either way.

#### Scenario: Unselective predicate
- **WHEN** a scan predicate keeps nine of every ten rows
- **THEN** after the first batch the scan applies it to one batch in sixteen, and the query's result is unchanged

### Requirement: Relationship scan predicates
An extend's rel scan SHALL evaluate scan predicates over its projected relationship properties the same way: the predicate columns decode first, failing rows are dropped with their neighbor IDs, a bound parent left without rows is not served, the other columns decode only at the survivors, and no empty batch is published while parents remain.

#### Scenario: Parent whose relationships all fail
- **WHEN** every relationship of one bound node fails the scan predicates and other bound nodes have passing relationships
- **THEN** the batch's packed slices do not list that node, and the emitted rows equal an unfiltered extend followed by the same filter

### Requirement: Scan predicates never change errors
Only conjuncts that read the scan's own output and cannot raise an error SHALL become scan predicates, taken from the filters directly above the scan in application order up to the first filter whose conjunct may raise. Every filter SHALL remain in the plan and apply its conjunct, and `EXPLAIN` SHALL list the scan predicates on the scan in evaluation order.

#### Scenario: Filter that may raise blocks later predicates
- **WHEN** a filter whose conjunct may raise sits between the scan and a filter with an error-free conjunct
- **THEN** the later conjunct is not a scan predicate, and the query reports the same first error as without scan predicates
