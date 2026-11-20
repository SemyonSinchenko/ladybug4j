## MODIFIED Requirements

### Requirement: Evaluation order and first error
A generated stage SHALL fail exactly when the row reference evaluator fails on the same input, with the same error, failing node and failing row (expression/scalar-engine, requirement "Short-circuit evaluation and first error"), and it SHALL report that error through the deferred first-error protocol. Each fallible node SHALL raise only at the rows where the three-valued short-circuit of that requirement needs it: the right operand of `AND` only where the left is true or null, the right operand of `OR` only where the left is false or null, and a `CASE` branch only on its own rows. A stage MAY compute any node at every selected row, guarded or as a dense loop that records failing lanes, provided results and failures at unneeded rows are discarded. A failed batch MUST publish no result and leave the input selection unchanged.

#### Scenario: First failing row
- **WHEN** a date conversion fails at several selected rows of a batch
- **THEN** the error carries the native message, source span, and position of the lowest failing selected row, as the row reference evaluator reports

#### Scenario: Short-circuit in a fused region
- **WHEN** a fused filter `x = 0 OR 10 / x > 1` runs over a batch holding `x` = 0
- **THEN** no error is raised, and the selection equals the row reference evaluator's

#### Scenario: Later filter sees refined selection
- **WHEN** a region filters `c.length > 1000` and then filters a date conversion that would fail only on rows the first filter rejected
- **THEN** no error is raised, as on the scalar path

#### Scenario: No partial publication
- **WHEN** a batch fails at a row after earlier rows of the same run refined the working mask and wrote projected values
- **THEN** the chunk's published selection and projected vectors are unchanged

### Requirement: Fused CASE regions
A `CASE` whose result is `BOOL`, `DATE`, `SERIAL`, an integer type from `INT8` to `UINT64`, `DOUBLE` or `FLOAT` SHALL be fusable. When every node of every alternative and of the ELSE is infallible, it SHALL be fused as a branch-free select over computed branch values. Otherwise each per-row branch SHALL run only for the rows that select it, and the stage SHALL report the row reference evaluator's error for the `CASE` (expression/scalar-engine, requirement "CASE errors follow the row reference").

#### Scenario: Branch-free select
- **WHEN** `CASE WHEN x > 0 THEN x ELSE 0 END` is fused
- **THEN** its rendered stage computes every branch value unguarded and selects the result per row without a guarded block per alternative, and its results equal the scalar evaluators'

#### Scenario: Guarded fallible branch
- **WHEN** `CASE WHEN x = 0 THEN 0 ELSE 10 / x END` is fused and run over rows with `x` = 0
- **THEN** no error is raised, and the results equal the scalar evaluators'

#### Scenario: Fused CASE error order
- **WHEN** a fused `CASE` fails in its first alternative's THEN at row 9 and in its ELSE at row 2
- **THEN** it reports the same error, failing node and failing row as the row reference evaluator and the scalar evaluators, the first alternative's error at row 9

#### Scenario: Coverage
- **WHEN** one-node regions for `OR`, `IS NULL`, each implemented arithmetic overload, `^`, each integer and floating cast and a fixed-width `CASE` of every fusable result type are compiled with flat and unflat inputs
- **THEN** each region compiles, runs generated, and returns the scalar evaluators' result

### Requirement: CASE forms that stay scalar
A `CASE` whose result is not `BOOL`, `DATE`, `SERIAL`, an integer type from `INT8` to `UINT64`, `DOUBLE` or `FLOAT` SHALL run on the scalar evaluators with a stated reason; an `INTERNAL_ID` result has its own reason, because generated stages do not write internal IDs. A `CASE` with a fallible flat node in a branch after its first WHEN SHALL also stay scalar, because a flat node runs once per batch, outside the rows of its branch; the first WHEN runs over every row of the `CASE`, so its flat nodes MAY fail in a fused stage. An `AND` or `OR` whose right operand may raise SHALL be fused as the guarded `CASE` `CASE WHEN NOT l THEN false ELSE l AND r END` (`CASE WHEN l THEN true ELSE l OR r END`) whose ELSE reads the left operand's nodes from the first WHEN (change 135.15); a flat right operand that may raise therefore keeps the region scalar with the same reason. A malformed `CASE` node SHALL fail stage IR validation.

#### Scenario: String result falls back
- **WHEN** a `CASE` with a `STRING` result is prepared in eager mode
- **THEN** the region runs on the scalar evaluators, and the explain report names the node and the reason

#### Scenario: Internal-ID result falls back
- **WHEN** a `CASE` with an `INTERNAL_ID` result is lowered
- **THEN** its node is unsupported with the reason `CASE result is an internal ID, which generated stages do not write`

#### Scenario: Fallible flat branch falls back
- **WHEN** a `CASE` over an unflat column has the flat THEN `10 / 0`
- **THEN** its node is unsupported with the reason `CASE branch can fail outside the rows it produces`

#### Scenario: Malformed CASE node
- **WHEN** a stage IR holds a `CASE` node with an even input count, a non-`BOOL` condition, a recorded nullability that differs from its results', or branches whose nodes are not in `CASE` order
- **THEN** validation fails naming the node and the violated invariant

#### Scenario: Fallible flat right operand of a short-circuit falls back
- **WHEN** a filter `DATE(a) < d AND DATE(f) < d` over an unflat `a` and a flat `f` is prepared in eager mode
- **THEN** the region runs on the scalar evaluators with the reason `CASE branch can fail outside the rows it produces`, and a batch whose left operand is false at every row raises no error although `f` is not a date

#### Scenario: Fallible flat left operand of a short-circuit is fused
- **WHEN** a filter `DATE(f) < d AND DATE(a) < d` over a flat `f` and an unflat `a` is prepared in eager mode
- **THEN** the region is generated, and it reports the row reference evaluator's error whether `f` or `a` fails
