# scalar-engine Specification

## Purpose

Evaluates bound scalar expressions over selected `ValueVector` batches through the build-time generated kernels. It defines the evaluation framework every tier shares: selections, flatness, null rules, short-circuit and first-error order, comparison and key semantics, and the row reference evaluator that is the semantic oracle.

## Requirements

### Requirement: Expression evaluator families and mapping
Evaluation SHALL be organized by evaluator family: literal, reference, function, case, path, node/rel pattern, lambda parameter and list lambda. Bound expressions SHALL map to evaluator descriptions through a caller-supplied map from unique names to input chunk and vector positions; a resolvable expression maps to that input even when it is a function. Any other non-literal, non-implemented expression MUST fail at mapping, before any buffer is allocated, with a stable diagnostic naming it.

#### Scenario: Implemented families evaluate
- **WHEN** an expression tree of literals, column references, implemented functions, `CASE` expressions, node or relationship values and path values is evaluated
- **THEN** each node is evaluated by the evaluator of its family and the result equals the row reference evaluator's

#### Scenario: Placeholder family fails before allocation
- **WHEN** an evaluator is requested for an expression whose function has no implemented overload
- **THEN** mapping fails with a stable unsupported-feature diagnostic naming the expression, and the memory governor records no reservation

#### Scenario: Input resolution
- **WHEN** a property expression is resolvable to an input position
- **THEN** it maps to a reference to that position, even if it also has children or is a function

#### Scenario: Unresolvable reference
- **WHEN** a property expression has no input position
- **THEN** mapping fails with a diagnostic naming the expression's rendered text, before any evaluator is created

### Requirement: Immutable descriptions and worker-local evaluators
An evaluator description SHALL be immutable and shareable across workers. Each worker SHALL create its own evaluator from it. An evaluator owns its result buffers, reuses them for every batch, and releases them exactly once when it is closed. Closing is idempotent.

#### Scenario: Per-worker instances
- **WHEN** two workers create evaluators from one description and evaluate different batches concurrently
- **THEN** results are independent and equal to evaluating each batch alone

#### Scenario: Release on close
- **WHEN** an evaluator is closed after success, after an evaluation error, or without ever evaluating
- **THEN** every buffer it owned is released once, and the scope reports no leaked lease

### Requirement: Null propagation
A function with a propagating null rule SHALL give null exactly when an argument is null, never evaluating on null arguments' values, so a null row never errs; `IS NULL` and `IS NOT NULL` see validity and give valid results. `AND` SHALL be false if an operand is a valid false, else null if one is null, else true; `OR` true if one is a valid true, else null if one is null, else false; `NOT` negates, null staying null. Validity uses Arrow polarity. Every tier SHALL apply these rules identically.

#### Scenario: Null argument
- **WHEN** a comparison or `CONTAINS` has a null argument at a selected row
- **THEN** the result at that row is null

#### Scenario: Null input to a fallible function
- **WHEN** string-to-date conversion sees a null row holding the bytes `"x"`, and `INT64` division sees a null dividend over a zero divisor
- **THEN** both results are null and no error is recorded, in the interpreted kernels and in a fused stage

#### Scenario: Null arithmetic operand
- **WHEN** `x / 0`, `x + 9223372036854775807` and `-x` are evaluated at a selected row where `x` is null
- **THEN** each result is null and no error is raised

#### Scenario: Null tests
- **WHEN** `IS NULL` and `IS NOT NULL` evaluate a batch containing nulls
- **THEN** every selected result is valid, `IS NULL` true and `IS NOT NULL` false exactly where the argument is null

#### Scenario: Garbage under null
- **WHEN** a null input row holds an arbitrary data value
- **THEN** no result depends on that value, on any tier

#### Scenario: AND truth table
- **WHEN** `AND` evaluates all nine combinations of true, false and null
- **THEN** false dominates, null results only when no operand is false, and true results only when both are true

#### Scenario: OR truth table
- **WHEN** `OR` evaluates all nine combinations of true, false and null
- **THEN** true with anything gives true, false with false gives false, and every other combination gives null

#### Scenario: NOT truth table and filter
- **WHEN** `NOT` evaluates true, false and null, and a filter evaluates `NOT` over a column holding true, false and null
- **THEN** the results are false, true and null, and only the false rows remain selected, in their original order

### Requirement: Filter selection
Evaluating an expression as a filter SHALL keep only rows whose result is valid and true. It SHALL refine the batch's selection in place in the input row domain, preserving ascending positions, and SHALL NOT copy or compact vector data. A projection SHALL preserve input positions. Over a bitmask selection the refined selection SHALL be a bitmask over the same row domain; over an all or indexed selection it SHALL be indexed.

#### Scenario: Null and false rows dropped
- **WHEN** a filter evaluates to true, false and null on different rows
- **THEN** only the true rows remain selected, in their original order

#### Scenario: Selection form kept
- **WHEN** a filter runs over a bitmask selection, and over an all selection
- **THEN** the first refined selection is a bitmask over the same row domain, and the second is indexed

#### Scenario: No row passes
- **WHEN** no selected row passes
- **THEN** the selection becomes empty and the filter reports that no row passed

### Requirement: Selection forms
Every tier SHALL support all, indexed and bitmask selections, empty and partial batches up to the vector capacity, and sliced inputs at a non-zero, unaligned base. Results SHALL be defined at every selected position. Unselected variable-width, offset or nested positions SHALL NOT be read. Unselected fixed-width positions MAY be read only by operations whose definitions cannot fail, with their results discarded; no unselected row SHALL raise an error or form an address outside the batch.

#### Scenario: Selection-form equivalence
- **WHEN** an expression is evaluated over the same selected rows as an all, an indexed and a bitmask selection
- **THEN** the results at the selected positions are identical

#### Scenario: Unselected garbage is ignored
- **WHEN** unselected positions of an input hold invalid UTF-8 offsets or arbitrary bytes, or a value on which a conversion would fail
- **THEN** evaluation reads none of the variable-width ones, raises no error for them, and succeeds

#### Scenario: Empty, tail and sliced batches
- **WHEN** an expression is evaluated over an empty batch, a batch of one row, a batch one row short of capacity, a row count that is not a multiple of 64, and a slice with a non-zero base
- **THEN** each result equals the row reference result and no out-of-range address is formed

#### Scenario: Unselected fixed-width lanes do not leak
- **WHEN** an `INT64` comparison is evaluated over a `BITMASK` selection whose unselected positions hold arbitrary values
- **THEN** the results at the selected positions equal the row reference results, and no unselected position appears in the output selection

### Requirement: Flat and unflat inputs
A flat input SHALL be read once at its single selected position and applied to every selected row of the unflat inputs. A result over only flat inputs SHALL be flat; a result over unflat inputs SHALL share their row domain. Unflat inputs from different factorization domains in one expression, `CASE` included, MUST be rejected when the evaluator is created, with a planner invariant error naming the expression.

#### Scenario: Flat constant broadcast
- **WHEN** an unflat property is compared with a flat literal
- **THEN** each selected row is compared with the literal, and the result shares the property's row domain

#### Scenario: All-flat filter
- **WHEN** a filter over only flat inputs is evaluated
- **THEN** it reports whether the single tuple passes and leaves the selection unchanged

#### Scenario: Two unflat domains
- **WHEN** an expression references unflat vectors of two different factorization domains
- **THEN** evaluator creation fails with a planner invariant error naming the expression

#### Scenario: Flat CASE condition with unflat branches
- **WHEN** a flat WHEN selects an alternative whose THEN is an unflat column
- **THEN** every selected row takes that THEN's value

### Requirement: Error messages and context
An evaluation error SHALL carry its kind (conversion, runtime or overflow), a message naming the offending value or operands, operator or function and type, and the failing expression's span, rendered text and row as structured fields; queries surface it as `LBJ-processor-execution-failed`, and every tier raises an equal error. Building the message and context MUST happen only on the failure path. A failed batch SHALL publish no result and leave the input selection unchanged.

#### Scenario: Conversion error
- **WHEN** string-to-date conversion fails on `"1990-13-01"`
- **THEN** the error is a conversion error whose message names `1990-13-01` and `DATE`, and it names the expression's source span and rendered text

#### Scenario: No partial publication
- **WHEN** evaluation of a batch fails after earlier rows refined the working selection and wrote projected values
- **THEN** no result of that batch is published, the input selection is unchanged, and the evaluator can still be closed without leaks

### Requirement: Cancellation between batches
Evaluating one batch SHALL be bounded by the batch capacity, and nested child traversal by bounded child batches. Callers SHALL observe cancellation between batches. A cancelled evaluation loop SHALL leave no published partial result and no outstanding lease after its evaluators close.

#### Scenario: Cancel mid-stream
- **WHEN** a multi-batch evaluation loop is cancelled after some batches
- **THEN** no further batch is evaluated, and after close the governor and scope return to their baselines

### Requirement: Short-circuit row needs
Every tier SHALL use three-valued short-circuit. The root is needed at every selected row; a node needed at some rows needs its children there, except: the right operand of `AND` only where the left is true or null; of `OR` only where the left is false or null; each WHEN, THEN and ELSE of a `CASE` only on its rows ("CASE evaluates each branch over its own rows"); and an operand of a function returning an operand chosen by earlier ones (such as `COALESCE`) only where they leave it undecided.

#### Scenario: False AND skips a failing right operand
- **WHEN** `AND` has a false left operand and a right operand that fails to convert a date on the same row
- **THEN** the result at that row is false and no error is raised, on every tier

#### Scenario: True OR skips a failing right operand
- **WHEN** `OR` has a true left operand and a right operand that fails on the same row, including a fused `x = 0 OR 10 / x > 1` over `x` = 0
- **THEN** the result at that row is true and no error is raised, on every tier

#### Scenario: Error-free operand evaluated densely
- **WHEN** the right operand of an `AND` is an `INT64` comparison, whose definition cannot fail, and a tier evaluates it at every selected row, including rows where the left operand is false
- **THEN** the values, validity and filter selection equal the row reference evaluator's

#### Scenario: Later filter sees the refined selection
- **WHEN** a region filters `c.length > 1000` and then filters a date conversion that would fail only on rows the first filter rejected
- **THEN** no error is raised

#### Scenario: Simplified-away operand
- **WHEN** `MATCH (p:Person) WHERE p.ID / 0 = 1 OR true RETURN p.ID` is executed
- **THEN** no division error is raised

### Requirement: Deferred first-error order
A fallible operation SHALL raise only at rows where it is needed; a tier MAY compute it at other selected rows if results and failures there are discarded with no effect. For one plan and input every tier SHALL fail exactly when the row reference evaluator fails, with its error, failing node and row: nodes in post order (children before parents, left to right), each over its needed rows; the first failing node reports its lowest failing row, before any selection result.

#### Scenario: AND evaluates its right operand on true and null rows
- **WHEN** `AND` has a left operand that is false at rows 1 and 2, null at row 3 and true at row 5, and a right operand that fails to convert a date at rows 1, 3 and 5
- **THEN** every tier fails with the conversion error at row 3

#### Scenario: Earlier node wins over earlier row
- **WHEN** a filter `TO_DATE(a) < d AND TO_DATE(b) < d` fails for `a` only at row 9 and for `b` only at row 2, where `TO_DATE(a) < d` is true at row 2
- **THEN** every tier reports the conversion error of `TO_DATE(a)` at row 9

#### Scenario: Deterministic first error
- **WHEN** a batch has invalid date strings at several selected rows, under every selection form
- **THEN** the error reports the value at the lowest selected position, the same on every tier

#### Scenario: Error before empty selection
- **WHEN** a filter's predicate fails at one selected row and is false at every other selected row
- **THEN** the batch fails with the conversion error, and the empty selection is not reported

#### Scenario: CASE error order
- **WHEN** a THEN of the first alternative fails at row 9 and the ELSE fails at row 2, evaluated by the row reference evaluator, the interpreted kernels and a fused stage
- **THEN** all three report the first alternative's error at row 9, and a THEN that would fail only at rows its WHEN does not match raises nothing

#### Scenario: Casts and negation follow the same order
- **WHEN** a cast over a batch fails at rows 4 and 9, and `-n.u8 + n.u8 / (n.u8 - n.u8)` and `n.u8 / (n.u8 - n.u8) + -n.u8` are evaluated over rows with a non-zero `u8`
- **THEN** every tier reports row 4's cast error, then the negation's overflow error for the first expression and the divide-by-zero runtime error for the second

### Requirement: CASE evaluates each branch over its own rows
A `CASE` SHALL evaluate each WHEN over the selected rows no earlier WHEN matched, each THEN over the rows its WHEN matched, and the ELSE over the remaining rows. A null WHEN result SHALL count as no match. A missing ELSE SHALL give null. Every supported result type SHALL be copied from its branch without converting values. Errors follow "Deferred first-error order".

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

#### Scenario: Result types
- **WHEN** `CASE` results of type `BOOL`, `INT64`, `DATE`, `STRING`, `INTERNAL_ID` and `LIST(INT64)` are evaluated with nulls in each branch
- **THEN** every value and null equals the row reference evaluator's

### Requirement: Scalar comparison order
Comparisons SHALL order strings by unsigned byte order with a proper prefix less than the longer string, internal IDs by table ID then offset (both unsigned), unsigned integer types (`UINT8` to `UINT64`, `UINT128`) as unsigned values, and `INT128` as signed 128-bit values. Floating and interval comparisons follow "Floating-point order and equality" and "Interval equality and order".

#### Scenario: String ordering
- **WHEN** strings are compared where one is a byte prefix of the other, or where bytes differ above `0x7F`
- **THEN** the order is unsigned byte order, and a proper prefix is less than the longer string

#### Scenario: Internal-ID ordering
- **WHEN** internal IDs with different table IDs and offsets are compared
- **THEN** the order is by table ID first, then offset, both unsigned

#### Scenario: Unsigned and 128-bit ordering
- **WHEN** `UINT8` 200 is compared with 100, `UINT64` 18446744073709551615 with 1, `INT128` -1 with 2^64, and `UINT128` 2^127 with 1
- **THEN** 200, 18446744073709551615, 2^64 and 2^127 compare greater, never as negative signed values

### Requirement: Floating-point order and equality
`FLOAT` and `DOUBLE` comparisons SHALL be IEEE 754: with a NaN operand `=`, `<`, `<=`, `>`, `>=` are false and `<>` true; -0.0 equals 0.0. Key equality SHALL offer join equality (IEEE; NaN equals nothing; two nulls unequal) and grouping equality (every NaN of any sign and payload equals every NaN; a null equals a null). Key hashes SHALL hash both zeros as `murmurhash64(0)` and every NaN as the canonical NaN (`0x7fc00000`, `0x7ff8000000000000`). Nested comparisons compose leaf comparisons.

#### Scenario: NaN operands
- **WHEN** `NaN` and `1.0` are compared with each operator in both operand orders over columns, in the interpreted, generated and row-reference tiers
- **THEN** `<>` is true and the other five are false in both orders

#### Scenario: Filter over NaN
- **WHEN** `MATCH (n:T) WHERE n.d < 0.0 RETURN n.d` runs over rows holding -1.0, 1.0 and NaN
- **THEN** only the row -1.0 is returned

#### Scenario: NaN constant
- **WHEN** a column holding NaN, nulls and finite values is compared with a NaN constant on either side with each operator, as a filter and as a projection
- **THEN** every non-null row is false except under `<>`, where it is true, null rows are null, and every tier equals the row reference evaluator

#### Scenario: Signed zero
- **WHEN** -0.0 and 0.0 are compared with `=`, `<` and `>`
- **THEN** the results are true, false and false

#### Scenario: Floating key equality
- **WHEN** the `DOUBLE` pairs (-0.0, 0.0), (NaN, NaN) with one bit pattern, (NaN, -NaN) and (1.5, 1.5) are compared under join equality and under grouping equality
- **THEN** join equality gives true, false, false and true, and grouping equality gives true, true, true and true

#### Scenario: Floating hash values
- **WHEN** the `DOUBLE` and `FLOAT` keys 0.0, -0.0, 1.5, -inf and two NaNs with different payloads are hashed
- **THEN** each non-NaN, non-zero hash is `murmurhash64` of the bit pattern zero-extended to 64 bits, 0.0 and -0.0 hash alike, and the two NaNs hash alike, as the canonical NaN

### Requirement: Interval equality and order
`INTERVAL` comparisons, key equality (join and grouping), key hashes, `IN`, list and map key lookups SHALL use the normalized key `(keyDays, keyMicro)`, `keyDays = 30*months + days + floorDiv(micros, 86400000000)`, `keyMicro = floorMod(micros, 86400000000)`, computed exactly without overflow, ordered lexicographically. The key hash SHALL be `murmurhash64(keyDays) XOR murmurhash64(keyMicro)`. A null operand gives a null comparison.

#### Scenario: Thirty-day normalization
- **WHEN** `interval('1 month')` is compared with `interval('30 days')` and `interval('720 hours')`
- **THEN** `=`, `<=` and `>=` are true and `<>`, `<` and `>` are false

#### Scenario: Exact carries
- **WHEN** `interval('29 days 24 hours')` is compared with `interval('1 month')`, and (0, 30, -1) with (0, 29, 86399999999)
- **THEN** each pair is equal

#### Scenario: Exactly one order relation
- **WHEN** seeded pairs, including every combination of the field extremes (-2^31, -2^31, -2^63) and (2^31-1, 2^31-1, 2^63-1), are compared
- **THEN** exactly one of `<`, `=` and `>` holds for each pair, `<>` is the negation of `=`, `<=` and `>=` agree, the order is transitive, and no error is raised

#### Scenario: Interval keys
- **WHEN** `1 month` is compared as a key with `30 days`, `720 hours`, `29 days 24 hours` and `31 days`, and `1 month`, `30 days` and `720 hours` are hashed
- **THEN** the first three pairs are equal and the last is not, under join and grouping equality, and all three hashes equal `murmurhash64(30) XOR murmurhash64(0)`

#### Scenario: Nulls propagate
- **WHEN** either operand of an interval comparison is null
- **THEN** the comparison is null

### Requirement: Key hash definitions
Each key type SHALL have one per-value hash definition used by every hash path, and keys equal under a key equality SHALL hash alike. Defaults: integers and `BOOL` as `murmurhash64` of the value widened to 64 bits (signed sign-extended, unsigned zero-extended); 128-bit as `murmurhash64(low) XOR murmurhash64(high)`; decimals as their physical integer; timestamps as their stored `INT64`; strings, internal IDs, nulls and combining as native `Hash`/`CombineHash`.

#### Scenario: Native hash values
- **WHEN** keys of `BOOL`, every integer type, `SERIAL`, `DATE`, `STRING` and `INTERNAL_ID`, including null, negative integers and strings of one to 25 bytes, are hashed
- **THEN** every hash equals the native hash for that key, and a null hashes to the native null hash

#### Scenario: Signed and unsigned widths of one byte pattern
- **WHEN** the `INT8` value -1 and the `UINT8` value 255 are hashed
- **THEN** each hash equals native's hash for that value, and the two hashes differ

#### Scenario: Exact numeric and timestamp hash values
- **WHEN** the `INT128` keys -1, 0, 2^64 and -2^127, the `UINT128` key 2^128 − 1, the `DECIMAL(4, 2)` and `DECIMAL(38, 2)` keys -0.01, and the `TIMESTAMP_NS` key `Long.MIN_VALUE` are hashed
- **THEN** each equals native's hash for that key, the `DECIMAL(4, 2)` key hashes as the `INT16` value -1, and the timestamp as the same `INT64` value

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash, left to right

#### Scenario: Unsupported key type
- **WHEN** a key of a type without a hash definition is hashed, even one whose layout has the width of a supported type
- **THEN** it is rejected

### Requirement: Key equality
Key equality SHALL compare key values of two vectors at given position pairs, one Boolean per pair with no per-pair object, under a key equality the caller chooses explicitly: join equality (a null equals nothing) or grouping equality (a null equals a null). Integer types compare as their widened value, 128-bit types and decimals by both words or the physical integer, timestamps by the stored `INT64`. Floating and interval keys follow their cross-cutting requirements.

#### Scenario: Equality with nulls
- **WHEN** pairs of equal values, unequal values, a null and a value, and two nulls are compared under join equality and then under grouping equality
- **THEN** the results are true, false, false, false, and then true, false, false, true

#### Scenario: 128-bit key equality
- **WHEN** the `INT128` pairs (2^64, 2^64), (2^64, 0) and (1, 2^64 + 1), which share a low or high word, are compared
- **THEN** the results are true, false and false

#### Scenario: Timestamp key equality
- **WHEN** the `TIMESTAMP_NS` pairs (1500, 1500) and (1500, 1000) are compared
- **THEN** the results are true and false, although both values of the second pair have the same value text

### Requirement: Count aggregate inputs
Count inputs SHALL be computed over a batch's selected rows times a caller-supplied multiplicity: `COUNT(*)` counts every selected row, `COUNT(x)` only selected rows where `x` is valid. Aggregate state SHALL remain owned by the caller. A product that overflows the 64-bit signed range MUST fail deterministically instead of wrapping.

#### Scenario: Count with nulls and multiplicity
- **WHEN** `COUNT(x)` and `COUNT(*)` are computed over a selection with nulls and multiplicity 3
- **THEN** the results are 3 times the valid selected rows and 3 times the selected rows

#### Scenario: Factorized count input
- **WHEN** the counted vector is flat and the caller's multiplicity includes the selected counts of other unflat domains
- **THEN** the result equals the count over the flattened tuples, with no flattening performed

#### Scenario: Count overflow
- **WHEN** the count product exceeds the 64-bit signed range
- **THEN** the computation fails with a deterministic overflow error

### Requirement: Row reference evaluator
An independent row reference evaluator SHALL evaluate a bound expression on one row of values, computing each function by calling its per-value definition (function/registry "One per-value definition per overload"). It MUST NOT use the vector evaluators, kernels, fused stages, or the emitter's selection, null and loop handling, and SHALL compute `INTERVAL` operations with exact integers and calendar dates, sharing no code with the interval kernels. It is test infrastructure only.

#### Scenario: Differential agreement
- **WHEN** seeded random batches covering nulls, all selection forms, flat and unflat inputs, empty and multibyte strings, and dates are evaluated by the vector evaluators and the row reference evaluator
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Oracle independence
- **WHEN** the row reference evaluator's compiled references are inspected
- **THEN** it references definition classes and their leaf helpers, and no build-time kernel, evaluator, emitter, generated-stage class, interval kernel or interval math helper

### Requirement: All tiers equal the row reference
Interpreted, eager, tiered and adaptive execution SHALL give the row reference evaluator's values, validity, selected positions, selection form, flat results, first errors and per-operator row counts, over every selection form, flat and unflat inputs and sliced buffers, for every implemented operation, nested and graph values included. Floating values SHALL agree bit for bit. Adaptive execution switches only at a morsel boundary.

#### Scenario: Scalar and numeric tier differential
- **WHEN** seeded batches with nulls, overflow edges, zero divisors, NaNs, signed zeros, infinities, 128-bit carries, decimal rescaling ties, timestamps with sub-unit remainders and overflowing conversions are evaluated by the scalar evaluators, the eager generated filter and projection, and the row reference evaluator
- **THEN** results (floating by bit pattern), validity, filter selections and first errors are identical

#### Scenario: Interval tier differential
- **WHEN** seeded `INTERVAL`, `DATE` and `TIMESTAMP` operands, with extremes, nulls and equal values of different spelling, run through every interval operator on every tier
- **THEN** values, spelling, nulls, selections and the first error equal the row reference evaluator

#### Scenario: Nested tier differential
- **WHEN** random list, array, struct, map and union values with null parents, fields and members, slices, flat captures and every selection form evaluate in the row reference, interpreted, eager and adaptive modes, including a list region with an explicit fusion boundary
- **THEN** all modes return equal typed values, copies and errors

#### Scenario: Queries on every tier
- **WHEN** `OR`, `IS NULL`, `NOT`, arithmetic and `CASE` queries run in interpreted, eager and adaptive execution with 1 and 3 workers
- **THEN** every mode returns the same rows and per-operator row counts, and an arithmetic error fails the query in every mode

### Requirement: Expression allocation
Expression evaluation on every tier, including `CASE`, nested values, node, relationship and path assembly, path functions and quantifiers, SHALL meet architecture/code-rules "Steady-state allocation budget": result buffers, child vectors, scratch selections, error sinks and traversal capacity are reused. Output size arithmetic SHALL be checked before allocation or writes; failure SHALL discard untransferred output and close borrowed authority.

#### Scenario: Scalar allocation budget
- **WHEN** each implemented function, a filter over a conjunction, and a `CASE` with two alternatives and an ELSE are evaluated repeatedly over warmed batches
- **THEN** per-thread allocated bytes per batch are within the steady-state budget, and the governor records no allocation after the first batch

#### Scenario: Nested and graph values are warm
- **WHEN** list constructors, extraction, comparison, transform and filter, `STRUCT_PACK`, `STRUCT_EXTRACT`, `MAP`, `MAP_EXTRACT`, `UNION_VALUE`, node, relationship and path values of lengths 0 to 3 with STRING and LIST properties, `nodes`, `rels`, `properties` and `ALL` run over warmed batches of varying row counts inside reserved capacity
- **THEN** heap allocation per batch stays within a documented schema-sized constant independent of row count and list or path length, and native allocation, scope-registration and arena counters do not increase per batch

#### Scenario: Excessive output or cancellation
- **WHEN** `RANGE` or a constructor exceeds representable offsets or the budget, or a long lambda is cancelled
- **THEN** a deterministic managed error occurs before invalid access, and no partial result, leaked lease or retained page escapes

### Requirement: Constant divisors that cannot fail
An integer `/` or `%` (`INT8` to `UINT64`, `SERIAL`) whose divisor is a non-null constant other than 0 and -1, directly or under integer casts, SHALL count as error-free wherever the engine asks whether an expression may raise: an `AND` or `OR` over it MAY evaluate it densely on every tier, and it does not make its conjunct one that may raise. Its dividend and the casts keep their own error behaviour. A zero, minus-one, null, column, parameter, `INT128` or non-integer divisor SHALL keep the division fallible.

#### Scenario: A remainder by a constant evaluates densely
- **WHEN** `MATCH (p:Person) WHERE (p.id > 100 AND p.id % 3 = 0) OR p.id % 7 = 2 RETURN count(*)` runs interpreted and with eager code generation
- **THEN** the `AND` and `OR` evaluate both operands densely, the region compiles, and the count equals the definition's

#### Scenario: A zero divisor keeps the short-circuit
- **WHEN** `MATCH (p:Person) WHERE p.id < 0 AND p.id % 0 = 1 RETURN count(*)` and the same query with `p.id > 5` run on every tier
- **THEN** the first returns 0 without an error, and the second fails with `Modulo by zero.`

#### Scenario: Only safe constants count
- **WHEN** a remainder's divisor is the constant 0, -1 or null, a column, a parameter, or an integer constant under a narrowing cast
- **THEN** the remainder may raise, and so does a remainder by a safe constant whose dividend may raise
