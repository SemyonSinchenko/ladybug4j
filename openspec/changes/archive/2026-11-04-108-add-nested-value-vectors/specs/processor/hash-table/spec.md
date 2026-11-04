# Spec Delta

## MODIFIED Requirements

### Requirement: Supported key types
The hash table SHALL accept one or more key columns of every physical type that execution can hold: `BOOL`, `INT8`, `INT16`, `INT32`, `INT64`, `UINT8`, `UINT16`, `UINT32`, `UINT64`, `FLOAT`, `DOUBLE`, `STRING`, and `INTERNAL_ID`. Nested LIST, ARRAY and STRUCT execution keys, including structural MAP and dense UNION forms, SHALL also be accepted when their complete schemas contain only supported key leaves and every struct key has at least one field. A missing schema, graph-value semantic type, unsupported descendant or other key type SHALL be rejected at construction before allocation.

#### Scenario: Multi-column mixed-type key
- **WHEN** a table keyed on an `INT64`, a `STRING`, and an `INTERNAL_ID` column receives entries and is probed
- **THEN** a probe matches exactly the entries whose three key values are all equal to the probe's

#### Scenario: Every execution key type
- **WHEN** a single-column table is built and probed for each supported key type, with duplicate, distinct, and boundary values
- **THEN** each probe returns exactly the entries with an equal key

#### Scenario: Unsupported key type
- **WHEN** a table is constructed with a key whose complete type and layout execution cannot hold
- **THEN** construction fails with a stable diagnostic naming the type, and the governor records no allocation

### Requirement: One store and copy path per value form
Storing a value into a row or key buffer, reading it back, and copying it out to a vector SHALL each have one implementation per value form: fixed width of 1, 2, 4, 8 and 16 bytes, Boolean, UTF-8 with offsets, internal ID, and nested list, fixed-list, struct and dense-union forms. Existing scalar stored bytes SHALL remain unchanged. Nested append, range copy, gather and payload copy SHALL share the same structural operations.

#### Scenario: Stored row bytes are pinned
- **WHEN** one row holding a value of every value form, and one row of nulls, is appended to a hash-table chunk
- **THEN** the validity, value, offset and string bytes of each column equal the pinned layout: little-endian fixed widths, bit-packed Booleans, two 64-bit arrays for internal IDs, and 64-bit end offsets with out-of-line string bytes

#### Scenario: Round trip of every form
- **WHEN** values of every value form, with nulls, empty strings and boundary values, are appended to a row buffer and copied out as a range and as a gather over every selection form
- **THEN** every copied value and null equals its input

### Requirement: One allocation per chunk
A hash-table chunk SHALL hold its entry hashes, chain links, list references, state slots, and every fixed-size buffer of its key and payload columns in one allocation with one memory owner, sized for the chunk's fixed row capacity. Only string bytes and variable-sized nested child stores, which grow with the stored data, SHALL have owners of their own. Fixed-size nested metadata SHALL share the chunk allocation; child stores SHALL grow geometrically under the same governor. A chunk SHALL be released as a whole, with its partition.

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

## ADDED Requirements

### Requirement: Nested key schema admission
Nested key admission SHALL resolve complete ordered child schemas once at construction through the shared key-admission boundary. Equality SHALL require the same parameterized schema. A nested physical type ID alone SHALL not supply child semantics. Stored/probe, probe/probe and stored/stored comparisons SHALL reuse one nested traversal and the same leaf definitions.

#### Scenario: Schema mismatch
- **WHEN** keys have equal leaf bytes but different array sizes, field names, field order or union member declarations
- **THEN** they cannot compare equal or be probed as interchangeable schemas

#### Scenario: Unsupported key leaf
- **WHEN** a nested key contains an unsupported hash leaf, such as INT128, an empty STRUCT, or a NODE, REL or path semantic type
- **THEN** admission fails with the stable key diagnostic before allocation and all hash/equality entry points reject the same schema

### Requirement: Native nested key semantics
Lists and arrays SHALL hash by folding child hashes left to right from the native null hash. Structs SHALL fold from their first field hash in declaration order. Equality SHALL compare lengths and corresponding children, treating nested nulls as equal. Dense unions SHALL preserve native tagged-struct semantics, including null inactive members. Existing leaf and top-level null-key policies SHALL remain unchanged.

#### Scenario: List hash and equality
- **WHEN** empty lists, null lists, lists containing nulls, repeated elements and lists differing only in order or length are hashed and compared
- **THEN** their hashes follow the pinned native fold, equality distinguishes their contents, and hash collisions never cause unequal keys to match

#### Scenario: Struct and union keys
- **WHEN** structs differ only in a later field, or unions have equal payload bytes in different members
- **THEN** comparison observes the field or union tag difference, all three table comparison paths agree, and hashes follow the native field fold including union tag and inactive-null slots

#### Scenario: Parent null policy
- **WHEN** a nested null key is inserted with nulls-skipped and with null-equals-null policies
- **THEN** the existing top-level null policy applies, independent of any inaccessible payload underneath that null

### Requirement: Nested structural comparison
Shared value operations SHALL expose native lexicographic comparison for same-schema lists, arrays and structs over BOOL, INT64, DATE and STRING leaves. A common prefix SHALL order shorter lists first; nested nulls SHALL order above non-null values. Structural MAP comparison SHALL use stored entry order. This contract SHALL not enable nested SQL ORDER BY keys or new scalar overloads.

#### Scenario: Nested null and prefix ordering
- **WHEN** [1], [1, 2], [1, null] and [2] are compared pairwise
- **THEN** they follow that ascending order and struct fields follow the same first-difference rule

### Requirement: Nested key and payload reuse
Nested hash and copy work SHALL use reusable primitive or governed buffer scratch. Traversal SHALL use bounded explicit state rather than Java recursion per row. Stored state SHALL contain no per-value object graphs, and selected children SHALL never be compacted merely for hashing or comparison.

#### Scenario: Nested collisions and allocation
- **WHEN** repeated same-shape nested batches are appended and probed with forced hash collisions under every parent selection form
- **THEN** every equal entry is found once, unequal entries never match, no per-value heap allocation occurs, and native allocations occur only at admitted growth boundaries

#### Scenario: Nested payload range and gather
- **WHEN** nested payloads are stored, copied as a contiguous range and gathered in a different row order
- **THEN** all parent and descendant values and nulls match the requested rows, copy metrics include descendant bytes, and closing their storage returns every byte
