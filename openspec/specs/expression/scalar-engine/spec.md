# scalar-engine Specification

## Purpose

Evaluates bound scalar expressions over selected `ValueVector` batches with native `v0.22.1` semantics. It runs the build-time generated kernels, which are the complete fallback for generated stages; the row reference evaluator is the semantic oracle, and it is checked against an independent row reference evaluator and native fixtures.

## Requirements

### Requirement: Native evaluator families
Expression evaluation SHALL be organized by the native `v0.22.1` evaluator families: literal, reference, function, case, path, node/rel pattern, lambda parameter, and list lambda. Every family is implemented for the declared query subset. An expression outside that subset SHALL fail at mapping with a stable unsupported-feature diagnostic, before any buffer is allocated.

#### Scenario: Implemented families evaluate
- **WHEN** an expression tree of literals, column references, implemented functions, `CASE` expressions, node or relationship values and path values is evaluated
- **THEN** each node is evaluated by the evaluator of its native family and produces the native result, except where a recorded divergence states otherwise

#### Scenario: Placeholder family fails before allocation
- **WHEN** an evaluator is requested for an expression whose function has no implemented overload
- **THEN** mapping fails with a stable unsupported-feature diagnostic naming the expression, and the memory governor records no reservation

### Requirement: Expression mapping from bound expressions
Bound expressions SHALL be mapped to evaluator descriptions using a caller-supplied resolution from expression unique names to input chunk and vector positions. An expression that is neither resolvable as an input, nor a literal, nor an implemented function MUST fail at mapping with a stable diagnostic naming the expression.

#### Scenario: Input resolution
- **WHEN** a property expression is resolvable to an input position
- **THEN** it maps to a reference to that position, even if it also has children or is a function

#### Scenario: Unresolvable reference
- **WHEN** a property expression has no input position
- **THEN** mapping fails with a diagnostic naming the expression's rendered text, before any evaluator is created

#### Scenario: Unimplemented overload
- **WHEN** a function expression's overload has no scalar implementation
- **THEN** mapping fails with the stable unsupported-feature diagnostic naming the function and its signature

### Requirement: Immutable descriptions and worker-local evaluators
An evaluator description SHALL be immutable and shareable across workers. Each worker SHALL create its own evaluator from it. An evaluator owns its result buffers, reuses them for every batch, and releases them exactly once when it is closed. Closing is idempotent.

#### Scenario: Per-worker instances
- **WHEN** two workers create evaluators from one description and evaluate different batches concurrently
- **THEN** results are independent and equal to evaluating each batch alone

#### Scenario: Release on close
- **WHEN** an evaluator is closed after success, after an evaluation error, or without ever evaluating
- **THEN** every buffer it owned is released once, and the scope reports no leaked lease

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `INTERVAL`, `STRING`, and `INTERNAL_ID`; three-valued `AND` and `OR`; three-valued `NOT`; `IS NULL` and `IS NOT NULL`; `CONTAINS`; string-to-date conversion; the casts among the integer, 128-bit, decimal and floating types that native defines; the casts among `DATE` and the timestamp types; the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over every integer type, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`; the decimal overloads of `+`, `-`, `*`, `%` and `NEGATE`; `^` over `DOUBLE`; and the `INTERVAL`, `DATE` and `TIMESTAMP` operators of the interval requirements below. Results SHALL equal native `v0.22.1` results for the same values, except where a requirement records a divergence from native (corpus intent `beyond-native`); the expression fixture records each such case with native's result and Ladybug4j's.

#### Scenario: Native fixture equivalence
- **WHEN** each implemented function is evaluated over the native expression fixture values
- **THEN** every value and null equals the captured native result, except in the records whose kind ends in `-beyond-native`, where it equals the recorded Ladybug4j result

#### Scenario: String ordering
- **WHEN** strings are compared where one is a byte prefix of the other, or where bytes differ above `0x7F`
- **THEN** the order is unsigned byte order, and a proper prefix is less than the longer string

#### Scenario: Internal-ID ordering
- **WHEN** internal IDs with different table IDs and offsets are compared
- **THEN** the order is by table ID first, then offset, both unsigned

#### Scenario: Containment with edge needles
- **WHEN** `CONTAINS` evaluates an empty needle or a needle longer than the value, as a constant and as a per-row needle, in the interpreted, generated and row-reference tiers
- **THEN** the empty needle is contained in every non-null value, the longer needle in none, a null operand gives null, and every tier equals the row reference evaluator

#### Scenario: Unsigned ordering
- **WHEN** `UINT8` 200 is compared with `UINT8` 100, and `UINT64` 18446744073709551615 with `UINT64` 1
- **THEN** the larger unsigned value compares greater in both cases, never as a negative signed value

#### Scenario: Floating fixture equivalence
- **WHEN** each floating comparison, arithmetic overload, `^` and cast is evaluated over the native expression fixture pairs, which include NaN, -0.0, 0.0, ±inf, subnormals, the largest finite values and values halfway between integers
- **THEN** every result bit pattern, null and error equals the captured native result, except in the `float-compare-beyond-native` and `float-cast-error-beyond-native` records, where it equals the recorded Ladybug4j result

#### Scenario: Exact numeric fixture equivalence
- **WHEN** each comparison, arithmetic overload and cast over `INT128`, `UINT128` and `DECIMAL` is evaluated over the native expression fixture pairs, which include each type's extremes, zero, values whose low word is all ones, decimals at `±(10^p − 1)` and values ending in 5 at the dropped digit
- **THEN** every result value, null and error equals the captured native result, except in the `exact-negate-beyond-native`, `exact-arith-error-beyond-native` and `exact-cast-error-beyond-native` records, where it equals the recorded Ladybug4j result

#### Scenario: 128-bit ordering
- **WHEN** `INT128` -1 is compared with `INT128` 2^64, and `UINT128` 2^127 with `UINT128` 1
- **THEN** -1 is less than 2^64, and 2^127 is greater than 1, never compared as a signed value

#### Scenario: Timestamp fixture equivalence
- **WHEN** each comparison and cast over `DATE` and the timestamp types is evaluated over the native expression fixture pairs, which include values before the epoch with a remainder below the target unit, each unit's `INT64` limits, dates beyond the `TIMESTAMP_NS` range and a `TIMESTAMP_NS` pair that differs only below one microsecond
- **THEN** every result value, null and error equals the captured native result

#### Scenario: Interval fixture equivalence
- **WHEN** the interval records of the expression fixture are evaluated
- **THEN** every value, null and error equals the captured native result, except in the records whose kind ends in `-beyond-native`, where it equals the recorded Ladybug4j result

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

### Requirement: Filter selection
Evaluating an expression as a filter SHALL keep only rows whose result is valid and true. It SHALL refine the batch's selection in place in the input row domain, preserving ascending positions, and SHALL NOT copy or compact vector data.

#### Scenario: Null and false rows dropped
- **WHEN** a filter evaluates to true, false, and null on different rows
- **THEN** only the true rows remain selected, in their original order

#### Scenario: Selection form kept
- **WHEN** a filter runs over a bitmask selection
- **THEN** the refined selection is a bitmask over the same row domain; over an all or indexed selection it is indexed

#### Scenario: No row passes
- **WHEN** no selected row passes
- **THEN** the selection becomes empty and the filter reports that no row passed

### Requirement: Selection forms, tails, and slices
Evaluation SHALL support all, indexed, and bitmask selections, empty batches, partial final batches, and sliced inputs whose window starts at a non-zero base. Results SHALL be defined at every selected position, aligned with the input positions. Unselected positions of variable-width, offset, or nested inputs SHALL NOT be read. Unselected fixed-width positions within the batch MAY be read only by operations whose definitions cannot fail, and their results SHALL be discarded.

#### Scenario: Selection-form equivalence
- **WHEN** an expression is evaluated over the same selected rows as an all, an indexed, and a bitmask selection
- **THEN** the results at the selected positions are identical

#### Scenario: Unselected garbage is ignored
- **WHEN** unselected positions of an input hold invalid UTF-8 offsets or arbitrary bytes
- **THEN** evaluation reads none of them and succeeds

#### Scenario: Empty, tail, and sliced batches
- **WHEN** an expression is evaluated over an empty batch, a batch of one row, a batch one row short of capacity, and a slice with a non-zero base
- **THEN** each result equals the row reference result

#### Scenario: Unselected fixed-width lanes do not leak
- **WHEN** an `INT64` comparison is evaluated over a `BITMASK` selection whose unselected positions hold arbitrary values
- **THEN** the results at the selected positions equal the row reference results, and no unselected position appears in the output selection

### Requirement: Flat and unflat inputs
A flat input SHALL be read once at its single selected position and applied to every selected row of the unflat inputs. A result over only flat inputs SHALL be flat. A result over unflat inputs SHALL share their row domain. Unflat inputs from different factorization domains in one expression MUST be rejected when the evaluator is created.

#### Scenario: Flat constant broadcast
- **WHEN** an unflat property is compared with a flat literal
- **THEN** each selected row is compared with the literal, and the result shares the property's row domain

#### Scenario: All-flat filter
- **WHEN** a filter over only flat inputs is evaluated
- **THEN** it reports whether the single tuple passes and leaves the selection unchanged

#### Scenario: Two unflat domains
- **WHEN** an expression references unflat vectors of two different factorization domains
- **THEN** evaluator creation fails with a planner invariant error naming the expression

### Requirement: Error messages and context
An evaluation error SHALL carry the native `v0.22.1` message text, unchanged. It SHALL also expose the failing expression's source span and rendered text, and the failing row position, as structured fields. Building the message and context MUST happen only on the failure path.

#### Scenario: Conversion error
- **WHEN** string-to-date conversion fails on `"1990-13-01"`
- **THEN** the message equals the native conversion message for that input, and the error names the expression's source span and rendered text

#### Scenario: No partial publication
- **WHEN** evaluation of a batch fails
- **THEN** no result of that batch is published, the input selection is unchanged, and the evaluator can still be closed without leaks

### Requirement: Cancellation between batches
Evaluating one batch SHALL be bounded by the batch capacity. Callers SHALL observe cancellation between batches. A cancelled evaluation loop SHALL leave no published partial result and no outstanding lease after its evaluators close.

#### Scenario: Cancel mid-stream
- **WHEN** a multi-batch evaluation loop is cancelled after some batches
- **THEN** no further batch is evaluated, and after close the governor and scope return to their baselines

### Requirement: Kernel descriptors
Each implemented kernel SHALL have one immutable, versioned descriptor that states its per-value definition method, its physical input and output types, null rule, error behavior, side effect, whether it is fusable and if not why, relative per-row cost, kernel ABI version, and native source location. Descriptors SHALL be the single place the kernel emitter reads these facts from.

#### Scenario: Descriptor coverage
- **WHEN** the descriptor registry is compared with the implemented function overloads
- **THEN** every implemented overload has exactly one descriptor for its physical types, and every descriptor's null rule, error behavior, and side effect equal the overload's

#### Scenario: Version change is visible
- **WHEN** a kernel's semantics change
- **THEN** its descriptor version changes, and a test pins every current descriptor version together with the definition body fingerprint

#### Scenario: Definition named
- **WHEN** the descriptor of `LESS_THAN(INT64, INT64)` is looked up
- **THEN** it names the `INT64` less-than definition method, and states no reason against fusion

### Requirement: Aggregate inputs: counts
Count inputs SHALL be computed over a batch's selected rows times a caller-supplied multiplicity: `COUNT(*)` counts every selected row, and `COUNT(x)` counts only selected rows where `x` is valid. Aggregate state SHALL remain owned by the caller. A product that overflows MUST fail instead of wrapping.

#### Scenario: Count with nulls and multiplicity
- **WHEN** `COUNT(x)` and `COUNT(*)` are computed over a selection with nulls and multiplicity 3
- **THEN** the results are 3 times the valid selected rows and 3 times the selected rows

#### Scenario: Factorized count input
- **WHEN** the counted vector is flat and the caller's multiplicity includes the selected counts of other unflat domains
- **THEN** the result equals the count over the flattened tuples, with no flattening performed

#### Scenario: Count overflow
- **WHEN** the count product exceeds the 64-bit signed range
- **THEN** the computation fails with a deterministic overflow error

### Requirement: Aggregate inputs: key hashing
Each key type SHALL have exactly one per-value hash definition, and the aggregate input path, the vector hash kernels and the hash table (processor/hash-table, requirement "One key hash definition per key type") SHALL all use it. Keys that compare equal under the requirement "Aggregate inputs: key equality" SHALL hash alike. Native `v0.22.1` `Hash` and `CombineHash` are the default definitions, and a definition MAY depart from native only under the rules of the hash-table requirement "One key hash definition per key type"; while the defaults hold, the scenarios below pin them. The default definitions cover `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `INTERVAL`, `STRING`, and `INTERNAL_ID`, selected by the key's logical type: an integer key SHALL hash as native's `murmurhash64` of its value converted to 64 bits, sign-extended for signed types and zero-extended for unsigned types; a 128-bit key as `murmurhash64` of its low word XOR `murmurhash64` of its high word; a decimal key as its physical integer type; a timestamp key as `murmurhash64` of its stored `INT64` value; an `INTERVAL` key as `murmurhash64(keyDays) XOR murmurhash64(keyMicro)` of its normalized key (a recorded divergence from native, which hashes its three fields); and a floating key as `murmurhash64` of zero when it equals zero, of the canonical NaN's bit pattern (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`) when it is a NaN of any sign and payload, and otherwise of its bit pattern zero-extended to 64 bits. The NaN hash is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which hashes a NaN by its raw bits. A key of any other type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

#### Scenario: Native hash values
- **WHEN** keys of each supported type, including null, negative integers, and strings of one to 25 bytes, are hashed
- **THEN** every hash equals the native hash for that key

#### Scenario: Signed and unsigned widths of one byte pattern
- **WHEN** the `INT8` value -1 and the `UINT8` value 255 are hashed
- **THEN** each hash equals native's hash for that value, and the two hashes differ

#### Scenario: Floating hash values
- **WHEN** the `DOUBLE` and `FLOAT` keys 0.0, -0.0, 1.5, -inf and two NaNs with different payloads are hashed
- **THEN** each non-NaN hash equals native's hash for that key, 0.0 and -0.0 hash alike, and the two NaNs hash alike, as the canonical NaN; the expression fixture's `float-hash-beyond-native` records keep native's raw-bit NaN hashes

#### Scenario: Exact numeric hash values
- **WHEN** the `INT128` keys -1, 0, 2^64 and `-2^127`, the `UINT128` key 2^128 − 1, and the `DECIMAL(4, 2)` and `DECIMAL(38, 2)` keys -0.01 are hashed
- **THEN** each hash equals native's hash for that key, and the `DECIMAL(4, 2)` key hashes as the `INT16` value -1

#### Scenario: Timestamp hash values
- **WHEN** the `TIMESTAMP` key -1, the `TIMESTAMP_SEC` key 1577836800 and the `TIMESTAMP_NS` key `Long.MIN_VALUE` are hashed
- **THEN** each hash equals native's hash for that key, which is the hash of the same `INT64` value

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash

#### Scenario: Interval hash values
- **WHEN** `1 month`, `30 days` and `720 hours` are hashed
- **THEN** all three hashes equal `murmurhash64(30) XOR murmurhash64(0)`, and a null hashes to the native null hash

### Requirement: Aggregate inputs: key equality
Key equality SHALL compare key values of two vectors at given position pairs with native equality for each supported type, including every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128` and `DECIMAL` as equality of both 64-bit words or of the physical integer, each timestamp type as equality of its stored `INT64` value, `INTERVAL` as equality of its normalized key `(keyDays, keyMicro)` under both join and grouping equality (a recorded divergence from native `v0.22.1`, corpus intent `beyond-native`), and `DOUBLE` and `FLOAT` as the caller's chosen key equality: join equality, IEEE equality under which -0.0 equals 0.0 and a NaN equals no value, itself included, and two nulls are not equal; or grouping equality, under which additionally every NaN, of any sign and payload, equals every other NaN, and a null equals a null. The NaN rule of grouping equality is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`). The caller SHALL choose the equality explicitly. The result SHALL be one Boolean per pair, without per-pair objects.

#### Scenario: Equality with nulls
- **WHEN** pairs of equal values, unequal values, a null and a value, and two nulls are compared under join equality and then under grouping equality
- **THEN** the results are true, false, false, false, and then true, false, false, true

#### Scenario: Floating key equality
- **WHEN** the `DOUBLE` pairs (-0.0, 0.0), (NaN, NaN) with one bit pattern, (NaN, -NaN) and (1.5, 1.5) are compared under join equality and under grouping equality
- **THEN** join equality gives true, false, false and true, and grouping equality gives true, true, true and true

#### Scenario: 128-bit key equality
- **WHEN** the `INT128` pairs (2^64, 2^64), (2^64, 0) and (1, 2^64 + 1), which share a low or high word, are compared
- **THEN** the results are true, false and false

#### Scenario: Timestamp key equality
- **WHEN** the `TIMESTAMP_NS` pairs (1500, 1500) and (1500, 1000) are compared
- **THEN** the results are true and false, although both values of the second pair have the same native text

#### Scenario: Interval key equality
- **WHEN** `1 month` is compared with `30 days`, `720 hours`, `29 days 24 hours` and `31 days`
- **THEN** the first three pairs are equal, the last is not, and nulls follow the caller's chosen equality

### Requirement: Row reference evaluator
An independent row reference evaluator SHALL evaluate a bound expression on one row of values using per-value function semantics. It SHALL compute each function by calling that overload's per-value definition, and MUST NOT use the vector evaluators, the build-time kernels, the fused stages, or any selection, null, and loop handling of the kernel emitter. It is test infrastructure, not an execution path.

#### Scenario: Differential agreement
- **WHEN** seeded random batches covering nulls, all selection forms, flat and unflat inputs, empty strings, multibyte strings, and dates are evaluated by both the vector evaluators and the row reference evaluator
- **THEN** results, validity, filter selections, and first errors are identical

#### Scenario: Oracle independence
- **WHEN** the row reference evaluator's compiled references are inspected
- **THEN** it references definition classes and their leaf helpers, and no build-time kernel, evaluator, emitter, or generated-stage class

### Requirement: Benchmark expression coverage
Every filter, projection, and aggregate-input expression of the 30 bound benchmark queries SHALL map to evaluators and evaluate correctly through the scalar vector path and the row reference path.

#### Scenario: All benchmark expressions
- **WHEN** each benchmark query's expressions are mapped and evaluated over seeded batches of the benchmark schema types
- **THEN** every expression maps without an unsupported-feature error and its vector results equal the row reference results

### Requirement: Steady-state allocation budget
Evaluating a steady-state batch through the build-time kernels SHALL allocate no Java object per row and no heap array or native buffer per batch. Result buffers, scratch selections, error sinks, and evaluation state SHALL be reused across batches.

#### Scenario: Allocation budget
- **WHEN** each implemented function and a filter over a conjunction are evaluated repeatedly over warmed batches
- **THEN** per-thread allocated bytes per batch are within the steady-state budget of `common/vector-memory`, and the governor records no allocation after the first batch

### Requirement: List value semantics
The implemented list operations SHALL match pinned native values, null rules and errors. Constructors SHALL preserve null elements; extraction SHALL be 1-based with negative indices from the end and fail for zero or out-of-range indices. Slices SHALL use native inclusive normalized endpoints. IN SHALL use native LIST_CONTAINS semantics, where unmatched null elements do not turn false into null; for `INTERVAL` elements, `IN`, `LIST_CONTAINS` and `LIST_POSITION` SHALL compare by the normalized interval rule.

#### Scenario: Extraction errors
- **WHEN** [10,20] is extracted at indices 1, -1, 0 and 3
- **THEN** the first two values are 10 and 20, index zero fails with `List extract takes 1-based position.`, and index 3 fails with `list_extract(list, index): index=3 is out of range.`

#### Scenario: Native slice endpoints
- **WHEN** LIST_SLICE([10,20,30], 2, -1) and LIST_SLICE([10,20,30], 3, 1) execute
- **THEN** they return [20,30] and [] respectively

#### Scenario: Membership with nulls
- **WHEN** 2 IN [1,NULL], 1 IN [1,NULL] and NULL IN [1,NULL] execute
- **THEN** the values are false, true and null respectively

#### Scenario: Range endpoints and errors
- **WHEN** RANGE(1,3), RANGE(3,1,-1), RANGE(3,1), and RANGE(1,3,0) execute
- **THEN** they return [1,2,3], [3,2,1], [], and the native error `Step of range cannot be 0.` respectively

#### Scenario: Interval membership
- **WHEN** `interval('24 hours') IN [interval('1 day')]`, `list_contains([interval('1 month')], interval('30 days'))` and `list_position([interval('1 day')], interval('24 hours'))` are evaluated
- **THEN** they are true, true and 1, a recorded divergence from native (`beyond-native`, kind `defect`), which answers false, false and 0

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

### Requirement: List execution allocation and lifetime
List execution SHALL reuse governed output and traversal capacity, with no object per parent or element and no heap array or native allocation per warmed stable-capacity batch. Output size arithmetic SHALL be checked before allocation or writes. Child traversal SHALL observe cancellation between bounded child batches. Failure SHALL discard untransferred output and close all borrowed authority.

#### Scenario: Capacity is warm
- **WHEN** the steady-state allocation measurement measures small and full batches and long lists inside pre-reserved capacity for constructors, extraction, comparison, transform and filter
- **THEN** heap allocation is within a documented schema-sized constant and native allocation, scope-registration and arena counters do not increase per batch

#### Scenario: Excessive output or cancellation
- **WHEN** RANGE or a constructor exceeds representable offsets or budget, or a long lambda is cancelled
- **THEN** a deterministic managed error occurs before invalid access and no partial result, leaked lease or retained page escapes

### Requirement: List reference and tier equivalence
The independent row reference evaluator SHALL call the same per-value definitions as generated list kernels, with independent selection, null and loop handling. Interpreted, eager and adaptive execution SHALL agree on values, validity, selections, copies and first errors, including when a list region has an explicit fusion boundary.

#### Scenario: Seeded nested differential test
- **WHEN** generated random list/array values with nulls, slices, flat captures and every selection form evaluate in the row reference, interpreted, eager and adaptive modes
- **THEN** all modes return equal typed values and errors, and adaptive switching happens only at the existing morsel boundary

### Requirement: Struct value semantics
`STRUCT_PACK` SHALL produce a valid struct whose fields keep their argument values and nulls. `STRUCT_EXTRACT` SHALL return the field value of a valid struct and null for a null struct. Equality SHALL require equal field names and values in order, nested nulls compare equal, and ordering is field by field with a nested null ordering greater, as native `v0.22.1` does.

#### Scenario: Struct with null field
- **WHEN** `RETURN {a: 1, b: NULL}.b, {a: 1, b: 'x'}.a` executes over a STRING-typed `b`
- **THEN** it returns null and 1, and the packed struct itself is not null

#### Scenario: Nested null ordering
- **WHEN** a valid `STRUCT(a INT64)` with a null `a` is compared with `{a: 1}` using `<` and `=`
- **THEN** `{a: 1}` is less than it, the two are not equal, and two structs with null `a` are equal

### Requirement: Map value semantics
`MAP(keys, values)` SHALL pair equal-length lists in order, keeping duplicate and null keys as native does with its default key check disabled, and fail with `Unaligned key list and value list.` otherwise. `MAP_EXTRACT` SHALL return a list of every value whose key equals the argument, in entry order, with `INTERVAL` keys compared by the normalized interval rule. `MAP_KEYS`, `MAP_VALUES` and `SIZE` SHALL return keys, values and entry count.

#### Scenario: Duplicate and absent keys
- **WHEN** `map_extract(map([1,1],[2,3]), 1)`, `element_at(map(['a'],[1]), 'b')` and `size(map([1,2],[3,4]))` execute
- **THEN** they return [2,3], [] and 2

#### Scenario: Unaligned lists
- **WHEN** `map([1],[2,3])` executes
- **THEN** it fails with `Runtime exception: Unaligned key list and value list.` and publishes no partial batch

#### Scenario: Null values keep their nulls
- **WHEN** `map_values(map([1,2],[3,NULL]))` and `map_keys(map([1,NULL],[3,4]))` execute
- **THEN** they return [3,NULL] and [1,NULL]; native `v0.22.1` returns 0 in place of these fixed-width nulls, and this recorded divergence is pinned by a test

#### Scenario: Interval map key
- **WHEN** `map_extract(map([interval('1 day')], [1]), interval('24 hours'))` is evaluated
- **THEN** it returns `[1]`, a recorded divergence from native (`beyond-native`, kind `defect`), which returns `[]`

### Requirement: A null map key never matches
`MAP_EXTRACT` SHALL never match an entry whose key is null, whatever the argument. This is a recorded divergence from native `v0.22.1`, which compares the zeroed bytes under a null key.

#### Scenario: A null key never matches
- **WHEN** `map_extract(map([NULL, 1], [5, 6]), 0)` and `map_extract(map([NULL, 'a'], [5, 6]), '')` execute
- **THEN** both return []; native `v0.22.1` returns [5] for each, and this recorded divergence is pinned by a test

### Requirement: Union value semantics
`UNION_VALUE` SHALL produce a valid one-member union, even over a null argument. `UNION_TAG` SHALL return the active member name, or null for a null union. `UNION_EXTRACT` SHALL return the member value when that member is active and null otherwise, a recorded divergence from native's stored inactive bytes. Equality and ordering SHALL compare tags first, then active values.

#### Scenario: Null member is not a null union
- **WHEN** `RETURN union_tag(union_value(a := NULL)), union_tag(u)` executes with `u` a null stored union
- **THEN** it returns `a` and null

#### Scenario: Extract inactive member
- **WHEN** `union_extract(u, 'y')` executes over stored `UNION(x INT64, y STRING)` rows of each member
- **THEN** rows with member `y` return their string and every other row, including a null union, returns null; native `v0.22.1` returns the inactive member's stored bytes (0 for an INT64 member), and this recorded divergence is pinned by a test

### Requirement: Struct, map and union execution allocation and lifetime
Struct, map and union expression execution SHALL reuse governed output capacity, allocate no object per row, field, entry or member, and allocate no heap array or native buffer per warmed stable-capacity batch. Output size arithmetic SHALL be checked before writes, and failure SHALL discard untransferred output.

#### Scenario: Capacity is warm
- **WHEN** the steady-state allocation measurement measures warmed batches of `STRUCT_PACK`, `STRUCT_EXTRACT`, `MAP`, `MAP_EXTRACT`, `UNION_VALUE` and struct comparison inside reserved capacity
- **THEN** heap allocation stays within a documented schema-sized constant and native allocation, scope-registration and arena counters do not increase per batch

### Requirement: Struct, map and union reference and tier equivalence
The row reference evaluator SHALL call the same per-value definitions as the generated struct, map and union kernels. Interpreted, eager and adaptive execution SHALL agree on values, validity, selections and first errors.

#### Scenario: Seeded nested differential test
- **WHEN** random struct, map and union values with null parents, null fields, null members, slices, flat inputs and every selection form evaluate in the row reference, interpreted, eager and adaptive modes
- **THEN** all modes return equal typed values and errors

### Requirement: Node and relationship value assembly
The node/rel pattern evaluator SHALL assemble a value by evaluating its children (`_ID`, the label, the properties, and for a relationship the endpoint IDs) and writing them as fields of one NODE or REL vector through the shared struct-pack definition. The value SHALL be null exactly where its `_ID` is null. Mixed flat and unflat children SHALL follow the existing flat broadcast rule.

#### Scenario: Value of a node with null properties
- **WHEN** node values are assembled for rows whose `name` property is null and whose table lacks the `age` property
- **THEN** each value is valid, its `name` and `age` fields are null, and its other fields equal the scanned properties

#### Scenario: Relationship value from a flat source
- **WHEN** relationship values are assembled after an extension whose bound node ID is flat and whose neighbor IDs and properties are unflat
- **THEN** each row's `_SRC` is the broadcast bound ID and every other field is that row's value, under all, indexed and bitmask selections

#### Scenario: Null internal ID
- **WHEN** a value is assembled over an `_ID` child with a null row
- **THEN** that row's value is null

### Requirement: Label operation
`_LABEL` of a multi-table value SHALL be computed by one LABEL definition over the internal ID and a STRING list constant indexed by table ID, as native's `Label` operation. A table ID outside the list SHALL fail deterministically with an invariant diagnostic and publish no row.

#### Scenario: Label by table ID
- **WHEN** LABEL is evaluated over internal IDs of tables 0 and 2 with the constant `['A', '', 'C']`
- **THEN** it returns `A` and `C`, the same in the row reference evaluator and every execution tier

### Requirement: Value assembly allocation
After warmup, assembling node and relationship values SHALL allocate no Java objects per row and no native memory per steady-state batch; it SHALL reuse the result vector and its child vectors across batches.

#### Scenario: Warm value batches
- **WHEN** node and relationship values with STRING, LIST and INT32 properties are assembled over warmed batches of varying row counts inside warmed capacity
- **THEN** the per-thread allocated bytes stay within the documented per-batch constant, independent of the row count

### Requirement: Path value assembly
The path evaluator SHALL assemble a named path from its segments in pattern order, as native's path evaluator does: each node value, then each recursive relationship's `_NODES` between its endpoints, and each fixed relationship value or recursive relationship's `_RELS`. Fields SHALL be matched by name, with null for a field a segment lacks. A path with no relationship SHALL hold only its first node; otherwise every endpoint node SHALL be written, as native writes it.

#### Scenario: Path of a variable-length segment
- **WHEN** a path `p = (a)-[e*1..3]->(b)` is assembled for a row whose `e` has intermediate nodes `[n1]` and relationships `[r1, r2]`
- **THEN** `_NODES` is `[a, n1, b]` and `_RELS` is `[r1, r2]`, each element with the path's field order

#### Scenario: Zero-length path
- **WHEN** `p = (a)-[e*0..2]->(b)` is assembled for the length-0 row
- **THEN** `_NODES` is `[a]` and `_RELS` is empty, as native `v0.22.1` returns

#### Scenario: Missing fields
- **WHEN** a path over node tables `P` and `Q` is assembled and `name` is declared only by `P`
- **THEN** every `Q` element of `_NODES` has a null `name` field, and every other field equals the segment's value

### Requirement: Path function semantics
`nodes` and `rels` SHALL return the path's `_NODES` and `_RELS` lists. `is_trail` SHALL return true exactly when no relationship `_ID` repeats in `_RELS`, and `is_acyclic` exactly when no node `_ID` repeats in `_NODES`, as native's path function executor. A null path SHALL give a null result. Each SHALL have one definition used by the row reference evaluator and every tier.

#### Scenario: Trail and acyclic checks
- **WHEN** `is_trail` and `is_acyclic` are evaluated over walks `0 → 1 → 0` and `0 → 1 → 2`
- **THEN** the first walk gives true and false, the second true and true

#### Scenario: Null path
- **WHEN** `nodes`, `rels`, `is_trail` and `is_acyclic` are evaluated over a null path row
- **THEN** each result row is null

### Requirement: Property list semantics
`properties(list, key)` SHALL return, for each graph list, the list of the named field of every element, in element order, with null where the element's field is null. A null list SHALL give null and an empty list an empty list.

#### Scenario: Weights of a path
- **WHEN** `properties(rels(p), 'w')` is evaluated over a path whose relationships have `w` values 5, null and 7
- **THEN** the result is `[5, NULL, 7]`

### Requirement: Quantifier semantics
`ALL`, `ANY`, `NONE` and `SINGLE` SHALL count the elements whose predicate is true, with a null predicate counted as not true, and return true exactly when the count equals the list size, is at least one, is zero, or is exactly one. A null list SHALL give null. The result SHALL be two-valued, as native `v0.22.1` evaluates it, and SHALL use the list lambda child domains.

#### Scenario: Null elements and predicates
- **WHEN** `all(x IN [1, NULL] WHERE x > 0)`, `any(x IN [NULL] WHERE x > 0)`, `none(x IN [NULL] WHERE x > 0)` and `single(x IN [1, 2, NULL] WHERE x > 1)` are evaluated
- **THEN** the results are false, false, true and true

#### Scenario: Empty and null lists
- **WHEN** each quantifier is evaluated over `[]` and over a null list
- **THEN** `ALL` and `NONE` give true, `ANY` and `SINGLE` give false over `[]`, and each gives null over the null list

#### Scenario: Quantifier over long lists
- **WHEN** selected parents carry lists spanning several child batches and captured thresholds
- **THEN** each parent's result uses its own elements and threshold, and the row reference, interpreted, eager and adaptive tiers agree

### Requirement: Graph value field extraction
`STRUCT_EXTRACT` SHALL accept a NODE or REL operand and return the named field, with the same null rules as for a STRUCT. List extraction, slices, reverse, transform and filter over graph lists SHALL copy whole element values through the shared nested definitions.

#### Scenario: Element field
- **WHEN** `r.w` is evaluated over the relationship elements of a path inside `list_transform`
- **THEN** each result equals that element's `w` field, null where the field is null

### Requirement: Path evaluation allocation
After warmup, path assembly, the path functions, `properties` and the quantifiers SHALL allocate no Java object per row or element and no native memory per steady-state batch inside warmed capacity, and SHALL reuse result vectors and child vectors across batches.

#### Scenario: Warm path batches
- **WHEN** path values of lengths 0 to 3 with STRING and LIST properties are assembled and passed to `nodes`, `rels`, `properties` and `ALL` over warmed batches of varying row counts
- **THEN** the per-thread allocated bytes stay within the documented per-batch constant, independent of the row count and path length

### Requirement: Arithmetic error messages
An arithmetic evaluation error's native message SHALL be native's message with its exception prefix: `Overflow exception: Value <l> <op> <r> is not within <T> range.` for `+ - * / %`, `Overflow exception: Value <v> cannot be negated within <T> range.` for the negation of a signed type, `Overflow exception: Value 0 - <v> is not within <T> range.` for the negation of a non-zero unsigned value, and `Runtime exception: Divide by zero.` or `Runtime exception: Modulo by zero.` for a zero divisor. `<T>` SHALL be native's type name for the overload's type, and unsigned operands SHALL print as unsigned decimals.

#### Scenario: Messages
- **WHEN** an addition overflows on `9223372036854775807` and `1`, a division has divisor zero, and a modulo has divisor zero
- **THEN** the messages are `Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.`, `Runtime exception: Divide by zero.` and `Runtime exception: Modulo by zero.`

#### Scenario: Division overflow message
- **WHEN** `-9223372036854775808 / -1` is evaluated over columns
- **THEN** the message is `Overflow exception: Value -9223372036854775808 / -1 is not within INT64 range.`

#### Scenario: Narrow and unsigned messages
- **WHEN** `INT8` 127 + 1 and `UINT64` 18446744073709551615 + 1 are evaluated over columns, and a `SERIAL` addition overflows
- **THEN** the messages are `Overflow exception: Value 127 + 1 is not within INT8 range.`, `Overflow exception: Value 18446744073709551615 + 1 is not within UINT64 range.`, and native's message for the `SERIAL` overload recorded in the expression fixture

#### Scenario: Unsigned negation message
- **WHEN** the negation of the `UINT64` 18446744073709551615 is evaluated over a column
- **THEN** the message is `Overflow exception: Value 0 - 18446744073709551615 is not within UINT64 range.`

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
`OR`, `IS NULL`, the arithmetic overloads, the floating comparisons and casts, the 128-bit and decimal comparisons, arithmetic and casts, the timestamp comparisons and casts, the `INTERVAL` comparisons and operators, and `CASE` SHALL give the same values, nulls, selections and first errors in interpreted, eager and adaptive execution as the row reference evaluator, over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers. Floating values SHALL agree bit for bit. Adaptive execution runs each batch on either the scalar evaluators or the eager generated stage, so the seeded differential compares those two per-batch paths, and end-to-end queries cover the switch between them.

#### Scenario: Tier differential
- **WHEN** seeded batches with nulls, overflow edges and zero divisors are evaluated by the scalar evaluators, the eager generated filter and projection, and the row reference evaluator
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Floating tier differential
- **WHEN** seeded batches of `FLOAT` and `DOUBLE` values with nulls, NaNs, signed zeros, infinities and zero divisors are evaluated on every tier
- **THEN** result bit patterns, validity, filter selections and first errors are identical

#### Scenario: Exact numeric tier differential
- **WHEN** seeded batches of `INT128`, `UINT128` and `DECIMAL` values of every physical width, with nulls, carries between the 64-bit words, values at each type's limits, rescaling ties and zero divisors, are evaluated on every tier
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Timestamp tier differential
- **WHEN** seeded batches of `DATE` and every timestamp type, with nulls, negative values with remainders below each unit, and values whose conversion overflows, are compared and cast between every pair of types on every tier
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Queries on every tier
- **WHEN** `OR`, `IS NULL`, arithmetic and `CASE` queries run in interpreted, eager and adaptive execution with 1 and 3 workers
- **THEN** every mode returns the same rows, and an arithmetic error fails the query in every mode

#### Scenario: Interval tier differential
- **WHEN** seeded `INTERVAL`, `DATE` and `TIMESTAMP` operands, with extremes, nulls and equal values of different spelling, run through every interval operator in interpreted, eager and adaptive execution
- **THEN** values, spelling, nulls, selections and the first error equal the row reference evaluator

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

### Requirement: Floating arithmetic follows IEEE 754 without errors
`+`, `-`, `*` and `/` over `FLOAT` and `DOUBLE` SHALL compute in the overload's type with IEEE 754 round-to-nearest-even, `%` SHALL be native's `fmod`, `NEGATE` SHALL flip the sign, also of zero and NaN, and `^` SHALL equal native's `pow` result for the expression fixture pairs. No floating operation SHALL fail: overflow gives an infinity, and a zero divisor gives an infinity or NaN, as native returns.

#### Scenario: Division and modulo by zero
- **WHEN** `1.0 / 0.0`, `-1.0 / 0.0`, `0.0 / 0.0` and `5.5 % 0.0` are evaluated over columns
- **THEN** the results are +inf, -inf, NaN and NaN, and no error is raised

#### Scenario: Overflow to infinity
- **WHEN** the largest finite `DOUBLE` is multiplied by 2, and the largest finite `FLOAT` is added to itself
- **THEN** the results are +inf in their own types, and no error is raised

#### Scenario: Single precision
- **WHEN** an `INT64` column holding 16777217 is added to a `FLOAT` column holding 0.0
- **THEN** the result is the `FLOAT` 16777216, because the integer is cast to `FLOAT` first, as native does

#### Scenario: Negating zero
- **WHEN** the negation of the `DOUBLE` 0.0 is evaluated over a column
- **THEN** the result is -0.0

### Requirement: Floating cast evaluation
A cast into a floating type SHALL round to nearest-even and never fail, a `DOUBLE` beyond the `FLOAT` range giving an infinity, and `FLOAT` to `DOUBLE` being exact. A cast from a floating type to an integer type SHALL round half to even and SHALL fail when the rounded value is outside the target range, or the value is NaN or infinite, with `Overflow exception: Value <v> is not within <T> range`, where `<v>` is native's `%f` text and a `SERIAL` target is named `INT64`. Checking the rounded value is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which checks the unrounded value first and so rejects values that round into the range.

#### Scenario: Rounding to integers
- **WHEN** the `DOUBLE` values 2.5, 3.5, -2.5 and 127.4 are cast to `INT8`
- **THEN** the results are 2, 4, -2 and 127

#### Scenario: Out-of-range and NaN
- **WHEN** the `DOUBLE` values 128.0, -0.6 to `UINT8`, NaN and +inf are cast to `INT8` or `UINT8` over columns
- **THEN** each fails with native's message, as `Overflow exception: Value 128.000000 is not within INT8 range`, and no result of the batch is published

#### Scenario: Rounding beyond the range check
- **WHEN** the `DOUBLE` 127.6 is cast to `INT8`, which passes native's range check but rounds to 128
- **THEN** the cast fails with `Overflow exception: Value 127.600000 is not within INT8 range`

#### Scenario: Rounding into the range
- **WHEN** the `DOUBLE` values -128.4, -128.5 and -128.6 are cast to `INT8`, and -0.4 and -0.5 to `UINT8`, over columns in interpreted, eager and adaptive execution
- **THEN** the results are -128, -128, a failure with `Overflow exception: Value -128.600000 is not within INT8 range`, 0 and 0, where native fails all five, and the expression fixture records the answers as `float-cast-error-beyond-native`

#### Scenario: Unsigned and wide integer sources
- **WHEN** `UINT64` 18446744073709551615 and `INT64` 9007199254740993 are cast to `DOUBLE`
- **THEN** the results are 18446744073709551616.0 and 9007199254740992.0, as native returns

### Requirement: 128-bit arithmetic is checked
`+`, `-`, `*`, `/`, `%` and `NEGATE` over `INT128` and `UINT128` SHALL compute exactly, with division and modulo truncating toward zero, and SHALL fail with native's messages: `INT128 is out of range: cannot add.`, `cannot subtract.`, `cannot multiply.` and `cannot negate INT128_MIN`, their `UINT128` forms for `+`, `-` and `*`, and `Divide by zero.` and `Modulo by zero.`, each with native's exception prefix. `UINT128` negation of a non-zero value SHALL fail with `UINT128 is out of range: cannot subtract.`, and negation of 0 SHALL give 0; this is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which wraps modulo 2^128.

#### Scenario: Carries and overflow
- **WHEN** `2^64 − 1 + 1`, `2^127 − 1 + 1` and `2^127 − 1 * 2` are evaluated over `INT128` columns
- **THEN** the first gives 2^64, and the others fail with native's add and multiply overflow messages

#### Scenario: Unsigned limits
- **WHEN** `2^128 − 1 + 1`, `0 − 1`, `-(1)` and `-(0)` are evaluated over `UINT128` columns
- **THEN** the first three fail with native's `UINT128` add and subtract messages, where native's negation gives 2^128 − 1, and the last gives 0

#### Scenario: Division
- **WHEN** `-7 / 2`, `-7 % 2`, `x / 0` and `-2^127 / -1` are evaluated over `INT128` columns
- **THEN** the results are -3 and -1, then native's zero-divisor message, then `INT128 is out of range: cannot negate INT128_MIN`

### Requirement: INT128_MIN operands and results
`INT128` `-`, `*`, `/` and `%` with an `INT128_MIN` operand or result SHALL return the exact result when it is representable. A result outside the `INT128` range SHALL fail with native's exception prefix and `INT128 is out of range: cannot negate INT128_MIN` for `*` and `/` with an `INT128_MIN` operand, or `INT128 is out of range: cannot subtract.` for `-`. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which negates negative operands of `*`, `/` and `%` first and rejects every difference equal to `INT128_MIN`.

#### Scenario: Subtraction reaching INT128_MIN
- **WHEN** `-2^127 - 0` and `-1 - (2^127 − 1)` are evaluated over `INT128` columns
- **THEN** both give `-2^127`, where native fails with `INT128 is out of range: cannot subtract.`, and the expression fixture records them as `exact-arith-error-beyond-native`

#### Scenario: INT128_MIN operands
- **WHEN** `-2^127 * 1`, `-2^127 * 0`, `-2^127 / 1`, `-2^127 % 3`, `-2^127 % -1`, `-2^127 * -1`, `-2^127 / -1` and `-2^127 - 1` are evaluated over `INT128` columns
- **THEN** the first five give `-2^127`, 0, `-2^127`, -2 and 0, where native fails each with `cannot negate INT128_MIN`; the next two fail with `INT128 is out of range: cannot negate INT128_MIN`, and the last with `INT128 is out of range: cannot subtract.`

### Requirement: Decimal arithmetic evaluation
Decimal `+`, `-` and `*` SHALL add, subtract or multiply the operands' scaled integers in the result's physical type, and fail with native's `Decimal Addition result is out of range`, `Decimal Subtraction result is out of range` or `Decimal Multiplication Result is out of range` when the result's magnitude reaches `10^p` of the result precision. `%` SHALL be the truncating remainder, failing with `Modulo by zero.` for a zero divisor, and `NEGATE` SHALL negate.

#### Scenario: Exact decimal results
- **WHEN** `a + b`, `a * b` and `a % b` are evaluated over `DECIMAL(4, 2)` columns with `a` = -1.10 and `b` = 2.25
- **THEN** the results are 1.15 as `DECIMAL(5, 2)`, -2.4750 as `DECIMAL(9, 4)` and -1.10 as `DECIMAL(4, 2)`, because `+` and `-` add an integer digit (binder/query-binding requirement "Decimal arithmetic result types"), where native gives 1.150 as `DECIMAL(5, 3)`

#### Scenario: Precision overflow
- **WHEN** `99.9 + 0.1` is evaluated over two `DECIMAL(4, 1)` columns, `99.99 + 0.01` over two `DECIMAL(4, 2)` columns, `(10^18 − 1) + 1` over two `DECIMAL(18, 0)` columns, and `(10^38 − 1) + (10^38 − 1)` over two `DECIMAL(38, 0)` columns
- **THEN** the first gives 100.0 as `DECIMAL(5, 1)` and the second 100.00 as `DECIMAL(5, 2)`, where native fails, and the last two fail with `Decimal Addition result is out of range` at the precision caps 18 and 38

#### Scenario: Capped product
- **WHEN** a `DECIMAL(4, 2)` column is multiplied by an `INT128` column, a product typed `DECIMAL(38, 2)` at the precision cap, over the rows 1.50 × 10^35, 0.01 × (10^38 − 1) and a row whose scaled product reaches 10^38, in interpreted, eager and adaptive execution
- **THEN** the first two products are exact, and the third fails with `Decimal Multiplication Result is out of range`

### Requirement: Decimal cast evaluation
A cast to a decimal SHALL produce `value · 10^s`, a cast between decimals SHALL rescale by a power of ten, and a cast from a decimal to an integer SHALL divide by `10^s`, each rounding half away from zero; a cast to a floating type SHALL divide by `10^s` in that type. A result outside the target's range SHALL fail with native's message for the cast kind, with native's value text and type name.

#### Scenario: Rounding half away from zero
- **WHEN** `DECIMAL(6, 3)` values 123.125, -123.125 and 0.005 are cast to `DECIMAL(5, 2)`, and the `DECIMAL(3, 1)` values 2.5 and -2.5 to `INT8`
- **THEN** the results are 123.13, -123.13 and 0.01, then 3 and -3

#### Scenario: Range failures
- **WHEN** the `INT64` 1000 is cast to `DECIMAL(4, 1)`, the `DECIMAL(5, 1)` 1000.0 to `DECIMAL(4, 1)`, and the `DECIMAL(4, 1)` 200.0 to `INT8` over columns
- **THEN** they fail with `To Decimal Cast Failed: 1000 is not in DECIMAL(4, 1) range`, `Decimal Cast Failed: input 1000.0 is not in range of DECIMAL(4, 1)` and `Cast Failed: 200.0 is not in INT8 range`, with native's exception prefix, and no result of the batch is published

#### Scenario: Narrow targets fail instead of wrapping
- **WHEN** an `INT64` value whose scaled form does not fit the target's physical integer, such as 65541 cast to `DECIMAL(4, 0)`, which leaves 5 in 16 bits, is cast over a column
- **THEN** the cast fails with native's range message, and the expression fixture records native's own result for the same input

### Requirement: 128-bit cast evaluation
Casts between `INT128`, `UINT128`, the narrower integer types and the floating types SHALL be exact where the value fits, round to nearest-even into a floating type, and round half to even from a floating type, checking the rounded value against the target's range. A value outside the target's range, a negative value cast to `UINT128`, and a NaN SHALL fail with native's message for that cast.

#### Scenario: Narrowing and sign
- **WHEN** the `INT128` values 2^63 and -1 are cast to `INT64` and to `UINT128`, and the `UINT128` 2^127 to `INT128`
- **THEN** 2^63 to `INT64` fails with `Value 9223372036854775808 is not within INT64 range`, -1 to `INT64` gives -1, -1 to `UINT128` fails with `Cannot cast negative INT128 value -1 to UINT128`, and 2^127 to `INT128` fails with `Value 170141183460469231731687303715884105728 is not within INT128 range.`, each with native's exception prefix

#### Scenario: Floating sources beyond the range
- **WHEN** the `DOUBLE` values 1e39, -1e39, NaN and 2.5 are cast to `INT128` over a column
- **THEN** the first three fail with the narrowing message, 2.5 gives 2, and the expression fixture records native's own result for each input

### Requirement: Timestamp conversions follow native rounding
A conversion between timestamp units SHALL go through microseconds as native `v0.22.1` does. A division (microseconds to milliseconds or seconds, nanoseconds to microseconds) SHALL truncate toward zero. A conversion to `DATE` SHALL floor the microsecond value by day.

#### Scenario: Values before the epoch
- **WHEN** the `TIMESTAMP` value -1 is cast to `TIMESTAMP_MS` and to `DATE`, and the `TIMESTAMP_NS` value -1 to `DATE`
- **THEN** the results are 0, 1969-12-31 and 1970-01-01, as native's

### Requirement: Timestamp multiplications fail on overflow
Every timestamp unit multiplication, including the scaling of a parsed `TIMESTAMP_NS` value, SHALL fail when its result leaves the `INT64` range, with native's checked `INT64` multiplication message `Value <a> * <b> is not within INT64 range.` and overflow prefix. Native wraps silently at `v0.22.1`, so the expression fixture records each wrapped value with the `beyond-native` intent.

#### Scenario: Overflow
- **WHEN** the `TIMESTAMP_SEC` value 10000000000000 is cast to `TIMESTAMP`
- **THEN** the cast fails with `Value 10000000000000 * 1000000 is not within INT64 range.`, beyond native, which returns the wrapped value `265698-05-04 (BC) 09:44:50.448384`

#### Scenario: DATE beyond the timestamp range
- **WHEN** a stored `DATE` of 200000000 days is cast to `TIMESTAMP`
- **THEN** the cast fails with the `INT64` range message for `200000000 * 86400000000`, beyond native, which wraps silently; the expression fixture records native's wrapped value with the `beyond-native` intent

### Requirement: Timestamp value text never fails
The value text of a `TIMESTAMP_SEC` or `TIMESTAMP_MS` value whose microsecond value leaves the `INT64` range SHALL be native's text of the two's-complement wrapped microsecond value, as native prints it.

#### Scenario: Wrapped value text
- **WHEN** the value text of the `TIMESTAMP_MS` and the `TIMESTAMP_SEC` value `Long.MAX_VALUE` is produced
- **THEN** it is `1969-12-31 23:59:59.999` and `1969-12-31 23:59:59`, equal to native's text, and nothing fails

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

### Requirement: Floating comparisons are IEEE
`FLOAT` and `DOUBLE` comparisons SHALL be IEEE 754 comparisons: with a NaN operand, `=`, `<`, `<=`, `>` and `>=` SHALL be false and `<>` true, and -0.0 SHALL equal 0.0. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which computes `<` as `!(>=)` and `<=` as `!(>)`, true for a NaN operand. Nested `LIST`, `ARRAY` and `STRUCT` comparisons SHALL keep native's composition of their leaf comparisons.

#### Scenario: NaN operands
- **WHEN** `NaN` and `1.0` are compared with each operator in both operand orders over columns, in the interpreted, generated and row-reference tiers
- **THEN** `<>` is true and the other five are false in both orders, and the expression fixture records the `<` and `<=` cases as `float-compare-beyond-native` with native's true result

#### Scenario: Filter over NaN
- **WHEN** `MATCH (n:T) WHERE n.d < 0.0 RETURN n.d` runs over rows holding -1.0, 1.0 and NaN
- **THEN** only the row -1.0 is returned

#### Scenario: NaN constant
- **WHEN** a column holding NaN, nulls and finite values is compared with a NaN constant on either side with each operator, as a filter and as a projection
- **THEN** every non-null row is false except under `<>`, where it is true, null rows are null, and every tier equals the row reference evaluator

#### Scenario: Signed zero
- **WHEN** -0.0 and 0.0 are compared with `=`, `<` and `>`
- **THEN** the results are true, false and false

### Requirement: Checked integer arithmetic
Integer `+`, `-` and `*` SHALL fail on overflow of the overload's type instead of wrapping, for every integer type and `SERIAL`. `/` SHALL truncate toward zero and `%` SHALL take the sign of the dividend. A zero divisor SHALL fail for `/` and `%`. For signed types, the type's minimum divided by or modulo `-1` and the negation of the type's minimum SHALL fail as overflow.

#### Scenario: Native values
- **WHEN** each arithmetic overload is evaluated over the native expression fixture pairs, including `INT64` minimum and maximum, zero, one and minus one
- **THEN** every value and null equals the captured native result

#### Scenario: Native values per width
- **WHEN** each arithmetic overload of every integer type is evaluated over the native expression fixture pairs of that type, including its minimum and maximum, zero, one and, for signed types, minus one
- **THEN** every value, null and error equals the captured native result, except in the `int-negate-beyond-native` records, where it equals the recorded error of requirement "Checked unsigned negation"

#### Scenario: Truncation and sign
- **WHEN** `-7 / 2`, `7 / -2`, `-7 % 2` and `7 % -2` are evaluated over columns
- **THEN** the results are `-3`, `-3`, `-1` and `1`

#### Scenario: Overflow
- **WHEN** `9223372036854775807 + 1`, `-9223372036854775808 - 1`, `4611686018427387904 * 2`, `-9223372036854775808 / -1`, `-9223372036854775808 % -1` and the negation of `-9223372036854775808` are evaluated over columns
- **THEN** each fails, and no result of the batch is published

#### Scenario: Narrow and unsigned overflow
- **WHEN** `INT8` 127 + 1, `INT16` -32768 / -1, `UINT8` 1 - 2, `UINT32` 65536 * 65536 and `UINT64` 18446744073709551615 + 1 are evaluated over columns
- **THEN** each fails as overflow of its own type, and no result of the batch is published

### Requirement: Checked unsigned negation
Negation of a non-zero value of an unsigned integer type from `UINT8` to `UINT64` SHALL fail with the overflow error that `0 - x` gives for its type, and negation of 0 SHALL give 0. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which wraps modulo the type's range.

#### Scenario: Unsigned negation is checked
- **WHEN** the negations of `UINT8` 24 and of `UINT8` 0 are evaluated over a column in interpreted, eager and adaptive execution
- **THEN** the first fails with `Overflow exception: Value 0 - 24 is not within UINT8 range.`, where native returns 232, and the second gives 0

#### Scenario: Negation error order
- **WHEN** `-n.u8 + n.u8 / (n.u8 - n.u8)` and `n.u8 / (n.u8 - n.u8) + -n.u8` are evaluated over rows with a non-zero `u8`
- **THEN** the first fails with the negation's error and the second with `Runtime exception: Divide by zero.` in every tier

### Requirement: Decimal casts to UINT128 round
A cast of a decimal to `UINT128` SHALL fail with `Cannot cast negative value to UINT128.` and native's exception prefix for a negative value, checked before rounding, and otherwise SHALL round half away from zero, as the other decimal-to-integer casts do. For a decimal with precision above 18 this is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which fails every such cast with `Value 340282366920938463463374607431768211455 is not within INT128 range.`

#### Scenario: UINT128 casts of decimals
- **WHEN** the `DECIMAL(38, 10)` values 0, 1.5 and 2.5 and the `DECIMAL(4, 2)` values -0.01 and 1.25 are cast to `UINT128` over columns
- **THEN** the results are 0, 2 and 3, where native fails with the `INT128` range message, then the negative-value failure, and 1

#### Scenario: Negative wide decimal
- **WHEN** the `DECIMAL(38, 10)` value -0.5 is cast to `UINT128`
- **THEN** the cast fails with `Overflow exception: Cannot cast negative value to UINT128.`, although the value would round to zero

### Requirement: Normalized interval comparison
The six comparisons over `INTERVAL` SHALL order values lexicographically by `(keyDays, keyMicro)`, where `keyDays = 30*months + days + floorDiv(micros, 86400000000)` and `keyMicro = floorMod(micros, 86400000000)`, computed exactly. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose order is contradictory and misses carries.

#### Scenario: Thirty-day normalization
- **WHEN** `interval('1 month')` is compared with `interval('30 days')` and `interval('720 hours')`
- **THEN** `=`, `<=` and `>=` are true and `<>`, `<` and `>` are false, where native answers `1 month < 30 days` and `30 days < 1 month` both true

#### Scenario: Exact carry
- **WHEN** `interval('29 days 24 hours')` is compared with `interval('1 month')`
- **THEN** they are equal, where native answers `<`

#### Scenario: Sub-day carry with negative micros
- **WHEN** (0, 30, -1) and (0, 29, 86399999999) are compared
- **THEN** they are equal, where native answers `>`

#### Scenario: Exactly one order relation
- **WHEN** seeded pairs, including every combination of the field extremes, are compared
- **THEN** exactly one of `<`, `=` and `>` holds for each pair, `<>` is the negation of `=`, `<=` and `>=` agree with them, and the order is transitive

#### Scenario: Extremes do not overflow
- **WHEN** the comparison reads (-2^31, -2^31, -2^63) and (2^31-1, 2^31-1, 2^63-1)
- **THEN** it orders them correctly and raises no error

#### Scenario: Nulls propagate
- **WHEN** either operand is null
- **THEN** the comparison is null

### Requirement: Interval addition and subtraction
`INTERVAL + INTERVAL` and `INTERVAL - INTERVAL` SHALL operate field by field, with no normalization, and SHALL fail when any of the three result fields overflows its type.

#### Scenario: Field-wise result
- **WHEN** `interval('1 month') - interval('1 day')` is evaluated
- **THEN** the result is (1, -1, 0), printed `1 month -1 days`, as native

#### Scenario: Days overflow
- **WHEN** `interval('2147483647 days') + interval('1 day')` is evaluated
- **THEN** it fails with the interval overflow error, where native wraps

#### Scenario: Micros overflow
- **WHEN** `interval('9223372036854775807 us') + interval('1 us')` is evaluated
- **THEN** it fails with the interval overflow error, where native crashes

#### Scenario: Months overflow in subtraction
- **WHEN** (-2^31, 0, 0) minus (1, 0, 0) is evaluated
- **THEN** it fails with the interval overflow error

### Requirement: Interval multiplication
`INTERVAL * INT64` and `INT64 * INTERVAL` SHALL multiply each field by the factor, without normalization, and SHALL fail when any result field overflows.

#### Scenario: Each sign
- **WHEN** (1, 2, 10800000000) is multiplied by 2, by -1 and by 0, in both operand orders
- **THEN** the results are (2, 4, 21600000000), (-1, -2, -10800000000) and (0, 0, 0)

#### Scenario: Overflow of each field
- **WHEN** a value with `months`, `days` or `micros` at its maximum is multiplied by 2
- **THEN** each fails with the interval overflow error

#### Scenario: Only one field overflows
- **WHEN** (1, 0, 2^62) is multiplied by 2
- **THEN** it fails, even though the months and days of the product fit

### Requirement: Interval division
`INTERVAL / INT64` SHALL divide each field truncating toward zero, carrying the month remainder times 30 into days and the day remainder times 86400000000 into micros, with exact intermediates. It SHALL equal native for positive operands where native does not wrap, and SHALL apply the same rule to every sign combination.

#### Scenario: Positive operands as native
- **WHEN** `1 month 1 day / 2` and `5 months / 2` are evaluated
- **THEN** the results are `15 days 12:00:00` and `2 months 15 days`, equal to native

#### Scenario: Negative dividend
- **WHEN** (-1, 0, 0) / 3 and (0, 0, -3600000000) / 2 are evaluated
- **THEN** the results are (0, -10, 0) and (0, 0, -1800000000), where native returns wrapped values

#### Scenario: Negative divisor
- **WHEN** (0, 3, 0) / -1 and (1, 0, 0) / -2 are evaluated
- **THEN** the results are (0, -3, 0) and (0, -15, 0), where native returns `00:00:00` for the first

#### Scenario: Both negative
- **WHEN** (-1, 0, 0) / -2 is evaluated
- **THEN** the result is (0, 15, 0)

#### Scenario: Mixed-sign fields
- **WHEN** (1, -1, 0) / 2 is evaluated
- **THEN** the result is (0, 14, 43200000000)

#### Scenario: Intermediate wider than INT64
- **WHEN** (0, 200000000, 0) / 300000000 is evaluated
- **THEN** the result is (0, 0, 57600000000), the exact truncated quotient

#### Scenario: Division by zero
- **WHEN** any interval is divided by 0
- **THEN** it fails with `Runtime exception: Divide by zero.`, where native crashes

#### Scenario: Quotient overflow
- **WHEN** a value with `months`, `days` or `micros` at its minimum is divided by -1
- **THEN** it fails with the interval overflow error

### Requirement: DATE plus or minus INTERVAL
`DATE + INTERVAL`, `INTERVAL + DATE` and `DATE - INTERVAL` SHALL apply months first, clamping the day to the month end, then days, then the micros truncated toward zero to whole days, as native `v0.22.1`. Subtraction SHALL be the exact negation of the interval, also for a field at its minimum.

#### Scenario: Month-end clamp
- **WHEN** `date('2020-01-31') + interval('1 month')`, `interval('1 month') + date('2020-01-31')` and `date('2020-03-31') - interval('1 month')` are evaluated
- **THEN** all three are `2020-02-29`

#### Scenario: Micros truncate to days
- **WHEN** `date('2020-01-15') + interval('25 hours')` and `date('2020-01-15') - interval('25 hours')` are evaluated
- **THEN** the results are `2020-01-16` and `2020-01-14`

#### Scenario: Negating a minimum field
- **WHEN** a `DATE` minus an interval whose `days` is -2^31 has a result inside the DATE range
- **THEN** the result is that exact date, with no error

### Requirement: TIMESTAMP plus or minus INTERVAL
`TIMESTAMP + INTERVAL`, `INTERVAL + TIMESTAMP` and `TIMESTAMP - INTERVAL` SHALL apply the date rule to the timestamp's floored day, then add the remaining signed micros to the time of day with one carry, as native `v0.22.1`. Subtraction SHALL be the exact negation of the interval, also for a field at its minimum.

#### Scenario: Month and time
- **WHEN** `timestamp('2020-01-31 23:00:00') + interval('1 month 2 hours')` is evaluated
- **THEN** the result is `2020-03-01 01:00:00`

#### Scenario: Borrow across a day
- **WHEN** `timestamp('2020-01-01 00:00:00') - interval('1 us')` is evaluated
- **THEN** the result is `2019-12-31 23:59:59.999999`

#### Scenario: Before the epoch
- **WHEN** `timestamp('1969-12-31 23:59:59') + interval('2 seconds')` and `timestamp('1960-03-31 12:00:00') - interval('1 month')` are evaluated
- **THEN** the results are `1970-01-01 00:00:01` and `1960-02-29 12:00:00`

#### Scenario: Negating the minimum micros
- **WHEN** a timestamp minus an interval whose `micros` is -2^63 has a result inside the `INT64` range
- **THEN** the result is that exact timestamp, with no error

### Requirement: Date and timestamp differences
`DATE - DATE` SHALL return the `INT64` difference in days. `TIMESTAMP - TIMESTAMP` SHALL return an `INTERVAL` with zero months and with days and micros of one sign, computed exactly from the two `INT64` values, and SHALL never fail.

#### Scenario: Date difference
- **WHEN** `date('2020-03-01') - date('2020-01-01')` is evaluated
- **THEN** the result is the `INT64` 60

#### Scenario: Both signs
- **WHEN** `timestamp('2020-03-01 00:00:00') - timestamp('2020-01-01 12:00:00')` and its reverse are evaluated
- **THEN** the results are `59 days 12:00:00` and `-59 days -12:00:00`

#### Scenario: Extreme timestamps
- **WHEN** `Long.MAX_VALUE` minus `Long.MIN_VALUE` and its reverse are evaluated as `TIMESTAMP` values
- **THEN** the results are (0, 213503982, 28909551615) and (0, -213503982, -28909551615), with no error

### Requirement: Temporal results stay in range
A `DATE` result SHALL fail when its day count leaves the signed 32-bit range or when a month step leaves native's year range, with native's `Date out of range` message for the month step. A `TIMESTAMP` result SHALL fail when it leaves the `INT64` range. No result SHALL wrap.

#### Scenario: Month step out of range
- **WHEN** `date('294247-12-31') + interval('1 month')` is evaluated
- **THEN** it fails with `Conversion exception: Date out of range: 294248-1-31.`, as native

#### Scenario: Day count overflow
- **WHEN** `date('2020-01-01') + interval('2147483647 days')` is evaluated
- **THEN** it fails with the DATE range error, where native returns a wrapped date

#### Scenario: Day step past the last native year
- **WHEN** `date('294247-12-31') + interval('1 day')` is evaluated
- **THEN** the result is `294248-01-01`, as native

#### Scenario: Timestamp overflow
- **WHEN** `timestamp('294247-01-10 04:00:54.775807') + interval('1 us')` is evaluated
- **THEN** it fails with the TIMESTAMP range error, where native returns a wrapped timestamp

### Requirement: Interval arithmetic error messages
An interval field overflow SHALL fail with `Overflow exception: Value <l> <op> <r> is not within INTERVAL range.`, and a `DATE` or `TIMESTAMP` range failure other than the month step with the same form naming `DATE` or `TIMESTAMP`. Operands SHALL print in written order as native value text. The message SHALL be built only on the failure path.

#### Scenario: Deterministic messages
- **WHEN** `interval('2147483647 days') + interval('1 day')` fails on every tier
- **THEN** the message is `Overflow exception: Value 2147483647 days + 1 day is not within INTERVAL range.` on each tier

#### Scenario: First error in row order
- **WHEN** a batch holds an overflow in row 3 and a zero divisor in row 5
- **THEN** every tier reports the error of row 3

### Requirement: Interval value text
`INTERVAL` text SHALL equal native `v0.22.1` `IntervalToStringCast` for every value native formats without undefined behavior, and SHALL be defined for `micros` of `Long.MIN_VALUE`.

#### Scenario: Native text
- **WHEN** the interval fixture values are formatted
- **THEN** each text equals the native capture

#### Scenario: Minimum micros
- **WHEN** (0, 0, -2^63) is formatted
- **THEN** the text is the exact negative duration, and no error is raised

### Requirement: Independent interval oracle
The row reference evaluator SHALL compute every `INTERVAL` comparison and operator with exact integers and calendar dates, sharing no code with the kernels it checks.

#### Scenario: Independence check
- **WHEN** the row reference evaluator independence test runs
- **THEN** it finds no dependency of the evaluator on the interval kernels or their math helper

### Requirement: Session zone semantics
`TIMESTAMP_TZ` SHALL be an instant, shown and extracted in the session zone. `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS` and `TIMESTAMP_NS` SHALL be wall-clock values independent of the zone. A wall-clock value in a daylight-saving gap SHALL use the offset before the transition, and one in an overlap the earlier offset.

#### Scenario: Extraction follows the zone
- **WHEN** the zone is `America/New_York` and `hour` is taken of the `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` and of the `TIMESTAMP` value `2024-07-01 12:00:00`
- **THEN** the results are 8 and 12

#### Scenario: Gap and overlap
- **WHEN** the zone is `America/New_York` and the `TIMESTAMP` values `2024-03-10 02:30:00` and `2024-11-03 01:30:00` are cast to `TIMESTAMP_TZ`
- **THEN** the instants are `2024-03-10 07:30:00Z` and `2024-11-03 05:30:00Z`

#### Scenario: Instant plus interval
- **WHEN** the zone is `America/New_York` and `TIMESTAMP_TZ` `2024-03-09 17:00:00Z` is added to one day and, separately, to 24 hours held as micros
- **THEN** the results are `2024-03-10 16:00:00Z` and `2024-03-10 17:00:00Z`

### Requirement: Date part extraction
`date_part(unit, x)` and `datepart` SHALL accept a constant, case-insensitive unit over `DATE`, each timestamp type and `INTERVAL`, and return `INT32`, or `DECIMAL(8,6)` for seconds. A unit outside the lists of "Date part units" MUST fail.

#### Scenario: Date and timestamp parts
- **WHEN** `date_part` is evaluated on `2024-03-17 11:22:33.456789` for `YEAR`, `QUARTER`, `WEEK`, `DOW`, `DOW_ISO`, `DOY` and `SECOND`
- **THEN** the results are 2024, 1, 11, 1, 7, 77 and 33.456789

#### Scenario: Interval parts carry
- **WHEN** `date_part` is evaluated on 26 months, 40 days and 30:06:30.5 for `YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE` and `SECOND`
- **THEN** the results are 2, 2, 41, 6, 6 and 30.5

#### Scenario: Rejected units
- **WHEN** `date_part` is bound with `nonsense`, `MILLISECOND` or `EPOCH`, or over an interval with `QUARTER`, `WEEK` or `DOW`
- **THEN** binding fails with a clear error, and no internal assertion is reached

### Requirement: Date part units
Over dates and timestamps the units SHALL be Spark's `YEAR`, `YEAROFWEEK`, `QUARTER`, `MONTH`, `WEEK`, `DAY`, `DAYOFWEEK`/`DOW` (Sunday 1), `DAYOFWEEK_ISO`/`DOW_ISO` (Monday 1), `DOY`, `HOUR`, `MINUTE` and `SECOND` with Spark's aliases, plus `DECADE`, `CENTURY` and `MILLENNIUM`. Over intervals they SHALL be `YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE` and `SECOND`, carried as Spark carries them.

#### Scenario: Aliases
- **WHEN** `date_part` is evaluated on `2024-03-17 11:22:33` with `YRS`, `MONS`, `HR` and `SECS`
- **THEN** the results are 2024, 3, 11 and 33.000000

#### Scenario: Calendar-correct century
- **WHEN** `date_part` is evaluated on `2024-03-15` with `DECADE`, `CENTURY` and `MILLENNIUM`
- **THEN** the results are 202, 21 and 3

### Requirement: Temporal accessors
`year`, `quarter`, `month`, `day`, `dayofmonth`, `dayofweek`, `weekday` (Monday 0), `dayofyear`, `weekofyear`, `hour`, `minute`, `second` and `century` SHALL return `INT32`, with `second` the whole seconds. `dayname` and `monthname` SHALL return Spark's three-letter English names.

#### Scenario: Accessors
- **WHEN** they are evaluated on `2024-03-17 11:22:33.456789`
- **THEN** `dayofweek` is 1, `weekday` is 6, `second` is 33, `century` is 21, `dayname` is `Sun` and `monthname` is `Mar`

### Requirement: Timestamp truncation
`date_trunc(unit, x)` and `datetrunc` over `DATE` and each timestamp type SHALL return the input type, truncating in the session zone for `TIMESTAMP_TZ`. Over `DATE`, a unit finer than a day SHALL return the date unchanged. Units SHALL be Spark's `YEAR`/`YYYY`/`YY`, `QUARTER`, `MONTH`/`MON`/`MM`, `WEEK` (Monday), `DAY`/`DD`, `HOUR`, `MINUTE`, `SECOND`, `MILLISECOND`, `MICROSECOND`, plus `DECADE`, `CENTURY` and `MILLENNIUM`. An unknown unit MUST fail, and a NULL unit or value SHALL give NULL.

#### Scenario: Century agrees with its part
- **WHEN** `date_trunc('century', timestamp('2024-03-15 00:00:00'))` and `date_trunc('millennium', timestamp('2024-03-15 00:00:00'))` are evaluated
- **THEN** both are `2001-01-01 00:00:00`

#### Scenario: Truncation in the session zone
- **WHEN** the zone is `America/New_York` and the `TIMESTAMP_TZ` value `2024-07-01 02:00:00Z` is truncated to `DAY`
- **THEN** the result is `2024-06-30 04:00:00Z`

#### Scenario: A truncated date stays a date
- **WHEN** `date_trunc('month', date('2024-03-15'))` and `date_trunc('hour', date('2024-03-15'))` are evaluated in any session zone
- **THEN** the results are the `DATE` values `2024-03-01` and `2024-03-15`

#### Scenario: Unknown unit
- **WHEN** `date_trunc('nonsense', x)` is evaluated
- **THEN** it fails with a clear error instead of returning NULL

### Requirement: Calendar helpers
`last_day` SHALL return the month's last `DATE`. `make_date(y, m, d)` SHALL fail on an invalid date or a year below 1. `greatest` and `least` SHALL take two or more arguments of any ordered common type, skip NULLs, and return NULL only when all arguments are NULL. `time_bucket(interval, x)` SHALL keep native's epoch-anchored buckets and fail on a non-positive interval or an out-of-range bucket.

#### Scenario: Greatest skips NULL
- **WHEN** `greatest(date('2024-01-01'), NULL, date('2025-01-01'))` and `least(NULL, 2)` are evaluated
- **THEN** the results are `2025-01-01` and 2

#### Scenario: Invalid make_date
- **WHEN** `make_date(2023, 2, 29)`, `make_date(2024, 13, 1)` or `make_date(0, 1, 1)` is evaluated
- **THEN** it fails with a clear error

### Requirement: Epoch conversions
`epoch_ms`, `timestamp_millis`, `timestamp_seconds`, `timestamp_micros` and `to_timestamp(DOUBLE)` SHALL return `TIMESTAMP_TZ`. `to_epoch_ms`, `unix_millis`, `unix_seconds` and `unix_micros` SHALL return `INT64`, flooring. `unix_date` and `date_from_unix_date` SHALL convert between `DATE` and days. A result outside its range MUST fail, and a NaN seconds value SHALL give NULL.

#### Scenario: Floor before the epoch
- **WHEN** `unix_millis` and `to_epoch_ms` of `1969-12-31 23:59:59.9995` and `unix_seconds` of `1969-12-31 23:59:59.5` are evaluated
- **THEN** the results are -1, -1 and -1

#### Scenario: Overflow
- **WHEN** `epoch_ms(9223372036854775807)` or `timestamp_seconds(1e300)` is evaluated
- **THEN** it fails with a range error and does not wrap

### Requirement: Spark datetime patterns
`date_format(x, pattern)`, `to_date(text[, pattern])` and `to_timestamp(text[, pattern])` SHALL implement Spark 4.0.1's datetime patterns and reject what Spark rejects, including week-based letters. A constant invalid pattern SHALL fail at binding. Parsing MUST consume the whole text and reject impossible dates. A NULL argument SHALL give NULL. `to_timestamp` over text SHALL return `TIMESTAMP_TZ`.

#### Scenario: Formatting
- **WHEN** `date_format(timestamp('2024-03-17 11:22:33.456789'), 'yyyy-MM-dd HH:mm:ss.SSSSSS EEE MMMM')` is evaluated
- **THEN** the result is `2024-03-17 11:22:33.456789 Sun March`

#### Scenario: Parsing
- **WHEN** `to_date('05 Mar 2024', 'dd MMM yyyy')` and `to_timestamp('2024-03-05 01 PM', 'yyyy-MM-dd hh a')` are evaluated at UTC
- **THEN** the results are `2024-03-05` and `2024-03-05 13:00:00`

#### Scenario: Invalid input
- **WHEN** `to_date('31/02/2024', 'dd/MM/yyyy')` or `to_date('2024-03-05 tail', 'yyyy-MM-dd')` is evaluated
- **THEN** it fails with a clear parse error

#### Scenario: Rejected pattern
- **WHEN** `date_format(x, 'w')` is bound
- **THEN** binding fails with a clear pattern error

### Requirement: Time zone functions
`current_timezone()` SHALL return the session zone. `from_utc_timestamp(x, zone)`, `to_utc_timestamp(x, zone)` and `convert_timezone([source,] target, x)` SHALL follow Spark. An invalid zone MUST fail.

#### Scenario: Conversions
- **WHEN** at UTC `from_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Europe/Amsterdam')`, `to_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Europe/Amsterdam')` and `convert_timezone('UTC', 'Asia/Tokyo', timestamp('2024-07-01 12:00:00'))` are evaluated
- **THEN** the results are `2024-07-01 14:00:00`, `2024-07-01 10:00:00` and `2024-07-01 21:00:00`

#### Scenario: Invalid zone
- **WHEN** `from_utc_timestamp(x, 'Nope/Zone')` is evaluated
- **THEN** it fails with a clear error

### Requirement: Checked interval constructors
`to_years`, `to_months`, `to_days`, `to_hours`, `to_minutes`, `to_seconds`, `to_milliseconds` and `to_microseconds` SHALL build an `INTERVAL` from `INT64` and MUST fail when the value leaves its field's range.

#### Scenario: Constructor overflow
- **WHEN** `to_years(1000000000)`, `to_days(3000000000)` or `to_hours(9223372036854775807)` is evaluated
- **THEN** it fails with the interval range error and does not wrap

### Requirement: DATE plus or minus INT64
`DATE + INT64`, `INT64 + DATE` and `DATE - INT64` SHALL add whole days and MUST fail when the result leaves the `DATE` range.

#### Scenario: Day arithmetic
- **WHEN** `date('2024-03-15') + 1`, `1 + date('2024-03-15')` and `date('2024-03-15') - 1` are evaluated
- **THEN** the results are `2024-03-16`, `2024-03-16` and `2024-03-14`

#### Scenario: Overflow
- **WHEN** `date('2024-03-15') + 3000000000` is evaluated
- **THEN** it fails with the DATE range error and does not wrap

### Requirement: Computed temporal strings run interpreted
`dayname`, `monthname`, `date_format` and the run-time cast from `INTERVAL` to `STRING` SHALL evaluate on the interpreted tier with the same values and errors as the row oracle. A fused stage SHALL not contain them and SHALL report the boundary with its reason. Every fixed-width temporal function SHALL be fusable.

#### Scenario: Visible boundary
- **WHEN** a query computing `dayname(n.d)` and `year(n.d)` is explained with code generation
- **THEN** `dayname` is reported as not fused with a reason, and `year` is fused

### Requirement: Current time is stable per query
`current_date()` and `current_timestamp()` SHALL return one value for the whole query, on every row and tier, with `current_date` taken in the session zone.

#### Scenario: One value per query
- **WHEN** a query returns `current_timestamp()` over many rows and batches
- **THEN** every row holds the same value
