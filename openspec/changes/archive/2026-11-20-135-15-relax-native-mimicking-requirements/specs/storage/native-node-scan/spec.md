## MODIFIED Requirements

### Requirement: Scan predicates that keep most rows are sampled
A node scan SHALL handle its scan predicates in one of two ways. Either the filters above it stay in the plan and apply every conjunct again, and the scan follows a documented sampling policy; or the scan owns its error-free predicates the way an extend does (requirement "Extend owns its error-free predicates"): the filters that applied those conjuncts are not mapped, `EXPLAIN` lists them on the scan, and the scan applies them to every batch. The default sampling policy SHALL be: a worker's node scan stops applying its scan predicates once the rows its sampled batches kept exceed half of their input, decodes the whole projection for the other batches, and still samples every sixteenth batch. These thresholds are policy defaults, not fixed constants; a change MAY replace them when its design records the measurement behind the new values. Predicates that a scan or an extend owns SHALL be applied to every batch, because no filter applies them again.

#### Scenario: Unselective predicate
- **WHEN** a node scan predicate that the filters above apply again keeps nine of every ten rows, under the default sampling policy
- **THEN** after the first batch the scan applies it to one batch in sixteen, and the query's result is unchanged

#### Scenario: Unselective owned predicate
- **WHEN** an extend's owned predicate keeps nine of every ten relationships
- **THEN** the extend applies it to every batch, and the query's result equals the unfused plan's

#### Scenario: Owned node scan predicate
- **WHEN** a node scan owns an error-free predicate that keeps nine of every ten rows
- **THEN** no filter above the scan applies that conjunct, the scan applies it to every batch, `EXPLAIN` lists it on the scan, and the query's result equals the unfused plan's

### Requirement: Scan predicate pass estimates
The pass fraction that orders a scan's predicates SHALL come from one documented estimate that is deterministic for a plan and its statistics. The default estimate SHALL be native's selectivity for the conjunct (`1/NDV` or `0.01` for equalities, the fraction of the column's `[min, max]` for an ordered comparison with a folded literal, `0.1` otherwise), evaluated with the node table's statistics for node properties and, for relationship properties, with the union of the relationship table's column chunk statistics over its stored directions (integer, `DATE` and timestamp columns). A change MAY replace the estimate when its design records why; the estimate MAY then differ from native's logical selectivity. Without statistics for a column, its conjuncts SHALL keep the estimate's fixed selectivity. The stage order SHALL never change a query's results, and SHALL change its errors only as requirement "Scan predicates keep conjuncts that may raise behind their guards" permits.

#### Scenario: Time window before amount threshold
- **WHEN** temporal `a01_window_sum_1pct` is mapped, whose extend owns `t.ts >= timestamp('2024-10-01 00:00:00')`, `t.ts < timestamp('2024-10-03 00:00:00')` and `t.amount * 1.08 > 10000`
- **THEN** the extend's `predicates=[...]` lists the two `t.ts` comparisons first and adjacent, `amount` is decoded only at relationships inside the window, and the result equals the result in application order

#### Scenario: Parameter bound
- **WHEN** an owned predicate compares a relationship property with a parameter
- **THEN** it is estimated at the fixed selectivity and keeps its application order among ties

### Requirement: Relationship property statistics stay physical
Relationship column statistics SHALL feed the order of scan predicate stages. They MAY also feed logical cardinality estimates, join order and filter order, which native `v0.22.1` computes without relationship property statistics; a change that uses them there SHALL record that use in its design. A plan that differs from native's because of relationship column statistics SHALL be shown by `EXPLAIN` with the estimates that chose it, and SHALL return the same results as the plan computed without them. Until such a change, logical estimates, join order and filter order SHALL be computed without relationship column statistics.

#### Scenario: Logical plan unchanged
- **WHEN** a query with filters over relationship properties is optimized with relationship column statistics present, and no change has recorded their use in logical planning
- **THEN** its logical estimates and its filter order equal those computed without them

#### Scenario: Plan changed by relationship statistics
- **WHEN** a recorded use of relationship column statistics gives a query a join order or filter order that differs from native's
- **THEN** `EXPLAIN` shows that order with the estimates that chose it, and the query returns the same rows as the plan computed without the statistics

### Requirement: Scan predicates with late materialization
A sequential node scan SHALL evaluate its scan predicates inside the scan: per batch it SHALL decode only the columns the predicates read, evaluate the predicates in increasing cost class (fixed-width comparisons and null tests before string predicates) and, within a class, in ascending estimated pass fraction (requirement "Scan predicate pass estimates"), ties in application order, except that a scan predicate that may raise SHALL be evaluated after every scan predicate that precedes it in application order (requirement "Scan predicates keep conjuncts that may raise behind their guards"), and decode the other projected columns only at the surviving rows. A batch with no surviving row SHALL read no page of the other columns. The emitted chunk SHALL hold exactly the rows a scan without scan predicates followed by the same filters would keep, densely in ascending offset order, and the rows dropped SHALL be counted.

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

### Requirement: Scan predicates keep conjuncts that may raise behind their guards
Only conjuncts that read the scan's own output SHALL become scan predicates, taken from the filters directly above the scan. A node scan or an extend MAY take conjuncts that may raise an error, under the optimizer requirement "Only error-free conjuncts move": a conjunct that may raise SHALL become a scan predicate only together with every conjunct of the chain that precedes it in application order, and SHALL be evaluated after them. Taking only error-free conjuncts conforms to this requirement.

Inside a scan, the scan predicates SHALL be evaluated as successive stages with short-circuit semantics: a later stage sees only the rows that the earlier stages kept. For one plan and one input, every backend (the row reference evaluator, the interpreted kernels and the fused stages) SHALL fail on the same queries with the same error; the row reference evaluator defines which node and row are reported. Scan predicates SHALL NOT make a conjunct that may raise fail at a row where the filters alone, applied in application order, would not evaluate it.

A filter whose conjuncts a node scan only samples SHALL remain in the plan and apply its conjunct; a filter whose conjuncts a node scan or an extend owns SHALL be removed; every other filter SHALL remain. `EXPLAIN` SHALL list the scan predicates on the scan in evaluation order.

#### Scenario: A guard and the conjunct it guards are both owned
- **WHEN** one `WHERE` over a scanned table holds `a.y > 0` and then `a.x / a.y > 1`, and the scan owns both
- **THEN** the division raises only at rows where `a.y > 0` holds, so a row with `a.y = 0` raises no error, and the rows returned equal those of the filters alone

#### Scenario: A conjunct that may raise is not taken without its guard
- **WHEN** a conjunct that may raise follows, in application order, a conjunct that the scan cannot take
- **THEN** the conjunct that may raise is not a scan predicate, its filter stays above the scan, and the query fails or succeeds exactly as with the filters alone

#### Scenario: A conjunct that may raise stays behind an earlier operator
- **WHEN** `MATCH (a:F) WHERE a.y > 0 WITH a WHERE a.x / a.y > 1 RETURN a.x` is planned, with `a.y > 0` applied in a filter below the `WITH` projection
- **THEN** no scan predicate evaluates `a.x / a.y > 1` at a row that fails `a.y > 0`, and the query returns its rows without an error

#### Scenario: Backends report the same error
- **WHEN** a scan owns a conjunct that may raise and that conjunct fails at several rows of a batch it is evaluated on
- **THEN** the row reference evaluator, the interpreted kernels and the fused stages report the same error, at the node and row that the row reference evaluator reports, with native's message text

## REMOVED Requirements

### Requirement: Scan predicates never change errors
**Reason**: Scans and extends may own conjuncts that may raise behind the conjuncts that precede them, evaluated with short-circuit semantics (design D2.3 of change 135.15).
**Migration**: None; replaced by "Scan predicates keep conjuncts that may raise behind their guards".
