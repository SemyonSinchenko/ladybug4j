package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeOffsetMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A node table served from frozen heap columns behind {@link NodeTableSource}, with the native
 * geometry: offsets {@code [0, cardinality)} in node groups of {@code NODE_GROUP_SIZE} rows.
 *
 * <p>Lifetime: immutable after build. Scalar columns are heap arrays; nested columns are native
 * stores owned by the {@link InMemoryTables} that built the table, and scans of them fail once
 * those tables are closed. The table registers nothing with a query governor.
 */
final class InMemoryNodeTable implements NodeTableSource {

  static final String PRIMARY_KEY_INDEX = "_PK";

  private final String tableName;
  private final long tableId;
  private final String[] columnNames;
  private final LogicalTypeFrame[] columnTypes;
  private final InMemoryColumn[] columns;
  private final long cardinality;
  private final long[] deleted;
  private final int primaryKeyColumnId;
  private final InMemoryPrimaryKey primaryKey;
  private final IndexDescriptor primaryKeyDescriptor;

  InMemoryNodeTable(
      String tableName,
      long tableId,
      String[] columnNames,
      LogicalTypeFrame[] columnTypes,
      InMemoryColumn[] columns,
      long cardinality,
      long[] deleted,
      int primaryKeyColumnId,
      InMemoryPrimaryKey primaryKey,
      IndexDescriptor primaryKeyDescriptor) {
    this.tableName = tableName;
    this.tableId = tableId;
    this.columnNames = columnNames;
    this.columnTypes = columnTypes;
    this.columns = columns;
    this.cardinality = cardinality;
    this.deleted = deleted;
    this.primaryKeyColumnId = primaryKeyColumnId;
    this.primaryKey = primaryKey;
    this.primaryKeyDescriptor = primaryKeyDescriptor;
  }

  @Override
  public String tableName() {
    return tableName;
  }

  @Override
  public long tableId() {
    return tableId;
  }

  @Override
  public int columnCount() {
    return columnNames.length;
  }

  @Override
  public String columnName(int columnId) {
    return columnNames[columnId];
  }

  @Override
  public LogicalTypeFrame columnType(int columnId) {
    return columnTypes[columnId];
  }

  InMemoryColumn column(int columnId) {
    return columns[columnId];
  }

  @Override
  public List<VectorLayout> scanVectorLayouts(int[] columnIds) {
    List<VectorLayout> layouts = new ArrayList<>(columnIds.length);
    for (int columnId : columnIds) {
      layouts.add(
          columnId == INTERNAL_ID_COLUMN_ID || columnId == UNREAD_ID_COLUMN_ID
              ? VectorLayout.internalId()
              : columnId == ABSENT_COLUMN_ID ? null : columns[columnId].layout());
    }
    return layouts;
  }

  @Override
  public long cardinality() {
    return cardinality;
  }

  @Override
  public int numNodeGroups() {
    return (int) ((cardinality + NativeFormat.NODE_GROUP_SIZE - 1) / NativeFormat.NODE_GROUP_SIZE);
  }

  @Override
  public long numRowsInNodeGroup(int groupIndex) {
    if (groupIndex < 0 || groupIndex >= numNodeGroups()) {
      throw new IndexOutOfBoundsException(
          tableName + ": node group " + groupIndex + " outside 0.." + (numNodeGroups() - 1));
    }
    long start = (long) groupIndex * NativeFormat.NODE_GROUP_SIZE;
    return Math.min(NativeFormat.NODE_GROUP_SIZE, cardinality - start);
  }

  @Override
  public boolean isVisible(long offset) {
    return offset >= 0
        && offset < cardinality
        && (deleted[(int) (offset >>> 6)] & (1L << offset)) == 0;
  }

  @Override
  public int primaryKeyColumnId() {
    return primaryKeyColumnId;
  }

  @Override
  public IndexDescriptor indexDescriptor(String name) {
    return PRIMARY_KEY_INDEX.equals(name) ? primaryKeyDescriptor : null;
  }

  @Override
  public IndexProbeContext newIndexReadContext(ProviderMemory memory) {
    return new IndexReadContext(GovernedMemory.of(memory).governor());
  }

  @Override
  public long lookupPrimaryKey(ValueVector keys, int position, IndexProbeContext context) {
    if (primaryKey == null) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_INDEX,
          tableName + " index _PK: no index structure serves lookups; the table must be scanned");
    }
    return primaryKey.lookup(keys, position, IndexReadContext.of(context));
  }

  @Override
  public NodeTableScan scan(
      ReadSnapshot snapshot,
      List<Integer> columnIds,
      Map<Integer, ColumnPredicateSet> predicates,
      NodeOffsetMask semiMask,
      ScanRowFilter rowFilter,
      ProviderMemory memory) {
    if (snapshot == null || memory == null) {
      throw new IllegalArgumentException("snapshot and memory");
    }
    if (columnIds.isEmpty()) {
      throw new FormatException(tableName + ": a scan must project at least one column");
    }
    int[] ids = new int[columnIds.size()];
    Set<Integer> seen = new HashSet<>();
    for (int slot = 0; slot < ids.length; slot++) {
      // An unread internal-ID slot is written like a read one; a source may write its values.
      int columnId =
          columnIds.get(slot) == UNREAD_ID_COLUMN_ID ? INTERNAL_ID_COLUMN_ID : columnIds.get(slot);
      if (columnId != ABSENT_COLUMN_ID && !seen.add(columnId)) {
        throw new FormatException(tableName + ": projection repeats column " + columnId);
      }
      if (columnId != INTERNAL_ID_COLUMN_ID
          && columnId != ABSENT_COLUMN_ID
          && (columnId < 0 || columnId >= columns.length)) {
        throw new FormatException(
            tableName
                + ": projection names column "
                + columnId
                + " outside 0.."
                + (columns.length - 1)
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
      if (!set.isEmpty() && columnId == ABSENT_COLUMN_ID) {
        throw new FormatException(tableName + ": an absent column takes no pushed predicates");
      }
      ids[slot] = columnId;
    }
    // Pushed predicates are pruning hints; a filter above the scan re-applies them, so nothing is
    // pruned here.
    return new InMemoryNodeTableScan(this, ids, SemiMask.of(semiMask), rowFilter);
  }

  /** The scan applies an active row filter in stages, as the native chunked node groups do. */
  @Override
  public boolean appliesRowFilter() {
    return true;
  }
}
