package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeOffsetMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.TemporalWindow;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An inner relationship table served from heap CSR arrays behind {@link RelTableSource}. Edge
 * {@code e} of the build list has relationship offset {@code e}; each stored direction lists the
 * edges of every bound node in build order.
 *
 * <p>Lifetime: immutable after build; the table holds only heap arrays, leases no native memory,
 * and registers nothing with a governor.
 */
final class InMemoryRelTable implements RelTableSource {

  /**
   * The CSR of one stored direction: bound node {@code n} owns CSR rows {@code [listStart[n],
   * listStart[n + 1])}, each holding a neighbor offset and the edge's build index.
   */
  static final class Adjacency {
    final RelDirection direction;
    final long boundTableId;
    final long neighborTableId;
    final long boundRows;
    final long[] listStart;
    final long[] neighbors;
    final int[] edges;

    Adjacency(
        RelDirection direction,
        long boundTableId,
        long neighborTableId,
        long boundRows,
        long[] listStart,
        long[] neighbors,
        int[] edges) {
      this.direction = direction;
      this.boundTableId = boundTableId;
      this.neighborTableId = neighborTableId;
      this.boundRows = boundRows;
      this.listStart = listStart;
      this.neighbors = neighbors;
      this.edges = edges;
    }

    /** Whether node group {@code group} holds any CSR row, as a non-empty native CSR group does. */
    boolean groupHasRows(long group) {
      long first = group * NativeFormat.NODE_GROUP_SIZE;
      long last = Math.min(boundRows, first + NativeFormat.NODE_GROUP_SIZE);
      return first < boundRows && listStart[(int) last] > listStart[(int) first];
    }
  }

  private final String tableName;
  private final long relTableId;
  private final long srcTableId;
  private final long dstTableId;
  private final String[] columnNames;
  private final LogicalTypeFrame[] columnTypes;
  private final InMemoryColumn[] columns;
  private final long[] deletedEdges;
  private final Map<RelDirection, Adjacency> directions;

  InMemoryRelTable(
      String tableName,
      long relTableId,
      long srcTableId,
      long dstTableId,
      String[] columnNames,
      LogicalTypeFrame[] columnTypes,
      InMemoryColumn[] columns,
      long[] deletedEdges,
      Map<RelDirection, Adjacency> directions) {
    this.tableName = tableName;
    this.relTableId = relTableId;
    this.srcTableId = srcTableId;
    this.dstTableId = dstTableId;
    this.columnNames = columnNames;
    this.columnTypes = columnTypes;
    this.columns = columns;
    this.deletedEdges = deletedEdges;
    this.directions = new EnumMap<>(directions);
  }

  @Override
  public String tableName() {
    return tableName;
  }

  @Override
  public long relTableId() {
    return relTableId;
  }

  @Override
  public long srcTableId() {
    return srcTableId;
  }

  @Override
  public long dstTableId() {
    return dstTableId;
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

  /** The property column at {@code columnId}, which is at least 2. */
  InMemoryColumn column(int columnId) {
    return columns[columnId];
  }

  boolean isDeleted(int edge) {
    return (deletedEdges[edge >>> 6] & (1L << edge)) != 0;
  }

  @Override
  public boolean stores(RelDirection direction) {
    return directions.containsKey(direction);
  }

  @Override
  public List<RelDirection> storedDirections() {
    List<RelDirection> out = new ArrayList<>();
    for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
      if (directions.containsKey(direction)) {
        out.add(direction);
      }
    }
    return out;
  }

  /** The stored adjacency, or the refusal {@link RelTable} gives for a direction not stored. */
  Adjacency requireDirection(RelDirection direction) {
    Adjacency adjacency = directions.get(direction);
    if (adjacency == null) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_TABLE,
          tableName + ": direction " + direction + " is not stored by the catalog");
    }
    return adjacency;
  }

  /** The projection checks and messages of {@link RelTable#scan}. */
  @Override
  public RelTableScan scan(
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> columnIds,
      NodeOffsetMask mask,
      ScanRowFilter rowFilter,
      TemporalWindow window,
      ProviderMemory memory) {
    if (snapshot == null) {
      throw new IllegalArgumentException("snapshot");
    }
    if (columnIds.isEmpty()) {
      throw new FormatException(tableName + ": a scan must project at least one column");
    }
    if (!columnIds.contains(0)) {
      throw new FormatException(
          tableName + ": a relationship scan must project the neighbor-ID column 0");
    }
    int[] ids = new int[columnIds.size()];
    Set<Integer> seen = new HashSet<>();
    for (int slot = 0; slot < ids.length; slot++) {
      int columnId = columnIds.get(slot);
      if (columnId == RelTableSource.ABSENT_COLUMN_ID) {
        ids[slot] = columnId;
        continue;
      }
      if (columnId < 0 || columnId >= columnNames.length) {
        throw new FormatException(
            tableName
                + ": projection names relationship column "
                + columnId
                + " outside 0.."
                + (columnNames.length - 1));
      }
      if (!seen.add(columnId)) {
        throw new FormatException(tableName + ": projection repeats column " + columnId);
      }
      ids[slot] = columnId;
    }
    Adjacency adjacency = requireDirection(direction);
    if (memory == null) {
      throw new IllegalArgumentException("memory");
    }
    return new InMemoryRelTableScan(
        this,
        adjacency,
        ids,
        java.util.Collections.unmodifiableList(scanVectorLayouts(ids)),
        SemiMask.of(mask),
        rowFilter,
        TemporalAdjacencyWindow.of(window));
  }

  @Override
  public long storedListRows(
      ReadSnapshot snapshot,
      ProviderMemory memory,
      RelDirection direction,
      long start,
      long endExclusive) {
    if (memory == null || snapshot == null) {
      throw new IllegalArgumentException("snapshot and memory are required");
    }
    if (endExclusive < start
        || (endExclusive > start
            && start / NativeFormat.NODE_GROUP_SIZE
                != (endExclusive - 1) / NativeFormat.NODE_GROUP_SIZE)) {
      throw new IllegalArgumentException(
          "stored rows of [" + start + ", " + endExclusive + ") need one node group");
    }
    Adjacency adjacency = requireDirection(direction);
    long first = Math.min(start, adjacency.boundRows);
    long last = Math.min(endExclusive, adjacency.boundRows);
    return adjacency.listStart[(int) last] - adjacency.listStart[(int) first];
  }

  @Override
  public long[] longLists(
      ReadSnapshot snapshot,
      ProviderMemory memory,
      RelDirection direction,
      long start,
      long endExclusive,
      long minLength) {
    if (memory == null || snapshot == null) {
      throw new IllegalArgumentException("snapshot and memory are required");
    }
    if (endExclusive < start
        || (endExclusive > start
            && start / NativeFormat.NODE_GROUP_SIZE
                != (endExclusive - 1) / NativeFormat.NODE_GROUP_SIZE)) {
      throw new IllegalArgumentException(
          "long lists of [" + start + ", " + endExclusive + ") need one node group");
    }
    Adjacency adjacency = requireDirection(direction);
    long last = Math.min(endExclusive, adjacency.boundRows);
    long[] pairs = new long[0];
    for (long node = start; node < last; node++) {
      long length = adjacency.listStart[(int) node + 1] - adjacency.listStart[(int) node];
      if (length > minLength) {
        pairs = java.util.Arrays.copyOf(pairs, pairs.length + 2);
        pairs[pairs.length - 2] = node;
        pairs[pairs.length - 1] = length;
      }
    }
    return pairs;
  }

  @Override
  public long boundRowCount(RelDirection direction) {
    return requireDirection(direction).boundRows;
  }

  @Override
  public List<VectorLayout> scanVectorLayouts(int[] columnIds) {
    List<VectorLayout> layouts = new ArrayList<>(columnIds.length);
    for (int columnId : columnIds) {
      layouts.add(
          columnId == ABSENT_COLUMN_ID
              ? null
              : columnId < 2 ? VectorLayout.internalId() : columns[columnId].layout());
    }
    return layouts;
  }

  @Override
  public long degree(
      ReadSnapshot snapshot, ProviderMemory memory, RelDirection direction, long nodeOffset) {
    if (memory == null) {
      throw new IllegalArgumentException("memory is required");
    }
    if (snapshot == null) {
      throw new IllegalArgumentException("snapshot");
    }
    Adjacency adjacency = requireDirection(direction);
    if (nodeOffset < 0 || nodeOffset >= adjacency.boundRows) {
      throw new FormatException(
          tableName
              + " "
              + direction.lowerName()
              + ": degree node offset "
              + nodeOffset
              + " leaves the bound table's "
              + adjacency.boundRows
              + " rows");
    }
    return visibleEdges(adjacency, nodeOffset, nodeOffset + 1);
  }

  @Override
  public long count(
      ReadSnapshot snapshot,
      ProviderMemory memory,
      RelDirection direction,
      long start,
      long endExclusive) {
    if (memory == null) {
      throw new IllegalArgumentException("memory is required");
    }
    if (snapshot == null) {
      throw new IllegalArgumentException("snapshot");
    }
    if (endExclusive < start) {
      throw new IllegalArgumentException(
          "count range [" + start + ", " + endExclusive + ") is reversed");
    }
    Adjacency adjacency = requireDirection(direction);
    if (start < 0 || endExclusive > adjacency.boundRows) {
      throw new FormatException(
          tableName
              + " "
              + direction.lowerName()
              + ": count range ["
              + start
              + ", "
              + endExclusive
              + ") leaves the bound "
              + "table's "
              + adjacency.boundRows
              + " rows");
    }
    return visibleEdges(adjacency, start, endExclusive);
  }

  private long visibleEdges(Adjacency adjacency, long start, long endExclusive) {
    long visible = 0;
    for (long row = adjacency.listStart[(int) start];
        row < adjacency.listStart[(int) endExclusive];
        row++) {
      if (!isDeleted(adjacency.edges[(int) row])) {
        visible++;
      }
    }
    return visible;
  }
}
