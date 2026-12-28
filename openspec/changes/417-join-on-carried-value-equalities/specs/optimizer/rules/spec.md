## MODIFIED Requirements

### Requirement: Filter pushdown
The optimizer SHALL push each filter down through filters, cross products and extensions to the lowest operator whose scope evaluates it. Re-applied filters SHALL be applied one at a time, each next the free conjunct with the lowest estimated output cardinality; ties, and every choice without statistics, keep equalities first, then the others, each in top-down plan order, the first applied lowest. A recursive extend and an `OPTIONAL_` cross product are barriers. At a `REGULAR` cross product, each remaining conjunct that equates a key of the probe side, not evaluable on the build side, with a key of the build side, both of one key type among the booleans, integers (including `SERIAL`, `INT128` and `UINT128`), dates, timestamps, `STRING`, `BLOB` and `UUID`, SHALL become a value condition, in plan order, of an `INNER` hash join that replaces the cross product; the other remaining conjuncts are re-applied above it. A key SHALL be a property its side evaluates, or a value its side has already computed (in its scope, such as a carried `WITH` column or aggregate). Floating, `DECIMAL`, `INTERVAL`, nested and graph keys, and expressions neither a property nor in scope, stay filters above the cross product.

#### Scenario: Filter reaches its scan
- **WHEN** a plan applies a filter on `pl.name` above an extension
- **THEN** after pushdown the filter sits directly above the scan of `pl`

#### Scenario: Tied filters keep plan order
- **WHEN** two non-equality filters on `c` (`c.length > 1000` above a `CONTAINS`) are re-applied, with statistics or without them
- **THEN** `c.length > 1000`, the upper filter of the planner's chain, is applied first, below the `CONTAINS` filter, and results are unchanged

#### Scenario: Filter order by selectivity
- **WHEN** two equality filters on `p2.firstName` and `p2.lastName` are re-applied with statistics where `lastName` has more distinct values
- **THEN** the `lastName` filter is applied first, and results are unchanged

#### Scenario: Optional cross product is a barrier
- **WHEN** a plan with a filter on the build side's variable directly above an `OPTIONAL_` cross product is optimized
- **THEN** the filter stays above the cross product, which keeps its `OPTIONAL_` type and is not replaced by a hash join, while a `REGULAR` cross product keeps its push-down and replacement

#### Scenario: Property equality between disconnected patterns
- **WHEN** `MATCH (a:P), (b:Q) WHERE a.x = b.x RETURN a.id, b.id` runs over INT64 and STRING keys with nulls on both sides, in either operand order, with another conjunct over both sides, in every execution tier with one and four workers
- **THEN** the plan has an `INNER` hash join on `(a.x, b.x)` and no cross product, null keys match nothing, the other conjunct is a filter above the join, the rows equal those of the cross product with the filter, and a `DOUBLE` equality stays a filter above the cross product

#### Scenario: Carried value equals a property
- **WHEN** `MATCH (a:P) WITH min(a.x) AS m MATCH (b:Q) WHERE b.x = m RETURN m, b.id`, and a match on `(b:Q {x: v})` with `v` a carried column holding nulls, run in every execution tier with one and four workers
- **THEN** each plan has an `INNER` hash join on the carried value and `b.x` and no cross product, the rows equal those of the cross product with the filter, and `b.x = a.id * 10` across two disconnected patterns stays a filter above the cross product
