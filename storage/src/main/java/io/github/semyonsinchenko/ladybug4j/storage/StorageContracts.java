package io.github.semyonsinchenko.ladybug4j.storage;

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
        SPILLING);
  }
}
