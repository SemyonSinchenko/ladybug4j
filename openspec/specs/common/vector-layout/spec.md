# vector-layout Specification

## Purpose

The off-heap execution layout shared by scans, operators, generated stages, and results: capacities, Arrow-compatible buffers and validity, value layouts, selections, batch views and reuse, factorization, nested forms, and copy and arena instrumentation.

## Requirements

### Requirement: Configurable bounded capacity
Each chunk and vector SHALL have a positive checked capacity. The execution vector capacity SHALL be an execution option, a power of two in [1,024, 65,536], default `Limits.DEFAULT_VECTOR_CAPACITY` (2,048), set only by benchmarks and tests. Main code MUST read it from the execution options or from the chunk it is given. Storage decode and format windows SHALL not depend on it. Counts, selections, slices, and writes MUST stay within capacity; generated code MUST treat it as keyed configuration.

#### Scenario: Capacity arithmetic overflows
- **WHEN** a requested capacity, element width, offset count, or aligned byte size overflows or exceeds the memory limit
- **THEN** allocation is rejected before reserving or accessing memory

#### Scenario: The capacity comes from the execution options
- **WHEN** the main sources are scanned for reads of `Limits.DEFAULT_VECTOR_CAPACITY`
- **THEN** only the execution options' default and the native release geometry text read it

#### Scenario: Scans at a non-default capacity
- **WHEN** a fixture node table and a relationship expansion are scanned with output chunks of 1,024, 2,048, 4,096 and 16,384 rows, including a node range aligned to the chunked-node-group capacity but not to the larger capacities
- **THEN** every scan returns the same rows, and no batch exceeds its chunk's capacity

#### Scenario: Suites at other default capacities
- **WHEN** the capacity test task runs the graph, processor, codegen and main suites with the default capacity set to 1,024 and to 16,384
- **THEN** every test passes, and a test that depends on the default capacity pins it explicitly

### Requirement: Arrow-compatible off-heap layouts
Fixed-width data, nullable validity, UTF-8 offsets and bytes, and internal-ID components SHALL reside in little-endian Arrow-compatible off-heap buffers. Views SHALL carry explicit logical offsets and bounded lengths, support slices and unaligned starts, and allocate no object per row on fixed-width paths.

#### Scenario: Sliced unaligned fixed-width view
- **WHEN** a fixed-width vector is sliced at a valid unaligned byte position and accessed within its logical row range
- **THEN** values and validity are read from the bounded slice in little-endian order without copying its data

#### Scenario: Malformed variable-width offsets
- **WHEN** UTF-8 offsets are non-monotonic, exceed the data buffer, omit the terminal offset, or overflow checked arithmetic
- **THEN** the view is rejected before any out-of-range access

#### Scenario: Empty UTF-8 values
- **WHEN** a vector contains empty and null UTF-8 values with a zero-length data region
- **THEN** offsets and validity distinguish the values without requiring a non-empty data allocation

### Requirement: Arrow validity semantics
Internal validity SHALL use Arrow polarity, bit `1` valid. Native null bits SHALL be inverted exactly once on import, nullable outputs write validity explicitly, and unused bits beyond the capacity or exposed count MUST be zero. Validity, Boolean value, and selection bitmaps the engine allocates SHALL have at least 8 zeroed, governor-counted readable bytes past the byte of their last bit, invisible in exported buffer lengths.

#### Scenario: Native null-mask import
- **WHEN** native null bits containing null and non-null positions are imported into a vector
- **THEN** each bit is inverted once into the corresponding Arrow-validity bit

#### Scenario: Validity tail publication
- **WHEN** a nullable result whose count is not a multiple of 8 is exposed
- **THEN** every validity bit above the exposed count is zero

#### Scenario: Word load at the last word
- **WHEN** a 64-bit word is loaded at the last bit position of an engine-allocated validity bitmap, and the bitmap is exported through the Arrow C Data Interface
- **THEN** the load reads within the allocation with zero bits past the last row, and the exported length equals the unpadded length

### Requirement: Zero-copy Arrow, FFM, and vector boundary
For supported fixed-width vectors, Arrow views, bounded FFM views, Vector API operations, and generated-stage access SHALL observe the same physical data and validity buffers. Crossing these boundaries MUST NOT copy data solely for interoperation or create a field vector per expression or operator, except for the counted client-export conversions that `main/arrow-export` names.

#### Scenario: Fixed-width round trip
- **WHEN** an engine-owned nullable fixed-width vector, also sliced with nulls and a final partial SIMD width, is viewed through FFM, modified with the Vector API, passed through a generated-stage-shaped boundary, and exposed again as Arrow, by the C Data export or a test's Arrow Java view over the same bytes
- **THEN** every boundary observes identical buffer addresses and values, loads and stores stay in bounds, and the interop-copy counter remains zero

#### Scenario: Interval export conversion is the named exception
- **WHEN** an INTERVAL column crosses the client Arrow export
- **THEN** its values are converted under the interval copy reason of `main/arrow-export`, and internal Arrow, FFM and generated-stage access to the vector still observes the same 16 bytes per value

### Requirement: Internal-ID execution layout
Internal IDs SHALL be logically `(tableId, offset)` and held in named table-ID and offset struct-of-arrays buffers. Import from native AoS bytes SHALL read the native `(offset, tableId)` order explicitly and MUST NOT expose ambiguous positional child buffers. Vectors SHALL provide primitive per-row and bulk access; internal-ID objects appear only at API, result, and diagnostic boundaries.

#### Scenario: Native ID import
- **WHEN** a native ID with offset and table ID in pinned AoS order is imported, and IDs are read through the primitive and the boundary object accessors
- **THEN** the execution view reports the same ID as named table-ID and offset components, and both accessors agree for every row

#### Scenario: Bulk copy of IDs
- **WHEN** a range of IDs is bulk-copied between vectors, including sliced and unaligned ranges
- **THEN** both SoA components are copied exactly, bounds are checked once, and no per-row object is created

### Requirement: 128-bit integer and decimal layouts
`INT128` and `UINT128` vectors SHALL store each value in 16 little-endian bytes, low 64 bits first (two's complement or unsigned), byte-identical to native `int128_t`/`uint128_t` and Arrow `decimal128`, read and written as two 64-bit words with no object per value. A `DECIMAL(p, s)` vector SHALL store `value · 10^s` in its physical type (`INT16`, `INT32`, `INT64` or `INT128` by precision), with precision and scale only in the logical type and every stored integer `|v| < 10^p`.

#### Scenario: Boundary values round-trip
- **WHEN** `-2^127`, `-1`, `0`, `1`, `2^64`, `2^127 − 1` and a null are written to an `INT128` vector, `0`, `1`, `2^64`, `2^127`, `2^128 − 1` and a null to a `UINT128` vector, and both are read back, also through an unaligned slice
- **THEN** each value's words equal the written ones, only the null positions are invalid, and the slice reads without copying

#### Scenario: Native byte order
- **WHEN** the value `2^64 + 2` is written to an `INT128` vector and `2^127 + 2` to a `UINT128` vector
- **THEN** their bytes are `02 00 00 00 00 00 00 00 01 00 00 00 00 00 00 00` and `02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 80`

#### Scenario: Scaled decimals
- **WHEN** the `DECIMAL(4, 2)` values 12.34, -0.05 and a null, and the `DECIMAL(38, 10)` value -9999999999999999999999999999.9999999999, are written
- **THEN** the `INT16` values are 1234 and -5 with only the null invalid, and the wide value is the `INT128` integer -(10^38 − 1)

### Requirement: Timestamp and interval layouts
A timestamp vector SHALL store a signed 8-byte little-endian count since 1970-01-01 00:00:00 UTC in its type's unit: microseconds for `TIMESTAMP` and `TIMESTAMP_TZ`, seconds for `TIMESTAMP_SEC`, milliseconds for `TIMESTAMP_MS`, nanoseconds for `TIMESTAMP_NS`; every `INT64` is a valid value. An INTERVAL vector SHALL store the native 16 bytes, `months` (int32) at 0, `days` (int32) at 4, `micros` (int64) at 8, read as two 64-bit words; every bit pattern is valid.

#### Scenario: Units by type
- **WHEN** the instant 2020-01-01 00:00:01 UTC is written to a vector of each timestamp type
- **THEN** the stored values are 1577836801000000 for `TIMESTAMP` and `TIMESTAMP_TZ`, 1577836801 for `TIMESTAMP_SEC`, 1577836801000 for `TIMESTAMP_MS` and 1577836801000000000 for `TIMESTAMP_NS`

#### Scenario: Interval word layout
- **WHEN** the value 1 month, -2 days, 3 microseconds is written to a vector
- **THEN** the 16 bytes are `01 00 00 00`, `FE FF FF FF`, `03 00 00 00 00 00 00 00`, and the first word read back is `0xFFFFFFFE00000001`

#### Scenario: Extreme values are values
- **WHEN** `Long.MIN_VALUE`, `-1`, `0`, `Long.MAX_VALUE` are written to a `TIMESTAMP_NS` vector and each interval field's minimum and maximum to an INTERVAL vector, next to nulls
- **THEN** each value reads back equal, and only the null positions are invalid

### Requirement: UTF-8 row range access
A UTF-8 vector SHALL expose each logical row's validated byte offset and byte length to execution callers without materializing a per-row `MemorySegment` slice or copying row bytes.

#### Scenario: Whole-column and sliced row access
- **WHEN** a kernel iterates the rows of a UTF-8 vector and of a slice of it
- **THEN** it obtains one data segment and per-row offset and length pairs from the validated offsets, translated by the slice base and inside the data segment, and no per-row segment is created

#### Scenario: Malformed row range
- **WHEN** a caller requests a row outside the vector's logical row range or a non-UTF-8 vector
- **THEN** the offset and length accessors fail before returning bytes

### Requirement: First-class selection forms
Selections SHALL preserve `ALL(start,count)`, ordered unique `INDEXED`, and ascending `BITMASK` forms within the row domain; conversion SHALL be explicit, measured, and never compact column data, and iteration amortized constant time per step with no object per position. A selection SHALL expose read-only bounded segments of `INDEXED` positions (little-endian 32-bit) and `BITMASK` words with a documented bit offset, zero for scratch bitmasks; heap-array constructors are test-only.

#### Scenario: Equivalent selection forms
- **WHEN** the same positions are iterated as `ALL`, `INDEXED`, and `BITMASK`, including empty, full, sparse, tail, and sliced cases
- **THEN** every form yields the same ascending positions, and a full `INDEXED` iteration of `n` positions costs work proportional to `n`

#### Scenario: Invalid indexed selection
- **WHEN** indexed positions are duplicated, descending, negative, or outside the row domain
- **THEN** the selection is rejected before a consumer accesses vector data

#### Scenario: Selection conversion without compaction
- **WHEN** a selection is converted from bitmask to indexed form
- **THEN** vector data addresses remain unchanged and the conversion metrics record the operation and its metadata cost

#### Scenario: Selection segments
- **WHEN** a consumer reads the positions segment of an `INDEXED` selection and loads the words of a `BITMASK` selection, including as vector-sized blocks
- **THEN** the first `selectedCount` positions are exact, reading allocates nothing, writes fail, bit `i` is at the documented word and offset, bits beyond the domain are zero, and loads stay in the segment

### Requirement: Range selection on a chunk
A chunk SHALL install the range selection `ALL(start, count)` on its state-owned selection without allocating, and every operator SHALL treat a range selection like the dense form over the same positions. Restoring a saved range selection and limit or skip edits of a range selection SHALL keep the range form.

#### Scenario: Range serving allocates nothing
- **WHEN** a chunk serves every two-row range of a 2,048-row batch in turn, warm
- **THEN** no heap, native or arena allocation happens

#### Scenario: Operators honour the start
- **WHEN** the processor suite runs with every fitting source batch emitted as `ALL(17, n)` over vectors whose first 17 rows hold garbage, and an `ALL(3, 5)` selection is saved, overwritten and restored
- **THEN** every test passes and the restored selection is `ALL(3, 5)`

### Requirement: In-place selection writer
A chunk's batch state SHALL provide a selection writer over reusable scratch that begins an `INDEXED` or `BITMASK` selection with a domain-checked capacity and exposes a writable bounded segment. An untrusted writer SHALL publish only after validating order, uniqueness, bounds; a generated loop that writes strictly ascending in-domain positions by construction MAY publish without validation, except in the checked lifetime mode. Reuse MUST NOT allocate native memory, an arena, or a heap array.

#### Scenario: Refine the current selection
- **WHEN** a filter reads the chunk's current selection, of any form, and writes the surviving positions through the writer across many batches
- **THEN** the published selection contains exactly the survivors in ascending order, the prior selection was readable until publication, and no native allocation, arena, governor call, or heap array happens after the first batch

#### Scenario: Invalid written positions
- **WHEN** written positions are descending, duplicated, negative, or outside the row domain, or the written count exceeds the begun capacity
- **THEN** publication fails, the previously published selection remains installed, and no consumer observes the invalid positions

#### Scenario: Bitmask tail bits
- **WHEN** a bitmask is written with bits set beyond the row domain
- **THEN** publication clears every out-of-domain bit before computing the selected count, so whole-word vector writes need no tail masking and no consumer observes those bits

#### Scenario: Trusted publication
- **WHEN** a generated filter loop publishes its survivors through the trusted path
- **THEN** no per-position validation runs, the published selection equals the validated publication's, and in the checked lifetime mode the same publication is validated

### Requirement: Validated batch views
A vector SHALL provide a per-batch view of its data, validity, offsets, table-ID, and offset segments with base, row count, validity bit offset, and a conservative may-have-nulls flag, which when clear guarantees all validity bits in range are one. Generation, open-state, and bounds checks SHALL run once per view. A chunk-owned scalar batch vector SHALL refill its own view shell, allocating nothing in steady state; other vectors return a fresh view.

#### Scenario: View obtained once per batch
- **WHEN** a kernel obtains a view and loops over its rows with primitive indices, and a warmed operator obtains views of the same vectors for many batches
- **THEN** results equal the per-row accessors, which keep their checks and diagnostics, the loop performs no generation, lease, or open-state check, and the views allocate zero heap bytes

#### Scenario: Stale or closed vector
- **WHEN** a view is requested from a returned pooled borrow, a closed vector, or a vector whose count exceeds its storage
- **THEN** the request fails before any segment is exposed

#### Scenario: Sliced validity
- **WHEN** a view is taken over a slice starting at a row that is not a multiple of eight
- **THEN** the view reports the validity bit offset and reading bit `offset + i` yields row `i`'s validity

#### Scenario: View after a mutation
- **WHEN** a vector's count or buffers change after a view was obtained
- **THEN** the next view reflects the change and the checks run again

#### Scenario: May-have-nulls flag
- **WHEN** a producer publishes a vector without nulls, a write path sets a row null, and a pooled vector is reset for the next batch
- **THEN** the flag is clear with every bit in range one, so a kernel may skip validity, then set before publication, then reflects only the new batch; validity buffers stay authoritative for Arrow consumers

### Requirement: Batch reset
A batch reset of a vector to `n` rows SHALL make validity bits `[0, n)` valid and every bit above zero, rewriting only bits below the larger of `n` and the end of the validity bits written since the last reset; every path that may set a validity bit SHALL record how far it may have written. Offsets keep their full reset, and a reused UTF-8 vector's offsets start from zero with no stale bytes logically visible.

#### Scenario: One-row batch
- **WHEN** a nullable vector of capacity 2,048 has one row written and is reset for a batch of zero rows, then reset again with no tracked write
- **THEN** the first reset rewrites only the validity bits below that row's end and leaves every bit zero, and the second writes no validity byte

#### Scenario: UTF-8 auxiliary reset
- **WHEN** a reused UTF-8 vector is reset after a larger prior batch
- **THEN** new offsets start from zero and no stale bytes or offsets become logically visible

### Requirement: Reusable bounded buffer pools
Per-worker or per-pipeline pools SHALL reuse vector, chunk, result-set, selection, and metadata storage across batches. Growth SHALL be geometric, overflow checked, and admitted by a memory governor. Exceptional oversized buffers SHALL NOT permanently raise the retained pool size beyond policy.

#### Scenario: Repeated same-shape batches
- **WHEN** a worker processes many batches of a stable schema and capacity
- **THEN** native allocation and the retained buffers, selections, and metadata shells stay bounded, and each borrow hands out one fresh shell set per chunk and vector over the reused storage so references saved from earlier borrows keep failing against the advanced acquisition generation

#### Scenario: Growth denied by governor
- **WHEN** geometric growth would exceed the applicable memory limit
- **THEN** acquisition fails deterministically without publishing a partial chunk or leaking the prior allocation

#### Scenario: Exceptional oversized batch returned
- **WHEN** an oversized temporary buffer is returned to a pool
- **THEN** retention policy releases it instead of permanently poisoning the normal high-water pool capacity

### Requirement: Factorization and multiplicity state
Chunk and result state SHALL preserve flat or unflat factorization domains, checked multiplicity, and packed parent/child slice metadata without hidden flattening. Packed offsets MUST begin at zero, be monotonic, contain one terminal entry per parent domain, and end at the selected child count.

#### Scenario: Packed children from multiple parents
- **WHEN** selected parents produce zero or more children in one packed output
- **THEN** parent selection and prefix offsets recover each ordered child slice, including empty slices, without duplicating parent values

#### Scenario: Reuse clears batch-local factorization state
- **WHEN** a chunk or result set is reset for reuse
- **THEN** stale packed slices, counts, multiplicity, and flatness cannot be observed in the next batch

#### Scenario: Multiplicity overflow
- **WHEN** combining factorization-domain counts and multiplicity would overflow the supported count range
- **THEN** tuple-count calculation fails deterministically instead of wrapping

#### Scenario: One-parent publication
- **WHEN** a packed output of one selected parent is published from its position and child count
- **THEN** it holds exactly that parent with child offsets from zero to the count, including zero children, passes publication validation, and a position outside the parent domain or a negative count is rejected before anything is published

### Requirement: Nested execution forms
Nested execution SHALL use the vector hierarchy with ordered children: LIST (int32 offsets, one child), FIXED_LIST (positive size, one child), STRUCT (named children), DENSE_UNION (int8 type IDs, int32 offsets, members, execution-only parent validity), apart from native codes, leaving native MAP and UNION declarations unchanged. A nested batch SHALL validate shape, depth, counts, child ranges, offsets, and union IDs before access; unsupported descendants fail before allocation.

#### Scenario: Every structural form
- **WHEN** list, fixed-list, struct and dense-union vectors containing scalar or nested children are constructed, and MAP and UNION declarations are inspected afterwards
- **THEN** buffers match the Arrow layout with independent child counts plus the union's parent validity, no second owning hierarchy exists, MAP still declares LIST of STRUCT(KEY, VALUE) and UNION STRUCT(tag UINT16, members)

#### Scenario: Invalid structural schema
- **WHEN** a schema declares duplicate field names, a nonpositive fixed-list size, no union members, more than 128 union members, or union IDs other than consecutive declaration-order IDs starting at zero, or includes an extension or unsupported scalar layout
- **THEN** shape construction fails deterministically, with the stable unsupported diagnostic for the descendant, before any child owner or buffer is allocated

#### Scenario: Malformed children
- **WHEN** a list lacks its terminal offset, an offset exceeds the child count, fixed-list multiplication overflows, a struct child is too short, or a union ID or offset is invalid
- **THEN** validation fails deterministically before access or publication and any allocations already acquired for the failed construction are released

#### Scenario: Dense-union member offsets
- **WHEN** valid union rows alternate members with offsets 0, 0, 1, 1
- **THEN** validation accepts the rows and reads the referenced values without imposing global list-offset monotonicity; repeated or decreasing offsets within one member are rejected

### Requirement: Independent nested row domains
Parent selections SHALL select parent rows without compacting child buffers or replacing child selections. Slices SHALL retain referenced storage and preserve parent-to-child addressing without data copies. STRUCT and FIXED_LIST children SHALL follow their parent row window; LIST and DENSE_UNION offsets SHALL remain relative to their retained child domains.

#### Scenario: Parent selection forms
- **WHEN** equivalent ALL, INDEXED and BITMASK selections select list or union parents
- **THEN** selected values agree, child addresses and counts stay unchanged, and no compaction is recorded

#### Scenario: Sliced nested value
- **WHEN** a nested vector is sliced at a nonzero parent base, including unaligned scalar children, and the original vector closes
- **THEN** the slice retains its referenced children and returns the same values and nulls until it closes

### Requirement: Nested validity and empty children
Nested parents SHALL have validity independent of child validity. A null dense-union row SHALL reference a null member-zero value, so the union exports without a validity buffer; a valid row MAY reference a null value. Shared nested copy, hash, equality, and comparison SHALL treat a union as null by parent validity only. Zero-length child domains SHALL be supported without relaxing positive top-level capacity, and publication SHALL clear validity tails at every nullable node.

#### Scenario: Empty versus null
- **WHEN** rows contain an empty list, a null list, a list with a null element, a null struct and a valid struct with null fields
- **THEN** every case remains distinguishable through slicing, copying and publication, including when a list child has zero values

#### Scenario: Union null
- **WHEN** one union row is null, a second is valid with a null active member value, and a third is valid with a valid member value
- **THEN** in execution the first is null and the second and third are not, the first two both reference a null member value (member zero for the null row), and export publishes the type IDs, offsets and member children without adding a union validity buffer

#### Scenario: Null union versus null member
- **WHEN** a null union row and a valid `UNION(a INT64)` row with a null `a` value are grouped, compared and copied
- **THEN** they form two different keys, a copy preserves both the parent validity and the member null, and two valid rows with null `a` values are equal

### Requirement: Nested lifetime and pool reuse
Closing, retaining, publishing, and resetting nested vectors SHALL cover the entire child tree under the common owner/lease model. Pool generations SHALL guard child views as well as parents, and retained descendant authority SHALL prevent reuse of its slot. Stable-shape batches SHALL allocate no native memory or heap arrays after warm-up, with only a documented schema-sized shell allowance.

#### Scenario: Escaped child prevents reuse
- **WHEN** a child slice or publication survives return of a pooled parent batch
- **THEN** the slot is discarded, the retained child stays readable, and a later borrow cannot overwrite it

#### Scenario: Reset every level
- **WHEN** repeated same-shape nested batches alternate large, small, empty and null values
- **THEN** counts, offsets, union tags and child cursors expose only the new batch, saved stale child views fail, and steady-state allocation measurements stay within a documented constant per schema node

#### Scenario: Failure cleanup
- **WHEN** allocation, cancellation or publication fails after some descendants have been acquired
- **THEN** every untransferred owner and lease closes exactly once and managed bytes return to baseline

### Requirement: Copy, memory, and arena instrumentation
The engine SHALL expose allocation, resize, retain, release, outstanding-lease, native-byte, high-water, page-pin, segment-view, arena, Arrow-wrapper, batch-reuse, selection-conversion, compaction, and copied-byte metrics, every copy with a stable reason, plus region chunks, closed bytes and high-water, fallbacks by reason, and arenas per execution. The memory status SHALL count shared arenas opened and closed by pool, holder kind, reason, and owner purpose, one counter update each.

#### Scenario: Instrumented lifecycle returns to baseline
- **WHEN** a query-shaped workload allocates, grows, reuses, transfers, and closes buffers, with and without execution regions
- **THEN** counters reconcile retains with releases and arena opens with closes, report the high-water mark, return native bytes and non-result leases to baseline, and with regions report one execution arena, every chunk released, closed bytes back to zero, and every fallback with its reason

#### Scenario: Copy reason is required
- **WHEN** an explicit decode, compaction, interop, spill, or growth copy is recorded
- **THEN** its byte count is attributed to the corresponding stable reason and an unattributed copy cannot be recorded

#### Scenario: A lookup's arenas by lifetime
- **WHEN** a one-row lookup with a string output runs ten times after a warm-up and each result is closed
- **THEN** the census shows ten more closes of the query execution region, at least ten more closes under the `CLIENT_RESULTS` result kind, and equal opens and closes for both kinds

#### Scenario: Exclusions counted by reason
- **WHEN** executions allocate region members, size fallbacks and adopted buffers, and owner-mode and checked-lease governors allocate, grow and release
- **THEN** the census counts one execution-region arena per execution, each fallback and adopted arena under its reason and owner purpose, owner and grown-owner arenas as closed only when their last authority closes, and one arena per checked lease
