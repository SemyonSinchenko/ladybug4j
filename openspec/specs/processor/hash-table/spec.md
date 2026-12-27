# hash-table Specification

## Purpose

One off-heap, hash-partitioned hash table that the hash join, aggregation, DISTINCT, and spilling build on: key types, hashing, key equality, entry layout, partitioning, and sealing and spilling worker partitions. Resource, cleanup, and generated-path rules are those of processor/pipeline-runtime "Operator resource contract".

## Requirements

### Requirement: Supported key types
The table SHALL accept one or more key columns of types `BOOL`, `INT8`, `INT16`, `INT32`, `INT64`, `UINT8`, `UINT16`, `UINT32`, `UINT64`, `FLOAT`, `DOUBLE`, `STRING`, `INTERNAL_ID`, `INTERVAL`, and nested LIST, ARRAY and STRUCT keys (structural MAP and dense UNION too) whose complete schemas hold only these leaves and no empty struct. It SHALL reject any other key, a missing schema or a graph-value semantic type at construction, before allocation.

#### Scenario: Every execution key type
- **WHEN** a single-column table is built and probed for each supported key type with duplicate, distinct, and boundary values, and a table keyed on an `INT64`, a `STRING`, and an `INTERNAL_ID` column is probed
- **THEN** each probe returns exactly the entries whose key values are all equal to the probe's, and an `INTERVAL` key is admitted as its own key type, never as a bitwise 16-byte key

#### Scenario: Unsupported key type
- **WHEN** a table is constructed with a key whose complete type and layout execution cannot hold
- **THEN** construction fails with a stable diagnostic naming the type, and the governor records no allocation

### Requirement: Lookups and hash partitioning
A lookup SHALL return every stored entry whose keys equal the probe's keys exactly once and no entry with different keys, whatever the hash values, and SHALL report no match explicitly. Every entry SHALL be placed in the partition chosen by fixed bits of its key hash, so equal keys share a partition in every worker; the partition bits SHALL be disjoint from the directory-slot and tag-filter bits, and a partition that receives no entry SHALL allocate no memory.

#### Scenario: Forced constant hash
- **WHEN** a table's entries are all appended with one forced hash value, with distinct and duplicate keys, including three entries with one key and different payloads
- **THEN** each probe returns exactly its equal entries (all three payloads for the duplicated key), and a probe with an absent key reports no match

#### Scenario: Equal keys share a partition
- **WHEN** several workers append entries with the same key
- **THEN** every such entry lies in the same partition

#### Scenario: Skewed partitions
- **WHEN** a forced hash sends every entry to one partition and leaves the others empty, and the same entries are built with one partition
- **THEN** lookups return the same entries as with an even spread and with one partition, and the empty partitions hold zero bytes

### Requirement: Entry layout and chunk allocation
Stored columns SHALL follow processor/pipeline-runtime "Arrow-shaped operator state" (internal IDs as table-ID and offset arrays, strings as `int64` offsets plus bytes); hashes and state slots are little-endian arrays. A chunk SHALL hold its fixed-size buffers (chain links only for chained tables) in one allocation with one owner, filling the allocator's rounded size within the row bound, a join table's first chunk of a partition starting from 32 rows and any other table's from 256; only string bytes and variable nested stores own memory separately, growing geometrically.

#### Scenario: Partition columns read as Arrow
- **WHEN** the key, payload, and hash buffers of a built partition are wrapped as Arrow vectors without copying
- **THEN** the Arrow vectors hold exactly the appended values and nulls, and the chunk's bytes stay accounted until every wrapper is released

#### Scenario: One owner per chunk
- **WHEN** a worker appends entries with internal-ID and fixed-width keys and payloads into one partition until it opens three chunks, and entries with string keys into one chunk
- **THEN** the partition holds exactly three memory owners, one per chunk, and the string bytes grow under owners of their own without copying the fixed-size buffers

#### Scenario: Aggregate tables store no chain links
- **WHEN** a distinct aggregates entries and its sink finalizes
- **THEN** its state holds no chain-link bytes, and finalizing such a table as a chained join table fails

#### Scenario: Chunks fill their rounded allocation
- **WHEN** a worker partition opens chunks until its capacity reaches the row bound
- **THEN** no chunk could hold one more row within the same rounded allocation size, and chunks at the row bound use a power-of-two size without rounding

#### Scenario: A small join build opens a small chunk
- **WHEN** a join table with one `INT64` key and a grouping table with the same key open their first chunk, and the join table then takes 5,000 entries into one partition
- **THEN** the join table's first chunk holds fewer than 256 rows and the grouping table's at least 256, the join partition grows over several chunks, and every entry is found by its key

### Requirement: Per-worker build and per-partition merge
Each worker SHALL append into its own partitions without synchronization. Finalize SHALL merge, once, each partition of every worker into that table partition without copying entries, and the finalized table SHALL be immutable and readable by any thread; readers borrow it and SHALL NOT retain it after the execution. Per-entry state SHALL be a fixed byte count declared at construction, zero on append, addressed by entry reference, surviving the merge; zero state bytes allocate no state.

#### Scenario: Multiple workers
- **WHEN** four workers append disjoint and overlapping keys and the table is finalized
- **THEN** every appended entry is visible to every reader, lookups equal those of a single-worker build of the same entries, and no copied bytes are recorded for the merge

#### Scenario: State survives merge
- **WHEN** entries with eight bytes of state are written by two workers and the table is finalized
- **THEN** each entry's state reads back the bytes written to it, and unwritten state reads zero

### Requirement: Table resources and partition release
A table SHALL meet processor/pipeline-runtime "Operator resource contract": its live Java objects depend on key and payload column count, partition, worker, and chunk count, never on entry count, and a build over the memory limit SHALL fail with `LBJ-processor-memory-limit`, leaving no partial table. A partition SHALL be releasable on its own while the others stay readable, returning its chunk, string, and list-store bytes to the governor at release.

#### Scenario: Failure during append
- **WHEN** one of several workers fails while appending
- **THEN** every worker's partitions are released, no leak is reported, and native bytes return to the baseline

#### Scenario: Release one partition
- **WHEN** one partition of a finalized table is released
- **THEN** the governor's bytes fall by the bytes of that partition's chunks, string bytes, and list stores, and lookups that land in other partitions still return their entries

### Requirement: Row references beyond 2^31 rows
Entry references SHALL be 64-bit, so neither the table nor a hash-join build is limited to `2^31` rows. A build whose partition would exceed its row-reference space, or that exceeds a row limit a test sets, SHALL fail before its directory or probe structure is allocated, with the stable row-limit diagnostic naming the limit and the row count, and SHALL release all build state.

#### Scenario: References past the 32-bit range
- **WHEN** a test geometry places entries, or hash-join build tuples, at chunk indexes whose row references exceed `2^31`
- **THEN** each reference resolves to its own entry, lookups return those entries, and the join matches every such tuple with its probe tuples

#### Scenario: Reference space or row limit exceeded
- **WHEN** a test geometry with a small row-reference space receives, on one worker, more entries than the space holds, or a test hash-join build reports more tuples than the limit
- **THEN** finalize or the query fails with the row-limit diagnostic, and native bytes, owners, leases, and scope balances return to their baselines

### Requirement: Join and grouping key equality
Two keys SHALL be equal when every column is equal under scalar `=` for its type, the table, probe and kernel having no equality logic of their own: integers widened to 64 bits, strings by bytes, internal IDs by table ID and offset, `INTERVAL` per expression/scalar-engine "Interval equality and order". A table SHALL use join equality (null keys skipped, matching nothing; `FLOAT`/`DOUBLE` by IEEE `==`) or grouping equality (null equals null; all NaNs equal), as its caller chooses.

#### Scenario: Floating-point join keys
- **WHEN** a `DOUBLE`-keyed join table holds `0.0` and `NaN` and is probed with `-0.0`, with `NaN`, with `-NaN` and with a NaN of another payload
- **THEN** `-0.0` matches the `0.0` entry and every NaN matches no entry

#### Scenario: NaN keys in a grouping table
- **WHEN** a `DOUBLE`-keyed grouping table receives `0.0`, `-0.0`, `NaN`, `-NaN` and a NaN of another payload
- **THEN** `-0.0` matches the `0.0` entry, every NaN matches the one NaN entry, and that entry stores the canonical NaN (`0x7ff8000000000000`; `0x7fc00000` for `FLOAT`)

#### Scenario: Null keys under both equalities
- **WHEN** a join table receives an entry with a null key column, and a grouping table receives two entries whose only key is null, and both are probed with a null key
- **THEN** the join entry is not stored and its probe matches nothing; the grouping probe matches both null entries and no entry with a non-null key

#### Scenario: Every equality path agrees
- **WHEN** seeded random pairs of every supported key type, including equal pairs, boundary values, `-0.0`/`0.0` and NaNs of both signs and several payloads, are compared stored-against-probe, probe-against-probe, stored-against-stored and by the vector key-equality kernel, under join and under grouping equality, and by scalar `=` on valid values
- **THEN** every path returns that equality's definition result for every pair, and join equality agrees with scalar `=`

#### Scenario: Interval keys under both equalities
- **WHEN** `1 month` and `30 days` are compared by the stored, probe and vector paths under join equality and under grouping equality
- **THEN** they are equal on every path under both, and a null interval key follows the chosen equality

### Requirement: Canonical interval group keys
A grouping table SHALL store an `INTERVAL` key, top-level or a nested leaf, in one canonical spelling of its normalized key: months hold whole 30-day units, days the rest, micros the sub-day part, all fields of one sign, and a value too large for a field keeping the excess in the next smaller field. The spelling SHALL preserve the normalized key. A join table SHALL compare by the normalized key but store and emit each key in its original spelling.

#### Scenario: One spelling for equal values
- **WHEN** `1 month`, `30 days` and `720 hours` are appended to a grouping table in each order and with 1 and 4 workers, and `[30 days]`/`[1 month]` and `{a: 720 hours}`/`{a: 1 month}` are appended in either order
- **THEN** the stored key, and each stored nested leaf, is always (1, 0, 0)

#### Scenario: Sign and extremes
- **WHEN** (0, 0, -1) is stored, and keys holding each field's extremes are stored
- **THEN** the stored key is (0, 0, -1) with all non-zero fields negative, and each canonical extreme fits its fields, has the same normalized key, and is unchanged when canonicalized again

#### Scenario: Join output keeps spelling
- **WHEN** a build row with key `30 days` matches a probe row with key `1 month`
- **THEN** the emitted build key is `30 days` and the probe key is `1 month`

### Requirement: One key hash definition per key type
Each key type SHALL have one per-value hash definition used by every hash path: scalar and vector hash kernels, the flat aggregate input path, every execution hash table, and generated operator stages, which call it per row left to right with the interpreted flat-key and null rules. Keys equal under either equality SHALL hash alike; several keys SHALL combine left to right with the native combine function.

#### Scenario: Scalar and vector paths agree
- **WHEN** the same keys are hashed one value at a time and through the vector hash kernels, over every selection form, with and without nulls, and a value of each supported key type and a null is hashed as a flat key by the aggregate input path
- **THEN** every selected position receives the same hash from every path

#### Scenario: Generated hash equivalence per schema
- **WHEN** seeded batches of one-, two- and three-column keys over every scalar key type, flat and unflat, with nulls, over every selection form and sliced views, are hashed by a generated stage and by the interpreted hash path
- **THEN** every selected row receives the same hash from both

### Requirement: Key hash values
Integers and Booleans SHALL hash as `murmurhash64` of the value widened to 64 bits (signed sign-extended, unsigned zero-extended), internal IDs as `murmurhash64(offset) ^ murmurhash64(tableId)`, strings by the native string hash, and nulls as the native null hash. `FLOAT`/`DOUBLE` SHALL hash every NaN as the canonical NaN, both zeros as `murmurhash64(0)`, other values by bit pattern. `INTERVAL` SHALL hash as `murmurhash64(keyDays) XOR murmurhash64(keyMicro)` of its normalized key.

#### Scenario: Pinned native hash values
- **WHEN** the hash of each supported key type is computed for the values in the native hash records, and, for types the records lack, for hand-checked values derived from the pinned `hash_functions.h`
- **THEN** every hash equals the recorded or derived value

#### Scenario: Signed zero and NaN
- **WHEN** `DOUBLE` and `FLOAT` keys of `-0.0` and `0.0`, and NaN keys of both signs and several payloads, are hashed
- **THEN** both zeros hash as `murmurhash64(0)`, every `FLOAT` NaN as `0x81b9490e94094d70` (the hash of `0x7fc00000`), and every `DOUBLE` NaN as `0x7f45b3e5de93871e` (the hash of `0x7ff8000000000000`)

#### Scenario: Interval hash on every path
- **WHEN** `1 month`, `30 days` and `720 hours` are hashed by the scalar kernel, the vector kernel, the flat aggregate path and a hash table
- **THEN** all paths return `murmurhash64(30) XOR murmurhash64(0)`

### Requirement: Native-compared hashes
A hash SHALL equal native `v0.22.1` `Hash` and `CombineHash` exactly wherever it is compared with a hash native computes or that is defined as native's: the probe of a native-format hash index (storage/native-ladybug "Native hash probe semantics"), and the precomputed native string hash of a query constant and the string hash kernel. Those consumers SHALL NOT read a hash whose definition departs from native's, such as the `FLOAT`/`DOUBLE` NaN or `INTERVAL` definitions.

#### Scenario: Native index probes keep the native hash
- **WHEN** a native-format primary hash index fixture is probed for each of its stored keys
- **THEN** each probe computes native's hash for the key, selects the slot native selects, and finds the key's offset

### Requirement: One key-type admission and pinned dispatch sites
The physical types a key can have SHALL be decided in exactly one place, mapping each admitted physical type to its key type and value form; every other per-type dispatch over keys is over the key type or value form, exhaustive with no default. Each switch over key type, value form, or byte width in table, row-buffer, join, aggregate, ORDER BY and key-kernel code SHALL be at a site an architecture test names; batch loops switch per row only in a chain walk's key compare.

#### Scenario: Same rejection everywhere
- **WHEN** a hash table, a vector hash kernel and a vector key-equality kernel are each requested for every physical type that a key cannot have
- **THEN** each request fails before allocating, the table with its stable diagnostic naming the type, and the three accept exactly the same set of physical types

#### Scenario: New site fails the build
- **WHEN** a switch over the key type or the value form is added in main sources at a site the architecture test does not list, or a listed site is removed
- **THEN** the architecture test fails and names the file and method

### Requirement: One store and copy path per value form
Storing a value into a row or key buffer, reading it back, and copying it out to a vector SHALL each have one implementation per value form (fixed width of 1, 2, 4, 8 and 16 bytes, Boolean, UTF-8 with offsets, internal ID, and nested list, fixed-list, struct and dense-union), shared by join payload copy and aggregate and DISTINCT key copy-out. Nested append, range copy, gather and payload copy SHALL share the same structural operations. Copied bytes SHALL count each value's real width.

#### Scenario: Stored row bytes are pinned
- **WHEN** one row holding a value of every value form, and one row of nulls, is appended to a hash-table chunk
- **THEN** the validity, value, offset and string bytes of each column equal the pinned layout: little-endian fixed widths, bit-packed Booleans, two 64-bit arrays for internal IDs, and 64-bit end offsets with out-of-line string bytes

#### Scenario: Round trip of every form
- **WHEN** values of every value form, with nulls, empty strings and boundary values, are appended to a row buffer and copied out as a range and as a gather over every selection form
- **THEN** every copied value and null equals its input

#### Scenario: Sparse string gather across chunks
- **WHEN** a string payload stored across several chunks, with nulls, empty strings and values longer than 12 bytes, is gathered for refs alternating between chunks at sparse positions of a wider window, with unmatched rows before, between and after the matches
- **THEN** the output declares the rows up to the last match, every matched row equals its stored value or is null, every other declared row is an empty valid value, and every row starts where the previous one ends

#### Scenario: Ascending string gathers append
- **WHEN** successive string gathers into one output vector start past the previous gather's last match, as the one-parent batches of a packed child group do, and a later gather starts below it
- **THEN** each ascending gather writes only the rows from its first to its last match, the rows below keep their values with ascending offsets, and the lower gather resets the vector before writing

#### Scenario: Join payload of every form
- **WHEN** a hash-join build side carries one payload column of each value form, 16-byte widths included, with nulls and empty strings, and is probed with unflat and with flat probe keys
- **THEN** every output payload value and null equals the build row it matched, and no width fails

#### Scenario: Group keys copied out
- **WHEN** a grouped aggregate and a DISTINCT run over keys of every type the aggregate operators accept, with a null group
- **THEN** every emitted key and null equals the input group key, and the copied-bytes counter equals the sum of each emitted key's width, string bytes plus four bytes per string row, and sixteen bytes per internal ID

### Requirement: Nested key schema admission and traversal
Nested key admission SHALL resolve complete ordered child schemas once at construction through the shared key-admission boundary; equality requires the same parameterized schema, and a nested physical type ID alone supplies no child semantics. Stored/probe, probe/probe and stored/stored comparisons SHALL reuse one nested traversal and the same leaf definitions, with reusable scratch and explicit traversal state, no per-row recursion, no per-value objects, and no compaction of selected children.

#### Scenario: Schema mismatch
- **WHEN** keys have equal leaf bytes but different array sizes, field names, field order, union member declarations, or decimal precisions or scales
- **THEN** they cannot compare equal or be probed as interchangeable schemas

#### Scenario: Unsupported key leaf
- **WHEN** a nested key contains an unsupported hash leaf, such as POINTER, an empty STRUCT, or a NODE, REL or path semantic type
- **THEN** admission fails with the stable key diagnostic before allocation and all hash/equality entry points reject the same schema, except that a hash table's stored join key admits a NODE or REL nested in a list or struct (compared whole, never orderable), while a top-level graph value and a recursive relationship stay rejected

#### Scenario: Exact numeric key leaves
- **WHEN** a nested key `STRUCT(a INT128, b DECIMAL(9, 2))[]` is admitted and used for grouping
- **THEN** admission succeeds, and hashing and equality use the 128-bit and `INT32` leaf definitions

#### Scenario: Nested collisions and allocation
- **WHEN** repeated same-shape nested batches are appended and probed with forced hash collisions under every parent selection form
- **THEN** every equal entry is found once, unequal entries never match, no per-value heap allocation occurs, and native allocations occur only at admitted growth boundaries

#### Scenario: Nested payload range and gather
- **WHEN** nested payloads are stored, copied as a contiguous range and gathered in a different row order
- **THEN** all parent and descendant values and nulls match the requested rows, copy metrics include descendant bytes, and closing their storage returns every byte

### Requirement: Nested key semantics
Lists and arrays SHALL hash by folding child hashes left to right from the native null hash; structs fold from their first field hash in declaration order. Equality SHALL compare lengths and children, nested nulls equal. Dense unions keep native tagged-struct semantics, null inactive members included; top-level null policies apply unchanged. A nested `FLOAT`/`DOUBLE` leaf SHALL keep IEEE equality under both equalities; a nested `INTERVAL` leaf compares and hashes by its normalized key.

#### Scenario: List hash and equality
- **WHEN** empty lists, null lists, lists containing nulls, repeated elements and lists differing only in order or length are hashed and compared
- **THEN** their hashes follow the pinned native fold, equality distinguishes their contents, and hash collisions never cause unequal keys to match

#### Scenario: Struct and union keys
- **WHEN** structs differ only in a later field, or unions have equal payload bytes in different members
- **THEN** comparison observes the field or union tag difference, all three table comparison paths agree, and hashes follow the native field fold including union tag and inactive-null slots

#### Scenario: Parent null policy
- **WHEN** a nested null key is inserted with nulls-skipped and with null-equals-null policies
- **THEN** the top-level null policy applies, independent of any inaccessible payload underneath that null

#### Scenario: NaN and interval leaves in nested keys
- **WHEN** the `LIST(DOUBLE)` values `[0.0]`, `[-0.0]` and two values `[NaN]`, and the `LIST(INTERVAL)` values `[1 month]` and `[30 days]` and `STRUCT(a INTERVAL)` values with those fields, are compared and hashed by the shared nested value operations
- **THEN** `[0.0]` equals `[-0.0]` and hashes alike, the two `[NaN]` values are unequal so a nested key holding a NaN leaf forms its own group, and each interval pair is equal and hashes alike

### Requirement: Nested structural comparison
Shared value operations SHALL expose lexicographic comparison for same-schema lists, arrays and structs over BOOL, INT64, DATE, STRING and `INTERVAL` leaves, an `INTERVAL` leaf ordering by its normalized key. A common prefix SHALL order shorter lists first; nested nulls SHALL order above non-null values. Structural MAP comparison SHALL use stored entry order. This contract SHALL NOT enable nested ORDER BY keys or new scalar overloads.

#### Scenario: Nested null and prefix ordering
- **WHEN** [1], [1, 2], [1, null] and [2] are compared pairwise, and `[interval('1 day')]` is compared with `[interval('24 hours')]` and with `[interval('2 days')]`
- **THEN** the lists follow that ascending order, struct fields follow the same first-difference rule, the first interval pair is equal and the second orders first

### Requirement: One table mechanics implementation for both paths
The directory walk, tag and word compare, entry append, partitioning, chunk and directory growth and resets, and the stored-key compare SHALL have one implementation, used by interpreted operators and generated operator stages alike. A generated stage SHALL supply only per-row hashes and probe key words to it.

#### Scenario: Generated stage reuses the table
- **WHEN** a grouped aggregate and a hash join run generated, and the constant pools of their stage classes are inspected
- **THEN** no stage class references a hash-table, directory or chunk type, and every entry found or stored on the generated path is found or stored by the table's own locate and append methods

### Requirement: Worker partitions seal, spill and restore
A worker's partitions SHALL seal on request: the directory resets, chunks appended since the previous seal become immutable, and later entries go to new chunks and string stores. A sealed chunk SHALL be writable to an Arrow record batch from its own buffers and restorable from one into new owners of its original capacity, with equal hashes, keys, payloads, states and string state. A table finalized with spilling on SHALL NOT read a chunk's buffers until its reader pins it.

#### Scenario: Seal, spill and restore round trip
- **WHEN** a worker's partitions with fixed-width, string, internal-ID and nested keys and string state are sealed, written and restored
- **THEN** every restored chunk's hashes, keys, payloads, states and strings equal the originals, and the originals' bytes returned to the governor when they were written

### Requirement: A chunk zeroes only what its appends read
A new hash-table chunk SHALL be allocated without zero-filling and SHALL zero exactly the bytes an append reads before it writes them: the validity bitmaps of its key and payload columns, packed boolean values, string offsets, nested value trees, and the list heads and state area of its entry region. The hash array, the chain links (written for every entry by the chained build) and the fixed-width and internal-ID key and payload values (written for every appended row, null or not) SHALL NOT be zero-filled. No reader SHALL read a row past a chunk's appended rows. While assertions are enabled, an unzeroed scratch allocation SHALL arrive filled with a nonzero pattern, so every test of a hash join, aggregate or distinct runs over chunks whose skipped bytes hold garbage.

#### Scenario: Results over poisoned chunks
- **WHEN** the hash-join, aggregate and distinct operator tests run with assertions enabled, so every new chunk's bytes start as a nonzero pattern before the chunk zeroes what it reads
- **THEN** every result equals its hand-checked or reference value, including null keys and payloads, boolean and string columns, list payload groups and aggregate state

#### Scenario: A chunk that skips zeroing a read member fails the tests
- **WHEN** a chunk skips zeroing its validity bitmaps, or its entry region's state area
- **THEN** the aggregate operator tests fail with wrong groups or states

#### Scenario: An unzeroed scratch allocation is poisoned under assertions
- **WHEN** a test allocates unzeroed scratch with assertions enabled
- **THEN** every byte reads as the poison pattern, while a zeroed allocation of the same size reads as zero
