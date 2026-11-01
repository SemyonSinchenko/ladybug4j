# Spec Delta

## MODIFIED Requirements

### Requirement: One native key hash
Every key hash SHALL follow native `v0.22.1` `Hash` and `CombineHash`: integers and Booleans as `murmurhash64` of the value widened to 64 bits (signed types sign-extended, unsigned zero-extended), internal IDs as `murmurhash64(offset) ^ murmurhash64(tableId)`, strings by the native string hash, nulls as the native null hash, and several keys combined left to right. There SHALL be one definition, used by the table, the join, and the vector hash kernels.

#### Scenario: Pinned native hash values
- **WHEN** the hash of each supported key type is computed for the values in the native hash records, and, for types the records lack, for hand-checked values derived from the pinned `hash_functions.h`
- **THEN** every hash equals the recorded or derived value

#### Scenario: Scalar and vector paths agree
- **WHEN** the same keys are hashed one value at a time and through the vector hash kernels, over every selection form, with and without nulls
- **THEN** every selected position receives the same hash from both paths

#### Scenario: Signed zero
- **WHEN** a `DOUBLE` or `FLOAT` key of `-0.0` and one of `0.0` are hashed
- **THEN** both hashes equal `murmurhash64(0)`
