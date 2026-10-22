package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import java.util.List;
import java.util.Map;

/**
 * A stored node table: the first real {@link StorageTable} implementation, holding the catalog
 * snapshot's property-to-column mapping and the validated checkpointed {@link NodeGroupCollection},
 * mirroring the native {@code NodeTable} read path.
 *
 * <p>Open-time validation re-checks every scan-relevant metadata invariant — group identity,
 * chunked-group start row indexes, per-column chunk counts and segment sums, page ranges against
 * file geometry, and declared cardinality versus group rows — before any page is read, so corrupt
 * geometry fails deterministically without side effects. Scans project columns explicitly; the
 * internal-ID column synthesizes dense {@code (tableId, offset)} pairs from group geometry and
 * never reads a page.
 *
 * <p>CSR relationship groups, write columns, local storage, and nested columns stay stable
 * placeholders: opening a scan that requires them fails with the stable unsupported-feature
 * diagnostic before any read.
 *
 * <p>Lifetime: one open database file ({@code EXECUTION_GLOBAL}); the table borrows the catalog
 * snapshot, the decoded storage metadata, and the page file, and owns no buffers or leases.
 */
public final class NodeTable implements StorageTable {

  /**
   * The projection sentinel for the node-internal-ID column, whose values synthesize from the table
   * id and decoded offsets without page reads. Distinct from every stored column id.
   */
  public static final int INTERNAL_ID_COLUMN_ID = -1;

  /** The scope statement carried by CSR-read refusals from the node-table path. */
  public static final String CSR_READ_LIMIT =
      "relationship/CSR column reads go through storage.RelTable and storage.CsrGroup, not the "
          + "node-table path";

  private final String tableName;
  private final long tableId;
  private final String[] columnNames;
  private final LogicalTypeFrame[] columnTypes;
  private final NodeGroupCollection nodeGroups;
  private final long cardinality;
  private final PageFile file;

  private NodeTable(
      String tableName,
      long tableId,
      String[] columnNames,
      LogicalTypeFrame[] columnTypes,
      NodeGroupCollection nodeGroups,
      long cardinality,
      PageFile file) {
    this.tableName = tableName;
    this.tableId = tableId;
    this.columnNames = columnNames;
    this.columnTypes = columnTypes;
    this.nodeGroups = nodeGroups;
    this.cardinality = cardinality;
    this.file = file;
  }

  /**
   * Opens the node table named by the catalog entry over its decoded storage section, validating
   * the full scan geometry before any page read. The entry must be a node-table entry and the
   * storage section must carry the same table id.
   */
  public static NodeTable open(
      CatalogEntry entry, StorageMetadata.NodeTableStorage storage, PageFile file) {
    CatalogEntry.Payload payload = entry.payload();
    if (!(payload instanceof CatalogEntry.NodeTablePayload nodePayload)) {
      throw new FormatException("catalog entry " + entry.name() + " is not a node table entry");
    }
    long tableId = entry.oid().value();
    if (storage.tableId() != tableId) {
      throw new FormatException(
          "catalog entry "
              + entry.name()
              + " has table id "
              + CatalogEntryId.ofUnsigned(tableId).toUnsignedString()
              + " but the storage section declares "
              + CatalogEntryId.ofUnsigned(storage.tableId()).toUnsignedString());
    }
    int columnCount = nodePayload.properties().definitions().size();
    String[] columnNames = new String[columnCount];
    LogicalTypeFrame[] columnTypes = new LogicalTypeFrame[columnCount];
    for (CatalogEntry.PropertyDefinition definition : nodePayload.properties().definitions()) {
      int columnId = nodePayload.properties().columnIdOf(definition.propertyId());
      if (columnId < 0 || columnId >= columnCount) {
        throw new FormatException(
            "catalog entry "
                + entry.name()
                + ": property "
                + definition.name()
                + " maps to column "
                + columnId
                + " outside the stored column count "
                + columnCount);
      }
      columnNames[columnId] = definition.name();
      columnTypes[columnId] = definition.type();
    }
    NodeGroupCollection nodeGroups =
        NodeGroupCollection.open(entry.name(), storage, columnCount, file.filePageCount());
    return new NodeTable(
        entry.name(),
        tableId,
        columnNames,
        columnTypes,
        nodeGroups,
        storage.declaredCardinality(),
        file);
  }

  /** The catalog name of the table. */
  public String tableName() {
    return tableName;
  }

  /** The table's catalog identifier. */
  public long tableId() {
    return tableId;
  }

  /** The number of stored property columns (the internal-ID column is synthesized, not stored). */
  public int columnCount() {
    return columnNames.length;
  }

  /** The catalog name of one stored column. */
  public String columnName(int columnId) {
    return columnNames[columnId];
  }

  /** The logical type of one stored column. */
  public LogicalTypeFrame columnType(int columnId) {
    return columnTypes[columnId];
  }

  /** The declared cardinality of the table. */
  public long cardinality() {
    return cardinality;
  }

  /** The checkpointed node groups in ID order. */
  NodeGroupCollection nodeGroups() {
    return nodeGroups;
  }

  /**
   * Opens a scan over {@code columnIds} in output order. A column id is either a stored column
   * ({@code 0..columnCount-1}) or {@link #INTERNAL_ID_COLUMN_ID}; duplicates and unknown ids fail
   * before any page read. {@code predicates} attaches an optional {@link ColumnPredicateSet} to an
   * output slot (keyed by slot, not column id); {@code semiMask} may be {@code null}.
   */
  public NodeTableScanState scan(
      List<Integer> columnIds, Map<Integer, ColumnPredicateSet> predicates, SemiMask semiMask) {
    if (columnIds.isEmpty()) {
      throw new FormatException(tableName + ": a scan must project at least one column");
    }
    int storedColumns = columnNames.length;
    int[] ids = new int[columnIds.size()];
    ColumnPredicateSet[] predicateSets = new ColumnPredicateSet[columnIds.size()];
    java.util.Set<Integer> seenIds = java.util.HashSet.newHashSet(ids.length);
    for (int slot = 0; slot < ids.length; slot++) {
      int columnId = columnIds.get(slot);
      if (!seenIds.add(columnId)) {
        throw new FormatException(tableName + ": projection repeats column " + columnId);
      }
      if (columnId == INTERNAL_ID_COLUMN_ID) {
        ids[slot] = columnId;
      } else if (columnId >= 0 && columnId < storedColumns) {
        ids[slot] = columnId;
      } else {
        throw new FormatException(
            tableName
                + ": projection names column "
                + columnId
                + " outside 0.."
                + (storedColumns - 1)
                + " or the internal-ID sentinel");
      }
      ColumnPredicateSet set =
          predicates == null
              ? ColumnPredicateSet.EMPTY
              : predicates.getOrDefault(slot, ColumnPredicateSet.EMPTY);
      if (!set.isEmpty() && columnId == INTERNAL_ID_COLUMN_ID) {
        throw new FormatException(
            tableName + ": the internal-ID column takes no pushed predicates");
      }
      predicateSets[slot] = set;
    }
    NodeGroupScanState groupState =
        new NodeGroupScanState(
            tableName, tableId, columnNames, columnTypes, ids, predicateSets, semiMask, file);
    return new NodeTableScanState(this, groupState);
  }

  /** Convenience overload: a full-table scan of the given columns without predicates or mask. */
  public NodeTableScanState scan(List<Integer> columnIds) {
    return scan(columnIds, Map.of(), null);
  }
}
