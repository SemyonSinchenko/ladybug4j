# byte-strings Specification

## Purpose

Defines UTF-8 byte-view string semantics for query evaluation: bounded byte views over validated
string storage, immutable UTF-8 query constants, scalar byte-oracle kernels matching native Ladybug
v0.22.1 behavior, and dictionary-aware evaluation that compares each distinct value once.

## Requirements

### Requirement: Byte-view string operands
String kernels SHALL operate on bounded byte views — a retained buffer lease, byte offset, and byte length — taken from validated UTF-8 offset/data buffers or dictionary entries. Kernels MUST NOT own views or decode bytes, MUST read only inside each declared byte range, and MUST NOT allocate a `java.lang.String` per processed row. Access through a closed lease MUST fail deterministically.

#### Scenario: Bounded reads on interior slices
- **WHEN** kernels evaluate values whose byte ranges sit at interior offsets of a larger buffer
- **THEN** results are correct and no access occurs outside any value's declared byte range

#### Scenario: Closed lease fails access
- **WHEN** a kernel is asked to evaluate a view whose lease is closed
- **THEN** the access fails deterministically instead of reading released memory

#### Scenario: Null operand reads no bytes
- **WHEN** a kernel evaluates a null string operand
- **THEN** the null semantics of the kernel are produced without examining the byte range

### Requirement: Columnar string kernel inputs
String kernel entry points for UTF-8 vectors SHALL bind the column data buffer once per morsel and pass each row's validated byte offset and length. Vector row loops SHALL NOT create a separate buffer-view object per row or copy row bytes. Dictionary evaluation MAY use per-entry views, including its documented per-row fallback.

#### Scenario: Whole-column binding
- **WHEN** a predicate evaluates a UTF-8 vector morsel
- **THEN** the kernel path binds the vector data buffer once and passes per-row offsets and lengths, and the row loop creates no buffer-view object per row

#### Scenario: Row bounds remain enforced
- **WHEN** a kernel reads a row through the whole-column binding
- **THEN** it reads only the bytes in that row's declared offset and length

#### Scenario: Sliced and misaligned columns
- **WHEN** the input vector is a slice or its data buffer starts at an unaligned address
- **THEN** the kernel path uses the vector's translated row offsets and keeps every load in range

#### Scenario: Dictionary entries stay per-entry
- **WHEN** a dictionary-backed predicate evaluates readable entries or its documented per-row fallback
- **THEN** readable entries use bounded per-entry views and no dictionary path copies row bytes

### Requirement: Immutable UTF-8 query constants
Query string literals SHALL be encoded exactly once into immutable UTF-8 constant bytes carrying byte length and the precomputed native string hash. The constant pool SHALL reuse one immutable object per distinct literal, and later stages MUST reference constants through typed slots rather than embedding user query text in generated source.

#### Scenario: One encoding per literal
- **WHEN** the same query literal is encoded repeatedly
- **THEN** every encoding yields the same immutable constant object with identical bytes, length, and precomputed hash

#### Scenario: Precomputed hash matches native
- **WHEN** a constant is created for ASCII, multibyte, and empty literals
- **THEN** its precomputed hash equals the native oracle hash of the same literal bytes

### Requirement: Scalar byte-oracle kernels
The system SHALL implement scalar byte kernels for case-sensitive equality, inequality, byte length, string hashing, and `CONTAINS` with native v0.22.1 byte semantics and null handling, except that `CONTAINS` with an empty needle SHALL be true for every non-null value. The empty-needle rule is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose `Find::operation` overwrites the result with false. Behavior SHALL otherwise be byte-exact against native fixtures for stored string bytes and against committed pure-JVM byte cases for invalid UTF-8 sequences that the native oracle cannot ingest.

#### Scenario: Kernel outputs match native fixtures
- **WHEN** equality, containment, and hash kernels run over fixture values including ASCII, multibyte, empty, and long strings
- **THEN** every result matches the captured native oracle output byte-for-byte, except containment with an empty needle, where every non-null value is contained and the string-kernel manifest records native's false next to Ladybug4j's true

#### Scenario: Empty and over-length needles
- **WHEN** `CONTAINS` evaluates an empty needle over the empty string, an ASCII value and a multibyte value, and a needle longer than the haystack
- **THEN** the empty needle is contained in all three, the over-length needle is not contained, and a null operand gives null

#### Scenario: Hash block and tail structure
- **WHEN** the hash kernel runs on strings of one to 25 bytes
- **THEN** hashes match the native block scheme including the zero-extended partial tail block

#### Scenario: Null hash input
- **WHEN** the hash kernel evaluates a null string
- **THEN** it returns `NULL_HASH` without examining the byte range

#### Scenario: Invalid byte sequences follow pinned byte behavior
- **WHEN** kernels evaluate byte ranges that are not valid UTF-8
- **THEN** results follow the pinned pure-JVM byte semantics and no decoding error is invented at the kernel layer

### Requirement: Non-ASCII routing and String boundaries
Equality and containment SHALL use the byte kernels for every UTF-8 value, ASCII or not, where byte semantics equal native semantics, and the system SHALL fail code-point-dependent, collation, and case-changing string operations with the stable unsupported-feature diagnostic. `java.lang.String` creation SHALL occur only at parser constants requiring semantic conversion, error construction, API result rows, and TUI rendering — never in kernel evaluation paths.

#### Scenario: Non-ASCII byte semantics match native
- **WHEN** equality or containment runs over valid non-ASCII UTF-8 values
- **THEN** results match the native oracle byte-level behavior

#### Scenario: Case and collation operations are placeholders
- **WHEN** a code-point-dependent, collation, or case-changing string operation is requested
- **THEN** it fails with the stable unsupported-feature diagnostic before evaluating

#### Scenario: String creation stays at boundaries
- **WHEN** a string value flows from storage through predicate evaluation to a result row
- **THEN** the kernel layers handle bytes only, and `String` objects appear only at the boundary consumers

### Requirement: Dictionary-aware evaluation
When a predicate applies to dictionary-backed string data and the dictionary bytes remain readable for the evaluation, the system SHALL evaluate the predicate once per distinct dictionary value and map per-entry results through the dictionary index to row outputs, without comparing or materializing per-row copies. Null entries SHALL map to null results, and when dictionary bytes are unavailable for the required lifetime the system SHALL fall back to per-row evaluation and record the fallback.

#### Scenario: Each distinct value compared once
- **WHEN** a predicate evaluates over a chunk whose many rows share few dictionary values
- **THEN** the predicate compares each distinct value once and row outputs equal the per-row scalar oracle

#### Scenario: Null dictionary entries
- **WHEN** dictionary entries are null
- **THEN** their rows produce null results without byte comparison

#### Scenario: Unavailable dictionary bytes fall back
- **WHEN** the dictionary bytes cannot remain readable for the evaluation
- **THEN** per-row evaluation produces identical results and the fallback is recorded in the counters

### Requirement: Kernel accounting
The system SHALL record per dictionary predicate evaluation the rows evaluated, the bytes examined, the dictionary comparisons avoided, and the per-row fallbacks with their reason, and SHALL expose the counters deterministically. No counter SHALL name a vector or scalar string path.

#### Scenario: Counters are stable and attributed
- **WHEN** the same dictionary predicate evaluation runs twice over the same input
- **THEN** both runs report identical rows evaluated, bytes examined, comparisons avoided, and fallbacks

#### Scenario: Counters name no string path
- **WHEN** a counter snapshot is taken after a dictionary predicate evaluation
- **THEN** it holds no vector-path or scalar-path row count and no path decision

### Requirement: Position-preserving string projections
A string kernel that produces a per-row value SHALL write each result at the input row's position in an output vector sharing the input row domain, and SHALL publish the input selection unchanged for that output. Rows outside the selection MUST NOT become logically visible.

#### Scenario: Sparse selection projection
- **WHEN** an equality projection evaluates a `BITMASK` selection of rows 3, 700, and 2,047
- **THEN** results are written at rows 3, 700, and 2,047 of the output, the output's selection equals the input selection, and the compaction counter is zero

#### Scenario: Null rows in projection
- **WHEN** a selected input row is null
- **THEN** the output row at the same position is null

### Requirement: Selection-refining string predicates
A string kernel used as a filter SHALL refine the chunk's selection in the input row domain through the selection writer, keeping exactly the selected rows whose predicate is true and non-null, without copying or compacting column data.

#### Scenario: Filter refines in place
- **WHEN** a `CONTAINS` filter evaluates an `INDEXED` selection
- **THEN** the published selection holds the matching input positions in ascending order and no column bytes are copied

#### Scenario: Filter on all-null or empty input
- **WHEN** every selected row is null or the selection is empty
- **THEN** the published selection is empty and no byte range is examined

### Requirement: Explicit counted compaction
A consumer that requires results compacted into a dense row domain SHALL request compaction explicitly. Every compaction SHALL be recorded with the `COMPACT` reason, its row count, and its copied bytes. String kernels MUST NOT compact implicitly.

#### Scenario: Requested compaction is counted
- **WHEN** a consumer compacts a sparse string-kernel output into a dense vector
- **THEN** the compaction counter records the rows and bytes under the `COMPACT` reason and the dense values equal the selected sparse values in order

#### Scenario: Kernels never compact
- **WHEN** any string projection or filter runs over any selection form
- **THEN** the `COMPACT` counters are unchanged

### Requirement: String kernel selection and cancellation
String kernels SHALL integrate with the execution selection and validity model: every selection form (`ALL`, `BITMASK` and ordered `INDEXED`) SHALL be accepted, every evaluation SHALL visit selected rows in ascending row order, null validity SHALL yield null outputs, and kernel entries SHALL be bounded per morsel so callers can interleave cancellation checks. Outputs SHALL stay in the input row domain.

#### Scenario: Selection-form equivalence
- **WHEN** the same predicate evaluates over `ALL`, `BITMASK`, and `INDEXED` selections of the same rows
- **THEN** outputs carry identical values and validity at identical input row positions

#### Scenario: Cancellation between morsels
- **WHEN** a caller cancels between per-morsel kernel entries
- **THEN** the caller stops without further kernel invocations and no partial output is published
