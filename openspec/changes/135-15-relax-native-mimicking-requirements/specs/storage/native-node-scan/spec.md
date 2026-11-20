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
The pass fraction that orders a scan's predicates SHALL come from one documented estimate that is deterministic for a plan and its statistics. The default estimate SHALL be native's selectivity for the conjunct (`1/NDV` or `0.01` for equalities, the fraction of the column's `[min, max]` for an ordered comparison with a folded literal, `0.1` otherwise), evaluated with the node table's statistics for node properties and, for relationship properties, with the union of the relationship table's column chunk statistics over its stored directions (integer, `DATE` and timestamp columns). A change MAY replace the estimate when its design records why; the estimate MAY then differ from native's logical selectivity. Without statistics for a column, its conjuncts SHALL keep the estimate's fixed selectivity. The stage order SHALL never change a query's results, and SHALL change its errors only as requirement "Scan predicate placement keeps native answers" permits.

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

## ADDED Requirements

### Requirement: Scan predicate placement keeps native answers
Only conjuncts that read the scan's own output SHALL become scan predicates, taken from the filters directly above the scan. A node scan or an extend MAY take conjuncts that may raise an error, under one safety rule: a conjunct that may raise SHALL NOT be evaluated at a row where native `v0.22.1`'s plan for the same query evaluates it at no row. A sufficient condition is that the conjuncts of one `WHERE` MAY be ordered freely, because native evaluates them all over the same rows, while a conjunct that may raise stays behind every predicate that native applies before it in a separate operator. Taking only error-free conjuncts, up to the first conjunct that may raise, conforms to this requirement.

Inside a scan, the scan predicates SHALL be evaluated as successive stages with short-circuit semantics: a later stage sees only the rows that the earlier stages kept, and a conjunct that may raise is evaluated only at those rows. For one plan and one input, every backend (the row reference evaluator, the interpreted kernels and the fused stages) SHALL fail on the same queries with the same error; the row reference evaluator defines which node and row are reported. No query that native answers SHALL fail because of scan predicate placement.

A filter whose conjuncts a node scan only samples SHALL remain in the plan and apply its conjunct; a filter whose conjuncts a node scan or an extend owns SHALL be removed; every other filter SHALL remain. `EXPLAIN` SHALL list the scan predicates on the scan in evaluation order.

#### Scenario: Conjuncts of one WHERE are ordered freely
- **WHEN** one `WHERE` over a scanned table holds `a.y > 0` and `a.x / a.y > 1`, the scan owns both, and orders the comparison first
- **THEN** the division is evaluated only at rows where `a.y > 0` holds, so a row with `a.y = 0` raises no error, and the rows returned equal native's result for the rows native answers

#### Scenario: A conjunct that may raise stays behind an earlier operator
- **WHEN** `MATCH (a:F) WHERE a.y > 0 WITH a WHERE a.x / a.y > 1 RETURN a.x` is planned, where native applies `a.y > 0` in a filter below the `WITH` projection
- **THEN** no scan predicate evaluates `a.x / a.y > 1` at a row that fails `a.y > 0`, and the query returns native's rows without an error

#### Scenario: Backends report the same error
- **WHEN** a scan owns a conjunct that may raise and that conjunct fails at several rows of a batch it is evaluated on
- **THEN** the row reference evaluator, the interpreted kernels and the fused stages report the same error, at the node and row that the row reference evaluator reports, with native's message text

## REMOVED Requirements

### Requirement: Scan predicates never change errors
**Reason**: Scans and extends may own conjuncts that may raise under the native safety rule, evaluated with short-circuit semantics.
**Migration**: None; replaced by "Scan predicate placement keeps native answers".
