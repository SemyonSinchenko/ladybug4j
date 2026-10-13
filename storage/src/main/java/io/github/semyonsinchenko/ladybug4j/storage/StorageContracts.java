package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code storage} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class StorageContracts {

  /** Durable table contract. */
  public static final SupportEntry STORAGE_TABLE =
      placeholder("storage", "StorageTable", "LBJ-storage-table", Set.of(StateOwnership.DURABLE));

  /** Durable node group contract. */
  public static final SupportEntry NODE_GROUP =
      placeholder("storage", "NodeGroup", "LBJ-storage-node-group", Set.of(StateOwnership.DURABLE));

  /** Durable CSR group contract. */
  public static final SupportEntry CSR_GROUP =
      placeholder("storage", "CsrGroup", "LBJ-storage-csr-group", Set.of(StateOwnership.DURABLE));

  /** Durable compression codec contract. */
  public static final SupportEntry CODEC =
      placeholder("storage", "Codec", "LBJ-storage-codec", Set.of(StateOwnership.DURABLE));

  /** Durable index contract. */
  public static final SupportEntry STORAGE_INDEX =
      placeholder("storage", "StorageIndex", "LBJ-storage-index", Set.of(StateOwnership.DURABLE));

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
          "read-only positioned access to v0.21.1 active and frozen WAL artifacts over a "
              + "snapshotted file length; no whole-file read and no writable API");

  /** The pinned native WAL object checksum algorithm. */
  public static final SupportEntry WAL_CHECKSUM =
      implemented(
          "storage",
          "WalChecksum",
          "LBJ-storage-wal-checksum",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 src/common/checksum.cpp port: unsigned 64-bit word XOR chain with the exact "
              + "0-7 byte remainder hash; golden-verified against native fixture objects");

  /** The WAL header object codec. */
  public static final SupportEntry WAL_HEADER =
      implemented(
          "storage",
          "WalHeader",
          "LBJ-storage-wal-header",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 WAL::writeHeader layout: 16-byte int128 database ID plus a one-byte "
              + "checksums-enabled flag, with an 8-byte object checksum when enabled");

  /** One validated record frame with byte ranges. */
  public static final SupportEntry WAL_FRAME =
      implemented(
          "storage",
          "WalFrame",
          "LBJ-storage-wal-frame",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 frame grammar: uint64 length prefix, type-byte-leading body, optional "
              + "checksum word; bounded cursor stops at the first untrusted boundary");

  /** Stable native record-type codes. */
  public static final SupportEntry WAL_RECORD_TYPE =
      implemented(
          "storage",
          "WalRecordType",
          "LBJ-storage-wal-record-type",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the 16 WALRecordType codes of v0.21.1 carried explicitly per constant");

  /** The sealed decoded record model and its exhaustive visitor. */
  public static final SupportEntry WAL_RECORD =
      implemented(
          "storage",
          "WalRecord",
          "LBJ-storage-wal-record",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "fixture-backed v0.21.1 variants with fixed primitive fields; catalog, index, and "
              + "alter payloads stay bounded opaque bodies");

  /** Format-layer serialized logical type identity. */
  public static final SupportEntry SERIALIZED_LOGICAL_TYPE =
      implemented(
          "storage",
          "SerializedLogicalType",
          "LBJ-storage-serialized-logical-type",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 LogicalType::serialize identity plus bounded extra-type-info grammar; "
              + "fixture-backed INT64 and STRING values decode while other valid types stay "
              + "typed opaque");

  /** Format-layer serialized value vector model. */
  public static final SupportEntry SERIALIZED_VALUE_VECTOR =
      implemented(
          "storage",
          "SerializedValueVector",
          "LBJ-storage-serialized-value-vector",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 ValueVector::serialize shape with explicit cardinality and validity, "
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
          "W0 only: read-only validation and inspection of v0.21.1 active and frozen WAL "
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

  /** Pinned native geometry constants of the v0.21.1 release build. */
  public static final SupportEntry SYSTEM_CONFIG =
      implemented(
          "storage",
          "SystemConfig",
          "LBJ-storage-system-config",
          Set.of(),
          "v0.21.1 release geometry: 4096-byte pages, 2048-slot vectors, 131072-page node groups");

  /** Validated contiguous page range. */
  public static final SupportEntry PAGE_RANGE =
      implemented(
          "storage",
          "PageRange",
          "LBJ-storage-page-range",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 PageRange: uint32 start and length with INVALID_PAGE_IDX = 0xFFFFFFFF; "
              + "overflow and impossible ranges are rejected at construction");

  /** Read-only positioned page source with bounded leases. */
  public static final SupportEntry PAGE_FILE =
      implemented(
          "storage",
          "PageFile",
          "LBJ-storage-page-file",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.BATCH_LOCAL),
          "read-only positioned access to v0.21.1 storage-version-47 database files; leases "
              + "close exactly once and close-order cleanup is reported");

  /** Strict version-47 database page-zero header codec. */
  public static final SupportEntry DATABASE_HEADER =
      implemented(
          "storage",
          "DatabaseHeader",
          "LBJ-storage-database-header",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 storage-version-47 header: LBUG magic, uint64 storage version 47, two uint32 "
              + "page ranges, int128 database id, uint8 header format version 2, uint32 "
              + "data-file page count (49 bytes total)");

  /** F0 inspection core with validated opaque payload ranges. */
  public static final SupportEntry FORMAT_INSPECTOR =
      implemented(
          "storage",
          "FormatInspector",
          "LBJ-storage-format-inspector",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "F0 only: read-only validation of v0.21.1 storage-version-47 headers, geometry, and "
              + "page references; payloads beyond the header are reported as bounded opaque "
              + "ranges and never decoded");

  /** Out-of-core spilling placeholder. */
  public static final SupportEntry SPILLING =
      placeholder(
          "storage", "Spilling", "LBJ-storage-spilling", Set.of(StateOwnership.WORKER_LOCAL));

  private StorageContracts() {}

  /** Every {@code storage} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        STORAGE_TABLE,
        NODE_GROUP,
        CSR_GROUP,
        CODEC,
        STORAGE_INDEX,
        WRITE_AHEAD_LOG,
        WAL_INPUT,
        WAL_CHECKSUM,
        WAL_HEADER,
        WAL_FRAME,
        WAL_RECORD_TYPE,
        WAL_RECORD,
        SERIALIZED_LOGICAL_TYPE,
        SERIALIZED_VALUE_VECTOR,
        WAL_REPLAY_PLAN,
        WAL_INSPECTOR,
        WRITE_PATH,
        CHECKPOINT_APPLICATION,
        WAL_REPLAY,
        SPILLING,
        SYSTEM_CONFIG,
        PAGE_RANGE,
        PAGE_FILE,
        DATABASE_HEADER,
        FORMAT_INSPECTOR);
  }
}
