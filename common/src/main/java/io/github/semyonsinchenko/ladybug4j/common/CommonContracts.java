package io.github.semyonsinchenko.ladybug4j.common;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code common} contract catalog: exactly one support entry for every public contract type of
 * this module. Public support infrastructure is itself covered by the catalog.
 */
public final class CommonContracts {

  /** Support status metadata; the meanings are fixed. */
  public static final SupportEntry SUPPORT_STATUS =
      implemented(
          "common",
          "SupportStatus",
          "LBJ-common-support-status",
          Set.of(),
          "JVM support metadata; statuses carry no native numeric encoding");

  /** State ownership classifications. */
  public static final SupportEntry STATE_OWNERSHIP =
      implemented(
          "common",
          "StateOwnership",
          "LBJ-common-state-ownership",
          Set.of(),
          "JVM support metadata; classifications carry no native numeric encoding");

  /** Per-contract support and ownership metadata record. */
  public static final SupportEntry SUPPORT_ENTRY =
      implemented(
          "common",
          "SupportEntry",
          "LBJ-common-support-entry",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "JVM metadata records; scope claims are carried per entry");

  /** Validated, deterministically ordered aggregation of support entries. */
  public static final SupportEntry SUPPORT_REGISTRY =
      implemented(
          "common",
          "SupportRegistry",
          "LBJ-common-support-registry",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "in-memory aggregation of catalog entries; no persistence");

  /** The single stable unsupported-feature error type. */
  public static final SupportEntry UNSUPPORTED_FEATURE_EXCEPTION =
      implemented(
          "common",
          "UnsupportedFeatureException",
          "LBJ-common-unsupported-feature-exception",
          Set.of(),
          "one stable error type for every unsupported public path");

  /** Side-effect-free rejection helper for placeholder paths. */
  public static final SupportEntry PLACEHOLDER =
      implemented(
          "common",
          "Placeholder",
          "LBJ-common-placeholder",
          Set.of(),
          "raises UnsupportedFeatureException without allocation, file access, or publication");

  /** Internal graph entity identifier with the native AoS encoding. */
  public static final SupportEntry INTERNAL_ID =
      implemented(
          "common",
          "InternalId",
          "LBJ-common-internal-id",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 AoS encoding: little-endian uint64 offset, then uint64 tableId");

  /** Explicit stable-code contract for boundary-crossing enums. */
  public static final SupportEntry STABLE_CODE =
      implemented(
          "common",
          "StableCode",
          "LBJ-common-stable-code",
          Set.of(),
          "explicit stable names/codes; never Java or Arrow ordinals");

  /** Declaration-order-independent lookup by stable code or name. */
  public static final SupportEntry STABLE_CODES =
      implemented(
          "common",
          "StableCodes",
          "LBJ-common-stable-codes",
          Set.of(),
          "lookups scan declared explicit values only");

  /** The human-owned contract type tables. */
  public static final SupportEntry TYPES =
      implemented(
          "common",
          "Types",
          "LBJ-common-types",
          Set.of(),
          "v0.22.1 LogicalTypeID and PhysicalTypeID codes, names, physical mapping, fixed widths, "
              + "Arrow formats, and the Ladybug4j support class of every logical type");

  /** The human-owned native format table. */
  public static final SupportEntry NATIVE_FORMAT =
      implemented(
          "common",
          "NativeFormat",
          "LBJ-common-native-format",
          Set.of(),
          "v0.22.1 storage version 49 format constants, platform, byte order, mask polarity, "
              + "hash constants, and the codec, index type, and capability level tables");

  /** The human-owned engine limits table. */
  public static final SupportEntry LIMITS =
      implemented(
          "common",
          "Limits",
          "LBJ-common-limits",
          Set.of(),
          "engine-wide default vector capacity, memory limits, pool shares, and timeouts");

  /** Lookups and native predicates over the contract type tables. */
  public static final SupportEntry LOGICAL_TYPE_UTILS =
      implemented(
          "common",
          "LogicalTypeUtils",
          "LBJ-common-logical-type-utils",
          Set.of(),
          "by-code lookups, diagnostic names, isNested, isNumerical, and getAllValidLogicTypeIDs "
              + "order");

  /** Logical types with their native extra type information. */
  public static final SupportEntry LOGICAL_TYPE =
      implemented(
          "common",
          "LogicalType",
          "LBJ-common-logical-type",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 logical types with native extra type info: decimal precision and scale, list and"
              + " map children, array child and size, and struct, union, node, and rel fields, with"
              + " maps and unions in native layout; structural identity with cached hashes, native"
              + " type names, and physical types from the contract, decimals by precision;"
              + " expression types NODE, REL, RECURSIVE_REL, INTERNAL_ID, the integers INT64,"
              + " INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, SERIAL, INT128 and UINT128,"
              + " DECIMAL, DOUBLE, FLOAT, STRING, DATE, TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS,"
              + " TIMESTAMP_NS, TIMESTAMP_TZ, INTERVAL, BOOL, BLOB, UUID and JSON, and LIST, ARRAY,"
              + " STRUCT, MAP and UNION types whose every descendant is one of them, where a NODE"
              + " or REL must be a complete top-level value, the element of a top-level graph list,"
              + " or the element of a path's list, and a RECURSIVE_REL a complete top-level path;"
              + " other parameterized types are declarations only");

  /** The one 128-bit integer word library. */
  public static final SupportEntry INT128_MATH =
      implemented(
          "common",
          "Int128Math",
          "LBJ-common-int128-math",
          Set.of(),
          "allocation-free signed and unsigned 128-bit comparison, exact comparison of"
              + " scaled signed and unsigned values, checked addition,"
              + " subtraction and multiplication, division and remainder over two 64-bit words,"
              + " powers of ten up to 10^38, and native integer and decimal text");

  /** The one INTERVAL value library. */
  public static final SupportEntry INTERVAL_MATH =
      implemented(
          "common",
          "IntervalMath",
          "LBJ-common-interval-math",
          Set.of(),
          "allocation-free INTERVAL steps over two 64-bit words: the normalized key, comparison,"
              + " canonical spelling, checked field-wise addition, subtraction, multiplication and"
              + " division, and the DATE and TIMESTAMP steps");

  /** The one calendar library of the temporal functions. */
  public static final SupportEntry TEMPORAL_MATH =
      implemented(
          "common",
          "TemporalMath",
          "LBJ-common-temporal-math",
          Set.of(),
          "allocation-free proleptic Gregorian calendar steps: Spark 4.0.1 date parts and"
              + " truncation units, plus decade, century and millennium, epoch conversions,"
              + " interval construction, epoch-anchored buckets, instant steps in a zone, Spark's"
              + " months between, weekday names, and timestamps built from fields");

  /** Session time zones as handles. */
  public static final SupportEntry TIME_ZONES =
      implemented(
          "common",
          "TimeZones",
          "LBJ-common-time-zones",
          Set.of(),
          "UTC offsets of a region or fixed zone without allocation per value, exact for every"
              + " instant through a 400-year cycle of the zone's recurring rules; a value in a"
              + " daylight-saving gap or overlap takes the offset before the transition; zone"
              + " names read from row values are looked up without allocation");

  /** The one shared serialized native logical-type vocabulary. */
  public static final SupportEntry SERIALIZED_LOGICAL_TYPE =
      implemented(
          "common",
          "SerializedLogicalType",
          "LBJ-common-serialized-logical-type",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 LogicalType::serialize identity plus bounded extra-type-info grammar; "
              + "fixture-backed INT64 and STRING values decode while other valid types stay "
              + "typed opaque; shared by the WAL and catalog readers");

  /** Bounded little-endian reader with the version-49 primitive encodings. */
  public static final SupportEntry FORMAT_READER =
      implemented(
          "common",
          "FormatReader",
          "LBJ-common-format-reader",
          Set.of(StateOwnership.BATCH_LOCAL),
          "v0.22.1 storage-version-49 primitive serialization: raw little-endian fields, "
              + "uint64-length UTF-8 strings, bounded uint64-count vectors, one-byte optional "
              + "isNull flags, one-byte enumeration tags, and int128/uuid halves");

  /** Malformed native-format input diagnostic. */
  public static final SupportEntry FORMAT_EXCEPTION =
      implemented(
          "common",
          "FormatException",
          "LBJ-common-format-exception",
          Set.of(),
          "stable invalid-format diagnostic for truncated, oversized, or mistyped input");

  /** Supported-native-format mismatch diagnostic. */
  public static final SupportEntry UNSUPPORTED_FORMAT_EXCEPTION =
      implemented(
          "common",
          "UnsupportedFormatException",
          "LBJ-common-unsupported-format-exception",
          Set.of(),
          "stable diagnostic for well-formed input outside the supported version-49 format");

  /** Java-side system representation of native int128_t. */
  public static final SupportEntry INT128 =
      implemented(
          "common",
          "Int128",
          "LBJ-common-int128",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 int128_t halves: little-endian uint64 low, then little-endian int64 high");

  /** The shared little-endian unaligned value layouts. */
  public static final SupportEntry NATIVE_LAYOUTS =
      implemented(
          "common",
          "NativeLayouts",
          "LBJ-common-native-layouts",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "little-endian unaligned short, int, long, float, and double layouts derived from the "
              + "contract byte order");

  /** Java-side value of native uuid with the pinned rendering. */
  public static final SupportEntry NATIVE_UUID =
      implemented(
          "common",
          "NativeUuid",
          "LBJ-common-native-uuid",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 uuid: int128 storage with the sign-bit-flipped 8-4-4-4-12 rendering");

  /** The single platform gate for native-file access. */
  public static final SupportEntry PLATFORM_SUPPORT =
      implemented(
          "common",
          "PlatformSupport",
          "LBJ-common-platform-support",
          Set.of(),
          "little-endian x86-64 Linux/POSIX; checked before any native file is opened");

  /** Stable unsupported-host-platform diagnostic. */
  public static final SupportEntry UNSUPPORTED_PLATFORM_EXCEPTION =
      implemented(
          "common",
          "UnsupportedPlatformException",
          "LBJ-common-unsupported-platform-exception",
          Set.of(),
          "stable diagnostic naming the unmet platform requirement");

  /** Immutable, validated physical-layout metadata of a value vector. */
  public static final SupportEntry VECTOR_LAYOUT =
      implemented(
          "common",
          "VectorLayout",
          "LBJ-common-vector-layout",
          Set.of(),
          "bit-packed Boolean, checked fixed width, int32-offset UTF-8, and named internal-ID"
              + " forms, plus the structural Arrow list, fixed-size list, struct, and dense-union"
              + " forms with complete child metadata, validated up to the contract nesting depth"
              + " before allocation; extension forms are explicit metadata that reject before"
              + " allocation");

  /** Stateless Arrow-polarity validity utility. */
  public static final SupportEntry VALIDITY =
      implemented(
          "common",
          "Validity",
          "LBJ-common-validity",
          Set.of(),
          "LSB-first bit access, word-at-a-time range fill/copy, native-null inversion (with "
              + "tail zeroing for decoders), and publication-tail clearing over Arrow-polarity "
              + "validity bitmaps");

  /** Governed native scratch allocation for reusable off-heap state outside vectors. */
  public static final SupportEntry SCRATCH_BUFFERS =
      implemented(
          "common",
          "ScratchBuffers",
          "LBJ-common-scratch-buffers",
          Set.of(),
          "zeroed governor-admitted scratch owners through the shared vector allocator, for "
              + "storage page frames and decode scratch");

  /** The growth rule of worker-local heap scratch sized to the rows served. */
  public static final SupportEntry HEAP_SCRATCH =
      implemented(
          "common",
          "HeapScratch",
          "LBJ-common-heap-scratch",
          Set.of(),
          "worker-local heap scratch that starts empty and grows once per batch to the next power"
              + " of two of the rows served, at least 16 and at most the batch capacity, copying"
              + " the existing prefix");

  /** Stable form values of the ordered selection vocabulary. */
  public static final SupportEntry SELECTION_FORM =
      implemented(
          "common",
          "SelectionForm",
          "LBJ-common-selection-form",
          Set.of(),
          "explicit stable codes ALL/INDEXED/BITMASK; declaration order never changes identity");

  /** Column/buffer-view contract of the single runtime hierarchy. */
  public static final SupportEntry VALUE_VECTOR =
      implemented(
          "common",
          "ValueVector",
          "LBJ-common-value-vector",
          Set.of(StateOwnership.BATCH_LOCAL),
          "fixed-width, bit-packed Boolean, UTF-8, and internal-ID layouts over Arrow-compatible "
              + "buffers, and nested list, fixed-size list, struct, and dense-union vectors with "
              + "ordered child vectors, independent list and union child domains, an "
              + "execution-only dense-union parent validity bitmap (a null union row references a "
              + "null member-zero value), batch-validated offsets and union rows, zero-copy "
              + "slices, recursive lifetime and pool reuse; extension layouts are rejected");

  /** Checked writable-region token enforcing one writer per vector unless ranges are disjoint. */
  public static final SupportEntry WRITABLE_REGION =
      implemented(
          "common",
          "WritableRegion",
          "LBJ-common-writable-region",
          Set.of(StateOwnership.WORKER_LOCAL),
          "checked single-writer token over one ValueVector window; overlapping live tokens are "
              + "rejected and disjoint ranges must be declared explicitly; the token is a checked "
              + "discipline and vector setters do not enforce it");

  /**
   * The structural mapping from complete logical types to nested execution layouts and the stable
   * rejection path for layouts execution cannot hold. Partial because graph value types and
   * extension layouts have no execution layout.
   */
  public static final SupportEntry NESTED_VECTORS =
      partial(
          "common",
          "NestedVectors",
          "LBJ-common-nested-vectors",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "structural execution layouts of complete LIST, ARRAY, STRUCT, MAP (as a list of"
              + " KEY/VALUE structs), and UNION (as a dense union of its members, with an"
              + " execution-only parent validity bitmap) types, leaving native type declarations"
              + " unchanged; complete NODE, REL and RECURSIVE_REL values as structs of their"
              + " fields; field-less graph values, extension and unsupported leaf layouts fail"
              + " with the stable diagnostic; queries, the list functions and native node scans"
              + " use every admitted shape's layout");

  /** Recursive support admission of complete types for queries and native storage. */
  public static final SupportEntry TYPE_ADMISSION =
      implemented(
          "common",
          "TypeAdmission",
          "LBJ-common-type-admission",
          Set.of(),
          "one recursive walk over LIST, ARRAY, STRUCT, MAP and UNION: queryable when every"
              + " descendant is one of those containers or a QUERY scalar, storage-readable when"
              + " every descendant is one of them or a QUERY or SCAN scalar; a union's tag field is"
              + " skipped, and empty STRUCTs, unions with no member or more than 128 members,"
              + " nesting deeper than the contract limit, graph, extension, decimal, and"
              + " RESULT-only descendants are never admitted; a top-level NODE or REL is admitted"
              + " only as a complete value, its exact native base fields (_ID, _LABEL; or _SRC,"
              + " _DST, _LABEL, _ID) then property fields that are QUERY or SCAN scalars or"
              + " query-admitted nested types, while a field-less value and a graph type below"
              + " any other type are rejected; a readable path names the first rejection");

  /** The recursive zero-copy publication boundary of a canonical vector tree. */
  public static final SupportEntry NESTED_PUBLICATION =
      implemented(
          "common",
          "NestedPublication",
          "LBJ-common-nested-publication",
          Set.of(StateOwnership.BATCH_LOCAL),
          "transactional publication retains of every buffer of a canonical base-zero vector"
              + " tree in Arrow schema preorder and C Data buffer order, with bounded ranges,"
              + " recursive validity tails, and exact-once release or transfer; slices and"
              + " selections must be materialized first");

  /** Ordered-selection contract of the single runtime hierarchy. */
  public static final SupportEntry SELECTION_VECTOR =
      implemented(
          "common",
          "SelectionVector",
          "LBJ-common-selection-vector",
          Set.of(StateOwnership.BATCH_LOCAL),
          "contiguous ALL, ordered INDEXED, and ascending BITMASK forms over off-heap metadata");

  /** One-batch and row/factorization-domain contract of the single runtime hierarchy. */
  public static final SupportEntry DATA_CHUNK =
      implemented(
          "common",
          "DataChunk",
          "LBJ-common-data-chunk",
          Set.of(StateOwnership.BATCH_LOCAL),
          "one-batch container over shared DataChunkState with ordered ValueVectors; positive "
              + "checked capacities, the execution vector capacity for execution chunks");

  /** Shared per-chunk factorization-domain state. */
  public static final SupportEntry DATA_CHUNK_STATE =
      implemented(
          "common",
          "DataChunkState",
          "LBJ-common-data-chunk-state",
          Set.of(StateOwnership.BATCH_LOCAL),
          "one shared selection, row-domain count, capacity, flat/unflat and single-value state, "
              + "and packed parent/child slices per batch");

  /** Packed parent/child slice state of one output batch. */
  public static final SupportEntry PACKED_CHILD_SLICES =
      implemented(
          "common",
          "PackedChildSlices",
          "LBJ-common-packed-child-slices",
          Set.of(StateOwnership.BATCH_LOCAL),
          "owned ordered parent-position buffer plus an owned off-heap int64 prefix-offset "
              + "buffer per batch, independent of the output selection; synchronous batch state "
              + "closed by reset or chunk close");

  /** Sealed auxiliary-storage view roles. */
  public static final SupportEntry AUXILIARY_BUFFER =
      implemented(
          "common",
          "AuxiliaryBuffer",
          "LBJ-common-auxiliary-buffer",
          Set.of(StateOwnership.BATCH_LOCAL),
          "UTF-8 cursor/data and named internal-ID component views over batch-local buffers");

  /** Bounded per-worker/per-pipeline pool of reusable chunk slots. */
  public static final SupportEntry DATA_CHUNK_POOL =
      implemented(
          "common",
          "DataChunkPool",
          "LBJ-common-data-chunk-pool",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "bounded chunk-slot reuse: generation-guarded acquisition, governor-admitted builds, "
              + "retention-ceiling and published-slot discards, and leak diagnostics at close");

  /** Worker- and batch-local borrow handle of one pooled chunk generation. */
  public static final SupportEntry POOLED_BATCH =
      implemented(
          "common",
          "PooledBatch",
          "LBJ-common-pooled-batch",
          Set.of(StateOwnership.WORKER_LOCAL, StateOwnership.BATCH_LOCAL),
          "generation-guarded borrow handle over one pooled chunk slot; markPublished discards the "
              + "slot at close and a double return is rejected");

  /** Stable purpose values recorded for every native allocation. */
  public static final SupportEntry MEMORY_PURPOSE =
      implemented(
          "common",
          "MemoryPurpose",
          "LBJ-common-memory-purpose",
          Set.of(),
          "explicit stable codes; declaration order never changes identity");

  /** Stable scope-role values of the memory lifetime model. */
  public static final SupportEntry SCOPE_ROLE =
      implemented(
          "common",
          "ScopeRole",
          "LBJ-common-scope-role",
          Set.of(),
          "explicit stable codes for query/worker/pool/sink/page-pin/result lifetimes");

  /** Stable copy-reason attribution values. */
  public static final SupportEntry COPY_REASON =
      implemented(
          "common",
          "CopyReason",
          "LBJ-common-copy-reason",
          Set.of(),
          "explicit stable codes DECODE/COMPACT/INTEROP/SPILL/GROW; unattributed copies are "
              + "impossible");

  /** Checked allocation-size arithmetic helpers. */
  public static final SupportEntry MEMORY_SIZES =
      implemented(
          "common",
          "MemorySizes",
          "LBJ-common-memory-sizes",
          Set.of(),
          "checked add/multiply/alignment; overflow fails deterministically before allocation");

  /** Thread-safe native-memory instrumentation with immutable snapshots. */
  public static final SupportEntry MEMORY_METRICS =
      implemented(
          "common",
          "MemoryMetrics",
          "LBJ-common-memory-metrics",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "allocation/retain/release/resize/view/wrapper/pin/pool/conversion/compaction/copy "
              + "counters plus byte gauges; exact after bounded joins");

  /** Hard-limit reserve/release accounting for one execution under the database budget. */
  public static final SupportEntry MEMORY_GOVERNOR =
      implemented(
          "common",
          "MemoryGovernor",
          "LBJ-common-memory-governor",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "reserves the complete aligned target before allocation, first against the query limit"
              + " and then from the database budget through its holder, with an optional floor;"
              + " denial changes no state");

  /** The single memory budget of one database. */
  public static final SupportEntry MEMORY_MANAGER =
      implemented(
          "common",
          "MemoryManager",
          "LBJ-common-memory-manager",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one lock-free database budget with named holders, per-pool accounting, eviction of"
              + " PAGE_CACHE then DERIVED, bounded polling waits, status, and a leak report at"
              + " close; the database page cache is the PAGE_CACHE consumer, the index store's"
              + " rebuilt indexes are the DERIVED consumer, and a successful query's result bytes"
              + " move total-neutrally to a per-result CLIENT_RESULTS holder; with spilling on, a"
              + " denied EXECUTION reservation spills through its query's memory plan before and"
              + " during its bounded wait");

  /** A process-level budget several database budgets draw from. */
  public static final SupportEntry SHARED_MEMORY_BUDGET =
      implemented(
          "common",
          "SharedMemoryBudget",
          "LBJ-common-shared-memory-budget",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "an optional lock-free bound over the budgets of several databases of one process:"
              + " every member reservation also fits it, releases return to it without waiting,"
              + " and an execution reservation short of it evicts other members' page cache and"
              + " derived memory before its bounded wait");

  /** The named pools of the database budget. */
  public static final SupportEntry MEMORY_POOL =
      implemented(
          "common",
          "MemoryPool",
          "LBJ-common-memory-pool",
          Set.of(),
          "PAGE_CACHE, EXECUTION, CLIENT_RESULTS, DERIVED with stable codes and Limits shares;"
              + " evictable pools are capped at their share and never wait");

  /** A consumer of an evictable pool that releases unpinned memory on request. */
  public static final SupportEntry MEMORY_EVICTOR =
      implemented(
          "common",
          "MemoryEvictor",
          "LBJ-common-memory-evictor",
          Set.of(),
          "non-blocking eviction hook for PAGE_CACHE and DERIVED consumers; never releases"
              + " pinned bytes; the database page cache is the PAGE_CACHE consumer and the index"
              + " store, releasing unpinned rebuilt indexes least recently pinned first, is the"
              + " DERIVED consumer");

  /** Immutable snapshot of a database budget. */
  public static final SupportEntry MEMORY_STATUS =
      implemented(
          "common",
          "MemoryStatus",
          "LBJ-common-memory-status",
          Set.of(),
          "budget, effective query limit, per-pool share/current/high-water/eviction/denial/wait"
              + " counters, and current holders, each open result as its own CLIENT_RESULTS"
              + " holder; JVM heap, metaspace, and code cache reported separately, never in the"
              + " budget, with -1 for unknown; taken without blocking");

  /** The one owning abstraction for every production native buffer. */
  public static final SupportEntry MEMORY_OWNER =
      implemented(
          "common",
          "MemoryOwner",
          "LBJ-common-memory-owner",
          Set.of(
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL,
              StateOwnership.BATCH_LOCAL),
          "Arrow-owned allocations: idempotent close, deferred physical release at the final "
              + "lease close, no arbitrary deallocators");

  /** A retained bounded authority over one allocation. */
  public static final SupportEntry BUFFER_LEASE =
      implemented(
          "common",
          "BufferLease",
          "LBJ-common-buffer-lease",
          Set.of(
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL,
              StateOwnership.BATCH_LOCAL),
          "one retained authority per owner retain, publishable into any scope; close invalidates "
              + "handed-out segments then drops the Arrow reference; access after close fails "
              + "deterministically");

  /** Named hierarchical responsibility tracker for owners and leases. */
  public static final SupportEntry MEMORY_SCOPE =
      implemented(
          "common",
          "MemoryScope",
          "LBJ-common-memory-scope",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.WORKER_LOCAL),
          "reverse-order cleanup that closes escaped leases before reporting them, all-or-nothing "
              + "RESULT transfer, leak diagnostics with stable allocation and scope identity");

  /** The sanctioned publication channel from an owner to the Arrow C Data producer. */
  public static final SupportEntry PUBLICATION_RETAIN =
      implemented(
          "common",
          "PublicationRetain",
          "LBJ-common-publication-retain",
          Set.of(StateOwnership.BATCH_LOCAL),
          "one retained native reference whose buffer addresses only the Arrow C Data producer"
              + " writes into exported arrays; the receiver closes the reference exactly once and"
              + " persists neither the buffer nor the address");

  /** One native allocation of the engine's own allocator, reference-counted. */
  public static final SupportEntry NATIVE_BUFFER =
      implemented(
          "common",
          "NativeBuffer",
          "LBJ-common-native-buffer",
          Set.of(StateOwnership.BATCH_LOCAL),
          "64-byte aligned native bytes from the C allocator through FFM, released when the last"
              + " reference closes; the address never leaves the audited memory package");

  /** The engine's native allocator, accounted by the memory manager's pools. */
  public static final SupportEntry NATIVE_ALLOCATOR =
      implemented(
          "common",
          "NativeAllocator",
          "LBJ-common-native-allocator",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "aligned_alloc/free through FFM downcalls with 64-byte alignment, not zeroed, with"
              + " allocated, released and outstanding byte counters");

  /** The Arrow C Data Interface producer over publication retains. */
  public static final SupportEntry ARROW_C_DATA =
      implemented(
          "common",
          "ArrowCData",
          "LBJ-common-arrow-c-data",
          Set.of(StateOwnership.BATCH_LOCAL),
          "ArrowSchema, ArrowArray and ArrowArrayStream written into consumer-allocated structs"
              + " through FFM, with producer-owned children, buffer pointers and private data freed"
              + " only by the release callbacks, which run on any thread and never block");

  /** Deterministic diagnostic for leases that escaped a non-result scope. */
  public static final SupportEntry MEMORY_LEAK_EXCEPTION =
      implemented(
          "common",
          "MemoryLeakException",
          "LBJ-common-memory-leak-exception",
          Set.of(),
          "names the scope and the escaped allocation identifiers; cleanup precedes the report");

  /** Deterministic governor denial for a reservation that would exceed the hard limit. */
  public static final SupportEntry MEMORY_LIMIT_EXCEEDED_EXCEPTION =
      implemented(
          "common",
          "MemoryLimitExceededException",
          "LBJ-common-memory-limit-exceeded-exception",
          Set.of(),
          "typed hard-limit denial from MemoryGovernor.reserve; no governor state changes");

  /** The managed memory error of the database budget. */
  public static final SupportEntry MEMORY_BUDGET_EXCEEDED_EXCEPTION =
      implemented(
          "common",
          "MemoryBudgetExceededException",
          "LBJ-common-memory-budget-exceeded-exception",
          Set.of(),
          "budget denial naming pool, requested bytes, budget, free bytes, waited time, and"
              + " holders; a MemoryLimitExceededException; no budget state changes");

  /** The leak report of a database budget closed with held bytes. */
  public static final SupportEntry MEMORY_BUDGET_LEAK_EXCEPTION =
      implemented(
          "common",
          "MemoryBudgetLeakException",
          "LBJ-common-memory-budget-leak-exception",
          Set.of(),
          "raised by Database.close after every cleanup step, naming each holder with its pool"
              + " and bytes");

  /** Per-execution segment lifetime mode. */
  public static final SupportEntry SEGMENT_LIFETIME_MODE =
      implemented(
          "common",
          "SegmentLifetimeMode",
          "LBJ-common-segment-lifetime-mode",
          Set.of(),
          "per-governor OWNER (shared arena per owner), CHECKED_LEASE (arena per lease),"
              + " EXECUTION_REGION (one shared arena per execution), or RESULT_STREAM_REGION (one"
              + " shared arena per client-result stream epoch) segment scoping");

  /** The memory of one execution in the execution-region lifetime mode. */
  public static final SupportEntry EXECUTION_REGION =
      implemented(
          "common",
          "ExecutionRegion",
          "LBJ-common-execution-region",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one shared arena per execution; zeroed 64-byte-aligned slices bump-allocated from"
              + " per-thread region chunks; closed members stay reserved until the execution ends,"
              + " then the arena closes before the chunks are freed");

  /** The memory of one client-result stream in the result-stream region lifetime mode. */
  public static final SupportEntry RESULT_STREAM_REGION =
      implemented(
          "common",
          "ResultStreamRegion",
          "LBJ-common-result-stream-region",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one shared arena per epoch of a client-result stream; zeroed 64-byte-aligned slices that"
              + " can be published to Arrow exports; a released batch marks its slices closed, an"
              + " epoch retires at its closed-but-unreleased retention cap and closes with its last"
              + " member, and the current epoch closes with the result's holder, each arena before"
              + " its chunks are freed");

  /** Why an execution-region or result-stream allocation used an owner arena instead. */
  public static final SupportEntry REGION_FALLBACK =
      implemented(
          "common",
          "RegionFallback",
          "LBJ-common-region-fallback",
          Set.of(),
          "size threshold, closed-but-unreleased cap (a grown replacement once it would pass the"
              + " cap), or a chunk over the query's or the result's limit; counted per reason");

  /** Why a shared FFM arena was opened; the key of the database-wide arena census. */
  public static final SupportEntry ARENA_REASON =
      implemented(
          "common",
          "ArenaReason",
          "LBJ-common-arena-reason",
          Set.of(),
          "execution region, region exclusion by size, cap, or limit, adopted buffer,"
              + " owner-mode first or grown allocation, checked lease, or a result-stream epoch"
              + " (the first, or one opened at the retention cap); counted opened and closed per"
              + " holder kind and owner purpose in the memory status");

  /** Per-worker allocation credit. */
  public static final SupportEntry WORKER_MEMORY_CREDIT =
      implemented(
          "common",
          "WorkerMemoryCredit",
          "LBJ-common-worker-memory-credit",
          Set.of(StateOwnership.WORKER_LOCAL),
          "bounded per-worker admission credit drawn from the governor in chunks; returned at"
              + " worker scope close and before a denial");

  /** Validated per-batch vector view. */
  public static final SupportEntry VECTOR_VIEW =
      implemented(
          "common",
          "VectorView",
          "LBJ-common-vector-view",
          Set.of(StateOwnership.BATCH_LOCAL),
          "per-batch validated view: closed, generation, and storage checks once; unchecked typed"
              + " row helpers; may-have-nulls flag");

  /** In-place selection writer of one batch state. */
  public static final SupportEntry SELECTION_WRITER =
      implemented(
          "common",
          "SelectionWriter",
          "LBJ-common-selection-writer",
          Set.of(StateOwnership.BATCH_LOCAL),
          "in-place INDEXED/BITMASK refinement into the state's spare scratch; validated publish,"
              + " tail bits cleared, prior selection kept on failure");

  /** Constant-time selection iteration. */
  public static final SupportEntry SELECTION_CURSOR =
      implemented(
          "common",
          "SelectionCursor",
          "LBJ-common-selection-cursor",
          Set.of(StateOwnership.BATCH_LOCAL),
          "reusable amortized constant-time iteration over ALL, INDEXED, and BITMASK selections");

  /** Reusable packed parent/child slice writer. */
  public static final SupportEntry PACKED_SLICE_WRITER =
      implemented(
          "common",
          "PackedSliceWriter",
          "LBJ-common-packed-slice-writer",
          Set.of(StateOwnership.BATCH_LOCAL),
          "validated packed parent/child slice publication into state-owned buffers retained across"
              + " batches");

  /** Explicit counted compaction. */
  public static final SupportEntry COMPACTION =
      implemented(
          "common",
          "Compaction",
          "LBJ-common-compaction",
          Set.of(),
          "explicit counted copy of selected rows into a dense window under CopyReason.COMPACT;"
              + " never implicit");

  /** The spill directory and quota of a database. */
  public static final SupportEntry SPILL_OPTIONS =
      implemented(
          "common",
          "SpillOptions",
          "LBJ-common-spill-options",
          Set.of(),
          "spill directory and non-negative quota; no directory means spilling is off,"
              + " and a quota needs a directory");

  /** The spill root of one open database. */
  public static final SupportEntry SPILL_MANAGER =
      implemented(
          "common",
          "SpillManager",
          "LBJ-common-spill-manager",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "checks or creates the spill directory at open, removes unlocked owner"
              + " directories of ended processes, holds a locked owner directory per database,"
              + " and reserves spill bytes against the quota and the file store's usable space");

  /** The spill files of one execution. */
  public static final SupportEntry SPILL_DIRECTORY =
      implemented(
          "common",
          "SpillDirectory",
          "LBJ-common-spill-directory",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "engine-chosen file names confined to the execution's directory; every file"
              + " deleted and its space returned when the execution ends");

  /** Writes one spill file. */
  public static final SupportEntry SPILL_WRITER =
      implemented(
          "common",
          "SpillWriter",
          "LBJ-common-spill-writer",
          Set.of(StateOwnership.WORKER_LOCAL),
          "uncompressed Arrow IPC stream written from the runs' own segments without an"
              + " intermediate copy, CRC32C per message, space reserved before writing, a"
              + " partial file removed on failure");

  /** Reads spill files back. */
  public static final SupportEntry SPILL_READER =
      implemented(
          "common",
          "SpillReader",
          "LBJ-common-spill-reader",
          Set.of(StateOwnership.WORKER_LOCAL),
          "reads a batch into governed spillable owners after length, buffer, offset,"
              + " validity-tail, null-count and CRC32C checks; a failed check is the spill error");

  /** A finished spill file and its descriptor. */
  public static final SupportEntry SPILL_FILE =
      implemented(
          "common",
          "SpillFile",
          "LBJ-common-spill-file",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "per-batch offsets, lengths, rows and checksums kept in memory as the authority"
              + " for reading; delete returns its space exactly once");

  /** One batch described at the Arrow IPC level. */
  public static final SupportEntry SPILL_BATCH =
      implemented(
          "common",
          "SpillBatch",
          "LBJ-common-spill-batch",
          Set.of(StateOwnership.BATCH_LOCAL),
          "row count, field nodes in schema preorder, and borrowed buffer segments in IPC"
              + " order");

  /** The schema of a spill file, built in the physical forms spill files use. */
  public static final SupportEntry SPILL_SCHEMA =
      implemented(
          "common",
          "SpillSchema",
          "LBJ-common-spill-schema",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "fixed widths, bit-packed Booleans, int64-offset strings, internal IDs and nested"
              + " trees with their validity, each field with its layout in metadata");

  /**
   * Spill forms of canonical value trees: their field nodes and borrowed buffers, and their restore
   * into adopted spillable owners.
   */
  public static final SupportEntry SPILL_VECTORS =
      implemented(
          "common",
          "SpillVectors",
          "LBJ-common-spill-vectors",
          Set.of(StateOwnership.BATCH_LOCAL),
          "every nested form with nulls, a nullable dense union wrapped in a struct with its"
              + " validity; restore validates the tree through adoption");

  /** The managed spill failure. */
  public static final SupportEntry SPILL_EXCEPTION =
      implemented(
          "common",
          "SpillException",
          "LBJ-common-spill-exception",
          Set.of(),
          "quota, disk, validation or file-system failure of a spill, reported as"
              + " LBJ-processor-spill-failed and never as a memory denial");

  /** A spill directory that cannot be used. */
  public static final SupportEntry INVALID_SPILL_OPTIONS_EXCEPTION =
      implemented(
          "common",
          "InvalidSpillOptionsException",
          "LBJ-common-invalid-spill-options-exception",
          Set.of(),
          "raised when the database opens, before any database file is read; the client"
              + " reports it as an invalid argument");

  /** Spillable operator state under a fair grant. */
  public static final SupportEntry SPILLABLE_CONSUMER =
      implemented(
          "common",
          "SpillableConsumer",
          "LBJ-common-spillable-consumer",
          Set.of(StateOwnership.WORKER_LOCAL, StateOwnership.EXECUTION_GLOBAL),
          "open run plus sealed runs; checks entitlement and grant before each batch,"
              + " seals, borrows, or spills its own runs, and never waits");

  /** A sealed piece of consumer state that any thread may spill. */
  public static final SupportEntry SPILLABLE_RUN =
      implemented(
          "common",
          "SpillableRun",
          "LBJ-common-spillable-run",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "in memory with a pin count, spilling, spilled or dropped, changed by"
              + " compare-and-set; a pinned run is never spilled and a run is spilled at most"
              + " once");

  /** The plan-aware memory planner of spillable state. */
  public static final SupportEntry MEMORY_PLANNER =
      implemented(
          "common",
          "MemoryPlanner",
          "LBJ-common-memory-planner",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "max-min fair grants per spillable consumer from measured bytes only (budget"
              + " minus client results, pinned, working and one batch's growth per consumer),"
              + " borrowing with revocation, denied reservations that spill sealed runs on their"
              + " own thread, and a pipeline-start minimum; the grouped aggregate, DISTINCT, the"
              + " full sort and the hash-join build register consumers");

  /** The memory planner's view of one execution. */
  public static final SupportEntry QUERY_MEMORY_PLAN =
      implemented(
          "common",
          "QueryMemoryPlan",
          "LBJ-common-query-memory-plan",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "its consumers, pinned bytes and spill directory; the spill hook of its"
              + " governor; memory classes for the memory status; closed when production ends");

  /** What a denied reservation calls to spill. */
  public static final SupportEntry SPILL_HOOK =
      implemented(
          "common",
          "SpillHook",
          "LBJ-common-spill-hook",
          Set.of(),
          "called by the governor before a limit denial and on every poll of a budget"
              + " wait; frees memory on the calling thread and never reserves");

  private CommonContracts() {}

  /** Every {@code common} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        SUPPORT_STATUS,
        STATE_OWNERSHIP,
        SUPPORT_ENTRY,
        SUPPORT_REGISTRY,
        UNSUPPORTED_FEATURE_EXCEPTION,
        PLACEHOLDER,
        INTERNAL_ID,
        STABLE_CODE,
        STABLE_CODES,
        SERIALIZED_LOGICAL_TYPE,
        TYPES,
        NATIVE_FORMAT,
        LIMITS,
        LOGICAL_TYPE_UTILS,
        LOGICAL_TYPE,
        INT128_MATH,
        INTERVAL_MATH,
        TEMPORAL_MATH,
        TIME_ZONES,
        FORMAT_READER,
        FORMAT_EXCEPTION,
        UNSUPPORTED_FORMAT_EXCEPTION,
        INT128,
        NATIVE_LAYOUTS,
        NATIVE_UUID,
        PLATFORM_SUPPORT,
        UNSUPPORTED_PLATFORM_EXCEPTION,
        VECTOR_LAYOUT,
        VALIDITY,
        SCRATCH_BUFFERS,
        HEAP_SCRATCH,
        SELECTION_FORM,
        VALUE_VECTOR,
        WRITABLE_REGION,
        NESTED_VECTORS,
        TYPE_ADMISSION,
        NESTED_PUBLICATION,
        SELECTION_VECTOR,
        DATA_CHUNK,
        DATA_CHUNK_STATE,
        PACKED_CHILD_SLICES,
        AUXILIARY_BUFFER,
        DATA_CHUNK_POOL,
        POOLED_BATCH,
        MEMORY_PURPOSE,
        SCOPE_ROLE,
        COPY_REASON,
        MEMORY_SIZES,
        MEMORY_METRICS,
        MEMORY_GOVERNOR,
        MEMORY_MANAGER,
        SHARED_MEMORY_BUDGET,
        MEMORY_POOL,
        MEMORY_EVICTOR,
        MEMORY_STATUS,
        MEMORY_OWNER,
        BUFFER_LEASE,
        MEMORY_SCOPE,
        MEMORY_LEAK_EXCEPTION,
        MEMORY_LIMIT_EXCEEDED_EXCEPTION,
        MEMORY_BUDGET_EXCEEDED_EXCEPTION,
        MEMORY_BUDGET_LEAK_EXCEPTION,
        PUBLICATION_RETAIN,
        NATIVE_BUFFER,
        NATIVE_ALLOCATOR,
        ARROW_C_DATA,
        SEGMENT_LIFETIME_MODE,
        EXECUTION_REGION,
        RESULT_STREAM_REGION,
        REGION_FALLBACK,
        ARENA_REASON,
        WORKER_MEMORY_CREDIT,
        VECTOR_VIEW,
        SELECTION_WRITER,
        SELECTION_CURSOR,
        PACKED_SLICE_WRITER,
        COMPACTION,
        SPILL_HOOK,
        SPILL_OPTIONS,
        SPILL_MANAGER,
        SPILL_DIRECTORY,
        SPILL_WRITER,
        SPILL_READER,
        SPILL_FILE,
        SPILL_BATCH,
        SPILL_SCHEMA,
        SPILL_VECTORS,
        SPILL_EXCEPTION,
        INVALID_SPILL_OPTIONS_EXCEPTION,
        SPILLABLE_CONSUMER,
        SPILLABLE_RUN,
        MEMORY_PLANNER,
        QUERY_MEMORY_PLAN);
  }
}
