# Design

## Context

See proposal.md for scope. Changes 105, 106 and 107 are archived. Current code was
inspected on 2026-11-04; this design requires no later change.

- `common.vector.VectorLayout` has BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID and
  UNSUPPORTED forms; its sizing assumes five possible buffer members.
  `ValueVector`, `VectorView`, `DataChunkPool` and `processor.ResultSetPool` carry
  that assumption through allocation, slices, generation checks and publication.
- `common.types.LogicalType` already has complete parameterized LIST, ARRAY,
  STRUCT, MAP and UNION declarations. Native MAP has a KEY/VALUE struct child;
  native UNION has a UINT16 tag followed by members. These are catalog facts,
  not the Arrow execution representation.
- Change 106 centralized row forms in `function.row.ValueForm`, scalar key
  admission in `KeyType`, byte movement in the four `*Values` owners, and leaf
  semantics in `function.kernel.*Definitions`. `PerTypeDispatchSitesTest` pins
  dispatch sites. `RowBuffer` owns materialized bytes, not a second vector API.
- `HashTable` accepts `List<PhysicalTypeId>` and constructs flat layouts, so it
  cannot infer a nested schema. `RowBuffer.Column`, `ResultBatch.PublishedColumn`
  and `main.client.ResultStreamReader.Column` are flat descriptors.
  `QueryResult.columnType` exposes only `LogicalTypeId`; the Arrow schema path
  therefore also needs complete type metadata.
- `ArrowExport` exports a live result through `ExportedResult` and
  `ResultStreamReader`; publication retains, CLIENT_RESULTS accounting, C Data
  allocation and release rules already exist. Preserve them, including current
  scalar string-offset widths and result Boolean packing.
- `storage` test fixtures `InMemoryTables`, `InMemoryColumn`, and
  `InMemoryNodeTableScan` freeze scalar input and scan into production vectors.
  Nested support there remains test-only.

Native evidence was read from the clean `ladybug/` checkout at `v0.22.1`:
`src/function/vector_hash_functions.cpp` (`finalizeDataVecHash`,
`computeStructVecHash`), `src/function/comparison_functions.cpp`
(`executeNestedEqual`, list/struct Equals and GreaterThan),
`src/include/common/type_utils.h` (ARRAY and LIST visitation), and
`src/processor/operator/order_by/order_by_key_encoder.cpp`
(`getEncodingFunction`). Lists fold hashes from NULL_HASH; structs fold from the
first field; nested comparisons treat two nulls as equal and null as larger.
The native ORDER BY encoder does not handle nested keys. Existing provenance in
`fixtures/native-v49/provenance/contract-types-native-facts.md` also distinguishes
native UNION's STRUCT representation from its dense-union Arrow export.
No native format decoder or fixture generation is needed here.

The [Arrow columnar format](https://arrow.apache.org/docs/format/Columnar.html#dense-union)
defines union IDs as signed bytes, offsets as int32, and nulls in children rather
than a parent validity buffer. Offsets increase within each member, not globally.
Use the pinned Arrow Java 19.0.0 dependency; no dependency update is required.

## Goals / Non-Goals

**Goals:** one structural representation across execution views, shared stored-row
operations, internal result publication and Arrow IPC; independent child domains;
bounded allocation and explicit lifetime on success and failure.

**Non-Goals:** no nested SQL expressions, native nested scans, graph/path value
semantics, MAP functions, nested ORDER BY keys, spill manager, new scalar kernel
overloads or SIMD paths. Structural MAP storage uses LIST/STRUCT; semantic MAP
Arrow mapping and key restrictions remain with change 112. No Types.java support
row changes are authorized by this change.

## Decisions

### D1. Recursive metadata, one concrete vector type

Extend `VectorLayout` with immutable child layouts, field names, fixed-list size,
and dense-union member IDs. Add LIST, FIXED_LIST, STRUCT and DENSE_UNION forms.
Retain existing scalar factories. Add explicit nested factories requiring complete
metadata; never infer children from PhysicalTypeId. Cache layout hashes and depth
at construction and use exhaustive switches. Shape metadata is proportional to
schema size, never row count.

Use 0-based union IDs in declaration order, 1 to 128 members, with no ID for the
native tag field. Reject duplicate names/IDs, missing children and invalid fixed
sizes before allocation. Scalar depth is zero; one child edge adds one. The
operator approved adding `Limits.MAX_NESTING_DEPTH = 32` and updating its
`contract.sha256` entry. That is the only human-owned contract edit in scope;
keep existing decoder-local bounds local.

`ValueVector` contains ordered child shells over the same owner/lease machinery.
STRUCT and FIXED_LIST parents have only their nullable validity plus children;
LIST has validity and int32 offsets; DENSE_UNION has byte IDs and int32 offsets,
no validity. Reuse generic value and offset buffer members for union IDs/offsets
rather than introducing another owning batch class. Retaining a vector retains
its complete referenced child tree. Construction preflights the entire shape,
then rolls back all acquired buffers on any failure.

Alternative: subclass a vector per type or store nested Java values. Rejected:
it duplicates lifetime machinery and permits data-sized object graphs.

### D2. Counts, validation, nulls and slices

Keep top-level capacity positive. Provide an internal zero-count child-domain
path, with bounded storage and no relaxation of the public chunk capacity rule.
A LIST child's capacity and count are independent of the parent; a fixed-list
child covers `parent capacity * size`; STRUCT children cover the parent's row
domain; union children have independent counts. Child state is not the parent's
selection state. Overflow-check all products and offset-buffer lengths before
reservation. Lists permit nonzero initial offsets in borrowed slices, provided
the whole referenced range is valid; canonical stored results start from zero.

Validate once at batch/view publication: children, nullability, count/capacity,
list terminal offsets, struct coverage, fixed-list coverage, union member bounds
and increasing offsets per member. Never skip offset safety checks merely because
a parent is null. Dense-union nulls reference a nullable active member; generic
is-null access derives from that member. Parent nulls of LIST/STRUCT/FIXED_LIST
mask their children but do not rewrite them. Clear publication validity tails at
every exposed child node, not just at the parent.

Slices retain child leases. STRUCT child windows shift by the parent base;
FIXED_LIST windows shift by base times list size. LIST and union retain their
child domains and preserve offsets, while shifting only the parent window.
Selections filter parents, never compact children. `VectorView` exposes bounded
child views prepared once per batch. Per-value access uses cached primitive
segments/indices; no `asSlice`, child lookup allocation or lease calls in loops.
Explicit result materialization gathers selected/sliced input into canonical
base-zero result storage and counts the bytes, once. Export never repairs a slice.

Alternative: normalize every slice or selection immediately. Rejected: hidden
compaction, extra copies and loss of parent/child row domains.

### D3. Reuse and publication authority cover descendants

Extend allocation, adopt/retain, close, reset, pool borrowing, generation guards,
resident-byte accounting and escaped-authority detection recursively. Pooled
child shells must fail after their borrow generation changes. A retained child
slice or publication discards its whole owning slot on return; closing the slot
owners defers physical release until foreign authority ends.

Use bounded preallocated traversal scratch and schema-node arrays created at
setup. Child stores grow geometrically under the same query governor/database
EXECUTION pool. Warmed stable-shape batches allocate no native buffer, Arena or
heap array; fresh generation-checked shells have a measured constant per schema
node. Retention ceilings include all descendant bytes. Oversized batches must not
permanently inflate the pool. Do not add per-row recursion, locks or dispatch.

Alternative: track only parent leases. Rejected: permits reuse while a child is
still visible to another consumer.

### D4. Shared stored-row operations and complete key schemas

Extend `ValueForm` with LIST, FIXED_LIST, STRUCT, DENSE_UNION. Add structural
operations under `function.row` (one concrete owner such as `NestedValues`) for
geometry, append, range/gather copy, equality, hash and lexicographic comparison.
Metadata can recurse at setup; data traversal uses an explicit primitive stack
bounded by the contract depth. Resolve node operations once per schema, dispatch
once per node/batch, and retain existing scalar `*Values` leaf operations. Hash
and comparison work calls existing `HashDefinitions`, `ComparisonDefinitions`,
`OrderKeyDefinitions` and combine; no second leaf implementation or nested scalar
expression backend is introduced.

Add immutable schema metadata (for example `KeyShape`) combining LogicalType,
VectorLayout, scalar/composite KeyType and child shapes. Extend the one admission
boundary in `KeyType`; pass complete shapes to HashTable, vector hash/equality and
flat-position hash paths. Update callers together, rather than maintaining a
legacy nested path based on PhysicalTypeId alone. Physical IDs still map scalar
leaves; nested admission checks descendants and complete schema before allocation.
Reject graph semantic types and unsupported leaves. Empty STRUCT storage is valid,
but empty STRUCT hash keys are rejected before allocation because the pinned
native hash implementation assumes a first field. Union and nested structs with
unsupported hash leaves are similarly rejected. Comparison admission is separate
from hash admission: for this tranche orderable leaves remain BOOL, INT64, DATE
and STRING, while hash/equality retain all currently admitted scalar leaves.

Lists/arrays: length-sensitive equality; fold element hashes from HASH_NULL.
Struct: declaration-order equality and first-field hash followed by combine.
MAP structural keys follow the underlying ordered list, not an unordered map.
Union: project dense storage logically to the native UINT16 tag followed by all
members, with inactive members treated as null; fold and compare that logical
sequence. Preserve top-level NullKeys policy and HASH_NULL for null key values.
Nested comparison orders null after valid values and uses lexicographic order,
with shorter common-prefix lists first. Do not derive equality from comparator
zero: existing floating NaN equality must remain IEEE equality.

`RowBuffer` remains a materialization owner using the same forms and shared
operations, not another exposed execution hierarchy. Fixed nested parent metadata
and fixed-size descendants join the hash chunk's single allocation. Variable
child stores have separate governed owners. Store their data as Arrow-compatible
buffers, not per-value references. Preserve existing scalar stored bytes. Copy
metrics include descendant validity, offsets, tags and payload bytes actually
copied. `TableColumnGather`, joins, aggregate scan/merge and result collection
call these operations rather than writing independent nested loops. Existing
aggregate-function type admission stays unchanged; merely adding enum arms must
not admit nested MIN/MAX or SUM.

Alternative: encode each nested value into an opaque byte string. Rejected: not
Arrow-compatible, duplicates semantic ordering, and forces conversion at export.

### D5. Sort payloads, not nested SQL order keys

Extend SortRun/OrderBySink/OrderByScan and top-k payload gathering through D4.
Existing OrderKeys admission and encoded bytes for BOOL/INT64/DATE/STRING stay
unchanged. Preserve unflat payload groups and multiplicity and release nested
child stores when reductions or cancellation discard their storage. Low-level
structural comparison is available for later work without inventing a nested
memcomparable order-key encoding in this change.

### D6. Recursive result schema and export descriptors

Carry complete `LogicalType` metadata to internal result construction, replacing
ID-only schema transport where needed in ResultStream/QueryResult/ArrowExport and
updating callers. Keep binder type-support checks unchanged. Export needs the
actual child schema; the unparameterized `mapping(LogicalTypeId)` helper alone
cannot represent it. Nested LIST exports `+l`; ARRAY `+w:<size>`; STRUCT `+s`;
UNION `+ud:0,1,...`. Structural MAP is tested as its underlying list/struct form;
semantic `+m` mapping remains with 112. Existing scalar leaf export mappings stay
as specified, including large_utf8 in stored result columns and Boolean packing.

Generalize `ResultBatch.PublishedColumn` and `ResultStreamReader.Column` with
schema-sized ordered child descriptors, node lengths and bounded buffer ranges.
These are publication metadata, not a second owner model. Recursively emit
ArrowFieldNode and buffer lists in schema preorder (parent buffers before child
buffers). Union nodes have null count zero and no validity buffer. Reuse traversal
and list capacity after setup; no row-dependent wrappers or arrays.

Retain every published descendant transactionally through the existing
ResultHolder/ExportedResult path. All producer-owned schemas, child structs,
strings and private data remain owned until release; never retain consumer
addresses. Failure before handoff closes every partial retain and reports no
copy. Child/parent release, live-export counts and CLIENT_RESULTS accounting
follow existing Arrow C Data ownership. Keep the common `ArrowVectorView` scalar
publication contract; only extend its nested functionality if needed as an IPC
adapter, without silently widening its existing slice restrictions.

Alternative: export through newly allocated Arrow field vectors filled cell by
cell. Rejected: violates zero-copy and per-value allocation. Wrapper vectors at
the explicit export or IPC boundary may borrow existing buffers.

### D7. Test construction and IPC verification

Extend test-only InMemoryColumn freeze/write and InMemoryTables column builders
to use full LogicalType metadata. Accept Java lists/arrays and ordered field
values only at builder time, then freeze them to primitive SoA/offset/validity
storage. Release original object inputs. Scan through production vectors and D4
copy operations. Use direct source/operator tests for nested values; the SQL
binder must continue rejecting nested properties. Never add native semantic
captures or native binaries to check.

Exercise Arrow IPC using Arrow Java's pinned writer/reader over the same
publication descriptors, including empty children, null parents, null union
members and nontrivial nesting. IPC I/O is allowed to serialize bytes; the
zero-copy assertion is for adapting buffers to Arrow before writing. Verify
schema, node counts, buffer kinds and values after reading. This is format
readiness only, not a spill manager or a promise that future spill orchestration
requires no work.

## Risks / Trade-offs

- Child counts can greatly exceed parent capacity → checked sizing and explicit
  governed growth; denial tests after each descendant acquisition.
- Union logical metadata differs from execution → keep explicit shape mapping and
  test tag/member semantics independently of native declaration decoding.
- Hash-table/row buffer scalar byte contracts are mature → retain their golden
  byte and allocation tests, add composite cases, and update exhaustive dispatch
  pins without weakening the architecture gate.
- Arrow Java wrapper setup may allocate → distinguish setup from warmed batches;
  measure schema-node shell constants with ThreadMXBean, and test native counters.
- Internal nested export is broader than SQL support → support metadata names the
  structural foundation; no Types support level or A0 SQL-type claim is raised.

## Validation

Each task group lands its tests. Run focused common/function/processor/main and
storage-fixture tests first, bridge stress tests including subprocess shutdown,
then `./gradlew check`, `make python-test`, and `openspec validate
108-add-nested-value-vectors --strict`. Regenerate support-matrix/build-manifest
using existing make targets after updating registry scopes. No performance win is
claimed; ThreadMXBean and memory/copy counters establish allocation and lifetime
correctness. No JMH conclusion is required for this structural change.

## Implementation Decisions

Recorded during implementation on 2026-11-04.

- **Vector metadata.** `VectorLayout` caches depth, node count and hash. Union type IDs are
  implicit (`0..n-1`); the explicit-ID factory only validates them. A nested factory rejects an
  unsupported descendant with the stable `LBJ-common-nested-vectors` diagnostic. A depth beyond
  `Limits.MAX_NESTING_DEPTH` or an invalid name, size or member count fails with
  `IllegalArgumentException`. Nested physical type IDs still map to unsupported layouts, and
  `NestedVectors.layoutOf(LogicalType)` is the only mapping from complete types.
- **Child domains.** Child vectors carry no `DataChunkState`. Struct children follow the
  parent's base and count, and a fixed-list child follows them scaled by the list size. List
  children and union members are independent child domains: their capacity may be zero, and
  `ValueVector.ensureChildCapacity` grows them geometrically in place (copies counted as
  `GROW`). A materialized store is a parentless child-domain vector. It grows through
  `ensureDomainCapacity` and is released with `closeAndReleaseStorage`.
- **Validation.** Read views validate list offsets (nonnegative, monotonic, at most the child
  count) and union rows (declared ID, offset inside the member, strictly increasing within the
  member) once per batch. Write views check only storage coverage. A union validation scratch
  of one `int` per member is allocated with the vector. Adoption validates every entry of the
  capacity.
- **Shell allowance.** `DataChunkPool.borrowShellBudgetBytes(List<VectorLayout>)` documents
  the per-batch allowance as 288 bytes, plus 320 bytes per schema node (every child vector
  shell and its view shells count like a top-level vector), plus 32 bytes per nested parent
  node for the child view shells its views prepare. No arrays are allocated per batch. It was
  measured with
  `-XX:-DoEscapeAnalysis` on a list-of-struct plus union-of-fixed-list shape.
- **Shared operations.** `function.row.NestedValues` is the one structural owner. It expands
  selected parent rows top-down per schema node into reusable primitive scratch. It copies
  leaves through the existing `*Values` owners, hashes through `KeyHashing.hashInto` and
  `HashDefinitions.combine`, and resolves equality and comparison through
  `ComparisonDefinitions`, folding results bottom-up. No Java recursion runs per value. Copies
  write canonical base-zero Arrow storage. Nested stores bit-pack Booleans and use int32 UTF-8
  offsets inside nested children.
- **Null hashing.** A null value at any nesting level, including a null struct, hashes to
  `HASH_NULL`. Native `computeStructVecHash` does not test parent nulls; Ladybug4j does, to keep
  hashing consistent with nested equality, where two nulls are equal. A dense union whose active
  value is null is null.
- **Row buffers.** A nested `RowBuffer` column keeps its parent validity in the column
  validity buffer and its value tree in one nested store. In a hash-table chunk, the store's
  fixed-size buffers (offsets, type IDs and validity of the root and of every struct field and
  fixed-list child) are borrowed members of the chunk's single allocation
  (`ValueVector.chunkTreeBytes` and `allocateChunkTree`). Only list children, union members and
  UTF-8 data regions have owners of their own, and they grow under the same governor.
- **Views and scratch.** A view's layout and union flag live in the vector's null-tracking
  state, so a scalar `VectorView` shell keeps its pre-nested size. A nested vector owns one
  child-view array that each new view refills: no heap array is allocated per batch, and the
  child views of a view stay valid until the next view of the same vector. Pool borrow shells
  reuse their slot's child containers and refill them with fresh generation-checked child
  shells, so an acquisition allocates no array. Nested copies
  write target segments directly, without view objects. `NestedValues` takes a governor: it
  reserves every scratch growth beyond its initial schema-sized arrays before allocating, and
  returns the reservation on `close()`.
- **Schema identity.** Hash, equality and comparison entry points take each operand's complete
  `KeyShape` and reject any shape other than the admitted one, so layouts that coincide
  physically but differ in logical type (for example `LIST(DATE)` and `LIST(INT32)`) never
  compare as the same key.
- **Publication.** `common.vector.NestedPublication` retains a canonical vector tree for
  export and IPC. It requires every node at base zero and validates the whole tree as a read
  view first, so list offsets and union rows must lie inside their published child ranges. It
  clears recursive validity tails and releases or transfers every retain exactly once.
  `NestedArrowVectors` maps fields from complete logical types through the contract Arrow
  formats. Its retains close exactly once, when the last foreign Arrow view is released, even
  if that happens after `close()` and on another thread.
