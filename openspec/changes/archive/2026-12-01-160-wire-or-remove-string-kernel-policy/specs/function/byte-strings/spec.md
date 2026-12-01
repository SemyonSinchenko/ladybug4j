## MODIFIED Requirements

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

### Requirement: Kernel accounting
The system SHALL record per dictionary predicate evaluation the rows evaluated, the bytes examined, the dictionary comparisons avoided, and the per-row fallbacks with their reason, and SHALL expose the counters deterministically. No counter SHALL name a vector or scalar string path.

#### Scenario: Counters are stable and attributed
- **WHEN** the same dictionary predicate evaluation runs twice over the same input
- **THEN** both runs report identical rows evaluated, bytes examined, comparisons avoided, and fallbacks

#### Scenario: Counters name no string path
- **WHEN** a counter snapshot is taken after a dictionary predicate evaluation
- **THEN** it holds no vector-path or scalar-path row count and no path decision

## ADDED Requirements

### Requirement: String kernel selection and cancellation
String kernels SHALL integrate with the execution selection and validity model: every selection form (`ALL`, `BITMASK` and ordered `INDEXED`) SHALL be accepted, every evaluation SHALL visit selected rows in ascending row order, null validity SHALL yield null outputs, and kernel entries SHALL be bounded per morsel so callers can interleave cancellation checks. Outputs SHALL stay in the input row domain.

#### Scenario: Selection-form equivalence
- **WHEN** the same predicate evaluates over `ALL`, `BITMASK`, and `INDEXED` selections of the same rows
- **THEN** outputs carry identical values and validity at identical input row positions

#### Scenario: Cancellation between morsels
- **WHEN** a caller cancels between per-morsel kernel entries
- **THEN** the caller stops without further kernel invocations and no partial output is published

## REMOVED Requirements

### Requirement: Selection, validity, and cancellation integration
**Reason**: It let each selection form take the vector path where the policy's matrix chose it; both are removed (change 160, design D1).
**Migration**: None; replaced by "String kernel selection and cancellation".

### Requirement: Encoding facts and ASCII confirmation
**Reason**: The facts only gated the ASCII vector path, which this change removes (change 160, design D3). No execution vector ever carried an `ASCII` fact.
**Migration**: None; equality and containment use the byte kernels for every UTF-8 value ("Non-ASCII routing and String boundaries").

### Requirement: Vector ASCII equality kernels
**Reason**: No query path ran the kernel, and wiring it could not select it (change 160, design D1).
**Migration**: None; equality runs the scalar byte definition on every backend.

### Requirement: Vector ASCII containment kernels
**Reason**: No query path ran the kernel, and wiring it could not select it (change 160, design D1).
**Migration**: None; containment runs the scalar byte definition on every backend.

### Requirement: SIMD enablement policy
**Reason**: The policy chose between two paths, and one of them is removed (change 160, design D1). The decision record's entry is removed with it.
**Migration**: None.

### Requirement: Single-pass allocation-free kernel dispatch
**Reason**: There is no per-morsel path dispatch left to bound (change 160, design D1).
**Migration**: None; the allocation budgets of the build-time string kernels and the generated stages cover the query paths.
