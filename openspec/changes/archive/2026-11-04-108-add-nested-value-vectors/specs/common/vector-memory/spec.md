# Spec Delta

## ADDED Requirements

### Requirement: Nested execution forms
Nested execution SHALL use the existing vector hierarchy with ordered children: LIST with int32 offsets and one child, FIXED_LIST with a positive fixed size and one child, STRUCT with ordered named children, and DENSE_UNION with int8 type IDs, int32 offsets and member children. Metadata SHALL distinguish these execution forms from native logical physical-type codes.

#### Scenario: Every structural form
- **WHEN** list, fixed-list, struct and dense-union vectors containing scalar or nested children are constructed
- **THEN** their buffers match the corresponding Arrow physical layout, including independent child counts, and no second owning column hierarchy is created

#### Scenario: Invalid structural schema
- **WHEN** a schema declares duplicate field names, a nonpositive fixed-list size, no union members, more than 128 union members, or union IDs other than consecutive declaration-order IDs starting at zero
- **THEN** shape construction fails deterministically before any buffer allocation

#### Scenario: Native metadata is preserved
- **WHEN** MAP and UNION declarations are inspected after constructing nested execution layouts
- **THEN** MAP still declares native LIST of STRUCT(KEY, VALUE), UNION still declares native STRUCT(tag UINT16, members), and dense-union execution metadata does not change either declaration

### Requirement: Nested bounds validated before use
A nested batch SHALL validate its complete shape, depth, counts, child ranges, and checked size arithmetic before exposing access. LIST offsets SHALL be nonnegative, monotonic and within the child count. Dense-union IDs SHALL name declared members and each offset SHALL address that member; offsets SHALL increase within each member but need not be globally monotonic. Unsupported descendants SHALL fail before partial allocation or publication.

#### Scenario: Malformed children
- **WHEN** a list lacks its terminal offset, an offset exceeds the child count, fixed-list multiplication overflows, a struct child is too short, or a union ID or offset is invalid
- **THEN** validation fails deterministically before access or publication and any allocations already acquired for the failed construction are released

#### Scenario: Dense-union member offsets
- **WHEN** valid union rows alternate members with offsets 0, 0, 1, 1
- **THEN** validation accepts the rows and reads the referenced values without imposing global list-offset monotonicity; repeated or decreasing offsets within one member are rejected

#### Scenario: Unsupported descendant
- **WHEN** a nested shape includes an extension or unsupported scalar layout
- **THEN** construction fails with its stable unsupported diagnostic before any child allocation

### Requirement: Independent nested row domains
Parent selections SHALL select parent rows without compacting child buffers or replacing child selections. Slices SHALL retain referenced storage and preserve parent-to-child addressing without data copies. STRUCT and FIXED_LIST children SHALL follow their parent row window; LIST and DENSE_UNION offsets SHALL remain relative to their retained child domains.

#### Scenario: Parent selection forms
- **WHEN** equivalent ALL, INDEXED and BITMASK selections select list or union parents
- **THEN** selected values agree, child addresses and counts stay unchanged, and no compaction is recorded

#### Scenario: Sliced nested value
- **WHEN** a nested vector is sliced at a nonzero parent base, including unaligned scalar children, and the original vector closes
- **THEN** the slice retains its referenced children and returns the same values and nulls until it closes

### Requirement: Nested validity and empty children
Nullable list, fixed-list and struct parents SHALL have validity independent of child validity. A dense union SHALL represent null through a null value of its active child, with no parent validity buffer. Zero-length child domains SHALL be supported without relaxing positive top-level batch capacity. Publication SHALL clear validity tails at every published nullable node.

#### Scenario: Empty versus null
- **WHEN** rows contain an empty list, a null list, a list with a null element, a null struct and a valid struct with null fields
- **THEN** every case remains distinguishable through slicing, copying and publication, including when a list child has zero values

#### Scenario: Union null
- **WHEN** a union row references a null active member and another references a valid member
- **THEN** the first exports as a null member value and the second as its valid value without adding a union validity buffer

### Requirement: Nested lifetime and pool reuse
Closing, retaining, publishing and resetting nested vectors SHALL cover the entire child tree under the common owner/lease model. Pool generations SHALL guard child views as well as parents. Retained descendant authority SHALL prevent reuse of its slot. Stable-shape batches SHALL allocate no native memory or heap arrays after warmup, with only a documented schema-sized shell allowance.

#### Scenario: Escaped child prevents reuse
- **WHEN** a child slice or publication survives return of a pooled parent batch
- **THEN** the slot is discarded, the retained child stays readable, and a later borrow cannot overwrite it

#### Scenario: Reset every level
- **WHEN** repeated same-shape nested batches alternate large, small, empty and null values
- **THEN** counts, offsets, union tags and child cursors expose only the new batch, saved stale child views fail, and ThreadMXBean allocation measurements stay within a documented constant per schema node

#### Scenario: Failure cleanup
- **WHEN** allocation, cancellation or publication fails after some descendants have been acquired
- **THEN** every untransferred owner and lease closes exactly once and managed bytes return to baseline

### Requirement: Nested Arrow IPC readiness
Every supported nested execution shape SHALL round-trip through Arrow IPC with its schema, logical values, nulls and physical buffer kinds preserved. No custom nested serialization format SHALL be needed.

#### Scenario: Mixed nested IPC round trip
- **WHEN** list-of-struct, fixed-list-of-list and dense-union batches with empty and null children are written and read using Arrow IPC
- **THEN** the schemas and values agree and the same nested physical forms can be reconstituted without an object serializer

### Requirement: Nested in-memory test sources
Test-only in-memory sources SHALL construct nested columns using complete parameterized types and freeze input objects into primitive buffers and child metadata before scanning. Nested test scans SHALL use the production vector hierarchy and shared copy operations without allocating objects per value.

#### Scenario: Builder input is detached
- **WHEN** a nested test column is built, its caller-owned input collections are mutated, and it is scanned repeatedly
- **THEN** the original frozen values are returned with independent parent selection and the steady-state scan allocation budget holds

#### Scenario: Query support remains deferred
- **WHEN** a nested property from an in-memory or native catalog is used in a query expression or projection
- **THEN** the existing binder unsupported-type diagnostic still occurs and no native nested scan or nested SQL function becomes supported
