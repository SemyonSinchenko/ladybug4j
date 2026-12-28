package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.join.MaskBindings;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
 * <p>A scan with {@link KeyWindows} looks its key up in the primary-key index of every scanned
 * table once per execution and reads only the aligned window of {@link
 * NativeFormat#CHUNKED_NODE_GROUP_CAPACITY} rows holding each found node; the equality stays a
 * filter, which keeps the one matching row of each window.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); each worker opens one storage scan
 * state per table lazily and reuses it for every later morsel of that table.
 */
public final class ScanNodeTable implements PredicateScan {

  /**
   * A primary-key equality over every scanned table: {@code key} (a literal or a parameter) is
   * looked up in each table's primary-key index, whose planned access mode is {@code plannedMode}.
   */
  public record KeyWindows(ExpressionDescription key, String plannedMode) {}

  /** One scanned table: its storage handle, projected column IDs, and pushed predicates. */
  public record TableScan(
      NodeTableSource table,
      List<Integer> columnIds,
      Map<Integer, ColumnPredicateSet> predicates,
      Map<Integer, VectorLayout> absentLayouts) {

    public TableScan {
      columnIds = List.copyOf(columnIds);
      predicates = Map.copyOf(predicates);
      absentLayouts = Map.copyOf(absentLayouts);
    }

    /** A scan whose every slot some scanned table stores. */
    public TableScan(
        NodeTableSource table,
        List<Integer> columnIds,
        Map<Integer, ColumnPredicateSet> predicates) {
      this(table, columnIds, predicates, Map.of());
    }
  }

  private final int id;
  private final String alias;
  private final List<TableScan> tables;
  private final List<VectorLayout> layouts;
  private final int chunkPosition;
  private final ScanPredicates scanPredicates;
  private final KeyWindows keyWindows;

  /**
   * Whether the scan owns its predicates: no filter above applies them again, so it applies them to
   * every batch; otherwise the filters stay and the scan samples (requirement "Scan predicates that
   * keep most rows are sampled").
   */
  private final boolean owned;

  /**
   * The output slots only the owned predicates read, which nothing reads after them: the scan does
   * not write them at the rows that pass ({@code ScanRowFilter.emits}). Empty unless owned.
   */
  private final Set<Integer> predicateOnlySlots;

  private final int hash;

  public ScanNodeTable(int id, String alias, List<TableScan> tables, int chunkPosition) {
    this(id, alias, tables, chunkPosition, List.of(), false, null);
  }

  /** A scan with the scan predicates its layouts take ({@link ScanPredicates#of}). */
  public ScanNodeTable(
      int id,
      String alias,
      List<TableScan> tables,
      int chunkPosition,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean owned) {
    this(id, alias, tables, chunkPosition, scanPredicates, owned, null);
  }

  /**
   * A scan with the scan predicates its layouts take ({@link ScanPredicates#of}), reading only the
   * windows of {@code keyWindows} when it is not null.
   */
  public ScanNodeTable(
      int id,
      String alias,
      List<TableScan> tables,
      int chunkPosition,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean owned,
      KeyWindows keyWindows) {
    this(id, alias, tables, chunkPosition, scanPredicates, owned, keyWindows, Set.of());
  }

  /**
   * An owned scan that does not write {@code predicateOnlySlots} at the rows that pass, because
   * only its predicates read them.
   */
  public ScanNodeTable(
      int id,
      String alias,
      List<TableScan> tables,
      int chunkPosition,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean owned,
      KeyWindows keyWindows,
      Set<Integer> predicateOnlySlots) {
    this.id = id;
    this.keyWindows = keyWindows;
    this.alias = alias;
    this.tables = List.copyOf(tables);
    this.layouts = sharedLayouts(this.tables);
    this.scanPredicates = ScanPredicates.of(scanPredicates, layouts);
    this.owned = owned && !this.scanPredicates.isEmpty();
    this.predicateOnlySlots = this.owned ? Set.copyOf(predicateOnlySlots) : Set.of();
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
      if (keyWindows != null) {
        return keyWindowMorsels(context, handles, masks);
      }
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

  /** Whether this scan reads only the windows of a primary-key lookup. */
  public KeyWindows keyWindows() {
    return keyWindows;
  }

  /**
   * One morsel per table whose primary-key index holds the key: the aligned window of the found
   * node inside its node group. A null key finds no node.
   */
  private NodeScanMorsels keyWindowMorsels(
      ExecutionContext context, List<NodeTableSource> handles, MaskBindings masks) {
    int[] tableIndexes = new int[handles.size()];
    long[] starts = new long[handles.size()];
    long[] ends = new long[handles.size()];
    int count = 0;
    try (ExpressionEvaluator key =
        ExpressionEvaluators.create(
            keyWindows.key(),
            List.of(),
            context.parameters(),
            context.governor(),
            context.queryScope())) {
      key.evaluate();
      ValueVector value = key.resultVector();
      int position = value.state().selection().positionAt(0);
      if (!value.isNull(position)) {
        for (int t = 0; t < handles.size(); t++) {
          NodeTableSource table = handles.get(t);
          long offset = lookup(context, table, value, position);
          if (offset < 0) {
            continue;
          }
          long group = offset / NativeFormat.NODE_GROUP_SIZE;
          long groupEnd =
              group * NativeFormat.NODE_GROUP_SIZE + table.numRowsInNodeGroup((int) group);
          long start = offset - offset % NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;
          tableIndexes[count] = t;
          starts[count] = start;
          ends[count] = Math.min(groupEnd, start + NativeFormat.CHUNKED_NODE_GROUP_CAPACITY);
          count++;
        }
      }
    }
    return NodeScanMorsels.ranges(tableIndexes, starts, ends, count, masks);
  }

  private long lookup(
      ExecutionContext context, NodeTableSource table, ValueVector value, int position) {
    try (IndexProbeContext probe =
        table.newIndexReadContext(new GovernedMemory(context.governor(), context.queryScope()))) {
      try {
        long offset = table.lookupPrimaryKey(value, position, probe);
        var metrics = probe.metrics().snapshot();
        QueryProfile profile = context.profile();
        profile.add(QueryProfile.Metric.PAGES_READ, id, metrics.pagesRead());
        profile.add(QueryProfile.Metric.INDEX_REBUILD_DENIALS, id, metrics.rebuildDenials());
        profile.add(QueryProfile.Metric.INDEX_SCAN_LOOKUPS, id, metrics.scanLookups());
        return offset;
      } finally {
        probe.endWindow();
      }
    }
  }

  @Override
  public long exactWork(ExecutionContext context) {
    return ((NodeScanMorsels) context.sharedState(id)).rows();
  }

  @Override
  public int splitMorsels(ExecutionContext context, int workers, int minimumRows) {
    NodeScanMorsels morsels = (NodeScanMorsels) context.sharedState(id);
    if (slicesExactly()) {
      morsels.split(workers, sliceMinimumRows(minimumRows));
    }
    return morsels.morselCount();
  }

  /**
   * Whether every row this scan emits is decided the same way by every worker: no scan predicate,
   * or owned ones, applied to every batch. Only such a scan is sliced. A sampled predicate is
   * applied to the batches a worker samples, so the rows a sliced scan emitted, though not the
   * query's rows, would depend on scheduling.
   */
  private boolean slicesExactly() {
    return scanPredicates.isEmpty() || owned;
  }

  /**
   * The fewest range rows of a slice, for slices that emit at least {@code minimumRows} rows: a
   * scan whose predicates the statistics estimate (requirement "Sampled and owned scan predicates")
   * keeps that share of a slice's rows, so its slices hold proportionally more; without an estimate
   * every row is assumed kept. A selective scan therefore keeps its ranges whole.
   */
  int sliceMinimumRows(int minimumRows) {
    double kept = scanPredicates.isEmpty() ? 1.0 : scanPredicates.statisticsPassFraction();
    if (Double.isNaN(kept) || kept >= 1.0) {
      return minimumRows;
    }
    return (int) Math.min(Integer.MAX_VALUE, Math.ceil(minimumRows / Math.max(kept, 1e-9)));
  }

  /**
   * Splits the morsels of a scan whose first expanding operator is {@code extend}, an extend that
   * {@linkplain ScanRelTable#splitsLists splits lists}, for {@code workers} workers, and returns
   * the morsels handed out. A scan that cannot be sliced (sampled scan predicates), or that already
   * has {@link Pipeline#SLICES_PER_WORKER} ranges per worker, keeps the order of slices first, list
   * replicas only where no range was sliced. Otherwise list replicas come first, and then the
   * ranges' own morsels are sliced into about {@link Pipeline#SLICES_PER_WORKER} pieces per worker:
   * a range whose nodes own a few long lists is otherwise one morsel holding most of the edges (a
   * range sliced before its replicas could not be replicated), and a range's own morsel, which
   * expands its short lists whole, otherwise holds the rest.
   */
  public int spreadFanOut(
      ExecutionContext context, int workers, int minimumRows, ScanRelTable extend) {
    NodeScanMorsels morsels = (NodeScanMorsels) context.sharedState(id);
    int pieces = workers * Pipeline.SLICES_PER_WORKER;
    if (!slicesExactly() || morsels.morselCount() >= pieces) {
      splitMorsels(context, workers, minimumRows);
      return sliceLists(context, workers, extend);
    }
    sliceLists(context, workers, extend);
    morsels.split(workers, sliceMinimumRows(minimumRows), pieces);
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
                      new GovernedMemory(context.governor(), context.queryScope()),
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
                      new GovernedMemory(context.governor(), context.queryScope()),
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
        + (predicateOnlySlots.isEmpty()
            ? ""
            : " predicateOnly=" + new java.util.TreeSet<>(predicateOnlySlots))
        + (keyWindows == null
            ? ""
            : " keyWindows="
                + keyWindows.key().source().renderedText()
                + " index=_PK mode="
                + keyWindows.plannedMode())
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
  public List<TableScan> tables() {
    return tables;
  }

  /** The scan predicates in evaluation order, for tests. */
  public ScanPredicates scanPredicates() {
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
  public boolean mayOwnPredicates() {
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
  public boolean ownsPredicates() {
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

    LocalState(WorkerContext worker) {
      super(id, worker);
      this.chunk = worker.chunk(chunkPosition);
      this.morsels = (NodeScanMorsels) worker.execution().sharedState(id);
      // A table's scan at its index, its replicas' scan (through the replica mask) after them.
      this.scans = new NodeTableScan[2 * tables.size()];
      this.layouts = ScanNodeTable.this.layouts;
      VectorLayouts.install(chunk, layouts, worker);
      this.predicateFilter = scanPredicates.newFilter(owned, -1, predicateOnlySlots);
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
                    new GovernedMemory(worker.governor(), worker.scope()));
        scans[scanIndex] = scan;
        requireSharedLayouts(table, scan.vectorLayouts(), layouts);
      }
      return scan;
    }

    @Override
    public boolean next() {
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
        int slice = morsels.slice(morsel);
        int sliceCount = morsels.sliceCount(morsel);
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
        // The storage scan keeps this slice's rank range of every window before predicates.
        current.openRange(start, end, slice, sliceCount);
      }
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
   * nulls into it. A slot no scanned table stores, such as a property of a node value whose type
   * keeps tables label pruning removed (native {@code INVALID_COLUMN_ID}), takes the layout of its
   * type from {@link TableScan#absentLayouts()}.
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
        shared.set(slot, tables.getFirst().absentLayouts().get(slot));
      }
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
