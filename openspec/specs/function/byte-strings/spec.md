# byte-strings Specification

## Purpose

Defines UTF-8 byte-view string semantics for query evaluation: bounded byte views over validated
string storage, immutable UTF-8 query constants with tracked encoding facts, scalar byte-oracle
kernels matching native Ladybug v0.22.1 behavior, ASCII-specialized manual SIMD equality and
containment fast paths, dictionary-aware evaluation that compares each distinct value once, and
the checked-in policy that decides when the vector paths run.

## Requirements

### Requirement: Byte-view string operands
String kernels SHALL operate on bounded byte views — a retained buffer lease, byte offset, byte length, and encoding facts — taken from validated UTF-8 offset/data buffers or dictionary entries. Kernels MUST NOT own views or decode bytes, MUST read only inside each declared byte range, and MUST NOT allocate a `java.lang.String` per processed row. Access through a closed lease MUST fail deterministically.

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
- **THEN** it reads only the bytes in that row's declared offset and length, and masked loads never access outside the declared range

#### Scenario: Sliced and misaligned columns
- **WHEN** the input vector is a slice or its data buffer starts at an unaligned address
- **THEN** the kernel path uses the vector's translated row offsets and keeps every load in range

#### Scenario: Dictionary entries stay per-entry
- **WHEN** a dictionary-backed predicate evaluates readable entries or its documented per-row fallback
- **THEN** readable entries use bounded per-entry views and no dictionary path copies row bytes

### Requirement: Immutable UTF-8 query constants
Query string literals SHALL be encoded exactly once into immutable UTF-8 constant bytes carrying byte length, encoding facts, and the precomputed native string hash. The constant pool SHALL reuse one immutable object per distinct literal, and later stages MUST reference constants through typed slots rather than embedding user query text in generated source.

#### Scenario: One encoding per literal
- **WHEN** the same query literal is encoded repeatedly
- **THEN** every encoding yields the same immutable constant object with identical bytes, length, facts, and precomputed hash

#### Scenario: Precomputed hash matches native
- **WHEN** a constant is created for ASCII, multibyte, and empty literals
- **THEN** its precomputed hash equals the native oracle hash of the same literal bytes

### Requirement: Encoding facts and ASCII confirmation
The system SHALL track `ASCII`, `VALID_UTF8_NON_ASCII`, and `UNKNOWN` encoding facts per query constant, per dictionary entry, and per data chunk wherever the producer already holds the bytes, and SHALL confirm `ASCII` with a vectorized high-bit block test plus a scalar tail. Facts MUST be conservative: `UNKNOWN` and `VALID_UTF8_NON_ASCII` MUST NOT route to the ASCII fast path.

#### Scenario: ASCII fact confirmed vectorially
- **WHEN** a fact is computed for ASCII bytes longer than one vector block plus a tail
- **THEN** the fact is `ASCII` and the block test covered the body with a scalar tail pass

#### Scenario: Non-ASCII fact on multibyte data
- **WHEN** a fact is computed for bytes containing any high bit
- **THEN** the fact is `VALID_UTF8_NON_ASCII` and the data does not take the ASCII fast path

#### Scenario: Unknown fact stays conservative
- **WHEN** a consumer asks for a fast path over values whose fact is `UNKNOWN`
- **THEN** dispatch selects the general path instead of the ASCII fast path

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

### Requirement: Vector ASCII equality kernels
The system SHALL implement Vector API ASCII equality using block comparisons with masked in-range tails over the validated slice. Vector results MUST agree with the scalar oracle on values, validity, selection, and error order, and no access MAY occur outside the validated slice.

#### Scenario: Dense agreement with scalar oracle
- **WHEN** ASCII equality runs vectorially over dense, null-bearing, and empty-value morsels
- **THEN** every per-row result equals the scalar oracle result

#### Scenario: Tails and sliced views
- **WHEN** equality runs on sliced, misaligned views whose lengths end mid-block
- **THEN** results equal scalar results and all loads stay within the slice bounds

### Requirement: Vector ASCII containment kernels
The system SHALL implement Vector API ASCII `CONTAINS` as vectorized candidate-byte detection followed by verification bounded inside the haystack slice, with specialized one-byte and short-needle paths. Vector results MUST agree with the scalar oracle, including adversarial repeated-prefix needles, and no access MAY occur outside the haystack slice.

#### Scenario: One-byte and short-needle paths
- **WHEN** `CONTAINS` runs vectorially with one-byte and short needles over ASCII haystacks
- **THEN** per-row results equal the scalar oracle results

#### Scenario: Adversarial repeated-prefix needles
- **WHEN** needles consist of repeated prefixes of the haystack, such as many matched bytes followed by a mismatch
- **THEN** vector and scalar results still agree and evaluation stays bounded rather than scanning outside the slice

#### Scenario: Needle at the tail
- **WHEN** a match starts inside the final partial block of the haystack
- **THEN** the bounded verification reads only in-range bytes and reports the match correctly

### Requirement: Non-ASCII routing and String boundaries
For valid UTF-8 that is not ASCII, the system SHALL use byte kernels for equality and containment, where byte semantics equal native semantics, and SHALL fail code-point-dependent, collation, and case-changing string operations with the stable unsupported-feature diagnostic. `java.lang.String` creation SHALL occur only at parser constants requiring semantic conversion, error construction, API result rows, and TUI rendering — never in kernel evaluation paths.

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

### Requirement: Selection, validity, and cancellation integration
String kernels SHALL integrate with the execution selection and validity model: every selection form (`ALL`, `BITMASK` and ordered `INDEXED`) MAY take the vector path where the policy's matrix row for that form chooses it, every path SHALL visit selected rows in ascending row order, null validity SHALL yield null outputs, and kernel entries SHALL be bounded per morsel so callers can interleave cancellation checks. Vector and scalar paths MUST agree on values, validity, selection, and error order. Outputs SHALL stay in the input row domain.

#### Scenario: Selection-form equivalence
- **WHEN** the same predicate evaluates over `ALL`, `BITMASK`, and `INDEXED` selections of the same rows
- **THEN** outputs carry identical values and validity at identical input row positions

#### Scenario: Indexed selections follow the matrix
- **WHEN** a morsel under an `INDEXED` selection is dispatched
- **THEN** the decision comes from the matrix row of its operation, length buckets, `INDEXED` form and null bucket, not from a rule that precedes the matrix

#### Scenario: Cancellation between morsels
- **WHEN** a caller cancels between per-morsel kernel entries
- **THEN** the caller stops without further kernel invocations and no partial output is published

### Requirement: Kernel accounting
The system SHALL record per predicate evaluation the rows processed via the ASCII vector path and the scalar path, bytes examined, and dictionary comparisons avoided, and SHALL expose the counters deterministically.

#### Scenario: Counters are stable and attributed
- **WHEN** the same predicate evaluation runs twice over the same input
- **THEN** both runs report identical path row counts, bytes examined, and comparisons avoided, and the recorded path matches the policy decision

### Requirement: SIMD enablement policy
A checked-in policy SHALL decide vector versus scalar dispatch from the baseline machine and the benchmark matrix — input-length buckets, selection form and density, null density, warmup and sample counts — and SHALL enable a vector path only where the measured median improvement meets a recorded minimum margin, no measured length of the bucket loses by more than that margin, and the vector loop allocates nothing per row; otherwise it selects scalar and records the reason. Rows still marked unmeasured SHALL be justified or revised from the focused hot-path measurement suite, recorded with its exact scope.

#### Scenario: Policy is checked in and deterministic
- **WHEN** the policy is consulted with the same machine facts and input shape
- **THEN** it returns the same path decision and the decision records the matching matrix row

#### Scenario: Scalar fallback reports its reason
- **WHEN** a shape falls below the margin or has no measured matrix entry
- **THEN** dispatch selects scalar and reports the reason in the kernel counters

#### Scenario: Performance never gates correctness
- **WHEN** the policy selects the scalar path for every shape
- **THEN** all acceptance correctness results still hold with vector paths unused

#### Scenario: Matrix rows trace to measurements
- **WHEN** a policy row is enabled, disabled, or left unmeasured
- **THEN** the design of the change that set it records the focused measurement or the reason no measurement applies, with machine, JDK, and parameters

#### Scenario: Enabled vector rows allocate nothing per row
- **WHEN** warmed vector projections and filters run over `ALL`, `BITMASK` and `INDEXED` selections of values longer than one 512-bit vector
- **THEN** each morsel allocates at most the per-morsel constant of the scalar loops, independent of the row count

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

### Requirement: Single-pass allocation-free kernel dispatch
A string kernel entry SHALL decide its path from batch-level facts available without a separate pass over row bytes, and SHALL NOT rescan the whole vector per batch to confirm encoding. When no producer or cached fact establishes `ASCII`, dispatch SHALL be scalar. Recording a decision MUST NOT build a string per morsel.

#### Scenario: No full-vector rescan
- **WHEN** a predicate evaluates many morsels of one batch whose encoding fact is `UNKNOWN`
- **THEN** no row byte is examined outside the selected rows' predicate evaluation and dispatch is scalar

#### Scenario: Producer-declared ASCII fact
- **WHEN** a producer declares the batch `ASCII` and the policy enables the vector path for the shape
- **THEN** the vector path runs without a confirmation rescan

#### Scenario: Kernel loop allocation budget
- **WHEN** a warmed string projection or filter evaluates many morsels
- **THEN** measured heap allocation per morsel does not grow with row count and includes no `String`
