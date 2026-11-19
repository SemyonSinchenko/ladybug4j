# Spec Delta

## MODIFIED Requirements

### Requirement: Scan predicates with late materialization
A sequential node scan SHALL evaluate its scan predicates inside the scan: per batch it SHALL decode only the columns the predicates read, evaluate the predicates in increasing cost class (fixed-width comparisons and null tests before string predicates) and, within a class, in ascending estimated pass fraction (requirement "Scan predicate pass estimates"), ties in application order, and decode the other projected columns only at the surviving rows. A batch with no surviving row SHALL read no page of the other columns. The emitted chunk SHALL hold exactly the rows a scan without scan predicates followed by the same filters would keep, densely in ascending offset order, and the rows dropped SHALL be counted.

#### Scenario: Selective string predicate
- **WHEN** a scan of `Comment` carries the scan predicates `c.length > 1000` and `c.content CONTAINS 'World War II'`
- **THEN** the length test runs first, `content` is decoded only for rows whose length passes, and the result equals the result without scan predicates

#### Scenario: No row survives
- **WHEN** no row of a batch passes the scan predicates
- **THEN** no other projected column of that batch is decoded and no batch is emitted for it

#### Scenario: Selective predicate runs first
- **WHEN** a node scan carries two fixed-width scan predicates and the statistics estimate that the later-applied one keeps fewer rows
- **THEN** the scan evaluates the later-applied one first, `EXPLAIN` lists the scan predicates in that order, and the result equals the result in application order

## ADDED Requirements

### Requirement: Scan predicate pass estimates
The pass fraction that orders a scan's predicates SHALL be native's selectivity for the conjunct (`1/NDV` or `0.01` for equalities, the fraction of the column's `[min, max]` for an ordered comparison with a folded literal, `0.1` otherwise), evaluated with the node table's statistics for node properties and, for relationship properties, with the union of the relationship table's column chunk statistics over its stored directions, since native persists no relationship column statistics (integer, `DATE` and timestamp columns). Without statistics for a column, its conjuncts SHALL keep the fixed selectivity.

#### Scenario: Time window before amount threshold
- **WHEN** temporal `a01_window_sum_1pct` is mapped, whose extend owns `t.ts >= timestamp('2024-10-01 00:00:00')`, `t.ts < timestamp('2024-10-03 00:00:00')` and `t.amount * 1.08 > 10000`
- **THEN** the extend's `predicates=[...]` lists the two `t.ts` comparisons first and adjacent, `amount` is decoded only at relationships inside the window, and the result equals the result in application order

#### Scenario: Parameter bound
- **WHEN** an owned predicate compares a relationship property with a parameter
- **THEN** it is estimated at the fixed selectivity and keeps its application order among ties

### Requirement: One range per column
Ordered comparisons of one column with folded literals SHALL be estimated together, as the fraction of the column's `[min, max]` inside the intersection of their intervals, and SHALL run as adjacent stages in application order, so the column is decoded once.

#### Scenario: Two-sided window
- **WHEN** a scan carries `x >= 10` and `x < 20` over a column with range `[0, 100]`, and another fixed-width predicate estimated at `0.1`
- **THEN** the two comparisons are estimated together at `0.1`, run as adjacent stages, and `x` is decoded once per batch

### Requirement: Relationship property statistics stay physical
Relationship column statistics SHALL feed only the order of scan predicate stages. They SHALL NOT change logical cardinality estimates, join order or filter order, which follow native `v0.22.1`, whose planner has no relationship property statistics.

#### Scenario: Logical plan unchanged
- **WHEN** a query with filters over relationship properties is optimized with relationship column statistics present
- **THEN** its logical estimates and its filter order equal those computed without them
