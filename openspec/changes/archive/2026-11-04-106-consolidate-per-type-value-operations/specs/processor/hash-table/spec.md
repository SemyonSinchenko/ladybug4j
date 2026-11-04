# Spec Delta

## MODIFIED Requirements

### Requirement: One native key hash
Every key hash SHALL follow native `v0.22.1` `Hash` and `CombineHash`: integers and Booleans as `murmurhash64` of the value widened to 64 bits (signed types sign-extended, unsigned zero-extended), internal IDs as `murmurhash64(offset) ^ murmurhash64(tableId)`, strings by the native string hash, nulls as the native null hash, and several keys combined left to right. Each key type SHALL have one per-value kernel definition of its hash, used by every hash path.

#### Scenario: Pinned native hash values
- **WHEN** the hash of each supported key type is computed for the values in the native hash records, and, for types the records lack, for hand-checked values derived from the pinned `hash_functions.h`
- **THEN** every hash equals the recorded or derived value

#### Scenario: Scalar and vector paths agree
- **WHEN** the same keys are hashed one value at a time and through the vector hash kernels, over every selection form, with and without nulls
- **THEN** every selected position receives the same hash from both paths

#### Scenario: Signed zero
- **WHEN** a `DOUBLE` or `FLOAT` key of `-0.0` and one of `0.0` are hashed
- **THEN** both hashes equal `murmurhash64(0)`

#### Scenario: Flat aggregate keys hash like vector keys
- **WHEN** a value of each supported key type, and a null, is hashed as a flat key by the aggregate input path and as one selected position by the vector hash kernel
- **THEN** both hashes are equal

## ADDED Requirements

### Requirement: Key equality is the comparison definition
Key equality on two valid values SHALL be computed by the same per-value definition that the scalar `=` comparison uses for that physical type, with integer key types compared as their widened 64-bit value. `FLOAT` and `DOUBLE` SHALL use an IEEE `==` definition. The table, the join probe and the vector key-equality kernel SHALL have no equality logic of their own.

#### Scenario: Every equality path agrees
- **WHEN** seeded random pairs of every supported key type, including equal pairs, boundary values, `-0.0`/`0.0` and NaN, are compared by stored-against-probe, probe-against-probe and stored-against-stored table equality and by the vector key-equality kernel
- **THEN** all four results equal the comparison definition's result for every pair

### Requirement: One key-type admission
The physical types a key can have SHALL be decided in exactly one place, which maps each admitted physical type to its key type and value form. Every other per-type dispatch over keys SHALL be over the key type or the value form, exhaustive with no default branch.

#### Scenario: Same rejection everywhere
- **WHEN** a hash table, a vector hash kernel and a vector key-equality kernel are each requested for every physical type that a key cannot have
- **THEN** each request fails before allocating, the table with its stable diagnostic naming the type, and the three accept exactly the same set of physical types

### Requirement: One store and copy path per value form
Storing a value into a row or key buffer, reading it back, and copying it out to a vector SHALL each have one implementation per value form: fixed width of 1, 2, 4, 8 and 16 bytes, Boolean, UTF-8 with offsets, and internal ID. The stored bytes SHALL be unchanged by this consolidation.

#### Scenario: Stored row bytes are pinned
- **WHEN** one row holding a value of every value form, and one row of nulls, is appended to a hash-table chunk
- **THEN** the validity, value, offset and string bytes of each column equal the pinned layout: little-endian fixed widths, bit-packed Booleans, two 64-bit arrays for internal IDs, and 64-bit end offsets with out-of-line string bytes

#### Scenario: Round trip of every form
- **WHEN** values of every value form, with nulls, empty strings and boundary values, are appended to a row buffer and copied out as a range and as a gather over every selection form
- **THEN** every copied value and null equals its input

### Requirement: Per-type dispatch sites are pinned
Each switch over the key type, the value form, or a byte width in the hash table, row buffer, join, aggregate, ORDER BY and key kernel code SHALL be at a site named in an architecture test. Inside a batch loop there SHALL be no per-row type switch; only the per-candidate key comparison of a hash-chain walk MAY switch per key.

#### Scenario: New site fails the build
- **WHEN** a switch over the key type or the value form is added in main sources at a site the architecture test does not list, or a listed site is removed
- **THEN** the architecture test fails and names the file and method
