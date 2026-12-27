package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.List;
import java.util.Set;

/**
 * The {@code storage} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class StorageContracts {

  /**
   * The pending-artifact inspection/open-refusal guard for active WAL, frozen WAL, and shadow
   * siblings.
   */
  public static final SupportEntry PENDING_ARTIFACTS =
      implemented(
          "storage",
          "PendingWalArtifacts",
          "LBJ-storage-pending-artifacts",
          Set.of(),
          "v0.22.1 sibling-path existence check at database page-file open and at every "
              + "read-snapshot acquisition; refuses without mutation with one people-facing "
              + "diagnostic that names every detected artifact path (active WAL, frozen WAL, "
              + "shadow order) and gives the checkpoint remediation (read-write open with Ladybug "
              + "or CHECKPOINT); never advises deleting an artifact; no WAL replay");

  /**
   * The read-snapshot token: proof that the pending-artifact check ran once for one read; required
   * by node scans, relationship scans and degree/count helpers, and index-store open.
   */
  public static final SupportEntry READ_SNAPSHOT =
      implemented(
          "storage",
          "ReadSnapshot",
          "LBJ-storage-read-snapshot",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one read of a storage provider: the token every scan, degree/count helper and index"
              + " lookup receives, released when the read ends; not an MVCC snapshot");

  /** PageFileSnapshot. */
  public static final SupportEntry PAGE_FILE_SNAPSHOT =
      implemented(
          "storage",
          "PageFileSnapshot",
          "LBJ-storage-page-file-snapshot",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "the native provider's read snapshot over one open read-only page file: one"
              + " pending-artifact check per acquisition, identity-checked by every native read"
              + " entry point, and no per-call file-system checks");

  /** StorageProvider. */
  public static final SupportEntry STORAGE_PROVIDER =
      implemented(
          "storage",
          "StorageProvider",
          "LBJ-storage-provider",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the storage-provider extension interface: a named format that opens one database's"
              + " storage read-only; the built-in native provider and plugin providers implement"
              + " it, registered per database and selected by name");

  /** ByteSourceProvider. */
  public static final SupportEntry BYTE_SOURCE_PROVIDER =
      implemented(
          "storage",
          "ByteSourceProvider",
          "LBJ-storage-byte-source-provider",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the byte-source extension interface: where the bytes of a storage location live, by URI"
              + " scheme; reports an object's version, tests existence and opens it read-only; the"
              + " built-in local files and plugin sources implement it, registered per database");

  /** ByteSource. */
  public static final SupportEntry BYTE_SOURCE =
      implemented(
          "storage",
          "ByteSource",
          "LBJ-storage-byte-source",
          Set.of(StateOwnership.DURABLE, StateOwnership.EXECUTION_GLOBAL),
          "the bytes of one storage object opened read-only: size at open, positioned reads into"
              + " caller memory, an optional shared lock; closed once by its opener");

  /** SourceVersion. */
  public static final SupportEntry SOURCE_VERSION =
      implemented(
          "storage",
          "SourceVersion",
          "LBJ-storage-source-version",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "a storage object's version as its byte source reports it (identity, size, modification"
              + " time), compared with the open-time baseline to detect a changed database");

  /** LocalFiles. */
  public static final SupportEntry LOCAL_FILES =
      implemented(
          "storage",
          "LocalFiles",
          "LBJ-storage-local-files",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the built-in byte source of scheme file: local paths read through one read-only"
              + " descriptor each, versioned by file key, size and modification time");

  /** StorageHandle. */
  public static final SupportEntry STORAGE_HANDLE =
      implemented(
          "storage",
          "StorageHandle",
          "LBJ-storage-handle",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one opened database's storage: catalog, node and relationship tables in the engine's"
              + " fixed node-group geometry, reads, index descriptors and a changed-storage check;"
              + " closed once by the database");

  /** StorageContext. */
  public static final SupportEntry STORAGE_CONTEXT =
      implemented(
          "storage",
          "StorageContext",
          "LBJ-storage-context",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "what the engine lends a provider: byte sources by location, and provider memory"
              + " drawn from DERIVED governors the database closes after the handle, in the"
              + " database's memory scope");

  /** ProviderMemory. */
  public static final SupportEntry PROVIDER_MEMORY =
      implemented(
          "storage",
          "ProviderMemory",
          "LBJ-storage-provider-memory",
          Set.of(StateOwnership.WORKER_LOCAL),
          "memory the engine lends a storage provider for one scan, helper, probe context or"
              + " derived holder: zeroed owners under the engine's governor and scope");

  /** NodeOffsetMask. */
  public static final SupportEntry NODE_OFFSET_MASK =
      implemented(
          "storage",
          "NodeOffsetMask",
          "LBJ-storage-node-offset-mask",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "the read side of a semi mask a scan receives: enabled, masked offsets, next and count"
              + " of masked offsets in a range");

  /** IndexProbeContext. */
  public static final SupportEntry INDEX_PROBE_CONTEXT =
      implemented(
          "storage",
          "IndexProbeContext",
          "LBJ-storage-index-probe-context",
          Set.of(StateOwnership.WORKER_LOCAL),
          "a source's worker-local index read context as the engine sees it: truncation,"
              + " counters, reserved bytes, window end and idempotent close");

  /** TemporalWindow. */
  public static final SupportEntry TEMPORAL_WINDOW =
      implemented(
          "storage",
          "TemporalWindow",
          "LBJ-storage-temporal-window",
          Set.of(StateOwnership.WORKER_LOCAL),
          "the read side of a temporal adjacency window an extend scan receives: its bounds and"
              + " whether an adjacency is attached; a provider may ignore it");

  /**
   * Checkpoint detection: the open-time fingerprint of the main file, validated at snapshot
   * acquisition, before root result batches and end-of-stream are published, and before lazily
   * built indexes and statistics are published; a mismatch marks the database stale for good.
   */
  public static final SupportEntry CHECKPOINT_DETECTION =
      implemented(
          "storage",
          "CheckpointFingerprint",
          CheckpointFingerprint.DatabaseChangedException.DIAGNOSTIC,
          Set.of(),
          "every query starts on the checkpointed state of the main file that open recorded"
              + " (its byte source's version: identity, size, modification time; and header page),"
              + " checked once when"
              + " the query starts; without exclusiveReads native writers may open, commit, and"
              + " checkpoint at any time"
              + " and are never blocked: no lock is taken and the checkpoint sidecar lock files are"
              + " never read, so a checkpoint while a query runs can mix states in that query's"
              + " results; with exclusiveReads a running query holds a shared lock on the file,"
              + " which keeps a native writer that starts during it from opening, and the query"
              + " falls back to no lock when a writer already holds one; the first mismatch fails"
              + " that query and every later one until the database is reopened. Open waits until"
              + " the file's last write is at least a racy window old (100 ms, 2 s for"
              + " whole-second modification times), at most one window; a modification time"
              + " further than the window in the future (clock skew) is accepted, so a write"
              + " landing exactly on the skewed timestamp with an unchanged"
              + " header and size stays a residual risk. Optimistic native transaction writes to"
              + " the main file, and the header a native read-write session rewrites when it"
              + " checkpoints on close even without changes, mark the database stale too"
              + " (spurious refusal, never a mixed result). Same-process native liblbug writers"
              + " and network filesystems whose attribute caching hides changes are unsupported");

  /**
   * The node-table read contract that scan and lookup operators are typed against: served read-only
   * from native files by {@link NodeTable}, and from memory by test fixtures. Relationship tables
   * are served through {@link RelTableSource}.
   */
  public static final SupportEntry STORAGE_TABLE =
      implemented(
          "storage",
          "NodeTableSource",
          "LBJ-storage-table",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "read-only node-table and relationship-table storage of clean v0.22.1 files ("
              + CapabilityLevel.F0.publishedName()
              + " "
              + "prerequisites, no pending WAL/shadow artifacts), read through NodeTableSource "
              + "and RelTableSource; index declarations and read-only index-backed lookups are "
              + "delivered through IndexStore");

  /** The relationship-table read contract that the extend operator is typed against. */
  public static final SupportEntry REL_TABLE_SOURCE =
      implemented(
          "storage",
          "RelTableSource",
          "LBJ-storage-rel-table-source",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "identity, endpoints, columns, stored directions, worker-local extend scans, and exact "
              + "degree/count of one inner relationship table; a direction the catalog does not "
              + "store is refused");

  /** The node-scan contract: native batching, whichever source serves it. */
  public static final SupportEntry NODE_TABLE_SCAN =
      implemented(
          "storage",
          "NodeTableScan",
          "LBJ-storage-node-table-scan",
          Set.of(StateOwnership.WORKER_LOCAL),
          "one batch per window of the execution vector capacity of offsets inside a node group,"
              + " holding its visible, semi-masked rows densely in ascending offset order; ranges"
              + " aligned to "
              + NativeFormat.CHUNKED_NODE_GROUP_CAPACITY
              + " offsets and inside one node group;"
              + " pushed predicates are pruning hints; idempotent close");

  /** The extend-scan contract: native packed batching, whichever source serves it. */
  public static final SupportEntry REL_TABLE_SCAN =
      implemented(
          "storage",
          "RelTableScan",
          "LBJ-storage-rel-table-scan",
          Set.of(StateOwnership.WORKER_LOCAL),
          "bound batches served in node-offset order, at most the execution vector capacity of"
              + " visible, neighbor-masked children per batch, never mixing node groups, long "
              + "lists split across batches, a packed-child-slice descriptor per batch, -1 at the "
              + "end of a bound batch; idempotent close");

  /**
   * The node-table scan surface: catalog-backed open with full geometry validation, projected
   * morsel scans, and the synthesized internal-ID column.
   */
  public static final SupportEntry NODE_TABLE =
      implemented(
          "storage",
          "NodeTable",
          "LBJ-storage-node-table",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.WORKER_LOCAL),
          "projected, visibility-aware node-column scans of clean v0.22.1 files: INT64/DATE/BOOL/"
              + "STRING plus other fixed-width bodies under uncompressed, constant, integer "
              + "bit-packing, and boolean bit-packing codecs, FLOAT and DOUBLE under uncompressed, "
              + "constant, and ALP bit for bit, STRING as dictionary chunks of one "
              + "or more segments, each segment with its own dictionary; LIST and ARRAY columns "
              + "whose every descendant is a list, an array, or a decodable scalar decode "
              + "recursively from each segment's size, end-offset, null, and child chunks, with "
              + "every referenced range validated before the morsel is copied, consecutive ranges "
              + "decoded together, other ranges gathered, and canonical int32 offsets; STRUCT, "
              + "MAP and UNION columns, and lists or arrays of them, decode from each segment's "
              + "row-aligned field chunks, clearing field validity under a null struct parent "
              + "recursively; a union's UINT16 tag is validated against the member count before "
              + "any payload write and only active member rows are gathered; a table column whose "
              + "plan holds a union, list, or string validates its whole selection, across runs "
              + "and segments, before it writes any row; every string leaf of "
              + "a nested plan checks its own output domain plus the morsel's combined string-byte "
              + "preflight against the int32 UTF-8 offset limit before any write (a conservative "
              + "limit that can only fail earlier); nested scratch and descendant growth are "
              + "governed and reused, a warmed nested batch allocates only a schema-sized shell "
              + "constant, cancellation is checked between fields, members and child batches, and "
              + "a denied growth or cancellation publishes no row and leaves no pin; no writes, "
              + "local storage, "
              + "transaction-local rows, CSR rows, or index page content; "
              + "IndexStore provides lazy read-only index lookups over the same tables");

  /** Durable node group contract: checkpointed chunked groups of one node-group window. */
  public static final SupportEntry NODE_GROUP =
      implemented(
          "storage",
          "NodeGroup",
          "LBJ-storage-node-group",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "checkpointed REGULAR node groups of v0.22.1 node tables: morsels of at most one vector "
              + "capacity that never cross a chunked-group boundary; CSR-format relationship "
              + "groups are opened by CsrGroup/RelTableData");

  /** The node groups of one node table in native ID order. */
  public static final SupportEntry NODE_GROUP_COLLECTION =
      implemented(
          "storage",
          "NodeGroupCollection",
          "LBJ-storage-node-group-collection",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "ID-ordered checkpointed node groups validated against the declared table cardinality "
              + "and file geometry before any page read");

  /** One checkpointed chunked group and its native scan order. */
  public static final SupportEntry CHUNKED_NODE_GROUP =
      implemented(
          "storage",
          "ChunkedNodeGroup",
          "LBJ-storage-chunked-node-group",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.WORKER_LOCAL),
          "the checkpointed chunked group of each node group (one per group in v0.22.1, holding "
              + "all of its rows split into segments): chunk-level zone-map skip, committed "
              + "visibility, segment-level zone-map drops, semi-mask intersection, then column "
              + "decode into dense morsels of at most one vector capacity");

  /** Durable CSR group contract. */
  public static final SupportEntry CSR_GROUP = CsrGroup.SUPPORT;

  /** Durable relationship-group contract. */
  public static final SupportEntry REL_GROUP = RelGroup.SUPPORT;

  /** The inner relationship-table contract. */
  public static final SupportEntry REL_TABLE = RelTable.SUPPORT;

  /** Persisted directional CSR collection contract. */
  public static final SupportEntry REL_DIRECTION =
      implemented(
          "storage",
          "RelDirection",
          "LBJ-storage-rel-direction",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "native RelDataDirection codes FWD/BWD, bound and neighbor table resolution, and the "
              + "catalog-declared stored direction set");

  /** How an extend scan treats bound IDs it cannot serve. */
  public static final SupportEntry BOUND_CAPTURE =
      implemented(
          "storage",
          "BoundCapture",
          "LBJ-storage-bound-capture",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "STRICT rejects null bound IDs and IDs of other node tables; MATCHING_NON_NULL skips "
              + "them, so an extend captures a whole bound batch once");

  /** The reusable packed relationship-expansion state. */
  public static final SupportEntry REL_TABLE_SCAN_STATE = RelTableScanState.SUPPORT;

  /** Unsupported CSR operation boundary: writes, recursion, indexes, predicates, local rows. */
  public static final SupportEntry CSR_PLACEHOLDERS = CsrPlaceholders.SUPPORT;

  /** Durable compression codec contract. */
  public static final SupportEntry CODEC =
      implemented(
          "storage",
          "Codec",
          "LBJ-storage-codec",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the v0.22.1 codec set: uncompressed, constant, integer bit-packing (fastpfor 32-value "
              + "chunks with frame-of-reference), boolean bit-packing, and ALP for FLOAT and "
              + "DOUBLE columns; other codecs and pairings fail deterministically");

  /** The codec set and its factory. */
  public static final SupportEntry CODECS =
      implemented(
          "storage",
          "Codecs",
          "LBJ-storage-codecs",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "fixture-verified v0.22.1 wire decoders: little-endian uncompressed values, zero-page "
              + "constant segments (a floating minimum read as a double), fastpfor integer "
              + "bit-packing with statistics-derived frame-of-reference, one-bit-per-value boolean "
              + "packing, and ALP over a constant or bit-packed child with exception records "
              + "patched by a merge walk, its metadata validated before any page read");

  /** One pushed constant predicate with its zone-map check. */
  public static final SupportEntry COLUMN_PREDICATE =
      implemented(
          "storage",
          "ColumnPredicate",
          "LBJ-storage-column-predicate",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "typed constant comparisons, null tests, and string equality with native two-valued "
              + "zone-map checks; expression evaluation stays in later stages");

  /** The pushed predicate set of one scanned column. */
  public static final SupportEntry COLUMN_PREDICATE_SET =
      implemented(
          "storage",
          "ColumnPredicateSet",
          "LBJ-storage-column-predicate-set",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "per-column predicate conjunctions driving chunk-level and segment-level zone-map skips");

  /** Scan predicates a node or relationship scan evaluates before decoding the rest. */
  public static final SupportEntry SCAN_ROW_FILTER =
      implemented(
          "storage",
          "ScanRowFilter",
          "LBJ-storage-scan-row-filter",
          Set.of(StateOwnership.WORKER_LOCAL),
          "error-free predicates over projected node and relationship properties, evaluated on the "
              + "predicate columns first; the other projected columns decode only for the rows "
              + "that pass, and the filters above re-apply every predicate");

  /** The rows of a relationship scan predicate stage grouped by served parent. */
  public static final SupportEntry SERVED_PARENT_RUNS =
      implemented(
          "storage",
          "ServedParentRuns",
          "LBJ-storage-served-parent-runs",
          Set.of(StateOwnership.WORKER_LOCAL),
          "the runs of one predicate stage's rows per served parent, for stages over an extend's "
              + "bound-side values");

  /** A string scan predicate stage evaluated on the stored bytes of each value. */
  public static final SupportEntry STRING_RANGE_PREDICATE =
      implemented(
          "storage",
          "StringRangePredicate",
          "LBJ-storage-string-range-predicate",
          Set.of(StateOwnership.WORKER_LOCAL),
          "prefix, suffix, substring, equality and inequality against a string literal, evaluated "
              + "by a node scan on each value's bytes in its pinned dictionary page, without "
              + "copying the values");

  /** The node-offset semi mask a scan intersects with. */
  public static final SupportEntry SEMI_MASK =
      implemented(
          "storage",
          "SemiMask",
          "LBJ-storage-semi-mask",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "native SemiMask contract: mask, maskRange, isMasked, range, enable; the scan applies "
              + "the cheap range pre-check and the final intersection");

  /** Committed visibility from checkpointed version records. */
  public static final SupportEntry COMMITTED_VISIBILITY =
      implemented(
          "storage",
          "CommittedVisibility",
          "LBJ-storage-committed-visibility",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "checkpointed insertion/deletion version records of clean files at the latest committed "
              + "snapshot, including per-slot deletion arrays; transaction-local rows and update "
              + "overlays stay placeholders");

  /** Per-scan decode accounting. */
  public static final SupportEntry SCAN_METRICS =
      implemented(
          "storage",
          "ScanMetrics",
          "LBJ-storage-scan-metrics",
          Set.of(StateOwnership.WORKER_LOCAL),
          "page pins, page-cache hits, and page reads; pages skipped by reason, "
              + "groups and segments skipped, bytes read/decompressed/decoded into scratch/copied "
              + "with reasons, values decoded, rows dropped by visibility, predicates, and "
              + "neighbor masks, parents served, children emitted, and morsels emitted");

  /** The per-worker scan state of one node group. */
  public static final SupportEntry NODE_GROUP_SCAN_STATE =
      implemented(
          "storage",
          "NodeGroupScanState",
          "LBJ-storage-node-group-scan-state",
          Set.of(StateOwnership.WORKER_LOCAL),
          "projected columns opened per chunked group only, pushed predicates, visibility, and "
              + "decode accounting; unprojected columns never resolve codecs or read pages");

  /** The morsel loop of one node-table scan. */
  public static final SupportEntry NODE_TABLE_SCAN_STATE =
      implemented(
          "storage",
          "NodeTableScanState",
          "LBJ-storage-node-table-scan-state",
          Set.of(StateOwnership.WORKER_LOCAL),
          "single-worker morsel iteration across node-group, chunked-group, and vector "
              + "boundaries into dense DataChunks of at most the execution vector"
              + " capacity, inside a read snapshot, over worker-local pins of the database's shared"
              + " page cache (read-only pinned pages, pins returned after every batch) and reusable"
              + " decode scratch; values, validity, internal IDs, and dictionary strings decode"
              + " directly into vector memory with no per-row objects");

  /** Native-shaped read-only index contract: equality/range lookup and mutation placeholders. */
  public static final SupportEntry STORAGE_INDEX =
      implemented(
          "storage",
          "StorageIndex",
          "LBJ-storage-index",
          Set.of(StateOwnership.DURABLE, StateOwnership.EXECUTION_GLOBAL),
          "read-only native-shaped equality/range contract: INT64 (and SERIAL) primary HASH, and"
              + " ART over INT64/DATE/STRING, with insert/delete/update/finalize/checkpoint"
              + " placeholders; no durable index mutation");

  /** The native IndexInfo declaration record. */
  public static final SupportEntry INDEX_INFO =
      implemented(
          "storage",
          "IndexInfo",
          "LBJ-storage-index-info",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 IndexInfo fields: user name, type, table ID, column IDs, physical key-type "
              + "codes, primary and builtin flags; metadata only");

  /** Lookups over the contract index tables. */
  public static final SupportEntry INDEX_CODES =
      implemented(
          "storage",
          "IndexCodes",
          "LBJ-storage-index-codes",
          Set.of(),
          "native IndexConstraintType and IndexDefinitionType codes and builtin index type names "
              + "resolved against the contract tables; unknown codes fail as format errors");

  /** Decoded index storage-info vocabulary. */
  public static final SupportEntry INDEX_STORAGE_INFO =
      implemented(
          "storage",
          "IndexStorageInfo",
          "LBJ-storage-index-storage-info",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "8-byte HASH header-page info, 16-byte ART tree info, and bounded opaque bytes for "
              + "unestablished types; no index page is read");

  /** One named index storage component. */
  public static final SupportEntry INDEX_STORAGE_ENTRY =
      implemented(
          "storage",
          "IndexStorageEntry",
          "LBJ-storage-index-storage-entry",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "native component name, validated PageRange, and logical byte size");

  /** Planning/inspection index descriptor. */
  public static final SupportEntry INDEX_DESCRIPTOR =
      implemented(
          "storage",
          "IndexDescriptor",
          "LBJ-storage-index-descriptor",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "declaration, key type, equality/range capability, storage form/entries, planned and "
              + "effective access mode, rebuild estimate, and unavailable reason");

  /** Honest index access-path vocabulary. */
  public static final SupportEntry INDEX_ACCESS_MODE =
      implemented(
          "storage",
          "IndexAccessMode",
          "LBJ-storage-index-access-mode",
          Set.of(),
          "NATIVE, REBUILT, or SCAN disclosure; a native claim requires validated native pages");

  /** The native HyperLogLog distinct-value estimate of one persisted column. */
  public static final SupportEntry HYPER_LOG_LOG =
      implemented(
          "storage",
          "HyperLogLog",
          "LBJ-storage-hyper-log-log",
          Set.of(),
          "exact port of the v0.22.1 HyperLogLog count() over 64 persisted one-byte registers "
              + "(P=6, Redis tau/sigma, round half away from zero); validates register count and "
              + "range and names the table and column on failure; saturates where native is "
              + "undefined");

  /** Native planner degree statistics of one relationship direction. */
  public static final SupportEntry REL_DIRECTION_STATISTICS =
      implemented(
          "storage",
          "RelDirectionStatistics",
          "LBJ-storage-rel-direction-statistics",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "rows, active bound nodes, maximum degree, and unique bound keys of one stored "
              + "direction from batched CSR header decode (header pages only when visibility "
              + "tracks no hidden row), committed visibility otherwise; no per-node allocation, "
              + "a cancellation check per node group, and no lease or buffer after return");

  /** Degree moments of one node table over its stored relationship directions. */
  public static final SupportEntry NODE_DEGREE_MOMENTS =
      implemented(
          "storage",
          "NodeDegreeMoments",
          "LBJ-storage-node-degree-moments",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "per stored direction bound to a node table the degree sum, and per direction pair "
              + "the sum over nodes of the degree product, from one node-group-aligned pass over "
              + "batched CSR headers (committed visibility where a group hides rows); no per-node "
              + "allocation, a cancellation check per node group, and no lease or buffer after "
              + "return");

  /** Native planner node-table statistics and primary-key availability. */
  public static final SupportEntry PLANNER_TABLE_STATISTICS =
      implemented(
          "storage",
          "PlannerTableStatistics",
          "LBJ-storage-planner-table-statistics",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "persisted node-table cardinality, per-column HyperLogLog distinct-value estimates "
              + "(none for a column without registers), column-count validation, and the "
              + "primary-key access mode (loaded, else planned) with the SCAN reason, read "
              + "from decoded metadata and index descriptors without loading or rebuilding an "
              + "index");

  /** The owning lazy index store. */
  public static final SupportEntry INDEX_STORE =
      implemented(
          "storage",
          "IndexStore",
          "LBJ-storage-index-store",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "zero-index-page open, one lazy slot per declaration, native or rebuilt first-use "
              + "load with a bounded wait for concurrent loaders, lookups that fail with the "
              + "stable diagnostic (never a miss) on SCAN fallbacks, idempotent close, and a "
              + "process-local rebuild cache held off-heap in DERIVED, pinned per read window, "
              + "evicted when unpinned, and rebuilt on next use");

  /** A rebuilt time-ordered adjacency of one relationship direction and property. */
  public static final SupportEntry TEMPORAL_ADJACENCY =
      implemented(
          "storage",
          "TemporalAdjacency",
          "LBJ-storage-temporal-adjacency",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "per bound node, the committed edges of one stored direction sorted by (value, native "
              + "position) over an INT64, INT32, DATE or timestamp property, nulls last, as "
              + "off-heap values, positions and node offsets (16 bytes per edge, 8 per node), "
              + "with a per-node range search returning native positions in ascending order");

  /** The inclusive physical-value window of a range-bounded extend. */
  public static final SupportEntry TEMPORAL_ADJACENCY_BOUNDS =
      implemented(
          "storage",
          "TemporalAdjacencyBounds",
          "LBJ-storage-temporal-adjacency-bounds",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "optional lower and upper bounds, inclusive or exclusive, normalized to inclusive "
              + "physical values; an empty window admits no value and nulls are never inside");

  /** The identity of one temporal adjacency. */
  public static final SupportEntry TEMPORAL_ADJACENCY_KEY =
      implemented(
          "storage",
          "TemporalAdjacencyKey",
          "LBJ-storage-temporal-adjacency-key",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "inner relationship table, stored direction and relationship property column");

  /** The lazy temporal adjacencies of one database. */
  public static final SupportEntry TEMPORAL_ADJACENCY_STORE =
      implemented(
          "storage",
          "TemporalAdjacencyStore",
          "LBJ-storage-temporal-adjacency-store",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one lazy slot per (relationship table, direction, property), built by its first "
              + "request on that request's thread from one read snapshot and validated before "
              + "publication, never waited on (other requests read every edge), cancellable "
              + "every 4,096 bound nodes, held off-heap in DERIVED, pinned by readers, evicted "
              + "when unpinned and rebuilt on next use; memory denial, eviction, a concurrent "
              + "build, a disabled store and unsupported types fall back to reading every edge "
              + "with a disclosed SCAN reason; one store per database, disabled by temporal "
              + "adjacency OFF, built on first use under AUTO (the default) and also at open for "
              + "a validated EAGER table.property list; the physical mapper plans it for an "
              + "extend owning an ordered comparison of such a property with a literal or "
              + "parameter whose estimated pass fraction is at most 0.5, or whose bound is a "
              + "parameter, or without an estimate, shown as adjacency=REBUILT(<property>)");

  /** The worker-local range argument of an extend scan. */
  public static final SupportEntry TEMPORAL_ADJACENCY_WINDOW =
      implemented(
          "storage",
          "TemporalAdjacencyWindow",
          "LBJ-storage-temporal-adjacency-window",
          Set.of(StateOwnership.WORKER_LOCAL),
          "one pin at a time on an attached temporal adjacency; per bound node the in-range "
              + "positions copy into reused scratch and sort ascending without allocating, so "
              + "the extend reads only them with the plain extend's rows and order; a node with "
              + "more than 16,384 in-range edges, or a detached window, reads every edge");

  /** Worker-local index read scratch, accounting, and truncation reporting. */
  public static final SupportEntry INDEX_READ_CONTEXT =
      implemented(
          "storage",
          "IndexReadContext",
          "LBJ-storage-index-read-context",
          Set.of(StateOwnership.WORKER_LOCAL),
          "governor-admitted page, key, offset, and ART frame scratch reused across reads; "
              + "per-read counters and per-call cap truncation; idempotent close");

  /** Index load and read accounting. */
  public static final SupportEntry INDEX_METRICS =
      implemented(
          "storage",
          "IndexMetrics",
          "LBJ-storage-index-metrics",
          Set.of(StateOwnership.WORKER_LOCAL),
          "pages read, slots/chains/nodes visited, key comparisons, entries returned/hidden, "
              + "truncations, rebuild entries/bytes/nanos, and selected mode; one writer per "
              + "slot load or read context");

  /** Index declaration and storage-info reader. */
  public static final SupportEntry INDEX_METADATA_READER =
      implemented(
          "storage",
          "IndexMetadataReader",
          "LBJ-storage-index-metadata-reader",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "catalog/table cross-validation and 8-byte HASH / 16-byte ART storage-info decoding; "
              + "unknown types remain opaque and no index page is read");

  /** Durable WAL manager contract (the native write-side {@code WAL} class). */
  public static final SupportEntry WRITE_AHEAD_LOG =
      placeholder("storage", "WriteAheadLog", "LBJ-storage-wal", Set.of(StateOwnership.DURABLE));

  /** Read-only WAL input with a snapshotted length and checked range arithmetic. */
  public static final SupportEntry WAL_INPUT =
      implemented(
          "storage",
          "WalInput",
          "LBJ-storage-wal-input",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "read-only positioned access to v0.22.1 active and frozen WAL artifacts over a "
              + "snapshotted file length; no whole-file read and no writable API");

  /** The pinned native WAL object checksum algorithm. */
  public static final SupportEntry WAL_CHECKSUM =
      implemented(
          "storage",
          "WalChecksum",
          "LBJ-storage-wal-checksum",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 src/common/checksum.cpp port: unsigned 64-bit word XOR chain with the exact "
              + "0-7 byte remainder hash; golden-verified against native fixture objects");

  /** The WAL header object codec. */
  public static final SupportEntry WAL_HEADER =
      implemented(
          "storage",
          "WalHeader",
          "LBJ-storage-wal-header",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 WAL::writeHeader layout: 16-byte int128 database ID plus a one-byte "
              + "checksums-enabled flag, with an 8-byte object checksum when enabled");

  /** One validated record frame with byte ranges. */
  public static final SupportEntry WAL_FRAME =
      implemented(
          "storage",
          "WalFrame",
          "LBJ-storage-wal-frame",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 frame grammar: uint64 length prefix, type-byte-leading body, optional "
              + "checksum word; bounded cursor stops at the first untrusted boundary");

  /** Stable native record-type codes. */
  public static final SupportEntry WAL_RECORD_TYPE =
      implemented(
          "storage",
          "WalRecordType",
          "LBJ-storage-wal-record-type",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the 17 WALRecordType codes of v0.22.1 carried explicitly per constant");

  /** The sealed decoded record model and its exhaustive visitor. */
  public static final SupportEntry WAL_RECORD =
      implemented(
          "storage",
          "WalRecord",
          "LBJ-storage-wal-record",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "fixture-backed v0.22.1 variants with fixed primitive fields; catalog, index, and "
              + "alter payloads stay bounded opaque bodies");

  /** Format-layer serialized value vector model. */
  public static final SupportEntry SERIALIZED_VALUE_VECTOR =
      implemented(
          "storage",
          "SerializedValueVector",
          "LBJ-storage-serialized-value-vector",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 ValueVector::serialize shape with explicit cardinality and validity, "
              + "fixture-backed INT64/STRING values, and typed bounded opaque descriptors; owns "
              + "no execution buffer or Arrow memory");

  /** Immutable descriptive replay-plan metadata. */
  public static final SupportEntry WAL_REPLAY_PLAN =
      implemented(
          "storage",
          "WalReplayPlan",
          "LBJ-storage-wal-replay-plan",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "descriptive trusted-range metadata over fully validated frames; no apply method");

  /** The W0 read-only WAL inspection core. */
  public static final SupportEntry WAL_INSPECTOR =
      implemented(
          "storage",
          "WalInspector",
          "LBJ-storage-wal-inspector",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          CapabilityLevel.W0.publishedName()
              + " only: read-only validation and inspection of v0.22.1 active and frozen WAL "
              + "artifacts - framing, checksums, records, commit boundaries, and tail "
              + "classification; no replay, recovery, shadow, or write support");

  /** Storage-layer write path placeholder. */
  public static final SupportEntry WRITE_PATH =
      placeholder("storage", "WritePath", "LBJ-storage-write-path", Set.of(StateOwnership.DURABLE));

  /** Checkpoint application placeholder. */
  public static final SupportEntry CHECKPOINT_APPLICATION =
      placeholder(
          "storage",
          "CheckpointApplication",
          "LBJ-storage-checkpoint-application",
          Set.of(StateOwnership.DURABLE));

  /** WAL replay/recovery placeholder (replay, shadow handling, checkpoint cleanup, mutation). */
  public static final SupportEntry WAL_REPLAY =
      placeholder(
          "storage", "WalReplayer", "LBJ-storage-wal-replay", Set.of(StateOwnership.DURABLE));

  /** Validated contiguous page range. */
  public static final SupportEntry PAGE_RANGE =
      implemented(
          "storage",
          "PageRange",
          "LBJ-storage-page-range",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 PageRange: uint32 start and length with INVALID_PAGE_IDX = 0xFFFFFFFF; "
              + "overflow and impossible ranges are rejected at construction");

  /** Read-only positioned page source with bounded leases. */
  public static final SupportEntry PAGE_FILE =
      implemented(
          "storage",
          "PageFile",
          "LBJ-storage-page-file",
          Set.of(
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.BATCH_LOCAL,
              StateOwnership.WORKER_LOCAL),
          "read-only positioned access to v0.22.1 storage-version-49 database files: open refuses"
              + " pending WAL/shadow artifacts, read snapshots repeat that check once per"
              + " acquisition, and leases close exactly once with close-order cleanup reported."
              + " Scan states read through one shared page cache per database in the PAGE_CACHE"
              + " pool: lock-free pinned hits, read-only one-page views, second-chance clock"
              + " eviction of clean unpinned frames, budget eviction, deterministic exhaustion, and"
              + " pin leaks reported on the file; no mapped pages");

  /** The read-only POSIX descriptor behind page and WAL reads. */
  public static final SupportEntry NATIVE_FILE =
      implemented(
          "storage",
          "NativeFile",
          "LBJ-storage-native-file",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one read-only O_CLOEXEC descriptor per file, opened once and closed once, read with"
              + " positional pread through FFM; a thread interrupt never closes it, reads leave"
              + " the interrupt status untouched, EINTR retries are bounded, and a JVM without"
              + " native access fails at open with a diagnostic");

  /** The shared page cache of one database file, in the PAGE_CACHE pool. */
  public static final SupportEntry BUFFER_MANAGER =
      implemented(
          "storage",
          "BufferManager",
          "LBJ-storage-buffer-manager",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one shared page cache per database file: per-page CAS state words, lock-free pinned"
              + " hits, single-reader loads with bounded waits, 256 KiB frame blocks reserved in"
              + " PAGE_CACHE under the 'page cache' holder, second-chance clock over clean unpinned"
              + " frames, non-blocking budget eviction of fully unpinned blocks, and close that"
              + " defers pinned blocks and reports the leak; no prefetching, asynchronous I/O, or"
              + " compressed-page caching");

  /** A diagnostic snapshot of the shared page cache. */
  public static final SupportEntry PAGE_CACHE_STATUS =
      implemented(
          "storage",
          "PageCacheStatus",
          "LBJ-storage-page-cache-status",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "blocks, frames, resident and pinned frames, outstanding pins, high-water frames,"
              + " loads, and miss and budget evictions, read without a lock");

  /** The pinned release geometry, published in the database header scope. */
  private static final String GEOMETRY_SCOPE =
      "v0.22.1 release geometry: "
          + NativeFormat.PAGE_SIZE
          + "-byte pages, "
          + Limits.DEFAULT_VECTOR_CAPACITY
          + "-slot vectors, "
          + NativeFormat.NODE_GROUP_SIZE
          + "-row node groups";

  /** Strict version-49 database page-zero header codec. */
  public static final SupportEntry DATABASE_HEADER =
      implemented(
          "storage",
          "DatabaseHeader",
          "LBJ-storage-database-header",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 storage-version-49 header: LBUG magic, uint64 storage version 49, two uint32 "
              + "page ranges, int128 database id, uint8 header format version 2, uint32 "
              + "data-file page count (49 bytes total); "
              + GEOMETRY_SCOPE);

  /** Catalog/metadata and node/CSR inspection on the validated F0 header. */
  public static final SupportEntry FORMAT_INSPECTOR =
      implemented(
          "storage",
          "FormatInspector",
          "LBJ-storage-format-inspector",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          CapabilityLevel.F1.publishedName()
              + " catalog/metadata and node/CSR inspection on the validated "
              + CapabilityLevel.F0.publishedName()
              + " header: catalog sets, "
              + "storage metadata, node-scan and CSR relationship geometry/codecs; data pages, "
              + "index content, WAL replay, writes, and query execution stay unsupported");

  /** The bounded virtual byte stream over one header page range. */
  public static final SupportEntry PAGE_RANGE_READER =
      implemented(
          "storage",
          "PageRangeReader",
          "LBJ-storage-page-range-reader",
          Set.of(StateOwnership.BATCH_LOCAL),
          "v0.22.1 cold-path catalog/metadata input: one little-endian virtual stream over a "
              + "header PageRange with page continuation, absolute source offsets in every "
              + "diagnostic, checked lengths and counts, and no data-page access");

  /** The version-49 catalog section decoder. */
  public static final SupportEntry CATALOG_READER =
      implemented(
          "storage",
          "CatalogReader",
          "LBJ-storage-catalog-reader",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          CapabilityLevel.F1.publishedName()
              + " catalog slice: ten native sets in native order with fixture-established tag "
              + "dispatch, table/rel/index/sequence/type/macro/graph frames, logical-type and "
              + "default-expression frames, and pre-publication validation; no data-page reads");

  /** The storage-metadata section decoder. */
  public static final SupportEntry STORAGE_METADATA_READER =
      implemented(
          "storage",
          "StorageMetadataReader",
          "LBJ-storage-metadata-reader",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          CapabilityLevel.F1.publishedName()
              + " metadata slice: ID-sorted node tables, node groups, column chunk metadata, "
              + "statistics, index storage info with opaque buffers, relationship CSR records, "
              + "and the page-manager opaque tail, cross-validated against the catalog snapshot");

  /** The immutable decoded storage-metadata snapshot. */
  public static final SupportEntry STORAGE_METADATA =
      implemented(
          "storage",
          "StorageMetadata",
          "LBJ-storage-metadata",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE),
          "typed metadata records with source page and offset per structure; compression, CSR "
              + "rows, and statistics stay record-level facts, never payload interpretation");

  private StorageContracts() {}

  /** Every {@code storage} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        PENDING_ARTIFACTS,
        READ_SNAPSHOT,
        PAGE_FILE_SNAPSHOT,
        STORAGE_PROVIDER,
        BYTE_SOURCE_PROVIDER,
        BYTE_SOURCE,
        SOURCE_VERSION,
        LOCAL_FILES,
        STORAGE_HANDLE,
        STORAGE_CONTEXT,
        PROVIDER_MEMORY,
        NODE_OFFSET_MASK,
        INDEX_PROBE_CONTEXT,
        TEMPORAL_WINDOW,
        CHECKPOINT_DETECTION,
        STORAGE_TABLE,
        REL_TABLE_SOURCE,
        NODE_TABLE_SCAN,
        REL_TABLE_SCAN,
        NODE_TABLE,
        NODE_GROUP,
        NODE_GROUP_COLLECTION,
        CHUNKED_NODE_GROUP,
        CSR_GROUP,
        REL_GROUP,
        REL_TABLE,
        REL_DIRECTION,
        BOUND_CAPTURE,
        REL_TABLE_SCAN_STATE,
        CSR_PLACEHOLDERS,
        CODEC,
        CODECS,
        COLUMN_PREDICATE,
        COLUMN_PREDICATE_SET,
        SCAN_ROW_FILTER,
        SERVED_PARENT_RUNS,
        STRING_RANGE_PREDICATE,
        SEMI_MASK,
        COMMITTED_VISIBILITY,
        SCAN_METRICS,
        NODE_GROUP_SCAN_STATE,
        NODE_TABLE_SCAN_STATE,
        STORAGE_INDEX,
        INDEX_INFO,
        INDEX_CODES,
        INDEX_STORAGE_INFO,
        INDEX_STORAGE_ENTRY,
        INDEX_DESCRIPTOR,
        INDEX_ACCESS_MODE,
        HYPER_LOG_LOG,
        REL_DIRECTION_STATISTICS,
        NODE_DEGREE_MOMENTS,
        PLANNER_TABLE_STATISTICS,
        INDEX_STORE,
        TEMPORAL_ADJACENCY,
        TEMPORAL_ADJACENCY_BOUNDS,
        TEMPORAL_ADJACENCY_KEY,
        TEMPORAL_ADJACENCY_STORE,
        TEMPORAL_ADJACENCY_WINDOW,
        INDEX_READ_CONTEXT,
        INDEX_METRICS,
        INDEX_METADATA_READER,
        WRITE_AHEAD_LOG,
        WAL_INPUT,
        WAL_CHECKSUM,
        WAL_HEADER,
        WAL_FRAME,
        WAL_RECORD_TYPE,
        WAL_RECORD,
        SERIALIZED_VALUE_VECTOR,
        WAL_REPLAY_PLAN,
        WAL_INSPECTOR,
        WRITE_PATH,
        CHECKPOINT_APPLICATION,
        WAL_REPLAY,
        PAGE_RANGE,
        PAGE_FILE,
        NATIVE_FILE,
        BUFFER_MANAGER,
        PAGE_CACHE_STATUS,
        PAGE_RANGE_READER,
        DATABASE_HEADER,
        FORMAT_INSPECTOR,
        CATALOG_READER,
        STORAGE_METADATA_READER,
        STORAGE_METADATA);
  }
}
