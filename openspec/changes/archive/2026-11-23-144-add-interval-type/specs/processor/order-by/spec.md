# Spec Delta

## MODIFIED Requirements

### Requirement: Key ordering
Rows SHALL be ordered by the order keys from left to right, each ascending or descending as written. `BOOL` SHALL order false before true, the signed integer types, `SERIAL`, `INT128`, `DECIMAL`, `DATE` and the timestamp types numerically, `INTERVAL` by the normalized interval rule of expression/scalar-engine, the unsigned integer types and `UINT128` numerically as unsigned values, `FLOAT` and `DOUBLE` by the total order of Java's `Float.compare` and `Double.compare` (numeric order, -0.0 before 0.0, every NaN of any sign and payload after +inf and equal to every other NaN), the order of processor/hash-aggregate requirement "MIN and MAX total ordering", and `STRING` by unsigned byte comparison, where a proper prefix is smaller. Descending SHALL reverse each value order. The floating order is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose encoded key orders -0.0 before -inf and a NaN with the sign bit set among the negative values. The `INTERVAL` order is also a recorded divergence from native, whose order is contradictory.

#### Scenario: Mixed directions
- **WHEN** rows `(1, "b")`, `(2, "a")`, `(1, "a")`, and `(2, "b")` are ordered by the first key ascending and the second descending
- **THEN** the result is `(1, "b")`, `(1, "a")`, `(2, "b")`, `(2, "a")`

#### Scenario: String byte order
- **WHEN** `"b"`, `"ab"`, `"a"`, `"é"`, `""`, and two strings of 20 bytes that share their first 15 bytes are ordered ascending
- **THEN** `""` is first and `"é"` is last, `"a"` precedes `"ab"`, and the two long strings follow their first differing byte

#### Scenario: Every key type
- **WHEN** rows are ordered by a `BOOL`, an `INT64`, a `DATE`, and a `STRING` key, and some rows differ only in the last key
- **THEN** the order follows the first key on which two rows differ, with each key's value order

#### Scenario: Integer-width keys
- **WHEN** rows are ordered ascending by an `INT8` key holding -128, -1, 0 and 127, and by a `UINT64` key holding 0, 1, 2^63 and 2^64 − 1
- **THEN** the `INT8` order is -128, -1, 0, 127 and the `UINT64` order is 0, 1, 2^63, 2^64 − 1, and descending reverses both

#### Scenario: Floating keys
- **WHEN** rows are ordered ascending by a `DOUBLE` key and by a `FLOAT` key holding -inf, -1.5, the smallest negative subnormal, -0.0, 0.0, 1.5, +inf, a NaN with the sign bit clear, a NaN with the sign bit set, and a null
- **THEN** each order is -inf, -1.5, the negative subnormal, -0.0, 0.0, 1.5, +inf, then the two NaNs as one tied run, then the null, and descending reverses the value order with the null first; native's order, recorded in the node-scan fixture captures `order-by-S-*`, differs in the places of -0.0 and the negative NaN

#### Scenario: Exact numeric keys
- **WHEN** rows are ordered ascending by an `INT128` key holding `-2^127`, -1, 0, 2^64 − 1, 2^64 and `2^127 − 1`, by a `UINT128` key holding 0, 2^64 and 2^128 − 1, and by `DECIMAL(4, 2)` and `DECIMAL(38, 10)` keys holding negative, zero and positive values
- **THEN** each order is numeric, equals the order native returns for the same rows, the null is last, and descending reverses it

#### Scenario: Timestamp keys
- **WHEN** rows are ordered ascending by a key of each timestamp type holding the unit's `INT64` minimum, a value before the epoch, zero, a value after the epoch, the unit's `INT64` maximum and a null
- **THEN** each order is numeric over the stored values, equals the order native returns for the same rows, recorded in the node-scan fixture manifest, the null is last, and descending reverses it

#### Scenario: Top-k and MIN/MAX agree
- **WHEN** `ORDER BY x LIMIT 1`, `ORDER BY x DESC LIMIT 1` over the non-null rows, `min(x)` and `max(x)` run over `DOUBLE` and `FLOAT` values holding NaNs of both signs, signed zeros, infinities and nulls, in every execution mode with 1 and 4 workers
- **THEN** the ascending row's value equals `min(x)` and the descending row's value equals `max(x)`, a NaN up to its payload

#### Scenario: NaN run in a window
- **WHEN** a full sort and top-k windows before, inside, across and beyond the NaN run run over `DOUBLE` and `FLOAT` keys holding NaNs of both signs and several payloads and nulls, ascending and descending, with 1 and 4 workers and input long enough for top-k reductions
- **THEN** every result equals the reference order's window under the tie contract, the NaNs forming one tied run

#### Scenario: Interval keys
- **WHEN** `ORDER BY n.i` runs ascending and descending over `1 day`, `30 days`, `1 month`, `29 days 24 hours` and `31 days`
- **THEN** `1 day` orders first and `31 days` last, the three equal values are adjacent, and each row keeps its original spelling in the output

### Requirement: One order-key encoding per value form
Each order-key type SHALL be encoded by the owner of its value form: `BOOL` as a Boolean, each integer type, `SERIAL`, `DATE` and each timestamp type as a fixed width of the type's byte width with a sign flip for signed types and none for unsigned types, `INT128` as its big-endian high word with the sign bit flipped followed by its big-endian low word, `UINT128` as its big-endian high word followed by its big-endian low word, `DECIMAL` as its physical integer type, `INTERVAL` as 16 bytes, its `keyDays` big-endian with the sign bit flipped followed by its `keyMicro` big-endian, `FLOAT` and `DOUBLE` as their bit pattern with every NaN first replaced by the canonical NaN (`0x7fc00000`, `0x7ff8000000000000`), then all bits inverted when the sign bit is set and otherwise the sign bit flipped, computed without a data-dependent branch, and `STRING` as UTF-8. The value normalization (sign flip, floating transform and descending inversion) SHALL be a per-value kernel definition. The encoded bytes of `BOOL`, `INT64`, `DATE` and `STRING` keys SHALL be unchanged, and the admitted order-key types SHALL be `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, the timestamp types, `INTERVAL` and `STRING`.

#### Scenario: Encoded keys are pinned
- **WHEN** a value, an extreme value, and a null of each order-key type, the `DOUBLE` and `FLOAT` values -0.0, 0.0, ±inf and NaNs of both signs, the `INT128` values -1 and 2^64, and strings shorter than, equal to and longer than the 12-byte prefix, are encoded ascending and descending
- **THEN** each encoded key equals its pinned byte pattern, and all NaNs of one type encode alike

#### Scenario: Timestamp keys encode as INT64
- **WHEN** the same stored value is encoded as an `INT64` key and as a key of each timestamp type, ascending and descending
- **THEN** all encoded keys are byte-identical

#### Scenario: Encoded order equals the reference order
- **WHEN** seeded random rows of every order-key type with nulls are sorted by their encoded keys and by the reference comparator, ascending and descending
- **THEN** both orders are equal up to ties

#### Scenario: Other types still rejected
- **WHEN** an `ORDER BY` key of a type other than the admitted order-key types is mapped
- **THEN** mapping fails with an unsupported-feature diagnostic before any sort state is built

#### Scenario: Interval keys encode the normalized key
- **WHEN** `1 month` and `30 days` are encoded
- **THEN** the encoded bytes are identical, and the encoded order equals the reference order of seeded values
