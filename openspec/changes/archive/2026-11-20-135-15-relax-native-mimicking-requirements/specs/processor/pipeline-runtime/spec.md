## MODIFIED Requirements

### Requirement: Physical mapping of optimized plans
The physical mapper SHALL translate every operator of an optimized logical plan to physical operators, rooted at a result collector sink. The physical operators SHALL return the same rows, values, nulls and multiplicities as the logical operators they implement. Where native `v0.22.1` has a physical counterpart, the physical operator SHOULD name it in its explanation; a one-to-one mapping to native physical operators is the default, and a change MAY map an operator to another physical form, recording why in its design. Mapping SHALL be deterministic and SHALL allocate no native memory. A mapped plan is immutable and SHALL be executable more than once.

#### Scenario: Root sink added
- **WHEN** an optimized plan whose root is not a sink is mapped
- **THEN** the physical plan's root is a result collector over the plan's output expressions

#### Scenario: Deterministic mapping
- **WHEN** the same optimized plan is mapped twice
- **THEN** both physical plans have identical operator IDs, operator kinds, pipeline structure, and rendered explanation

#### Scenario: Repeated execution
- **WHEN** one mapped plan is executed twice against the same snapshot
- **THEN** both executions produce equal results and neither observes state left by the other

### Requirement: Aggregate pipeline cut
An aggregate SHALL end a child pipeline in its sink. The parent pipeline's source SHALL be the aggregate's result scan, which depends on that child pipeline. By default, a grouped aggregate SHALL map to the hash-aggregate operators and an ungrouped aggregate to the simple-aggregate operators, the native `v0.22.1` counterparts; another physical form MAY replace them under the requirement "Physical mapping of optimized plans" when it keeps this pipeline cut. The explanation SHALL name the operators used.

#### Scenario: Grouped aggregate pipelines
- **WHEN** `MATCH (p:Person) RETURN p.gender, COUNT(*)` is mapped
- **THEN** the scan and the hash-aggregate sink form a child pipeline, and the root pipeline starts with the hash-aggregate scan and depends on it

#### Scenario: Ungrouped aggregate pipelines
- **WHEN** `MATCH (p:Person) RETURN COUNT(*)` is mapped
- **THEN** the plan uses the simple-aggregate sink and scan with the same pipeline cut

### Requirement: Order-by pipeline cut
An order-by SHALL end a child pipeline in its sink, and the parent pipeline's source SHALL be its result scan, which depends on that child pipeline and runs with one worker. By default, an order-by with a limit SHALL map to the top-k operators, and one without to the order-by operators, the native `v0.22.1` counterparts; another physical form MAY replace them under the requirement "Physical mapping of optimized plans" when it keeps this pipeline cut. The explanation SHALL name the operators used and show their keys, payloads, skip, and limit.

#### Scenario: Full-sort pipelines
- **WHEN** `MATCH (p:Person) RETURN p.ID, p.firstName ORDER BY p.firstName` is mapped
- **THEN** the scan and an order-by sink form a child pipeline, and the root pipeline starts with the order-by scan, depends on it, and has one worker

#### Scenario: Top-k explanation
- **WHEN** `MATCH (p:Person) RETURN p.gender, COUNT(*) AS c ORDER BY c DESC LIMIT 1` is mapped
- **THEN** the plan has a top-k sink and a top-k scan above the aggregate scan, and their explanation shows the key `c`, skip 0, and limit 1

#### Scenario: Skip without limit
- **WHEN** `MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP 3` is mapped
- **THEN** the plan uses the full-sort operators, and a skip operator above the order-by scan keeps skip 3

## REMOVED Requirements

### Requirement: Bounded per-bound-node cost of extend
**Reason**: A one-off gate number against native timing, not a requirement on behaviour.
**Migration**: None; the measurement stays in change 129's design.
