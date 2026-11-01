package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A catalog relationship group: one stored {@link RelTable} per inner node-table pair. The group
 * owns only the inner tables; each table owns its directional CSR collections.
 *
 * <p>Opening cross-checks the catalog's inner node pairs against the metadata section, requires a
 * node-table row count for both endpoints of every inner table, and rejects foreign/scan-function
 * relationship groups before any page read. Multi-inner collection expansion within one scan is a
 * deterministic placeholder (the planner composes per-inner scans).
 *
 * <p>Lifetime: one open database file ({@code EXECUTION_GLOBAL}); owns no buffers.
 */
public final class RelGroup implements StorageTable {

  /** Support entry for the relationship-group contract. */
  public static final SupportEntry SUPPORT =
      SupportEntry.implemented(
          "storage",
          "RelGroup",
          "LBJ-storage-rel-group",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.WORKER_LOCAL),
          "read-only relationship groups of clean v0.22.1 files: one RelTable per catalog inner "
              + "node pair with validated endpoints and persisted directions; no writes, "
              + "multi-inner collection scans, partitioning, or index-backed access");

  private final String name;
  private final long groupId;
  private final Map<Long, RelTable> tables;
  private final List<RelTable> orderedTables;

  private RelGroup(
      String name, long groupId, Map<Long, RelTable> tables, List<RelTable> orderedTables) {
    this.name = name;
    this.groupId = groupId;
    this.tables = tables;
    this.orderedTables = List.copyOf(orderedTables);
  }

  /**
   * Opens and cross-checks one relationship group, reading pages through {@code cache}; the
   * pending-artifact refusal already ran when its file was opened, and reads re-check at
   * read-snapshot acquisition. {@code nodeTableRows} maps every metadata node table ID to its
   * decoded row count, and {@code nodeEntries} supplies the catalog entries used to reject
   * partitioned endpoints.
   */
  public static RelGroup open(
      CatalogEntry entry,
      StorageMetadata.RelGroupStorage storage,
      BufferManager cache,
      Map<Long, Long> nodeTableRows,
      Map<Long, CatalogEntry> nodeEntries) {
    if (!(entry.payload() instanceof CatalogEntry.RelGroupPayload payload)) {
      throw new FormatException(entry.name() + " is not a relationship-group entry");
    }
    if (payload.hasScanFunction() || payload.storageFormatCode() != 0) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_TABLE,
          entry.name()
              + ": foreign/scan-function or non-native relationship storage is not a native CSR "
              + "read");
    }
    if (storage.groupId() != entry.oid().value()) {
      throw new FormatException(entry.name() + ": storage group ID differs from the catalog entry");
    }
    if (payload.relTableInfos().size() != storage.inners().size()) {
      throw new FormatException(
          entry.name()
              + ": catalog declares "
              + payload.relTableInfos().size()
              + " inner tables but metadata carries "
              + storage.inners().size());
    }
    Map<Long, StorageMetadata.InnerRelStorage> storedByTable = new LinkedHashMap<>();
    for (StorageMetadata.InnerRelStorage inner : storage.inners()) {
      if (storedByTable.put(inner.relTableId(), inner) != null) {
        throw new FormatException(
            entry.name()
                + ": inner relationship table "
                + RelTable.unsigned(inner.relTableId())
                + " appears twice");
      }
    }
    Map<Long, RelTable> tables = new LinkedHashMap<>();
    List<RelTable> ordered = new ArrayList<>();
    for (CatalogEntry.RelTableInfo info : payload.relTableInfos()) {
      StorageMetadata.InnerRelStorage inner = storedByTable.get(info.relTableOid());
      if (inner == null) {
        throw new FormatException(
            entry.name()
                + ": catalog inner table "
                + RelTable.unsigned(info.relTableOid())
                + " is absent from the metadata section");
      }
      if (!nodeTableRows.containsKey(info.srcTableId())
          || !nodeTableRows.containsKey(info.dstTableId())) {
        throw new FormatException(
            inner.sourceLocation()
                + ": "
                + entry.name()
                + ": inner table "
                + RelTable.unsigned(info.relTableOid())
                + " references a node table absent from the metadata snapshot");
      }
      requireNativeEndpoints(entry.name(), info, inner.sourceLocation(), nodeEntries);
      RelTable table = RelTable.open(entry, info, inner, nodeTableRows, cache);
      tables.put(table.relTableId(), table);
      ordered.add(table);
    }
    return new RelGroup(entry.name(), entry.oid().value(), tables, ordered);
  }

  private static void requireNativeEndpoints(
      String groupName,
      CatalogEntry.RelTableInfo info,
      String sourceLocation,
      Map<Long, CatalogEntry> nodeEntries) {
    requireNativeEndpoint(groupName, info.srcTableId(), sourceLocation, nodeEntries);
    requireNativeEndpoint(groupName, info.dstTableId(), sourceLocation, nodeEntries);
  }

  private static void requireNativeEndpoint(
      String groupName,
      long nodeTableId,
      String sourceLocation,
      Map<Long, CatalogEntry> nodeEntries) {
    CatalogEntry nodeEntry = nodeEntries.get(nodeTableId);
    if (nodeEntry == null) {
      throw new FormatException(
          sourceLocation
              + ": "
              + groupName
              + ": relationship endpoint node table "
              + nodeTableId
              + " is absent");
    }
    if (nodeEntry.payload() instanceof CatalogEntry.NodeTablePayload payload
        && (payload.partitioning() != null || payload.partitionChild() != null)) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_TABLE,
          sourceLocation
              + ": "
              + groupName
              + ": partitioned node endpoint "
              + nodeTableId
              + " is not a native CSR read");
    }
  }

  /** The catalog name of the group. */
  public String name() {
    return name;
  }

  /** The group's catalog identifier. */
  public long groupId() {
    return groupId;
  }

  /** The inner tables in catalog declaration order. */
  public List<RelTable> tables() {
    return orderedTables;
  }

  /** One inner table by relationship table ID, or {@code null}. */
  public RelTable table(long relTableId) {
    return tables.get(relTableId);
  }
}
