## ADDED Requirements

### Requirement: One key hash definition per key type
Each key type SHALL have one per-value kernel definition of its hash, used by every hash path: the scalar and vector hash kernels, the flat aggregate input path, and every execution hash table (hash join, aggregate, and distinct). Keys equal under the requirement "Native key equality" SHALL hash alike, and several keys SHALL combine left to right. The default definitions follow native `v0.22.1` `Hash` and `CombineHash`: integers and Booleans as `murmurhash64` of the value widened to 64 bits (signed types sign-extended, unsigned zero-extended), internal IDs as `murmurhash64(offset) ^ murmurhash64(tableId)`, strings by the native string hash, nulls as the native null hash, and several keys combined by the native combine function. A hash SHALL equal native's exactly wherever its value is compared with a hash that native computes or that is defined as native's: the probe of a native-format hash index (storage/indexes, requirement "Native hash probe semantics"), and the precomputed native string hash of a query constant and the string hash kernel (function/byte-strings, requirements "Immutable UTF-8 query constants" and "Scalar byte-oracle kernels"). For execution hash tables, a key type's definition MAY differ from native's when the change that replaces it records why in its design and restates the pinned values below in its spec delta; the replacement SHALL then serve every execution hash path of that type at once, and SHALL NOT be used by the native-compared consumers above.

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

#### Scenario: Native index probes keep the native hash
- **WHEN** a native-format primary hash index fixture is probed for each of its stored keys
- **THEN** each probe computes native's hash for the key, selects the slot native selects, and finds the key's offset

## REMOVED Requirements

### Requirement: One native key hash
**Reason**: Native hash values are required only where a native-computed hash is compared (change 135.15, P8).
**Migration**: Replaced by the added requirement "One key hash definition per key type".

