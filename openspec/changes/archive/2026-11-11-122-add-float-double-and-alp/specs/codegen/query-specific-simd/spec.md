# Spec Delta

## MODIFIED Requirements

### Requirement: Differential coverage
Every kernel definition SHALL be differentially tested through the build-time kernels, the fused stages, and the row reference evaluator over seeded inputs covering nulls, empty and multibyte strings, dates, extreme values, floating NaNs, signed zeros and infinities, all selection forms, tails, slices, flat and unflat inputs, errors, and multi-worker execution. Floating values SHALL be compared by bit pattern.

#### Scenario: Seeded differential run
- **WHEN** the seeded differential suite runs every definition over its input matrix
- **THEN** values, validity, selections, and first errors are identical across fused, build-time kernel, and row reference results

#### Scenario: Verification mode
- **WHEN** a query runs in verification mode
- **THEN** each batch is evaluated by both the generated and scalar paths into separate outputs, and a mismatch fails the query with a diagnostic naming the region and row

#### Scenario: Verification compares floating bit patterns
- **WHEN** a region with a `DOUBLE` result runs in verification mode over rows producing NaN, -0.0 and 0.0
- **THEN** the generated and scalar outputs are compared by bit pattern, so equal NaNs match and -0.0 does not match 0.0

### Requirement: Fused CASE regions
A `CASE` whose result is `BOOL`, `DATE`, `SERIAL`, an integer type from `INT8` to `UINT64`, `DOUBLE` or `FLOAT` SHALL be fusable. When every node of every alternative and of the ELSE is infallible, it SHALL be fused as a branch-free select over computed branch values. Otherwise each per-row branch SHALL run only for the rows that select it, and the stage SHALL record errors in the `CASE` evaluation order.

#### Scenario: Branch-free select
- **WHEN** `CASE WHEN x > 0 THEN x ELSE 0 END` is fused
- **THEN** its rendered stage computes every branch value unguarded and selects the result per row without a guarded block per alternative, and its results equal the scalar evaluators'

#### Scenario: Guarded fallible branch
- **WHEN** `CASE WHEN x = 0 THEN 0 ELSE 10 / x END` is fused and run over rows with `x` = 0
- **THEN** no error is raised, and the results equal the scalar evaluators'

#### Scenario: Fused CASE error order
- **WHEN** a fused `CASE` fails in its first alternative's THEN at row 9 and in its ELSE at row 2
- **THEN** it reports the first alternative's error at row 9, as the scalar evaluators do

#### Scenario: Coverage
- **WHEN** one-node regions for `OR`, `IS NULL`, each implemented arithmetic overload, `^`, each integer and floating cast and a fixed-width `CASE` of every fusable result type are compiled with flat and unflat inputs
- **THEN** each region compiles, runs generated, and returns the scalar evaluators' result

### Requirement: CASE forms that stay scalar
A `CASE` whose result is not `BOOL`, `DATE`, `SERIAL`, an integer type from `INT8` to `UINT64`, `DOUBLE` or `FLOAT` SHALL run on the scalar evaluators with a stated reason; an `INTERNAL_ID` result has its own reason, because generated stages do not write internal IDs. A `CASE` with a fallible flat node in a branch SHALL also stay scalar, because a flat node runs once per batch, outside the rows of its branch. A malformed `CASE` node SHALL fail stage IR validation.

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

## ADDED Requirements

### Requirement: Floating types in generated stages
Generated stages SHALL read, compute and write `FLOAT` and `DOUBLE` values as Java `float` and `double` in their own width, with a slot type for each, so a `FLOAT` value is never widened to `double` between two `FLOAT` operations. Literal and parameter slots of these types SHALL hold the value's exact bit pattern. The slot type SHALL be part of the stage cache key.

#### Scenario: Floating filter and projection
- **WHEN** `MATCH (n:T) WHERE n.d < 0.5 RETURN n.f * n.f, n.d / n.i64` is run in eager mode over rows holding NaN, -0.0, infinities and zero divisors
- **THEN** the filter and projection run generated, the filter selects NaN rows as native's `<` does, and result bit patterns equal the scalar evaluators'

#### Scenario: Floating type separates cache keys
- **WHEN** the same expression shape is compiled over `FLOAT` and over `DOUBLE` columns
- **THEN** the two regions have different stage cache keys and are compiled separately

#### Scenario: Floating constants keep their bits
- **WHEN** a region with the `DOUBLE` parameter -0.0 and the literal `1e400` is compiled
- **THEN** the constant slots hold -0.0 and +inf exactly, and the generated source contains no value text of either constant
