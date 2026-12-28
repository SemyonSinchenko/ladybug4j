## MODIFIED Requirements

### Requirement: Only error-free conjuncts move
Every filter chain SHALL have a reference order: the order the unoptimized plan applies its conjuncts, lowest first (bound order within one `WHERE` at one operator). A conjunct whose functions are all declared error-free, counting an integer division by a constant that cannot fail (expression/scalar-engine "Constant divisors that cannot fail"), MAY be reordered, pushed, fused and moved through deterministic projections freely. A conjunct that may raise SHALL raise only at rows where every preceding conjunct evaluable in its scope holds. Estimates and tie-breaks order only the free conjuncts.

#### Scenario: A guard written first applies first
- **WHEN** `MATCH (a:F) WHERE a.y <> 0 AND a.x / a.y = 2 RETURN a.x` is optimized with statistics or without them, over rows that include `a.y = 0`
- **THEN** the division applies after `a.y <> 0`, although it is an equality, and the query returns its rows without an error

#### Scenario: An error-free conjunct moves ahead of one that may raise
- **WHEN** `MATCH (a:F) WHERE a.x / a.y = 2 AND a.id = 7 RETURN a.x` is optimized with statistics that estimate `a.id = 7` to keep fewer rows
- **THEN** `a.id = 7` applies first, the division is evaluated only at the rows it keeps, and the rows equal those of the reference order

#### Scenario: Conjuncts that may raise keep their written order
- **WHEN** `MATCH (a:F) WHERE 10 / a.x > 1 AND 10 / a.y > 1 RETURN a.x` is optimized with statistics that estimate the second conjunct to keep fewer rows
- **THEN** `10 / a.x > 1` applies first and `10 / a.y > 1` is evaluated only at the rows it keeps

#### Scenario: Short-circuit guards
- **WHEN** `WHERE t.x <> 0 AND 10 / t.x > 1` and `WHERE t.x = 0 OR 10 / t.x > 1` run over rows with `t.x = 0`
- **THEN** both succeed

#### Scenario: A remainder by a safe constant is error-free
- **WHEN** a scan or an adaptive filter orders the conjuncts `c.length > 10` and `c.id % 2 = 0`
- **THEN** it may apply the remainder first, and the rows equal those of the reference order
