package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeOffsetMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.TemporalWindow;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A stored inner relationship table: one directional CSR collection per persisted direction, over
 * the catalog-declared relationship columns. Column 0 is the implicit neighbor internal ID, column
 * 1 is the catalog {@code _ID} property, and later columns are catalog relationship properties.
 * Property bodies decode as node-table columns do, nested LIST, ARRAY, MAP, STRUCT and UNION
 * columns included, at the scan's CSR data rows.
 *
 * <p>Open validation cross-checks the catalog node pair, multiplicities, stored direction set, and
 * relationship column layout before any page read. Missing directions, foreign/scan-function
 * storage, and non-native storage formats fail with the stable unsupported-feature diagnostic.
 *
 * <p>Lifetime: one open database file ({@code EXECUTION_GLOBAL}); the table borrows the catalog and
 * metadata snapshots and owns no buffers.
 */
public final class RelTable implements RelTableSource {

  /** The synthesized execution type of the implicit neighbor-ID column. */
  private static final LogicalTypeFrame INTERNAL_ID_TYPE =
      LogicalTypeFrame.scalar(
          LogicalTypeId.INTERNAL_ID.nativeCode(),
          PhysicalTypeId.INTERNAL_ID.nativeCode(),
          SerializedLogicalType.CATEGORY_INTERNAL);

  /** Support entry for the relationship table contract. */
  public static final SupportEntry SUPPORT =
      SupportEntry.implemented(
          "storage",
          "RelTable",
          "LBJ-storage-rel-table",
          java.util.Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.WORKER_LOCAL),
          "read-only directional CSR relationship reads of clean v0.22.1 files: persisted"
              + " directions, internal-ID neighbor/_ID columns, projected properties (nested types"
              + " included), packed one-hop expansion with an owned descriptor on the output chunk,"
              + " and exact degree/count helpers, all inside a read snapshot; writes, recursive"
              + " traversal, and index-backed access are not delivered");

  private final String tableName;
  private final long relTableId;
  private final long srcTableId;
  private final long dstTableId;
  private final String[] columnNames;
  private final LogicalTypeFrame[] columnTypes;
  private final Map<RelDirection, RelTableData> directions;
  private final long srcRows;
  private final long dstRows;
  private final BufferManager cache;

  private RelTable(
      String tableName,
      long relTableId,
      long srcTableId,
      long dstTableId,
      String[] columnNames,
      LogicalTypeFrame[] columnTypes,
      Map<RelDirection, RelTableData> directions,
      long srcRows,
      long dstRows,
      BufferManager cache) {
    this.tableName = tableName;
    this.relTableId = relTableId;
    this.srcTableId = srcTableId;
    this.dstTableId = dstTableId;
    this.columnNames = columnNames;
    this.columnTypes = columnTypes;
    this.directions = directions;
    this.srcRows = srcRows;
    this.dstRows = dstRows;
    this.cache = cache;
  }

  static RelTable open(
      CatalogEntry entry,
      CatalogEntry.RelTableInfo info,
      StorageMetadata.InnerRelStorage inner,
      Map<Long, Long> nodeTableRows,
      BufferManager cache) {
    if (!(entry.payload() instanceof CatalogEntry.RelGroupPayload payload)) {
      throw new FormatException(entry.name() + " is not a relationship-group entry");
    }
    List<RelDirection> stored;
    try {
      stored = RelDirection.storedDirections(payload);
    } catch (FormatException failure) {
      throw new FormatException(inner.sourceLocation() + ": " + failure.getMessage());
    }
    if (stored.isEmpty()) {
      throw new io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException(
          StorageContracts.STORAGE_TABLE,
          entry.name()
              + ": foreign/scan-function or non-native relationship storage is not a native CSR "
              + "read");
    }
    if (inner.srcTableId() != info.srcTableId() || inner.dstTableId() != info.dstTableId()) {
      throw new FormatException(
          inner.sourceLocation()
              + ": "
              + entry.name()
              + ": stored inner table node pair differs from the catalog declaration");
    }
    if (inner.srcMultiplicityCode() != info.srcMultiplicityCode()
        || inner.dstMultiplicityCode() != info.dstMultiplicityCode()) {
      throw new FormatException(
          inner.sourceLocation()
              + ": "
              + entry.name()
              + ": stored inner table multiplicities differ from the catalog");
    }
    if (inner.directions().size() != stored.size()) {
      throw new FormatException(
          inner.sourceLocation()
              + ": "
              + entry.name()
              + ": catalog stores "
              + stored.size()
              + " direction(s) but metadata carries "
              + inner.directions().size());
    }
    for (int i = 0; i < stored.size(); i++) {
      if (inner.directions().get(i).direction() != stored.get(i)) {
        throw new FormatException(
            inner.directions().get(i).sourceLocation()
                + ": "
                + entry.name()
                + ": direction "
                + inner.directions().get(i).direction()
                + " is not the catalog's "
                + stored.get(i));
      }
    }
    List<CatalogEntry.PropertyDefinition> definitions = payload.properties().definitions();
    int columnCount = 1;
    for (CatalogEntry.PropertyDefinition definition : definitions) {
      int columnId = payload.properties().columnIdOf(definition.propertyId());
      if (columnId < 1) {
        throw new FormatException(
            entry.name()
                + ": relationship property "
                + definition.name()
                + " maps to column "
                + columnId
                + " before the _ID column");
      }
      columnCount = Math.max(columnCount, columnId + 1);
    }
    String[] names = new String[columnCount];
    LogicalTypeFrame[] types = new LogicalTypeFrame[columnCount];
    names[0] = "NBR_ID";
    types[0] = INTERNAL_ID_TYPE;
    for (CatalogEntry.PropertyDefinition definition : definitions) {
      int columnId = payload.properties().columnIdOf(definition.propertyId());
      names[columnId] = definition.name();
      types[columnId] = definition.type();
    }
    for (int columnId = 1; columnId < columnCount; columnId++) {
      if (types[columnId] == null) {
        throw new FormatException(
            entry.name() + ": catalog leaves relationship column " + columnId + " undefined");
      }
    }
    Map<RelDirection, RelTableData> data = new EnumMap<>(RelDirection.class);
    for (RelDirection direction : stored) {
      StorageMetadata.RelDirectionStorage directionStorage = inner.direction(direction);
      if (directionStorage == null) {
        throw new FormatException(
            inner.sourceLocation() + ": " + entry.name() + ": missing metadata for " + direction);
      }
      RelTableData tableData =
          RelTableData.open(entry.name(), direction, inner, directionStorage, columnCount, cache);
      RelTableData.validateColumnTypes(entry.name(), tableData.groups(), types);
      data.put(direction, tableData);
    }
    Long srcRows = nodeTableRows.get(inner.srcTableId());
    Long dstRows = nodeTableRows.get(inner.dstTableId());
    if (srcRows == null || dstRows == null) {
      throw new FormatException(
          inner.sourceLocation()
              + ": "
              + entry.name()
              + ": relationship endpoints are absent from the node-table metadata");
    }
    return new RelTable(
        entry.name(),
        inner.relTableId(),
        inner.srcTableId(),
        inner.dstTableId(),
        names,
        types,
        data,
        srcRows,
        dstRows,
        cache);
  }

  /** The catalog name of the relationship table. */
  public String tableName() {
    return tableName;
  }

  /** The relationship table's catalog identifier. */
  public long relTableId() {
    return relTableId;
  }

  /** The source node table identifier. */
  public long srcTableId() {
    return srcTableId;
  }

  /** The destination node table identifier. */
  public long dstTableId() {
    return dstTableId;
  }

  /** The number of stored columns, including the implicit neighbor-ID column. */
  public int columnCount() {
    return columnNames.length;
  }

  /** The catalog name of one stored column. */
  public String columnName(int columnId) {
    return columnNames[columnId];
  }

  /**
   * The logical type of one stored column; column 0 is the synthesized neighbor internal ID, column
   * 1 is the catalog {@code _ID} property, and later columns are catalog relationship properties.
   */
  public LogicalTypeFrame columnType(int columnId) {
    return columnTypes[columnId];
  }

  /** Column types whose chunk statistics are signed integers in the physical domain. */
  private static final Set<LogicalTypeId> SIGNED_RANGE_TYPES =
      EnumSet.of(
          LogicalTypeId.INT8,
          LogicalTypeId.INT16,
          LogicalTypeId.INT32,
          LogicalTypeId.INT64,
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_TZ,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_SEC);

  /** Column types whose chunk statistics are unsigned integers. */
  private static final Set<LogicalTypeId> UNSIGNED_RANGE_TYPES =
      EnumSet.of(
          LogicalTypeId.UINT8, LogicalTypeId.UINT16, LogicalTypeId.UINT32, LogicalTypeId.UINT64);

  /**
   * The value range of column {@code columnId} as {@code {min, max}} doubles in the physical domain
   * (integers widened, {@code DATE} as days, timestamps as their raw count), the union of every
   * stored direction's column chunk statistics; null for any other type or when the table holds no
   * chunk of the column. Native persists no relationship column statistics, so this is the only
   * range source; it reads metadata only, never a page. Rows that were deleted can make the range
   * wider than the live values, which only weakens an estimate.
   */
  public double[] valueRange(int columnId) {
    LogicalTypeId type = columnTypes[columnId].type().id();
    boolean signed = SIGNED_RANGE_TYPES.contains(type);
    if (!signed && !UNSIGNED_RANGE_TYPES.contains(type)) {
      return null;
    }
    double min = Double.POSITIVE_INFINITY;
    double max = Double.NEGATIVE_INFINITY;
    for (RelTableData data : directions.values()) {
      for (CsrGroup group : data.groups()) {
        if (group.isEmpty()) {
          continue;
        }
        for (StorageMetadata.ColumnChunkData segment : group.chunks().get(columnId).segments()) {
          if (segment.metadata().numValues() == 0) {
            continue;
          }
          StorageMetadata.CompressionMetadata statistics = segment.metadata().compression();
          min = Math.min(min, physical(Codecs.narrow(statistics.min(), signed), signed));
          max = Math.max(max, physical(Codecs.narrow(statistics.max(), signed), signed));
        }
      }
    }
    return min > max ? null : new double[] {min, max};
  }

  private static double physical(long value, boolean signed) {
    return signed || value >= 0 ? value : Double.parseDouble(Long.toUnsignedString(value));
  }

  /** Whether the catalog stores {@code direction}. */
  public boolean stores(RelDirection direction) {
    return directions.containsKey(direction);
  }

  /** The table's stored directions in native order. */
  public List<RelDirection> storedDirections() {
    List<RelDirection> out = new ArrayList<>();
    for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
      if (directions.containsKey(direction)) {
        out.add(direction);
      }
    }
    return out;
  }

  /** The persisted collection of one stored direction, for storage-internal inspection. */
  RelTableData directionData(RelDirection direction) {
    return requireDirection(direction);
  }

  /** The persisted collection, or the stable unsupported-feature refusal. */
  private RelTableData requireDirection(RelDirection direction) {
    RelTableData data = directions.get(direction);
    if (data == null) {
      throw new io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException(
          StorageContracts.STORAGE_TABLE,
          tableName + ": direction " + direction + " is not stored by the catalog");
    }
    return data;
  }

  /**
   * Opens a reusable worker-local scan over {@code columnIds} (relationship column ids in output
   * order) inside {@code snapshot}, which must have been acquired on this table's file. The
   * projection must include the neighbor-ID column 0. {@code mask} may be {@code null}. The
   * governor/scope own the scan state's page-access frames and the packed descriptor's off-heap
   * buffers.
   */
  public RelTableScanState scan(
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> columnIds,
      SemiMask mask,
      ScanRowFilter rowFilter,
      MemoryGovernor governor,
      MemoryScope scope) {
    return scan(snapshot, direction, columnIds, mask, rowFilter, null, governor, scope);
  }

  /**
   * {@link #scan(ReadSnapshot, RelDirection, List, SemiMask, ScanRowFilter, MemoryGovernor,
   * MemoryScope)} narrowed by {@code window} while it has a temporal adjacency attached ({@link
   * RelTableSource#scan(ReadSnapshot, RelDirection, List, NodeOffsetMask, ScanRowFilter,
   * TemporalWindow, ProviderMemory)}).
   */
  public RelTableScanState scan(
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> columnIds,
      SemiMask mask,
      ScanRowFilter rowFilter,
      TemporalAdjacencyWindow window,
      MemoryGovernor governor,
      MemoryScope scope) {
    requireSnapshot(snapshot);
    if (columnIds.isEmpty()) {
      throw new FormatException(tableName + ": a scan must project at least one column");
    }
    if (!columnIds.contains(0)) {
      throw new FormatException(
          tableName + ": a relationship scan must project the neighbor-ID column 0");
    }
    int[] ids = new int[columnIds.size()];
    java.util.Set<Integer> seen = java.util.HashSet.newHashSet(ids.length);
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
    RelTableData tableData = requireDirection(direction);
    validateProjection(ids);
    return new RelTableScanState(
        this,
        tableData,
        ids,
        mask,
        rowFilter,
        window,
        cache,
        boundRowCount(tableData),
        neighborRowCount(tableData),
        tableData.nextRelOffset(),
        governor,
        scope);
  }

  /**
   * Rejects undecodable projected property bodies before a scan state is built, including over an
   * empty table or empty CSR group where no data column would otherwise be opened.
   */
  private void validateProjection(int[] ids) {
    for (int columnId : ids) {
      if (columnId < 2) {
        // The ID columns, and an absent column, have no stored layout to check.
        continue;
      }
      Column.layoutOf(
          columnType(columnId),
          tableName,
          columnId,
          columnName(columnId),
          StorageContracts.REL_TABLE);
    }
  }

  @Override
  public List<VectorLayout> scanVectorLayouts(int[] columnIds) {
    List<VectorLayout> layouts = new ArrayList<>(columnIds.length);
    for (int columnId : columnIds) {
      layouts.add(
          columnId == RelTableSource.ABSENT_COLUMN_ID
              ? null
              : columnId < 2
                  ? VectorLayout.internalId()
                  : Column.layoutOf(
                      columnType(columnId),
                      tableName(),
                      columnId,
                      columnName(columnId),
                      StorageContracts.REL_TABLE));
    }
    return layouts;
  }

  /** Convenience overload without a neighbor mask. */
  public RelTableScanState scan(
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> columnIds,
      MemoryGovernor governor,
      MemoryScope scope) {
    return scan(snapshot, direction, columnIds, null, null, governor, scope);
  }

  /**
   * The exact visible degree of {@code nodeOffset} in {@code direction}. Header lengths are used
   * only when the group's visibility tracks no hidden row and no neighbor mask applies. This and
   * the other degree/count overloads are allocating boundary helpers that open a temporary scan
   * state per call; hot paths use {@link RelTableScanState#degree} and {@link
   * RelTableScanState#count}.
   */
  public long degree(
      ReadSnapshot snapshot, MemoryGovernor governor, RelDirection direction, long nodeOffset) {
    return degree(snapshot, governor, direction, nodeOffset, null, new ScanMetrics());
  }

  /** Exact visible degree with an optional neighbor mask. */
  public long degree(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long nodeOffset,
      SemiMask mask) {
    return degree(snapshot, governor, direction, nodeOffset, mask, new ScanMetrics());
  }

  /**
   * Exact visible degree with an optional neighbor mask and caller-owned decode accounting. The
   * metrics receive pages read, header/data values decoded, and empty-mask skips for this helper.
   */
  public long degree(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long nodeOffset,
      SemiMask mask,
      ScanMetrics metrics) {
    if (governor == null || metrics == null) {
      throw new IllegalArgumentException("governor and metrics are required");
    }
    requireSnapshot(snapshot);
    RelTableData data = requireDirection(direction);
    long rows = boundRowCount(data);
    if (nodeOffset < 0 || nodeOffset >= rows) {
      throw new FormatException(
          tableName
              + " "
              + direction.lowerName()
              + ": degree node offset "
              + nodeOffset
              + " leaves the bound table's "
              + rows
              + " rows");
    }
    if (mask != null && mask.isEnabled() && mask.getNumMaskedNodes() == 0) {
      metrics.recordPagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY, 1);
      return 0;
    }
    CsrGroup group = data.groupFor(nodeOffset);
    if (group == null || group.isEmpty()) {
      return 0;
    }
    return countWithTemporaryState(data, governor, mask, metrics, nodeOffset, nodeOffset + 1);
  }

  /** The exact visible degree summed over {@code [start, endExclusive)}. */
  public long count(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long start,
      long endExclusive) {
    return count(snapshot, governor, direction, start, endExclusive, null, new ScanMetrics());
  }

  /** Exact visible degree summed over a half-open bound-node range with an optional mask. */
  public long count(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long start,
      long endExclusive,
      SemiMask mask) {
    return count(snapshot, governor, direction, start, endExclusive, mask, new ScanMetrics());
  }

  /**
   * Exact visible degree summed over a half-open bound-node range with an optional mask and
   * caller-owned decode accounting.
   */
  public long count(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long start,
      long endExclusive,
      SemiMask mask,
      ScanMetrics metrics) {
    if (governor == null || metrics == null) {
      throw new IllegalArgumentException("governor and metrics are required");
    }
    requireSnapshot(snapshot);
    if (endExclusive < start) {
      throw new IllegalArgumentException(
          "count range [" + start + ", " + endExclusive + ") is reversed");
    }
    RelTableData data = requireDirection(direction);
    long boundRows = boundRowCount(data);
    if (start < 0 || endExclusive > boundRows) {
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
              + boundRows
              + " rows");
    }
    if (start == endExclusive) {
      return 0;
    }
    if (mask != null && mask.isEnabled() && mask.getNumMaskedNodes() == 0) {
      metrics.recordPagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY, 1);
      return 0;
    }
    return countWithTemporaryState(data, governor, mask, metrics, start, endExclusive);
  }

  /**
   * Runs one degree or range count on a temporary single-use scan state under the caller's governor
   * and a private scope. These helpers sit at the inspection and test boundary and allocate a state
   * per call; hot callers keep a {@link RelTableScanState} and call its {@code count}/{@code
   * degree}.
   */
  private long countWithTemporaryState(
      RelTableData data,
      MemoryGovernor governor,
      SemiMask mask,
      ScanMetrics metrics,
      long start,
      long endExclusive) {
    try (MemoryScope scope = MemoryScope.create(tableName + "-count", ScopeRole.WORKER);
        RelTableScanState state =
            new RelTableScanState(
                this,
                data,
                new int[] {0},
                mask,
                null,
                null,
                cache,
                boundRowCount(data),
                neighborRowCount(data),
                data.nextRelOffset(),
                governor,
                scope)) {
      long result = state.count(start, endExclusive);
      metrics.accumulate(state.metrics());
      return result;
    }
  }

  private void requireSnapshot(ReadSnapshot snapshot) {
    if (snapshot == null) {
      throw new IllegalArgumentException("snapshot");
    }
    PageFileSnapshot.of(snapshot, cache.file(), tableName);
  }

  public long storedListRows(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long start,
      long endExclusive) {
    if (governor == null) {
      throw new IllegalArgumentException("governor is required");
    }
    requireSnapshot(snapshot);
    RelTableData data = requireDirection(direction);
    CsrGroup group = data.groupFor(start);
    if (start >= endExclusive || group == null || group.isEmpty()) {
      return 0;
    }
    try (MemoryScope scope = MemoryScope.create(tableName + "-list-rows", ScopeRole.WORKER);
        RelTableScanState state =
            new RelTableScanState(
                this,
                data,
                new int[] {0},
                null,
                null,
                null,
                cache,
                boundRowCount(data),
                neighborRowCount(data),
                data.nextRelOffset(),
                governor,
                scope)) {
      return state.storedRows(start, endExclusive);
    }
  }

  public long[] longLists(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long start,
      long endExclusive,
      long minLength) {
    if (governor == null) {
      throw new IllegalArgumentException("governor is required");
    }
    requireSnapshot(snapshot);
    RelTableData data = requireDirection(direction);
    CsrGroup group = data.groupFor(start);
    if (start >= endExclusive || group == null || group.isEmpty()) {
      return new long[0];
    }
    try (MemoryScope scope = MemoryScope.create(tableName + "-long-lists", ScopeRole.WORKER);
        RelTableScanState state =
            new RelTableScanState(
                this,
                data,
                new int[] {0},
                null,
                null,
                null,
                cache,
                boundRowCount(data),
                neighborRowCount(data),
                data.nextRelOffset(),
                governor,
                scope)) {
      return state.longLists(start, endExclusive, minLength);
    }
  }

  @Override
  public long boundRowCount(RelDirection direction) {
    return boundRowCount(requireDirection(direction));
  }

  private long boundRowCount(RelTableData data) {
    return data.direction() == RelDirection.FWD ? srcRows : dstRows;
  }

  private long neighborRowCount(RelTableData data) {
    return data.direction() == RelDirection.FWD ? dstRows : srcRows;
  }

  PageFile file() {
    return cache.file();
  }

  /** The page cache this table reads through. */
  BufferManager cache() {
    return cache;
  }

  static String unsigned(long value) {
    return CatalogEntryId.ofUnsigned(value).toUnsignedString();
  }

  // The storage SPI: the engine lends its own memory, masks and windows, unwrapped once per call.

  @Override
  public RelTableScanState scan(
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> columnIds,
      NodeOffsetMask mask,
      ScanRowFilter rowFilter,
      TemporalWindow window,
      ProviderMemory memory) {
    GovernedMemory governed = GovernedMemory.of(memory);
    return scan(
        snapshot,
        direction,
        columnIds,
        SemiMask.of(mask),
        rowFilter,
        TemporalAdjacencyWindow.of(window),
        governed.governor(),
        governed.scope());
  }

  @Override
  public long storedListRows(
      ReadSnapshot snapshot,
      ProviderMemory memory,
      RelDirection direction,
      long start,
      long endExclusive) {
    return storedListRows(
        snapshot, GovernedMemory.of(memory).governor(), direction, start, endExclusive);
  }

  @Override
  public long[] longLists(
      ReadSnapshot snapshot,
      ProviderMemory memory,
      RelDirection direction,
      long start,
      long endExclusive,
      long minLength) {
    return longLists(
        snapshot, GovernedMemory.of(memory).governor(), direction, start, endExclusive, minLength);
  }

  @Override
  public long degree(
      ReadSnapshot snapshot, ProviderMemory memory, RelDirection direction, long nodeOffset) {
    return degree(snapshot, GovernedMemory.of(memory).governor(), direction, nodeOffset);
  }

  @Override
  public long count(
      ReadSnapshot snapshot,
      ProviderMemory memory,
      RelDirection direction,
      long start,
      long endExclusive) {
    return count(snapshot, GovernedMemory.of(memory).governor(), direction, start, endExclusive);
  }
}
