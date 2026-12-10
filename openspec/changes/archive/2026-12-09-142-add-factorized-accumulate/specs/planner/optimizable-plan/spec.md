## MODIFIED Requirements

### Requirement: Factorization strip and reconstruction round-trip
The planner SHALL provide a strip operation and a reconstruction operation. Strip removes every `FLATTEN`. Reconstruction re-inserts them bottom-up with the planner's native flatten rules and tie-breaks. Applied to a planner-produced plan, strip and then reconstruction SHALL return a plan structurally equal to the input, with identical explain text.

#### Scenario: Reference plans round-trip
- **WHEN** each of the 30 benchmark reference plans is stripped and reconstructed
- **THEN** the result is structurally equal to the reference plan and has identical explain text

#### Scenario: Round-trip after a rewrite preserves results
- **WHEN** a benchmark plan is stripped, rewritten by a test rewrite that swaps the probe and build children of an inner hash join, and reconstructed
- **THEN** the reconstructed plan passes the after-factorization checkpoint, and the interpreter returns the same statement result as the reference plan on every seeded graph

#### Scenario: Correlated accumulate keeps its flattens
- **WHEN** a plan whose outer accumulate of a correlated optional leg or subquery flattens the groups of the correlated expressions is stripped and reconstructed
- **THEN** the reconstruction flattens those groups below the accumulate again, as native `FactorizationRewriter::visitAccumulate` does over the accumulate's flat expressions, so the accumulate stores every correlated expression as a flat payload
