## MODIFIED Requirements

### Requirement: Aggregate inputs: key hashing
Each key type SHALL have exactly one per-value hash definition, and the aggregate input path, the vector hash kernels and the hash table (processor/hash-table, requirement "One key hash definition per key type") SHALL all use it. Keys that compare equal under the requirement "Aggregate inputs: key equality" SHALL hash alike. Native `v0.22.1` `Hash` and `CombineHash` are the default definitions, and a definition MAY depart from native only under the rules of the hash-table requirement "One key hash definition per key type"; while the defaults hold, the scenarios below pin them. The default definitions cover `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `STRING`, and `INTERNAL_ID`, selected by the key's logical type: an integer key SHALL hash as native's `murmurhash64` of its value converted to 64 bits, sign-extended for signed types and zero-extended for unsigned types; a 128-bit key as `murmurhash64` of its low word XOR `murmurhash64` of its high word; a decimal key as its physical integer type; a timestamp key as `murmurhash64` of its stored `INT64` value; and a floating key as `murmurhash64` of zero when it equals zero and otherwise of its bit pattern zero-extended to 64 bits. A key of any other type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

#### Scenario: Native hash values
- **WHEN** keys of each supported type, including null, negative integers, and strings of one to 25 bytes, are hashed
- **THEN** every hash equals the native hash for that key

#### Scenario: Signed and unsigned widths of one byte pattern
- **WHEN** the `INT8` value -1 and the `UINT8` value 255 are hashed
- **THEN** each hash equals native's hash for that value, and the two hashes differ

#### Scenario: Floating hash values
- **WHEN** the `DOUBLE` and `FLOAT` keys 0.0, -0.0, 1.5, -inf and two NaNs with different payloads are hashed
- **THEN** each hash equals native's hash for that key, 0.0 and -0.0 hash alike, and the two NaNs hash differently

#### Scenario: Exact numeric hash values
- **WHEN** the `INT128` keys -1, 0, 2^64 and `-2^127`, the `UINT128` key 2^128 − 1, and the `DECIMAL(4, 2)` and `DECIMAL(38, 2)` keys -0.01 are hashed
- **THEN** each hash equals native's hash for that key, and the `DECIMAL(4, 2)` key hashes as the `INT16` value -1

#### Scenario: Timestamp hash values
- **WHEN** the `TIMESTAMP` key -1, the `TIMESTAMP_SEC` key 1577836800 and the `TIMESTAMP_NS` key `Long.MIN_VALUE` are hashed
- **THEN** each hash equals native's hash for that key, which is the hash of the same `INT64` value

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash

### Requirement: List lambda child domains
LIST_TRANSFORM and LIST_FILTER SHALL traverse selected parents and their elements in native order using bounded child batches, including lists larger than one batch. Parent captures SHALL broadcast from their owning row. Transform SHALL preserve child order and result nulls; filter SHALL keep only valid true predicate results. Null parents SHALL remain null and empty parents empty.

#### Scenario: Filter null predicate
- **WHEN** LIST_FILTER([1,NULL,3], x -> x > 1) executes
- **THEN** it returns [3] in that order

#### Scenario: Long captured list
- **WHEN** selected parents carry different thresholds and lists spanning several child batches
- **THEN** each filter uses its own parent's threshold, elements occur once in order and input parent selections remain unchanged

#### Scenario: First child error
- **WHEN** several parent lists contain failing lambda conversions
- **THEN** every backend reports the row reference evaluator's error: within the first child batch that holds a failure, the first failing body node at its lowest failing element, failing at that element's parent row, with source and row context, and no partial batch is published

### Requirement: Integer cast evaluation
A runtime cast between integer types SHALL produce the source value in the target type. A widening cast SHALL never fail. A cast whose value is outside the target range SHALL fail with `Overflow exception: Value <v> is not within <T> range`, with no trailing period, where a `SERIAL` target names `INT64`, as native does. A null SHALL cast to a null.

#### Scenario: Widening and narrowing values
- **WHEN** `INT8` -1 is cast to `INT64` and to `INT16`, `UINT8` 255 to `INT16`, and `INT64` 100 to `UINT8`
- **THEN** the results are -1, -1, 255 and 100

#### Scenario: Out-of-range casts
- **WHEN** `INT64` 300 is cast to `INT8`, `INT8` -1 to `UINT64`, and `UINT64` 18446744073709551615 to `INT64` over columns
- **THEN** each fails with native's overflow message for that value and target, and no result of the batch is published

#### Scenario: Cast error order
- **WHEN** a cast over a batch fails at rows 4 and 9
- **THEN** every backend reports row 4's error, the row reference evaluator's, as for every other fallible scalar function

## ADDED Requirements

### Requirement: Short-circuit evaluation and first error
Every backend (the row reference evaluator, the interpreted build-time kernels and the fused generated stages) SHALL evaluate the planned expression with three-valued short-circuit. The root of an expression is needed at every selected row. A node needed at a set of rows needs its children at the same rows, except that:
- the right operand of `AND` is needed only at the rows where its left operand is true or null;
- the right operand of `OR` is needed only at the rows where its left operand is false or null;
- each WHEN, THEN and ELSE of a `CASE` is needed only at the rows the requirement "CASE evaluates each branch over its own rows" gives it.
- an operand of a function that returns one of its operands chosen by the values of earlier ones (such as `COALESCE`, `IFNULL` and `NULLIF`, when supported) is needed only at the rows the earlier operands leave undecided.

A fallible operation SHALL raise only at rows where it is needed. A backend MAY compute any operation at other selected rows too, speculatively, provided its results there are discarded and a failure there raises nothing, publishes nothing and has no other effect; this keeps dense generated loops legal (design D2.1 of change 135.15). For one plan and one input, every backend SHALL fail exactly when the row reference evaluator fails, with the same error, failing node and failing row. The row reference evaluator defines the reported error: it evaluates the nodes in post order, children before parents and left to right, each over the rows where it is needed, and the first node that fails reports its lowest failing row. Native `v0.22.1` evaluates the children of a function and both operands of `AND` and `OR` over every selected row; which of several failing nodes or rows is reported is not a native contract, and a query that native fails only at rows its result does not depend on succeeds here (design D2 of change 135.15).

#### Scenario: False AND skips a failing right operand
- **WHEN** `AND` has a false left operand and a right operand that fails to convert a date on the same row
- **THEN** the result at that row is false and no error is raised, on every backend, although native `v0.22.1` fails with the conversion error

#### Scenario: AND evaluates its right operand on true and null rows
- **WHEN** `AND` has a left operand that is false at rows 1 and 2, null at row 3 and true at row 5, and a right operand that fails to convert a date at rows 1, 3 and 5
- **THEN** every backend fails with the conversion error at row 3

#### Scenario: Error-free operand evaluated densely
- **WHEN** the right operand of an `AND` is an `INT64` comparison, whose definition cannot fail, and a backend evaluates it at every selected row, including rows where the left operand is false
- **THEN** the values, validity and filter selection equal the row reference evaluator's

#### Scenario: Deterministic first error
- **WHEN** a batch has invalid date strings at several selected rows
- **THEN** the error reports the value at the lowest selected position, and the same error is reported for every selection form and by every backend

### Requirement: Three-valued Boolean operators
`AND` SHALL follow the native truth table: false when any operand is a valid false, otherwise null when any operand is null, otherwise true. `OR` SHALL follow the native truth table: true when any operand is a valid true, otherwise null when any operand is null, otherwise false. `NOT` SHALL follow native `Not`: null for a null operand, otherwise the negation. Validity SHALL use Arrow polarity, where a set bit means valid. Which rows evaluate the right operand of `AND` and `OR` is fixed by the requirement "Short-circuit evaluation and first error".

#### Scenario: Truth table
- **WHEN** `AND` evaluates all nine combinations of true, false, and null
- **THEN** each result equals the native truth table

#### Scenario: OR truth table
- **WHEN** `OR` evaluates all nine combinations of true, false, and null
- **THEN** true with anything gives true, false with false gives false, and every other combination gives null

#### Scenario: True OR skips a failing right operand
- **WHEN** `OR` has a true left operand and a right operand that fails on the same row
- **THEN** the result at that row is true and no error is raised, on every backend, although native `v0.22.1` evaluates both operands and fails

#### Scenario: NOT truth table
- **WHEN** `NOT` evaluates true, false, and null
- **THEN** the results are false, true, and null

#### Scenario: NOT as a filter
- **WHEN** a filter evaluates `NOT` over a column holding true, false, and null on different rows
- **THEN** only the false rows remain selected, in their original order

#### Scenario: NOT on every tier
- **WHEN** an expression containing `NOT` runs in interpreted, eager and adaptive execution over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers
- **THEN** every value, null and selection equals the row reference evaluator's

### Requirement: CASE errors follow the row reference
The error a `CASE` reports SHALL be the row reference evaluator's, as the requirement "Short-circuit evaluation and first error" defines it: each alternative's WHEN over the rows no earlier WHEN matched, then its THEN over its matches, in alternative order, then the ELSE over the remaining rows; within one of them, the lowest failing row. Nested expressions SHALL see only the rows of the branch that contains them. Every backend SHALL report the same error, failing node and failing row.

#### Scenario: Backends agree on the CASE error
- **WHEN** a THEN of the first alternative fails at row 9 and the ELSE fails at row 2, and the `CASE` is evaluated by the row reference evaluator, the interpreted kernels and a fused stage
- **THEN** all three report the same error, the first alternative's at row 9

#### Scenario: Unselected branch rows
- **WHEN** a THEN would fail only at rows its WHEN does not match
- **THEN** no error is raised

## REMOVED Requirements

### Requirement: Eager native evaluation order and first error
**Reason**: Its name and scenario names described native evaluation that the requirement no longer demands (change 135.15, design D2).
**Migration**: Replaced by the added requirement "Short-circuit evaluation and first error".

### Requirement: Three-valued Boolean logic
**Reason**: Its name and scenario names described native evaluation that the requirement no longer demands (change 135.15, design D2).
**Migration**: Replaced by the added requirement "Three-valued Boolean operators".

### Requirement: CASE error order
**Reason**: Its name and scenario names described native evaluation that the requirement no longer demands (change 135.15, design D2).
**Migration**: Replaced by the added requirement "CASE errors follow the row reference".

