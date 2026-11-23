## MODIFIED Requirements

### Requirement: Key equality is the comparison definition
Key equality on two valid values SHALL be computed by the same per-value definition that the scalar `=` comparison uses for that physical type, with integer key types compared as their widened 64-bit value. `FLOAT` and `DOUBLE` SHALL use the IEEE `==` definition under join equality and a grouping equality definition, under which every NaN equals every NaN, under grouping equality. The table, the join probe and the vector key-equality kernel SHALL have no equality logic of their own.

#### Scenario: Every equality path agrees
- **WHEN** seeded random pairs of every supported key type, including equal pairs, boundary values, `-0.0`/`0.0` and NaNs of both signs and several payloads, are compared by stored-against-probe, probe-against-probe and stored-against-stored table equality and by the vector key-equality kernel, under join and under grouping equality
- **THEN** all four results equal that equality's definition result for every pair

### Requirement: Native nested key semantics
Lists and arrays SHALL hash by folding child hashes left to right from the native null hash. Structs SHALL fold from their first field hash in declaration order. Equality SHALL compare lengths and corresponding children, treating nested nulls as equal. Dense unions SHALL preserve native tagged-struct semantics, including null inactive members. Existing leaf and top-level null-key policies SHALL remain unchanged. A `FLOAT` or `DOUBLE` leaf inside a nested key SHALL keep IEEE equality under both join and grouping equality, as native does, so a nested key holding a NaN leaf equals no other key and forms its own group.

#### Scenario: List hash and equality
- **WHEN** empty lists, null lists, lists containing nulls, repeated elements and lists differing only in order or length are hashed and compared
- **THEN** their hashes follow the pinned native fold, equality distinguishes their contents, and hash collisions never cause unequal keys to match

#### Scenario: Struct and union keys
- **WHEN** structs differ only in a later field, or unions have equal payload bytes in different members
- **THEN** comparison observes the field or union tag difference, all three table comparison paths agree, and hashes follow the native field fold including union tag and inactive-null slots

#### Scenario: Parent null policy
- **WHEN** a nested null key is inserted with nulls-skipped and with null-equals-null policies
- **THEN** the existing top-level null policy applies, independent of any inaccessible payload underneath that null

#### Scenario: NaN leaves in nested keys
- **WHEN** the `LIST(DOUBLE)` values `[0.0]`, `[-0.0]` and two values `[NaN]` are compared and hashed by the shared nested value operations that both equalities use
- **THEN** `[0.0]` equals `[-0.0]` and hashes alike, and the two `[NaN]` values are unequal, as native compares them

### Requirement: One key hash definition per key type
Each key type SHALL have one per-value kernel definition of its hash, used by every hash path: the scalar and vector hash kernels, the flat aggregate input path, and every execution hash table (hash join, aggregate, and distinct). Keys equal under either equality of the requirement "Join and grouping key equality" SHALL hash alike, and several keys SHALL combine left to right. The default definitions follow native `v0.22.1` `Hash` and `CombineHash`: integers and Booleans as `murmurhash64` of the value widened to 64 bits (signed types sign-extended, unsigned zero-extended), internal IDs as `murmurhash64(offset) ^ murmurhash64(tableId)`, strings by the native string hash, nulls as the native null hash, and several keys combined by the native combine function. A hash SHALL equal native's exactly wherever its value is compared with a hash that native computes or that is defined as native's: the probe of a native-format hash index (storage/indexes, requirement "Native hash probe semantics"), and the precomputed native string hash of a query constant and the string hash kernel (function/byte-strings, requirements "Immutable UTF-8 query constants" and "Scalar byte-oracle kernels"). For execution hash tables, a key type's definition MAY differ from native's when the change that replaces it records why in its design and restates the pinned values below in its spec delta; the replacement SHALL then serve every execution hash path of that type at once, and SHALL NOT be used by the native-compared consumers above. The `FLOAT` and `DOUBLE` definitions depart from native: every NaN, of any sign and payload, hashes as the canonical NaN, so the two NaNs that grouping equality makes equal hash alike; the zeros hash as `murmurhash64(0)` and every other value by its bit pattern, as native's.

#### Scenario: Pinned native hash values
- **WHEN** the hash of each supported key type is computed for the values in the native hash records, and, for types the records lack, for hand-checked values derived from the pinned `hash_functions.h`
- **THEN** every hash equals the recorded or derived value

#### Scenario: Scalar and vector paths agree
- **WHEN** the same keys are hashed one value at a time and through the vector hash kernels, over every selection form, with and without nulls
- **THEN** every selected position receives the same hash from both paths

#### Scenario: Signed zero
- **WHEN** a `DOUBLE` or `FLOAT` key of `-0.0` and one of `0.0` are hashed
- **THEN** both hashes equal `murmurhash64(0)`

#### Scenario: Canonical NaN hash
- **WHEN** `DOUBLE` and `FLOAT` NaN keys of both signs and several payloads are hashed
- **THEN** every `FLOAT` NaN hashes as `0x81b9490e94094d70`, the hash of `0x7fc00000`, and every `DOUBLE` NaN as `0x7f45b3e5de93871e`, the hash of `0x7ff8000000000000`, where native hashes each NaN by its raw bits

#### Scenario: Flat aggregate keys hash like vector keys
- **WHEN** a value of each supported key type, and a null, is hashed as a flat key by the aggregate input path and as one selected position by the vector hash kernel
- **THEN** both hashes are equal

#### Scenario: Native index probes keep the native hash
- **WHEN** a native-format primary hash index fixture is probed for each of its stored keys
- **THEN** each probe computes native's hash for the key, selects the slot native selects, and finds the key's offset

## REMOVED Requirements

### Requirement: Native key equality
**Reason**: Grouping tables now make every `FLOAT` and `DOUBLE` NaN one key, a recorded divergence from native's key equality.
**Migration**: Replaced by "Join and grouping key equality", which keeps native equality for join tables and every other rule, and "Grouping equality makes every NaN one key".

## ADDED Requirements

### Requirement: Join and grouping key equality
Two keys SHALL be equal when every key column is equal under native `Equals` for its type: integers and Booleans by value, floating-point values by IEEE `==`, strings by their bytes, and internal IDs by both table ID and offset. The caller SHALL choose per table between join equality, under which a null key is skipped and matches nothing, and grouping equality, under which a null equals a null and the NaN rule of requirement "Grouping equality makes every NaN one key" applies.

#### Scenario: Floating-point keys
- **WHEN** a `DOUBLE`-keyed join table holds `0.0` and `NaN` and is probed with `-0.0`, with `NaN`, with `-NaN` and with a NaN of another payload
- **THEN** `-0.0` matches the `0.0` entry and every NaN matches no entry

#### Scenario: Nulls skipped
- **WHEN** a join table receives an entry with a null key column
- **THEN** the entry is not stored and a probe with a null key matches nothing

#### Scenario: Null equals null
- **WHEN** a grouping table receives two entries whose only key is null and is probed with a null key
- **THEN** the probe matches both entries and no entry with a non-null key

#### Scenario: Key equality agrees with comparison
- **WHEN** seeded random pairs of every supported key type are compared by the key-equality kernel under join equality and by the scalar `=` comparison on valid values
- **THEN** both return the same result for every pair

### Requirement: Grouping equality makes every NaN one key
Under grouping equality every `FLOAT` or `DOUBLE` NaN, of any sign and payload, SHALL equal every other NaN, and a grouping table SHALL store a NaN key as the canonical NaN (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`). This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), under whose key equality a NaN equals nothing.

#### Scenario: NaN keys in a grouping table
- **WHEN** a `DOUBLE`-keyed grouping table receives `0.0`, `-0.0`, `NaN`, `-NaN` and a NaN of another payload
- **THEN** `-0.0` matches the `0.0` entry, every NaN matches the one NaN entry, and that entry stores the canonical NaN
