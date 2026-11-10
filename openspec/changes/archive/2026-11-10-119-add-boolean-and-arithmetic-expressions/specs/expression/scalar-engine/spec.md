# Spec Delta

## MODIFIED Requirements

### Requirement: Native evaluator families
Expression evaluation SHALL be organized by the native `v0.22.1` evaluator families: literal, reference, function, case, path, node/rel pattern, lambda parameter, and list lambda. Every family is implemented for the declared query subset. An expression outside that subset SHALL fail at mapping with a stable unsupported-feature diagnostic, before any buffer is allocated.

#### Scenario: Implemented families evaluate
- **WHEN** an expression tree of literals, column references, implemented functions, `CASE` expressions, node or relationship values and path values is evaluated
- **THEN** each node is evaluated by the evaluator of its native family and produces the native result, except where a recorded divergence states otherwise

#### Scenario: Placeholder family fails before allocation
- **WHEN** an evaluator is requested for an expression whose function has no implemented overload
- **THEN** mapping fails with a stable unsupported-feature diagnostic naming the expression, and the memory governor records no reservation

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, `INT64`, `DATE`, `STRING`, and `INTERNAL_ID`; three-valued `AND` and `OR`; three-valued `NOT`; `IS NULL` and `IS NOT NULL`; `CONTAINS`; string-to-date conversion; and the `INT64` overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE`. Results SHALL equal native `v0.22.1` results for the same values.

#### Scenario: Native fixture equivalence
- **WHEN** each implemented function is evaluated over the native expression fixture values
- **THEN** every value and null equals the captured native result

#### Scenario: String ordering
- **WHEN** strings are compared where one is a byte prefix of the other, or where bytes differ above `0x7F`
- **THEN** the order is unsigned byte order, and a proper prefix is less than the longer string

#### Scenario: Internal-ID ordering
- **WHEN** internal IDs with different table IDs and offsets are compared
- **THEN** the order is by table ID first, then offset, both unsigned

#### Scenario: Containment with edge needles
- **WHEN** `CONTAINS` evaluates an empty needle or a needle longer than the value
- **THEN** the results follow the stage-08 byte-string semantics

### Requirement: Null propagation
A function with a propagating null rule SHALL produce null exactly when any argument is null and SHALL NOT examine the values of null arguments. `IS NULL` and `IS NOT NULL` SHALL never produce null.

#### Scenario: Null argument
- **WHEN** a comparison or `CONTAINS` has a null argument at a selected row
- **THEN** the result at that row is null

#### Scenario: Null input to a conversion
- **WHEN** string-to-date conversion sees a null at a selected row
- **THEN** the result is null and no conversion error is raised for that row

#### Scenario: IS NOT NULL
- **WHEN** `IS NOT NULL` evaluates a batch containing nulls
- **THEN** every selected result is valid, `false` exactly where the argument is null

#### Scenario: IS NULL
- **WHEN** `IS NULL` evaluates a batch containing nulls
- **THEN** every selected result is valid, `true` exactly where the argument is null

#### Scenario: Null arithmetic operand
- **WHEN** `x / 0`, `x + 9223372036854775807` and `-x` are evaluated at a selected row where `x` is null
- **THEN** each result is null and no error is raised, as in native

### Requirement: Three-valued Boolean logic
`AND` SHALL follow the native truth table: false when any operand is a valid false, otherwise null when any operand is null, otherwise true. `OR` SHALL follow the native truth table: true when any operand is a valid true, otherwise null when any operand is null, otherwise false. `NOT` SHALL follow native `Not`: null for a null operand, otherwise the negation. Validity SHALL use Arrow polarity, where a set bit means valid.

#### Scenario: Truth table
- **WHEN** `AND` evaluates all nine combinations of true, false, and null
- **THEN** each result equals the native truth table

#### Scenario: OR truth table
- **WHEN** `OR` evaluates all nine combinations of true, false, and null
- **THEN** true with anything gives true, false with false gives false, and every other combination gives null

#### Scenario: OR evaluates both operands
- **WHEN** `OR` has a true left operand and a right operand that fails on the same row
- **THEN** evaluation fails with the right operand's error, as native evaluates both operands

#### Scenario: NOT truth table
- **WHEN** `NOT` evaluates true, false, and null
- **THEN** the results are false, true, and null

#### Scenario: NOT as a filter
- **WHEN** a filter evaluates `NOT` over a column holding true, false, and null on different rows
- **THEN** only the false rows remain selected, in their original order

#### Scenario: NOT on every tier
- **WHEN** an expression containing `NOT` runs in interpreted, eager and adaptive execution over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers
- **THEN** every value, null and selection equals the row reference evaluator's

## ADDED Requirements

### Requirement: Checked INT64 arithmetic
`INT64` `+`, `-` and `*` SHALL fail on overflow instead of wrapping. `/` SHALL truncate toward zero and `%` SHALL take the sign of the dividend. A zero divisor SHALL fail for `/` and `%`, and `INT64` minimum divided by or modulo `-1` and the negation of `INT64` minimum SHALL fail as overflow.

#### Scenario: Native values
- **WHEN** each arithmetic overload is evaluated over the native expression fixture pairs, including `INT64` minimum and maximum, zero, one and minus one
- **THEN** every value and null equals the captured native result

#### Scenario: Truncation and sign
- **WHEN** `-7 / 2`, `7 / -2`, `-7 % 2` and `7 % -2` are evaluated over columns
- **THEN** the results are `-3`, `-3`, `-1` and `1`

#### Scenario: Overflow
- **WHEN** `9223372036854775807 + 1`, `-9223372036854775808 - 1`, `4611686018427387904 * 2`, `-9223372036854775808 / -1`, `-9223372036854775808 % -1` and the negation of `-9223372036854775808` are evaluated over columns
- **THEN** each fails, and no result of the batch is published

### Requirement: Arithmetic error messages
An arithmetic evaluation error's native message SHALL be native's message with its exception prefix: `Overflow exception: Value <l> <op> <r> is not within INT64 range.` for `+ - * / %`, `Overflow exception: Value <v> cannot be negated within INT64 range.` for negation, and `Runtime exception: Divide by zero.` or `Runtime exception: Modulo by zero.` for a zero divisor.

#### Scenario: Messages
- **WHEN** an addition overflows on `9223372036854775807` and `1`, a division has divisor zero, and a modulo has divisor zero
- **THEN** the messages are `Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.`, `Runtime exception: Divide by zero.` and `Runtime exception: Modulo by zero.`

#### Scenario: Division overflow message
- **WHEN** `-9223372036854775808 / -1` is evaluated over columns
- **THEN** the message is `Overflow exception: Value -9223372036854775808 / -1 is not within INT64 range.`

### Requirement: Where arithmetic messages surface
A bind-time folding error SHALL carry the arithmetic message with its prefix. A query execution error SHALL carry the message without the prefix, as date conversion errors do.

#### Scenario: Execution error message
- **WHEN** a query projecting `p.id * 9223372036854775807` overflows in interpreted, eager or adaptive execution
- **THEN** the query fails with a message containing ` * 9223372036854775807 is not within INT64 range.`

### Requirement: CASE evaluates each branch over its own rows
A `CASE` SHALL evaluate each WHEN over the selected rows no earlier WHEN matched, each THEN over the rows its WHEN matched, and the ELSE over the remaining rows. A null WHEN result SHALL count as no match. This is a recorded divergence from native `v0.22.1`, which evaluates every THEN and the ELSE over the whole batch, so that its errors depend on the batch's other rows.

#### Scenario: First match wins
- **WHEN** `CASE WHEN x > 0 THEN 'pos' WHEN x > -5 THEN 'small' ELSE 'neg' END` is evaluated over `x` = 3, -2, -9 and null
- **THEN** the results are `pos`, `small`, `neg` and `neg`

#### Scenario: Guarded division
- **WHEN** `CASE WHEN x = 0 THEN 0 ELSE 10 / x END` is evaluated over a batch holding `x` = 1, 0 and 5
- **THEN** the results are 10, 0 and 2 and no error is raised, whatever other rows the batch holds

#### Scenario: Missing ELSE
- **WHEN** a `CASE` without ELSE matches no WHEN at a row
- **THEN** the result at that row is null

#### Scenario: CASE as a filter
- **WHEN** a filter evaluates `CASE WHEN x > 0 THEN true WHEN x < 0 THEN NULL ELSE false END`
- **THEN** only the rows with `x > 0` remain selected, in their original order

### Requirement: CASE error order
The first error of a `CASE` SHALL follow its evaluation order: each alternative's WHEN, then its THEN, in alternative order, then the ELSE; within one of them, the lowest failing selected row. Nested expressions SHALL see only the rows of the branch that contains them.

#### Scenario: Earlier branch wins over earlier row
- **WHEN** a THEN of the first alternative fails at row 9 and the ELSE fails at row 2
- **THEN** the error is the first alternative's, at row 9

#### Scenario: Unselected branch rows
- **WHEN** a THEN would fail only at rows its WHEN does not match
- **THEN** no error is raised

### Requirement: CASE flatness, types and allocation
A `CASE` over only flat inputs SHALL give a flat result; otherwise its result SHALL share the row domain of its unflat inputs, and inputs from two unflat domains MUST be rejected when the evaluator is created. Every supported result type SHALL be copied from its branch without converting values. A steady-state batch SHALL allocate no Java object per row and no heap array or native buffer per batch; branch selections and result buffers are reused.

#### Scenario: Flat condition with unflat branches
- **WHEN** a flat WHEN selects an alternative whose THEN is an unflat column
- **THEN** every selected row takes that THEN's value

#### Scenario: Result types
- **WHEN** `CASE` results of type `BOOL`, `INT64`, `DATE`, `STRING`, `INTERNAL_ID` and `LIST(INT64)` are evaluated with nulls in each branch
- **THEN** every value and null equals the row reference evaluator's

#### Scenario: CASE allocation budget
- **WHEN** a `CASE` with two alternatives and an ELSE is evaluated repeatedly over warmed batches
- **THEN** per-thread allocated bytes per batch are within the steady-state budget and the governor records no allocation after the first batch

### Requirement: New operations on every tier
`OR`, `IS NULL`, the arithmetic overloads and `CASE` SHALL give the same values, nulls, selections and first errors in interpreted, eager and adaptive execution as the row reference evaluator, over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers. Adaptive execution runs each batch on either the scalar evaluators or the eager generated stage, so the seeded differential compares those two per-batch paths, and end-to-end queries cover the switch between them.

#### Scenario: Tier differential
- **WHEN** seeded batches with nulls, overflow edges and zero divisors are evaluated by the scalar evaluators, the eager generated filter and projection, and the row reference evaluator
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Queries on every tier
- **WHEN** `OR`, `IS NULL`, arithmetic and `CASE` queries run in interpreted, eager and adaptive execution with 1 and 3 workers
- **THEN** every mode returns the same rows, and an arithmetic error fails the query in every mode
