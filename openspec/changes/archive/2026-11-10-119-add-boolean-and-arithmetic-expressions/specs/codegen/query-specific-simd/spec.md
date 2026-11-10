# Spec Delta

## MODIFIED Requirements

### Requirement: Null and three-valued semantics
A generated stage SHALL apply each kernel's null rule and the three-valued `AND` and `OR`. A filter SHALL keep only rows whose predicate is valid and true. Values of null inputs MUST NOT influence any result.

#### Scenario: Null is not true
- **WHEN** a filter predicate evaluates to null at a selected row
- **THEN** the row is not selected

#### Scenario: Three-valued AND
- **WHEN** `AND` combines false with null, and true with null
- **THEN** the results are false and null respectively

#### Scenario: Three-valued OR
- **WHEN** `OR` combines true with null, and false with null
- **THEN** the results are true and null respectively

#### Scenario: Garbage under null
- **WHEN** a null input row holds an arbitrary data value
- **THEN** the result does not depend on that value

## ADDED Requirements

### Requirement: Generated stages write every fixed-width result type
A generated stage SHALL write each fixed-width result and scratch value at its own physical width. An `INT64` result SHALL be written as a 64-bit value, never truncated.

#### Scenario: Projected INT64 arithmetic
- **WHEN** a projection computes `x + 4294967296` over `INT64` values near both 64-bit limits, eagerly and interpreted
- **THEN** every projected value equals the interpreted result

#### Scenario: Arithmetic inside a filter
- **WHEN** a filter `x * 3 > y` is fused
- **THEN** its selection equals the scalar evaluators', and an overflow is raised at the same row

### Requirement: Fused CASE regions
A `CASE` whose result is `BOOL`, `INT32`, `DATE` or `INT64` SHALL be fusable. When every node of every alternative and of the ELSE is infallible, it SHALL be fused as a branch-free select over computed branch values. Otherwise each per-row branch SHALL run only for the rows that select it, and the stage SHALL record errors in the `CASE` evaluation order.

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
- **WHEN** one-node regions for `OR`, `IS NULL`, each implemented arithmetic overload and a fixed-width `CASE` are compiled with flat and unflat inputs
- **THEN** each region compiles, runs generated, and returns the scalar evaluators' result

### Requirement: CASE forms that stay scalar
A `CASE` whose result is not `BOOL`, `INT32`, `DATE` or `INT64` SHALL run on the scalar evaluators with a stated reason; an `INTERNAL_ID` result has its own reason, because generated stages do not write internal IDs. A `CASE` with a fallible flat node in a branch SHALL also stay scalar, because a flat node runs once per batch, outside the rows of its branch. A malformed `CASE` node SHALL fail stage IR validation.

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
