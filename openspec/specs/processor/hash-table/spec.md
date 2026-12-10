# hash-table Specification

## Purpose

One off-heap, hash-partitioned hash table that the hash join, aggregation, DISTINCT, and spilling build on. It covers key types, hashing, key equality, entry layout, partitioning, sealing and spilling worker partitions, memory accounting, and cleanup.

## Requirements

### Requirement: Supported key types
The hash table SHALL accept one or more key columns of every physical type that execution can hold: `BOOL`, `INT8`, `INT16`, `INT32`, `INT64`, `UINT8`, `UINT16`, `UINT32`, `UINT64`, `FLOAT`, `DOUBLE`, `STRING`, `INTERNAL_ID`, and `INTERVAL`. Nested LIST, ARRAY and STRUCT execution keys, including structural MAP and dense UNION forms, SHALL also be accepted when their complete schemas contain only supported key leaves and every struct key has at least one field. A missing schema, graph-value semantic type, unsupported descendant or other key type SHALL be rejected at construction before allocation.

#### Scenario: Multi-column mixed-type key
- **WHEN** a table keyed on an `INT64`, a `STRING`, and an `INTERNAL_ID` column receives entries and is probed
- **THEN** a probe matches exactly the entries whose three key values are all equal to the probe's

#### Scenario: Every execution key type
- **WHEN** a single-column table is built and probed for each supported key type, with duplicate, distinct, and boundary values
- **THEN** each probe returns exactly the entries with an equal key

#### Scenario: Unsupported key type
- **WHEN** a table is constructed with a key whose complete type and layout execution cannot hold
- **THEN** construction fails with a stable diagnostic naming the type, and the governor records no allocation

#### Scenario: Interval key type
- **WHEN** a table is built over an `INTERVAL` key
- **THEN** it is admitted as its own key type, never as a bitwise 16-byte key

### Requirement: Duplicates and collisions
A lookup SHALL return every stored entry whose keys equal the probe's keys, each exactly once, and SHALL return no entry with different keys, whatever the hash values. A lookup with no equal entry SHALL report no match explicitly.

#### Scenario: Forced constant hash
- **WHEN** a table's entries are all appended with one forced hash value, with distinct and duplicate keys
- **THEN** each probe returns exactly its equal entries, and a probe with an absent key reports no match

#### Scenario: Duplicate keys
- **WHEN** three entries with one key and different payloads are stored
- **THEN** a probe with that key returns all three payloads

### Requirement: Arrow-compatible entry layout
Every stored key and payload column SHALL use the Arrow-compatible execution layout: fixed-width values, bit-packed Booleans, internal IDs as table-ID and offset arrays, strings as `int64` offsets plus bytes, each with an Arrow-polarity validity bitmap. Entry hashes and state slots SHALL be fixed-width little-endian arrays. No column SHALL need conversion to be written as Arrow.

#### Scenario: Partition columns read as Arrow
- **WHEN** the key, payload, and hash buffers of a built partition are wrapped as Arrow vectors without copying
- **THEN** the Arrow vectors hold exactly the appended values and nulls

### Requirement: Hash partitioning
Every entry SHALL be placed in the partition chosen by fixed bits of its key hash, so equal keys always share a partition in every worker. The partition bits SHALL be disjoint from the bits that select a directory slot and from the tag-filter bits. A partition that receives no entry SHALL allocate no memory.

#### Scenario: Equal keys share a partition
- **WHEN** several workers append entries with the same key
- **THEN** every such entry lies in the same partition

#### Scenario: Skewed partitions
- **WHEN** a forced hash sends every entry to one partition and leaves the others empty
- **THEN** lookups return the same entries as with an even spread, and the empty partitions hold zero bytes

#### Scenario: Partition count does not change results
- **WHEN** the same entries are built with one partition and with the default partition count
- **THEN** every probe returns the same entries

### Requirement: Per-worker build and per-partition merge
Each worker SHALL append into its own partitions without synchronization. Finalize SHALL merge, once, each partition of every worker into that table partition without copying entries, and the finalized table SHALL be immutable and readable by any thread.

#### Scenario: Multiple workers
- **WHEN** four workers append disjoint and overlapping keys and the table is finalized
- **THEN** every appended entry is visible to every reader, and lookups equal those of a single-worker build of the same entries

#### Scenario: Merge copies nothing
- **WHEN** a multi-worker build is finalized
- **THEN** no copied bytes are recorded for the merge

### Requirement: Partitions are released independently
A partition's memory SHALL be releasable on its own, before the table closes, while the other partitions stay readable. A released partition's bytes SHALL return to the governor at release.

#### Scenario: Release one partition
- **WHEN** one partition of a finalized table is released
- **THEN** the governor's bytes fall by that partition's bytes, and lookups that land in other partitions still return their entries

### Requirement: Row references beyond 2^31 rows
Entry references SHALL be 64-bit, so the table's row count is not limited to `2^31` rows. A build whose partition would exceed its row-reference space SHALL fail before its directory is allocated, with the stable row-limit diagnostic naming the limit and the row count, and SHALL release all build state.

#### Scenario: References past the 32-bit range
- **WHEN** a test geometry places entries at chunk indexes whose row references exceed `2^31`
- **THEN** each reference resolves to its own entry, and lookups return those entries

#### Scenario: Reference space exceeded
- **WHEN** a test geometry with a small row-reference space receives, on one worker, more entries than the space holds, so the partition's chunk count does not depend on how build batches are spread over workers
- **THEN** finalize fails with the row-limit diagnostic, and native bytes, owners, and leases return to their baselines

### Requirement: Per-entry state slots
A table SHALL offer a fixed number of bytes of per-entry state, declared at construction and zero when the entry is appended. State SHALL be read and written through an entry reference, SHALL survive the merge, and SHALL be released with its partition. A table with zero state bytes SHALL allocate no state.

#### Scenario: State survives merge
- **WHEN** entries with eight bytes of state are written by two workers and the table is finalized
- **THEN** each entry's state reads back the bytes written to it, and unwritten state reads zero

### Requirement: Hash-table memory accounting
All entry, directory, and state memory SHALL be leased from the `EXECUTION` pool through the query governor. Live Java objects of a table SHALL depend on key and payload column count, partition count, worker count, and chunk count, never on entry count. A build that exceeds the memory limit SHALL fail with the stable memory-limit diagnostic and leave no partial table.

#### Scenario: Memory limit
- **WHEN** the governor limit is smaller than a table's build state
- **THEN** the build fails with `LBJ-processor-memory-limit`, and native bytes, owners, and leases return to their baselines

#### Scenario: Heap independent of entry count
- **WHEN** the same table shape is built with one thousand and with one hundred thousand entries
- **THEN** the table's live heap objects differ only by the change in chunk count

### Requirement: Steady-state hash-table allocation
In steady state, appending a batch and probing a batch SHALL allocate no Java object per entry or probe row, and no native buffer or heap array per batch. Chunk growth SHALL be geometric.

#### Scenario: Append and probe budget
- **WHEN** many same-shape batches are appended and then probed, for fixed-width, string, and internal-ID keys
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records allocations only at chunk boundaries

### Requirement: Hash-table cleanup on every path
Every worker partition, merged partition, directory, and state region SHALL be released exactly once after success, failure, cancellation, or timeout. Readers SHALL borrow the finalized table and SHALL NOT retain it after the execution.

#### Scenario: Failure during append
- **WHEN** one of several workers fails while appending
- **THEN** every worker's partitions are released, no leak is reported, and native bytes return to the baseline

### Requirement: One allocation per chunk
A hash-table chunk SHALL hold its entry hashes, its chain links when the table is chained, list references, state slots, and every fixed-size buffer of its key and payload columns in one allocation with one memory owner, sized for the chunk's fixed row capacity. A table that only publishes its partitions for an aggregate's merge SHALL store no chain links. A chunk's row capacity SHALL fill the size the allocator rounds its allocation to, within the row bound. Only string bytes and variable-sized nested child stores, which grow with the stored data, SHALL have owners of their own. Fixed-size nested metadata SHALL share the chunk allocation; child stores SHALL grow geometrically under the same governor. A chunk SHALL be released as a whole, with its partition.

#### Scenario: Fixed-width and internal-ID keys
- **WHEN** a worker appends entries with internal-ID and fixed-width keys and payloads into one partition until it opens three chunks
- **THEN** the partition holds exactly three memory owners, one per chunk

#### Scenario: String keys keep growable bytes
- **WHEN** a worker appends entries with string keys into one chunk
- **THEN** the chunk holds one owner for its fixed-size buffers, and the string bytes grow under owners of their own without copying the fixed-size buffers

#### Scenario: Chunk columns read as Arrow
- **WHEN** the key, payload, and hash buffers of a built partition whose chunks share one allocation are wrapped as Arrow vectors without copying
- **THEN** the Arrow vectors hold exactly the appended values and nulls, and the chunk's bytes stay accounted until every wrapper is released

#### Scenario: Partition release returns chunk bytes
- **WHEN** one partition of a finalized table is released
- **THEN** the governor's bytes fall by the bytes of that partition's chunks, string bytes, and list stores, and the other partitions stay readable

#### Scenario: Aggregate tables store no chain links
- **WHEN** a distinct aggregates entries and its sink finalizes
- **THEN** its state holds no chain-link bytes, and finalizing such a table as a chained join table fails

#### Scenario: Chunks fill their rounded allocation
- **WHEN** a worker partition opens chunks until its capacity reaches the row bound
- **THEN** no chunk could hold one more row within the same rounded allocation size, and chunks at the row bound use a power-of-two size without rounding

### Requirement: Key equality is the comparison definition
Key equality on two valid values SHALL be computed by the same per-value definition that the scalar `=` comparison uses for that physical type, with integer key types compared as their widened 64-bit value. `FLOAT` and `DOUBLE` SHALL use the IEEE `==` definition under join equality and a grouping equality definition, under which every NaN equals every NaN, under grouping equality. `INTERVAL` SHALL use the normalized comparison definition under both equalities. The table, the join probe and the vector key-equality kernel SHALL have no equality logic of their own.

#### Scenario: Every equality path agrees
- **WHEN** seeded random pairs of every supported key type, including equal pairs, boundary values, `-0.0`/`0.0` and NaNs of both signs and several payloads, are compared by stored-against-probe, probe-against-probe and stored-against-stored table equality and by the vector key-equality kernel, under join and under grouping equality
- **THEN** all four results equal that equality's definition result for every pair

#### Scenario: Interval equality path agrees
- **WHEN** the stored, probe and vector equality paths compare `1 month` with `30 days`
- **THEN** each path answers equal, as scalar `=` does

### Requirement: One key-type admission
The physical types a key can have SHALL be decided in exactly one place, which maps each admitted physical type to its key type and value form. Every other per-type dispatch over keys SHALL be over the key type or the value form, exhaustive with no default branch.

#### Scenario: Same rejection everywhere
- **WHEN** a hash table, a vector hash kernel and a vector key-equality kernel are each requested for every physical type that a key cannot have
- **THEN** each request fails before allocating, the table with its stable diagnostic naming the type, and the three accept exactly the same set of physical types

### Requirement: One store and copy path per value form
Storing a value into a row or key buffer, reading it back, and copying it out to a vector SHALL each have one implementation per value form: fixed width of 1, 2, 4, 8 and 16 bytes, Boolean, UTF-8 with offsets, internal ID, and nested list, fixed-list, struct and dense-union forms. Existing scalar stored bytes SHALL remain unchanged. Nested append, range copy, gather and payload copy SHALL share the same structural operations.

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

### Requirement: Nested key schema admission
Nested key admission SHALL resolve complete ordered child schemas once at construction through the shared key-admission boundary. Equality SHALL require the same parameterized schema. A nested physical type ID alone SHALL not supply child semantics. Stored/probe, probe/probe and stored/stored comparisons SHALL reuse one nested traversal and the same leaf definitions.

#### Scenario: Schema mismatch
- **WHEN** keys have equal leaf bytes but different array sizes, field names, field order, union member declarations, or decimal precisions or scales
- **THEN** they cannot compare equal or be probed as interchangeable schemas

#### Scenario: Unsupported key leaf
- **WHEN** a nested key contains an unsupported hash leaf, such as POINTER, an empty STRUCT, or a NODE, REL or path semantic type
- **THEN** admission fails with the stable key diagnostic before allocation and all hash/equality entry points reject the same schema

#### Scenario: Exact numeric key leaves
- **WHEN** a nested key `STRUCT(a INT128, b DECIMAL(9, 2))[]` is admitted and used for grouping
- **THEN** admission succeeds, and hashing and equality use the 128-bit and `INT32` leaf definitions

### Requirement: Native nested key semantics
Lists and arrays SHALL hash by folding child hashes left to right from the native null hash. Structs SHALL fold from their first field hash in declaration order. Equality SHALL compare lengths and corresponding children, treating nested nulls as equal. Dense unions SHALL preserve native tagged-struct semantics, including null inactive members. Existing leaf and top-level null-key policies SHALL remain unchanged. A `FLOAT` or `DOUBLE` leaf inside a nested key SHALL keep IEEE equality under both join and grouping equality, as native does, so a nested key holding a NaN leaf equals no other key and forms its own group. An `INTERVAL` leaf inside a nested key SHALL compare and hash by the normalized interval rule under both equalities, a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`).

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

#### Scenario: Interval leaves in nested keys
- **WHEN** the `LIST(INTERVAL)` values `[1 month]` and `[30 days]`, and the `STRUCT(a INTERVAL)` values with those fields, are compared and hashed
- **THEN** each pair is equal and hashes alike

### Requirement: Nested structural comparison
Shared value operations SHALL expose native lexicographic comparison for same-schema lists, arrays and structs over BOOL, INT64, DATE, STRING and `INTERVAL` leaves, an `INTERVAL` leaf ordering by the normalized interval rule. A common prefix SHALL order shorter lists first; nested nulls SHALL order above non-null values. Structural MAP comparison SHALL use stored entry order. This contract SHALL not enable nested SQL ORDER BY keys or new scalar overloads.

#### Scenario: Nested null and prefix ordering
- **WHEN** [1], [1, 2], [1, null] and [2] are compared pairwise
- **THEN** they follow that ascending order and struct fields follow the same first-difference rule

#### Scenario: Interval leaf ordering
- **WHEN** `[interval('1 day')]` is compared with `[interval('24 hours')]` and with `[interval('2 days')]`
- **THEN** the first pair is equal and the second orders first

### Requirement: Nested key and payload reuse
Nested hash and copy work SHALL use reusable primitive or governed buffer scratch. Traversal SHALL use bounded explicit state rather than Java recursion per row. Stored state SHALL contain no per-value object graphs, and selected children SHALL never be compacted merely for hashing or comparison.

#### Scenario: Nested collisions and allocation
- **WHEN** repeated same-shape nested batches are appended and probed with forced hash collisions under every parent selection form
- **THEN** every equal entry is found once, unequal entries never match, no per-value heap allocation occurs, and native allocations occur only at admitted growth boundaries

#### Scenario: Nested payload range and gather
- **WHEN** nested payloads are stored, copied as a contiguous range and gathered in a different row order
- **THEN** all parent and descendant values and nulls match the requested rows, copy metrics include descendant bytes, and closing their storage returns every byte

### Requirement: One key hash definition per key type
Each key type SHALL have one per-value kernel definition of its hash, used by every hash path: the scalar and vector hash kernels, the flat aggregate input path, and every execution hash table (hash join, aggregate, and distinct). Keys equal under either equality of the requirement "Join and grouping key equality" SHALL hash alike, and several keys SHALL combine left to right. The default definitions follow native `v0.22.1` `Hash` and `CombineHash`: integers and Booleans as `murmurhash64` of the value widened to 64 bits (signed types sign-extended, unsigned zero-extended), internal IDs as `murmurhash64(offset) ^ murmurhash64(tableId)`, strings by the native string hash, nulls as the native null hash, and several keys combined by the native combine function. A hash SHALL equal native's exactly wherever its value is compared with a hash that native computes or that is defined as native's: the probe of a native-format hash index (storage/indexes, requirement "Native hash probe semantics"), and the precomputed native string hash of a query constant and the string hash kernel (function/byte-strings, requirements "Immutable UTF-8 query constants" and "Scalar byte-oracle kernels"). For execution hash tables, a key type's definition MAY differ from native's when the change that replaces it records why in its design and restates the pinned values below in its spec delta; the replacement SHALL then serve every execution hash path of that type at once, and SHALL NOT be used by the native-compared consumers above. The `FLOAT` and `DOUBLE` definitions depart from native: every NaN, of any sign and payload, hashes as the canonical NaN, so the two NaNs that grouping equality makes equal hash alike; the zeros hash as `murmurhash64(0)` and every other value by its bit pattern, as native's. The `INTERVAL` definition departs from native: a value hashes as `murmurhash64(keyDays) XOR murmurhash64(keyMicro)` of its normalized key, because values of different spelling that are equal must hash alike. No native-compared consumer reads an `INTERVAL` hash, because native rejects `INTERVAL` primary keys.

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

#### Scenario: Interval hash on every path
- **WHEN** `1 month`, `30 days` and `720 hours` are hashed by the scalar kernel, the vector kernel, the flat aggregate path and a hash table
- **THEN** all paths return `murmurhash64(30) XOR murmurhash64(0)`

### Requirement: Join and grouping key equality
Two keys SHALL be equal when every key column is equal under native `Equals` for its type: integers and Booleans by value, floating-point values by IEEE `==`, strings by their bytes, internal IDs by both table ID and offset, and `INTERVAL` values by their normalized key, a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which compares the three fields. The caller SHALL choose per table between join equality, under which a null key is skipped and matches nothing, and grouping equality, under which a null equals a null and the NaN rule of requirement "Grouping equality makes every NaN one key" applies.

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

#### Scenario: Interval keys under both equalities
- **WHEN** `1 month` and `30 days` are compared under join equality and under grouping equality
- **THEN** they are equal under both, and a null interval key follows the chosen equality

### Requirement: Grouping equality makes every NaN one key
Under grouping equality every `FLOAT` or `DOUBLE` NaN, of any sign and payload, SHALL equal every other NaN, and a grouping table SHALL store a NaN key as the canonical NaN (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`). This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), under whose key equality a NaN equals nothing.

#### Scenario: NaN keys in a grouping table
- **WHEN** a `DOUBLE`-keyed grouping table receives `0.0`, `-0.0`, `NaN`, `-NaN` and a NaN of another payload
- **THEN** `-0.0` matches the `0.0` entry, every NaN matches the one NaN entry, and that entry stores the canonical NaN

### Requirement: Canonical interval group keys
A grouping table SHALL store an `INTERVAL` key, top-level or a leaf of a nested key, in one canonical spelling computed from its normalized key: months hold whole 30-day units, days the rest, micros the sub-day part, with all fields of one sign. A value too large for a field SHALL keep the excess in the next smaller field. The spelling SHALL preserve the normalized key.

#### Scenario: One spelling for equal values
- **WHEN** `1 month`, `30 days` and `720 hours` are appended to a grouping table in each order and with 1 and 4 workers
- **THEN** the stored key is always (1, 0, 0)

#### Scenario: Sign of the parts
- **WHEN** (0, 0, -1) is stored
- **THEN** the stored key is (0, 0, -1), and all non-zero fields are negative

#### Scenario: Extreme values stay representable
- **WHEN** keys holding each field's extremes are stored
- **THEN** each canonical value fits its fields, has the same normalized key, and is unchanged when canonicalized again

#### Scenario: Nested leaves
- **WHEN** `[30 days]` and `[1 month]`, and `{a: 720 hours}` and `{a: 1 month}`, are appended to a grouping table in either order
- **THEN** the stored leaves are the canonical spelling (1, 0, 0)

### Requirement: Join keys keep their spelling
A join table SHALL compare `INTERVAL` keys by the normalized rule and SHALL store and emit each key in its original spelling.

#### Scenario: Join output
- **WHEN** a build row with key `30 days` matches a probe row with key `1 month`
- **THEN** the emitted build key is `30 days` and the probe key is `1 month`

### Requirement: Generated key hashes equal the key hash definition
A generated operator stage SHALL hash each key schema by calling, per row and left to right, the key hash definition of each key type and the combine definition, with the flat-key and null rules of the interpreted hash paths, so every hash it produces equals the hash the interpreted path produces for the same row.

#### Scenario: Hash equivalence per schema
- **WHEN** seeded batches of one-, two- and three-column keys over every scalar key type, flat and unflat, with nulls, over every selection form and sliced views, are hashed by a generated stage and by the interpreted hash path
- **THEN** every selected row receives the same hash from both

### Requirement: One table mechanics implementation for both paths
The directory walk, tag and word compare, entry append, partitioning, chunk and directory growth and resets, and the stored-key compare of a hash table SHALL have one implementation, which interpreted operators and generated operator stages both use. A generated stage SHALL supply only per-row hashes and probe key words to it.

#### Scenario: Generated stage reuses the table
- **WHEN** a grouped aggregate and a hash join run generated, and the constant pools of their stage classes are inspected
- **THEN** no stage class references a hash-table, directory or chunk type, and every entry found or stored on the generated path is found or stored by the table's own locate and append methods

### Requirement: Worker partitions seal, spill and restore
A worker's partitions SHALL seal on request: the directory resets, the chunks appended since the previous seal become immutable, and later entries go to new chunks and, with string state, to a new string store. A sealed chunk SHALL be writable to an Arrow record batch from its own buffers and restorable from one into new owners of its original capacity, with equal hashes, keys, payloads, states and string state. A table finalized with spilling on SHALL NOT read a chunk's buffers until its reader pins it.

#### Scenario: Seal, spill and restore round trip
- **WHEN** a worker's partitions with fixed-width, string, internal-ID and nested keys and string state are sealed, written and restored
- **THEN** every restored chunk's hashes, keys, payloads, states and strings equal the originals, and the originals' bytes returned to the governor when they were written
