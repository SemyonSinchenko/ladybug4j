package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableScan;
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
 * <p>A scan targeted by semi maskers reads, per table, their merged mask: a morsel whose offset
 * range holds no masked offset is skipped before its storage range opens, and the storage scan
 * state skips empty 2048-row ranges and intersects rows with the mask before decoding any column.
 *
 * <p>Pushed predicates are zone-map hints: the planner keeps a filter applying the same conjunct,
 * so a predicate storage cannot take is simply not pushed.
 *
 * <p>Scan predicates are error-free conjuncts of the filters directly above the scan, in cost
 * order: the storage scan decodes the slots they read, evaluates them, and decodes the rest of the
 * projection only for the rows that pass. The filters above still apply every one.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); each worker opens one storage scan
 * state per table lazily and reuses it for every later morsel of that table.
 */
public final class ScanNodeTable implements PredicateScan {

  /** One scanned table: its storage handle, projected column IDs, and pushed predicates. */
  record TableScan(
      NodeTableSource table, List<Integer> columnIds, Map<Integer, ColumnPredicateSet> predicates) {

    TableScan {
      columnIds = List.copyOf(columnIds);
      predicates = Map.copyOf(predicates);
    }
  }

  private final int id;
  private final String alias;
  private final List<TableScan> tables;
  private final List<VectorLayout> layouts;
  private final int chunkPosition;
  private final ScanPredicates scanPredicates;

  /**
   * Whether the scan owns its predicates: no filter above applies them again, so it applies them to
   * every batch; otherwise the filters stay and the scan samples (requirement "Scan predicates that
   * keep most rows are sampled").
   */
  private final boolean owned;

  private final int hash;

  ScanNodeTable(int id, String alias, List<TableScan> tables, int chunkPosition) {
    this(id, alias, tables, chunkPosition, List.of(), false);
  }

  /** A scan with the scan predicates its layouts take ({@link ScanPredicates#of}). */
  ScanNodeTable(
      int id,
      String alias,
      List<TableScan> tables,
      int chunkPosition,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean owned) {
    this.id = id;
    this.alias = alias;
    this.tables = List.copyOf(tables);
    this.layouts = sharedLayouts(this.tables);
    this.scanPredicates = ScanPredicates.of(scanPredicates, layouts);
    this.owned = owned && !this.scanPredicates.isEmpty();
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
  public boolean repeatableSource() {
    return true;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    List<NodeTableSource> handles = new ArrayList<>(tables.size());
    long[] tableIds = new long[tables.size()];
    for (int t = 0; t < tables.size(); t++) {
      handles.add(tables.get(t).table());
      tableIds[t] = tables.get(t).table().tableId();
    }
    MaskBindings masks = MaskBindings.resolve(context, context.maskersOf(id), tableIds);
    try {
      return NodeScanMorsels.plan(
          handles,
          context.options().maxThreads(),
          context.options().splitEveryNodeTable(),
          masks,
          context.options().rowsPerWorker());
    } catch (RuntimeException | Error failure) {
      masks.close();
      throw failure;
    }
  }

  @Override
  public long exactWork(ExecutionContext context) {
    return ((NodeScanMorsels) context.sharedState(id)).rows();
  }

  @Override
  public int splitMorsels(ExecutionContext context, int workers, int minimumRows) {
    NodeScanMorsels morsels = (NodeScanMorsels) context.sharedState(id);
    if (selectsWithoutPredicates()) {
      morsels.split(workers, minimumRows);
    }
    return morsels.morselCount();
  }

  /**
   * Splits the morsels of a scan whose first expanding operator is {@code extend}, an extend that
   * {@linkplain ScanRelTable#splitsLists splits lists}, for {@code workers} workers, and returns
   * the morsels handed out. A scan that cannot be sliced (scan or pushed predicates), or that
   * already has {@link Pipeline#SLICES_PER_WORKER} ranges per worker, keeps the order of slices
   * first, list replicas only where no range was sliced. Otherwise list replicas come first, and
   * then the ranges' own morsels are sliced into about {@link Pipeline#SLICES_PER_WORKER} pieces
   * per worker: a range whose nodes own a few long lists is otherwise one morsel holding most of
   * the edges (a range sliced before its replicas could not be replicated), and a range's own
   * morsel, which expands its short lists whole, otherwise holds the rest.
   */
  int spreadFanOut(ExecutionContext context, int workers, int minimumRows, ScanRelTable extend) {
    NodeScanMorsels morsels = (NodeScanMorsels) context.sharedState(id);
    int pieces = workers * Pipeline.SLICES_PER_WORKER;
    if (!selectsWithoutPredicates() || morsels.morselCount() >= pieces) {
      splitMorsels(context, workers, minimumRows);
      return sliceLists(context, workers, extend);
    }
    sliceLists(context, workers, extend);
    morsels.split(workers, minimumRows, pieces);
    return morsels.morselCount();
  }

  /**
   * Replicates the heavy ranges of this scan for the list slices of {@code extend}, the first
   * operator after it that expands (see {@link NodeScanMorsels#sliceLists}), and returns the
   * morsels handed out. A range is heavy by the stored list rows of {@code extend}'s scans bound to
   * its table, from two list offsets per range; only a heavy range's list lengths are read, to find
   * its long lists and mark them in the replicas' mask. No list is decoded.
   */
  int sliceLists(ExecutionContext context, int workers, ScanRelTable extend) {
    NodeScanMorsels morsels = (NodeScanMorsels) context.sharedState(id);
    if (!morsels.maySliceLists(workers)) {
      return morsels.morselCount();
    }
    int count = morsels.morselCount();
    long[] listRows = new long[count];
    long total = 0;
    for (int m = 0; m < count; m++) {
      long tableId = tables.get(morsels.tableIndex(m)).table().tableId();
      for (ScanRelTable.RelScan scan : extend.relScans()) {
        if (scan.boundTableId() == tableId) {
          listRows[m] +=
              scan.table()
                  .storedListRows(
                      context.snapshot(),
                      context.governor(),
                      scan.direction(),
                      morsels.start(m),
                      Math.min(morsels.end(m), scan.table().boundRowCount(scan.direction())));
        }
      }
      total = Math.addExact(total, listRows[m]);
    }
    int[] rangeSlices = new int[count];
    SemiMask[] replicaMasks = new SemiMask[tables.size()];
    long sliceRows = NodeScanMorsels.LIST_SLICE_ROWS;
    try {
      for (int m = 0; m < count; m++) {
        rangeSlices[m] = 1;
        if (!NodeScanMorsels.heavy(listRows[m], total, workers)) {
          continue;
        }
        int t = morsels.tableIndex(m);
        long tableId = tables.get(t).table().tableId();
        SemiMask tableMask = morsels.masks().mask(t);
        for (ScanRelTable.RelScan scan : extend.relScans()) {
          if (scan.boundTableId() != tableId) {
            continue;
          }
          long[] pairs =
              scan.table()
                  .longLists(
                      context.snapshot(),
                      context.governor(),
                      scan.direction(),
                      morsels.start(m),
                      Math.min(morsels.end(m), scan.table().boundRowCount(scan.direction())),
                      sliceRows);
          for (int k = 0; k < pairs.length; k += 2) {
            long node = pairs[k];
            if (tableMask != null && tableMask.isEnabled() && !tableMask.isMasked(node)) {
              continue;
            }
            int slices = RelTableScan.listSlices(pairs[k + 1], workers, sliceRows);
            rangeSlices[m] = Math.max(rangeSlices[m], slices);
            if (replicaMasks[t] == null) {
              replicaMasks[t] =
                  SemiMask.create(
                      morsels.tableEnd(t) - 1, context.governor(), context.queryScope());
            }
            replicaMasks[t].mask(node);
          }
        }
      }
      for (SemiMask mask : replicaMasks) {
        if (mask != null) {
          mask.enable();
        }
      }
      morsels.sliceLists(workers, sliceRows, rangeSlices, replicaMasks);
    } catch (RuntimeException failure) {
      for (SemiMask mask : replicaMasks) {
        if (mask != null) {
          try {
            mask.close();
          } catch (RuntimeException closeFailure) {
            failure.addSuppressed(closeFailure);
          }
        }
      }
      throw failure;
    }
    return morsels.morselCount();
  }

  /**
   * Whether this scan has no scan predicate and no pushed predicate. Only such a scan is sliced:
   * each slice decodes its range again, which the fan-out of the rows it emits repays only when it
   * emits the rows it decodes (a semi mask is applied before decoding); and sampled scan predicates
   * are worker-local, so slices of one range could cut different selections.
   */
  private boolean selectsWithoutPredicates() {
    if (!scanPredicates.isEmpty()) {
      return false;
    }
    for (TableScan table : tables) {
      if (!table.predicates().isEmpty()) {
        return false;
      }
    }
    return true;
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
        + scanPredicates.describe(owned ? "predicates" : "scanPredicates")
        + " out=chunk "
        + chunkPosition;
  }

  /**
   * One single-filter region per scan predicate stage, in evaluation order, over this scan's chunk:
   * the stage evaluates over rows {@code [0, count)} of the decoded window, whose read slots hold
   * the rows' values.
   */
  @Override
  public List<ExpressionStageRegion> predicateStages() {
    List<ExpressionStageRegion> regions = new ArrayList<>();
    for (ScanPredicates.Candidate candidate : scanPredicates.ordered()) {
      List<DataPos> inputs = new ArrayList<>(candidate.slots().size());
      for (int slot : candidate.slots()) {
        inputs.add(new DataPos(chunkPosition, slot));
      }
      regions.add(
          new ExpressionStageRegion(
              List.of(id),
              inputs,
              List.of(),
              List.of(
                  new ExpressionStageRegion.FilterStep(
                      id, candidate.expression(), chunkPosition, List.of(chunkPosition))),
              java.util.Set.of()));
    }
    return regions;
  }

  /**
   * The estimated pass fraction below which a scan that decodes columns its predicates do not read
   * owns them. On c7i.4xlarge (scenario-medium, 1 and 8 workers, eager and interpreted) owned
   * predicates took 0.93 to 0.98 of the sampled time at half the rows kept and lost by 1.27 to 1.29
   * at nine in ten; the range between was not measured.
   */
  static final double OWNED_PASS_FRACTION = 0.5;

  /** The scanned tables with their columns and zone-map predicates, for tests. */
  List<TableScan> tables() {
    return tables;
  }

  /** The scan predicates in evaluation order, for tests. */
  ScanPredicates scanPredicates() {
    return scanPredicates;
  }

  /**
   * Whether the scan may own its predicates: every scanned table's source applies the row filter
   * ({@code NodeTableSource.appliesRowFilter}), and either the predicates read every property slot
   * the scan decodes or the statistics estimate that they keep less than {@link
   * #OWNED_PASS_FRACTION} of the rows. Owning them in the first case gives up no lazily decoded
   * column: the scan evaluates each conjunct once and the filters above are not mapped. When the
   * scan decodes other columns, an owned predicate gathers them at the kept rows instead of
   * decoding them contiguously once sampling has stopped, which pays only when few rows pass. A
   * default selectivity is no estimate here: those predicates stay sampled.
   */
  boolean mayOwnPredicates() {
    if (scanPredicates.isEmpty()) {
      return false;
    }
    if (!scanPredicates.readsEverySlotFrom(1, layouts.size())
        && !(scanPredicates.statisticsPassFraction() < OWNED_PASS_FRACTION)) {
      return false;
    }
    for (TableScan table : tables) {
      if (!table.table().appliesRowFilter()) {
        return false;
      }
    }
    return true;
  }

  /** Whether the scan owns its predicates, whose filters are then not mapped. */
  boolean ownsPredicates() {
    return owned;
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
    private final NodeTableScan[] scans;
    private final List<VectorLayout> layouts;
    private final ScanPredicateFilter predicateFilter;
    private NodeTableScan current;
    private int slice;
    private int sliceCount = 1;

    LocalState(WorkerContext worker) {
      super(id, worker);
      this.chunk = worker.chunk(chunkPosition);
      this.morsels = (NodeScanMorsels) worker.execution().sharedState(id);
      // A table's scan at its index, its replicas' scan (through the replica mask) after them.
      this.scans = new NodeTableScan[2 * tables.size()];
      this.layouts = ScanNodeTable.this.layouts;
      VectorLayouts.install(chunk, layouts, worker);
      this.predicateFilter = scanPredicates.newFilter(owned, -1);
      if (predicateFilter != null) {
        predicateFilter.open(worker, id, worker.execution().stageBindings().predicateKernelsAt(id));
      }
    }

    private NodeTableScan open(int tableIndex, boolean replica) {
      int scanIndex = replica ? tables.size() + tableIndex : tableIndex;
      NodeTableScan scan = scans[scanIndex];
      if (scan == null) {
        TableScan table = tables.get(tableIndex);
        scan =
            table
                .table()
                .scan(
                    worker.snapshot(),
                    table.columnIds(),
                    table.predicates(),
                    replica ? morsels.replicaMask(tableIndex) : morsels.masks().mask(tableIndex),
                    predicateFilter,
                    worker.governor(),
                    worker.scope());
        scans[scanIndex] = scan;
        requireSharedLayouts(table, scan.vectorLayouts(), layouts);
      }
      return scan;
    }

    @Override
    boolean next() {
      while (true) {
        if (current != null && current.next(chunk)) {
          int rows = chunk.rowCount();
          if (sliceCount > 1) {
            // The slice's share of the batch rows, also for a slice that keeps none: the slices of
            // a range count its rows once, whatever the selection held when it was cut.
            rows =
                (int) ((long) rows * (slice + 1) / sliceCount - (long) rows * slice / sliceCount);
            if (!keepSlice()) {
              profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, rows);
              profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, rows);
              continue;
            }
          }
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
        slice = morsels.slice(morsel);
        sliceCount = morsels.sliceCount(morsel);
        int listSlice = morsels.listSlice(morsel);
        worker
            .morsels()
            .listSlice(listSlice, morsels.listSliceCount(morsel), morsels.listSliceRows());
        profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        // A replica scans only the range's long lists' nodes, through the replica mask.
        boolean replica = listSlice > 0;
        SemiMask mask =
            replica ? morsels.replicaMask(tableIndex) : morsels.masks().mask(tableIndex);
        if (mask != null && !mask.anyMasked(start, end)) {
          current = null;
          worker.morsels().morselClaimed(operatorId, start, end, null);
          profile.add(QueryProfile.Metric.MASK_GROUPS_SKIPPED, operatorId, 1);
          continue;
        }
        current = open(tableIndex, replica);
        worker.morsels().morselClaimed(operatorId, start, end, current.metrics());
        current.openRange(start, end);
      }
    }

    /**
     * Keeps this worker's slice of the batch just read: the selected positions of rank {@code
     * [s*slice/n, s*(slice+1)/n)}; false when it holds none of them.
     */
    private boolean keepSlice() {
      int selected = (int) chunk.state().selection().selectedCount();
      int from = (int) ((long) selected * slice / sliceCount);
      int to = (int) ((long) selected * (slice + 1) / sliceCount);
      if (from == to) {
        return false;
      }
      if (to < selected) {
        SelectionEdits.keepPrefix(chunk, to);
      }
      if (from > 0) {
        SelectionEdits.dropPrefix(chunk, from);
      }
      return true;
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      for (int i = 0; i < scans.length; i++) {
        NodeTableScan scan = scans[i];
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
      if (predicateFilter != null) {
        try {
          predicateFilter.close();
        } catch (RuntimeException closeFailure) {
          failure = Cleanup.attach(failure, closeFailure);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  /**
   * The output layout per slot shared by every scanned table: the layout of the tables that store
   * the slot's column; a table without the column ({@link NodeTableSource#ABSENT_COLUMN_ID}) writes
   * nulls into it.
   */
  private static List<VectorLayout> sharedLayouts(List<TableScan> tables) {
    List<VectorLayout> shared = new java.util.ArrayList<>(layoutsOf(tables.getFirst()));
    for (TableScan table : tables) {
      List<VectorLayout> own = layoutsOf(table);
      for (int slot = 0; slot < shared.size(); slot++) {
        if (shared.get(slot) == null) {
          shared.set(slot, own.get(slot));
        }
      }
    }
    for (int slot = 0; slot < shared.size(); slot++) {
      if (shared.get(slot) == null) {
        throw new IllegalArgumentException("no scanned table stores the column of slot " + slot);
      }
    }
    for (TableScan table : tables) {
      requireSharedLayouts(table, layoutsOf(table), shared);
    }
    return List.copyOf(shared);
  }

  private static void requireSharedLayouts(
      TableScan table, List<VectorLayout> own, List<VectorLayout> shared) {
    for (int slot = 0; slot < shared.size(); slot++) {
      if (own.get(slot) != null && !own.get(slot).equals(shared.get(slot))) {
        throw new IllegalStateException(
            "multi-table node scan: "
                + table.table().tableName()
                + " decodes slot "
                + slot
                + " to a different vector layout than the other tables");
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
        QueryProfile.Metric.PREDICATE_ROWS_DROPPED, operatorId, metrics.rowsDroppedByPredicates());
    profile.add(
        QueryProfile.Metric.PREDICATE_DICTIONARY_VALUES,
        operatorId,
        metrics.dictionaryValuesEvaluated());
    profile.add(
        QueryProfile.Metric.PREDICATE_IN_PLACE_VALUES,
        operatorId,
        metrics.valuesEvaluatedInPlace());
    profile.add(
        QueryProfile.Metric.ADJACENCY_EDGES_SKIPPED, operatorId, metrics.adjacencyEdgesSkipped());
    profile.add(
        QueryProfile.Metric.BYTES_COPIED, operatorId, metrics.snapshot().bytesCopiedTotal());
  }
}
