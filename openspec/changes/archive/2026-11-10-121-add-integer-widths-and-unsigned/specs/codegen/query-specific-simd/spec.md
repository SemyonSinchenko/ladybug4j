# Spec Delta

## MODIFIED Requirements

### Requirement: Fused CASE regions
A `CASE` whose result is `BOOL`, `DATE`, `SERIAL` or an integer type from `INT8` to `UINT64` SHALL be fusable. When every node of every alternative and of the ELSE is infallible, it SHALL be fused as a branch-free select over computed branch values. Otherwise each per-row branch SHALL run only for the rows that select it, and the stage SHALL record errors in the `CASE` evaluation order.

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
- **WHEN** one-node regions for `OR`, `IS NULL`, each implemented arithmetic overload, each integer cast and a fixed-width `CASE` of every fusable result type are compiled with flat and unflat inputs
- **THEN** each region compiles, runs generated, and returns the scalar evaluators' result

### Requirement: CASE forms that stay scalar
A `CASE` whose result is not `BOOL`, `DATE`, `SERIAL` or an integer type from `INT8` to `UINT64` SHALL run on the scalar evaluators with a stated reason; an `INTERNAL_ID` result has its own reason, because generated stages do not write internal IDs. A `CASE` with a fallible flat node in a branch SHALL also stay scalar, because a flat node runs once per batch, outside the rows of its branch. A malformed `CASE` node SHALL fail stage IR validation.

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

### Requirement: Integer widths in generated stages
Generated stages SHALL read, compute and write every integer type from `INT8` to `UINT64` and `SERIAL` in its own width, with slot types for 1-, 2-, 4- and 8-byte integers. Signedness SHALL be part of the node's operation, not of its slot type, and SHALL be part of the stage cache key through the operation. Literal and parameter slots of these types SHALL hold their values in the same-width primitive.

#### Scenario: Narrow filter and projection
- **WHEN** `MATCH (n:T) WHERE n.u8 > CAST(100 AS UINT8) RETURN n.i16 * n.i16` is run in eager mode over values above 127 and with overflowing products
- **THEN** the filter and projection run generated, the filter compares unsigned, and values and errors equal the scalar evaluators'

#### Scenario: Signedness separates cache keys
- **WHEN** the same expression shape is compiled over `INT8` and over `UINT8` columns
- **THEN** the two regions have different stage cache keys and are compiled separately
