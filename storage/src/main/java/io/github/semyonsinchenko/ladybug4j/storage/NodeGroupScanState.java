package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.ColumnChunk;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import java.util.List;

/**
 * The per-worker scan state of one node group: the projected columns opened for the chunked group
 * currently being scanned, their pushed predicates, the visibility of that chunked group, and the
 * decode accounting. Mirrors the per-chunked-group part of the native {@code NodeGroupScanState}.
 *
 * <p>Only projected columns are ever opened here, which is the observable projection contract: an
 * unprojected column never resolves a codec, never pins a page, and never decodes a value.
 *
 * <p>Lifetime: one open scan, single worker ({@code WORKER_LOCAL}); columns are reopened whenever
 * the scan advances to the next chunked group.
 */
public final class NodeGroupScanState {

  /** The scanned table's id, for synthesized internal IDs. */
  final long tableId;

  /**
   * The projected column id per output slot; {@link NodeTable#INTERNAL_ID_COLUMN_ID} synthesizes
   * IDs.
   */
  final int[] columnIds;

  /** The pushed predicate set per output slot. */
  final ColumnPredicateSet[] predicates;

  /** The opened column per output slot; {@code null} until the chunked group is opened. */
  final Column[] columns;

  /** The enabled semi mask, or {@code null}. */
  final SemiMask semiMask;

  /** The scan predicates evaluated before the rest of the projection decodes, or {@code null}. */
  final ScanRowFilter rowFilter;

  /** The decode accounting of this scan. */
  final ScanMetrics metrics = new ScanMetrics();

  /**
   * Shared ascending position scratch for one morsel, grown by {@link #positionScratch(int)} to the
   * largest morsel scanned, at most the vector capacity.
   */
  private int[] positionScratch = HeapScratch.emptyInts();

  /** The row indices that pass the scan predicates, grown like the position scratch. */
  private int[] keptScratch = HeapScratch.emptyInts();

  /** Per output slot, whether it holds the current survivors of a staged scan-predicate pass. */
  private final boolean[] currentSlots;

  /** Per scan-predicate stage, its dictionary outcomes, created on the stage's first use. */
  private DictionaryVerdicts[] dictionaryVerdicts;

  private final String tableName;
  private final String[] columnNames;
  private final LogicalTypeFrame[] columnTypes;

  /** The scan's page pins; set by the owning table scan state. */
  PagePins frames;

  /** The scan's reusable decode scratch; set by the owning table scan state. */
  DecodeScratch scratch;

  private CommittedVisibility visibility = CommittedVisibility.FULLY_VISIBLE;
  private ChunkedNodeGroup openedForChunkedGroup;

  /** The chunked group being scanned within its node group; {@code -1} before the first morsel. */
  int chunkedGroupIdx = -1;

  /** The absolute row to scan next, inside the current node group. */
  long nextRowToScan;

  /**
   * The group-local row at which the current group's scan stops; set per group by the table scan.
   */
  long scanEndRow = Long.MAX_VALUE;

  /**
   * The rows of one batch: the capacity of the caller's output chunk, the execution's vector
   * capacity (native {@code DEFAULT_VECTOR_CAPACITY}); set by the table scan per batch.
   */
  int batchCapacity;

  /**
   * The rank slice of every window this scan keeps, {@code slice} of {@code sliceCount}: see {@link
   * NodeTableScan#openRange(long, long, int, int)}. One slice of one keeps every row.
   */
  int slice;

  int sliceCount = 1;

  /** The position scratch, grown once per morsel to hold {@code rows} positions. */
  int[] positionScratch(int rows) {
    positionScratch = HeapScratch.ensure(positionScratch, rows, batchCapacity);
    return positionScratch;
  }

  /** The kept-row scratch of the scan predicates, grown once per morsel to {@code rows}. */
  int[] keptScratch(int rows) {
    keptScratch = HeapScratch.ensure(keptScratch, rows, batchCapacity);
    return keptScratch;
  }

  /** The per-slot flags of a staged scan-predicate pass, reused across batches. */
  boolean[] currentSlots() {
    return currentSlots;
  }

  /** The dictionary outcomes of scan-predicate stage {@code stage} of {@code stages}. */
  DictionaryVerdicts dictionaryVerdicts(int stage, int stages) {
    if (dictionaryVerdicts == null) {
      dictionaryVerdicts = new DictionaryVerdicts[stages];
    }
    DictionaryVerdicts verdicts = dictionaryVerdicts[stage];
    if (verdicts == null) {
      verdicts = new DictionaryVerdicts();
      dictionaryVerdicts[stage] = verdicts;
    }
    return verdicts;
  }

  /** The current position scratch length, for tests. */
  int positionScratchLength() {
    return positionScratch.length;
  }

  NodeGroupScanState(
      String tableName,
      long tableId,
      String[] columnNames,
      LogicalTypeFrame[] columnTypes,
      int[] columnIds,
      ColumnPredicateSet[] predicates,
      SemiMask semiMask,
      ScanRowFilter rowFilter) {
    this.columns = new Column[columnIds.length];
    this.tableName = tableName;
    this.tableId = tableId;
    this.columnNames = columnNames;
    this.columnTypes = columnTypes;
    this.columnIds = columnIds;
    this.predicates = predicates;
    this.semiMask = semiMask;
    this.rowFilter = rowFilter;
    this.currentSlots = new boolean[columnIds.length];
  }

  /**
   * The page streams one chunked group of this projection may read at once: a value and a null
   * stream per stored column, plus the three dictionary sub-chunks of a string column.
   */
  /** Whether a slot's values are synthesized or absent rather than read from a stored column. */
  static boolean synthesized(int columnId) {
    return columnId == NodeTable.INTERNAL_ID_COLUMN_ID
        || columnId == NodeTable.UNREAD_ID_COLUMN_ID
        || columnId == NodeTable.ABSENT_COLUMN_ID;
  }

  int streamCount() {
    int streams = 0;
    for (int columnId : columnIds) {
      if (synthesized(columnId)) {
        continue;
      }
      streams +=
          streams(
              Column.layoutOf(columnTypes[columnId], tableName, columnId, columnNames[columnId]));
    }
    return streams;
  }

  /**
   * The page streams one column of {@code layout} reads per segment: values and nulls, a string's
   * index and two dictionary bodies, and a list's or array's nulls, sizes, and end offsets above
   * its element column.
   */
  private static int streams(
      io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout layout) {
    return switch (layout.form()) {
      case UTF8 -> 5;
      case LIST, FIXED_LIST -> 3 + streams(layout.child(0));
      case BOOLEAN, FIXED_WIDTH, INTERNAL_ID, STRUCT, DENSE_UNION, UNSUPPORTED -> 2;
    };
  }

  /**
   * Opens the projected columns of one chunked group, unless they are already open for it. Only
   * resolves metadata and codecs; no page is read.
   */
  void openColumnsFor(
      ChunkedNodeGroup chunkedGroup, int chunkedGroupIdx, List<ColumnChunk> chunks) {
    if (openedForChunkedGroup == chunkedGroup) {
      return;
    }
    for (int slot = 0; slot < columnIds.length; slot++) {
      if (synthesized(columnIds[slot])) {
        continue;
      }
      columns[slot] =
          Column.open(
              tableName,
              columnIds[slot],
              columnNames[columnIds[slot]],
              columnTypes[columnIds[slot]],
              chunks.get(columnIds[slot]),
              frames,
              scratch,
              chunkedGroup.numRows(),
              metrics,
              StorageContracts.NODE_TABLE,
              0,
              chunkedGroup.segmentCache(),
              columnIds[slot]);
    }
    openedForChunkedGroup = chunkedGroup;
  }

  /** Whether any pushed predicate is proven false by the chunked group's merged statistics. */
  boolean zoneMapProvesIrrelevant() {
    for (int slot = 0; slot < columns.length; slot++) {
      if (predicates[slot].isEmpty()) {
        continue;
      }
      Column column = columns[slot];
      if (column.zoneMapProvesIrrelevant(predicates[slot])) {
        return true;
      }
    }
    return false;
  }

  /** The page count the projected columns would read, for skip accounting. */
  long projectedPageCount() {
    long pages = 0;
    for (Column column : columns) {
      if (column != null) {
        pages += column.pageCount();
      }
    }
    return pages;
  }
}
