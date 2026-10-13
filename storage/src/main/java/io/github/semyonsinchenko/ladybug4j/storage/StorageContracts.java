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

  /** Durable WAL contract. */
  public static final SupportEntry WRITE_AHEAD_LOG =
      placeholder("storage", "WriteAheadLog", "LBJ-storage-wal", Set.of(StateOwnership.DURABLE));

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

  /** WAL replay/recovery placeholder. */
  public static final SupportEntry WAL_REPLAY =
      placeholder("storage", "WalReplay", "LBJ-storage-wal-replay", Set.of(StateOwnership.DURABLE));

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
