package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableScanState;
import io.github.semyonsinchenko.ladybug4j.storage.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The node-table scan source: native {@code ScanNodeTable} ({@code
 * src/processor/operator/scan/scan_node_table.cpp}). Workers draw node-group morsels from {@link
 * NodeScanMorsels}, scan every batch of a morsel before drawing the next, and emit only non-empty
 * batches. The internal ID and the projected properties are written into vector slots {@code [0,
 * k)} of the node's chunk; committed visibility and pushed column predicates are applied by the
 * storage scan state.
 *
 * <p>A scan targeted by semi maskers reads, per table, their merged mask (design D13): a morsel
 * whose offset range holds no masked offset is skipped before its storage range opens, and the
 * storage scan state skips empty 2048-row ranges and intersects rows with the mask before decoding
 * any column.
 *
 * <p>Pushed predicates are zone-map hints: the planner keeps a filter applying the same conjunct,
 * so a predicate storage cannot take is simply not pushed.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); each worker opens one storage scan
 * state per table lazily and reuses it for every later morsel of that table.
 */
public final class ScanNodeTable implements PhysicalOperator {

  /** One scanned table: its storage handle, projected column IDs, and pushed predicates. */
  record TableScan(
      NodeTable table, List<Integer> columnIds, Map<Integer, ColumnPredicateSet> predicates) {

    TableScan {
      columnIds = List.copyOf(columnIds);
      predicates = Map.copyOf(predicates);
    }
  }

  private final int id;
  private final String alias;
  private final List<TableScan> tables;
  private final int chunkPosition;
  private final int hash;

  ScanNodeTable(int id, String alias, List<TableScan> tables, int chunkPosition) {
    this.id = id;
    this.alias = alias;
    this.tables = List.copyOf(tables);
    this.chunkPosition = chunkPosition;
    this.hash = 31 * id + PhysicalOperatorType.SCAN_NODE_TABLE.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.SCAN_NODE_TABLE;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of();
  }

  @Override
  public boolean isSource() {
    return true;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    List<NodeTable> handles = new ArrayList<>(tables.size());
    long[] tableIds = new long[tables.size()];
    for (int t = 0; t < tables.size(); t++) {
      handles.add(tables.get(t).table());
      tableIds[t] = tables.get(t).table().tableId();
    }
    NodeScanMorsels morsels = NodeScanMorsels.plan(handles, context.options().maxThreads());
    morsels.bindMasks(MaskBindings.resolve(context, context.maskersOf(id), tableIds));
    return morsels;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
    return new LocalState(worker);
  }

  @Override
  public String describe() {
    List<String> names = new ArrayList<>();
    int predicates = 0;
    for (TableScan scan : tables) {
      names.add(scan.table().tableName());
      predicates += scan.predicates().size();
    }
    return "tables="
        + names
        + " alias="
        + alias
        + " columns="
        + tables.getFirst().columnIds()
        + " pushedPredicates="
        + predicates
        + " out=chunk "
        + chunkPosition;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class LocalState extends StreamingState {

    private final DataChunk chunk;
    private final NodeScanMorsels morsels;
    private final NodeTableScanState[] scans;
    private final List<VectorLayout> layouts;
    private NodeTableScanState current;

    LocalState(WorkerContext worker) {
      super(id, worker);
      this.chunk = worker.chunk(chunkPosition);
      this.morsels = (NodeScanMorsels) worker.execution().sharedState(id);
      this.scans = new NodeTableScanState[tables.size()];
      this.layouts = layoutsOf(tables.getFirst());
      VectorLayouts.install(chunk, layouts, worker.governor(), worker.scope());
    }

    private NodeTableScanState open(int tableIndex) {
      NodeTableScanState scan = scans[tableIndex];
      if (scan == null) {
        TableScan table = tables.get(tableIndex);
        scan =
            table
                .table()
                .scan(
                    worker.snapshot(),
                    table.columnIds(),
                    table.predicates(),
                    morsels.masks().mask(tableIndex),
                    worker.governor(),
                    worker.scope());
        scans[tableIndex] = scan;
        if (tableIndex > 0 && !scan.vectorLayouts().equals(layouts)) {
          throw new IllegalStateException(
              "multi-table node scan: "
                  + table.table().tableName()
                  + " decodes to different vector layouts than "
                  + tables.getFirst().table().tableName());
        }
      }
      return scan;
    }

    @Override
    boolean next() {
      while (true) {
        if (current != null && current.next(chunk)) {
          int rows = chunk.rowCount();
          profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, rows);
          profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, rows);
          return true;
        }
        worker.checkCancelled(operatorId);
        if (completedEarly()) {
          current = null;
          return false;
        }
        int morsel = morsels.next();
        if (morsel < 0) {
          current = null;
          worker.morsels().sourceExhausted();
          return false;
        }
        int tableIndex = morsels.tableIndex(morsel);
        long start = morsels.start(morsel);
        long end = morsels.end(morsel);
        profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        SemiMask mask = morsels.masks().mask(tableIndex);
        if (mask != null && !mask.anyMasked(start, end)) {
          current = null;
          worker.morsels().morselClaimed(operatorId, start, end, null);
          profile.add(QueryProfile.Metric.MASK_GROUPS_SKIPPED, operatorId, 1);
          continue;
        }
        current = open(tableIndex);
        worker.morsels().morselClaimed(operatorId, start, end, current.metrics());
        current.openRange(start, end);
      }
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      for (int i = 0; i < scans.length; i++) {
        NodeTableScanState scan = scans[i];
        if (scan == null) {
          continue;
        }
        scans[i] = null;
        recordStorage(profile, operatorId, scan.metrics());
        try {
          scan.close();
        } catch (RuntimeException closeFailure) {
          failure = Cleanup.attach(failure, closeFailure);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  private static List<VectorLayout> layoutsOf(TableScan scan) {
    int[] columnIds = new int[scan.columnIds().size()];
    for (int i = 0; i < columnIds.length; i++) {
      columnIds[i] = scan.columnIds().get(i);
    }
    return scan.table().scanVectorLayouts(columnIds);
  }

  static void recordStorage(OperatorProfile profile, int operatorId, ScanMetrics metrics) {
    profile.add(QueryProfile.Metric.BYTES_READ, operatorId, metrics.bytesRead());
    profile.add(QueryProfile.Metric.BYTES_DECOMPRESSED, operatorId, metrics.bytesDecompressed());
    profile.add(QueryProfile.Metric.PAGES_READ, operatorId, metrics.pagesRead());
    profile.add(
        QueryProfile.Metric.MASK_PAGES_SKIPPED,
        operatorId,
        metrics.pagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY));
    profile.add(
        QueryProfile.Metric.MASK_ROWS_FILTERED, operatorId, metrics.rowsDroppedBySemiMask());
    profile.add(
        QueryProfile.Metric.MASK_EDGES_FILTERED, operatorId, metrics.rowsDroppedByNeighborMask());
    profile.add(
        QueryProfile.Metric.BYTES_COPIED, operatorId, metrics.snapshot().bytesCopiedTotal());
  }
}
