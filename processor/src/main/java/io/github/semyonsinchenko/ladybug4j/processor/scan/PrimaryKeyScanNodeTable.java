package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The primary-key lookup source: native {@code PrimaryKeyScanNodeTable} ({@code
 * src/processor/operator/scan/primary_key_scan_node_table.cpp}). It has one morsel, so one worker
 * runs it, and emits at most one flat row: the internal ID of the visible node whose primary key
 * equals the key expression, and its projected properties. Properties are read by scanning the
 * aligned vector-capacity window holding the node and selecting its row, as native {@code
 * table.lookup} reads one row. The planned index access mode was confirmed against the opened index
 * store at mapping; the mode the lookup actually used is reported in the profile: an index whose
 * rebuild was denied answers by scanning its key column, reported as {@code SCAN} with the denial
 * and scan-lookup counters, instead of failing the query. The index read scratch is the worker's
 * {@code EXECUTION} memory, and the read window ends with each {@code next}.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); each execution's shared state hands
 * out the single morsel once.
 */
public final class PrimaryKeyScanNodeTable implements PhysicalOperator {

  private final int id;
  private final String alias;
  private final NodeTableSource table;
  private final List<Integer> columnIds;
  private final ExpressionDescription key;
  private final String plannedMode;
  private final int chunkPosition;
  private final int hash;

  public PrimaryKeyScanNodeTable(
      int id,
      String alias,
      NodeTableSource table,
      List<Integer> columnIds,
      ExpressionDescription key,
      String plannedMode,
      int chunkPosition) {
    this.id = id;
    this.alias = alias;
    this.table = table;
    this.columnIds = List.copyOf(columnIds);
    this.key = key;
    this.plannedMode = plannedMode;
    this.chunkPosition = chunkPosition;
    this.hash = 31 * id + PhysicalOperatorType.PRIMARY_KEY_SCAN_NODE_TABLE.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.PRIMARY_KEY_SCAN_NODE_TABLE;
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
  public int maxParallelism(ExecutionOptions options) {
    return 1;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new SingleMorsel();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
    return new LocalState(worker);
  }

  @Override
  public String describe() {
    return "table="
        + table.tableName()
        + " alias="
        + alias
        + " columns="
        + columnIds
        + " key="
        + key.source().renderedText()
        + " index=_PK mode="
        + plannedMode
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

  /** The one morsel of a single-row source, handed out once per execution. */
  public static final class SingleMorsel implements OperatorSharedState {

    private final AtomicBoolean claimed = new AtomicBoolean();

    public boolean claim() {
      return claimed.compareAndSet(false, true);
    }
  }

  private final class LocalState extends StreamingState {

    private final DataChunk chunk;
    private final SingleMorsel morsel;
    private final ExpressionEvaluator keyEvaluator;
    private ValueVector ids;
    private int keyPosition;
    private IndexProbeContext readContext;
    private NodeTableScan rows;

    LocalState(WorkerContext worker) {
      super(id, worker);
      this.morsel = (SingleMorsel) worker.execution().sharedState(id);
      this.chunk = worker.chunk(chunkPosition);
      this.keyEvaluator =
          ExpressionEvaluators.create(
              key, List.of(), worker.parameters(), worker.governor(), worker.scope());
      try {
        keyEvaluator.evaluate();
        keyPosition = keyEvaluator.resultVector().state().selection().positionAt(0);
        List<VectorLayout> layouts = List.of(VectorLayout.internalId());
        if (columnIds.size() > 1) {
          rows =
              table.scan(
                  worker.snapshot(),
                  columnIds,
                  Map.of(),
                  null,
                  null,
                  new GovernedMemory(worker.governor(), worker.scope()));
          layouts = rows.vectorLayouts();
        }
        ids = VectorLayouts.install(chunk, layouts, worker)[0];
        readContext =
            table.newIndexReadContext(new GovernedMemory(worker.governor(), worker.scope()));
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
    }

    /** One lookup; its read window ends before returning, so the index is evictable again. */
    @Override
    public boolean next() {
      try {
        return lookupAndEmit();
      } finally {
        readContext.endWindow();
      }
    }

    private boolean lookupAndEmit() {
      if (completedEarly()) {
        return false;
      }
      if (!morsel.claim()) {
        worker.morsels().sourceExhausted();
        return false;
      }
      profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
      worker.morsels().morselClaimed(operatorId, 0, 1, rows == null ? null : rows.metrics());
      // A null key, such as an untyped null parameter, equals no primary key.
      if (keyEvaluator.resultVector().isNull(keyPosition)) {
        return false;
      }
      long offset = table.lookupPrimaryKey(keyEvaluator.resultVector(), keyPosition, readContext);
      IndexMetrics.Snapshot metrics = readContext.metrics().snapshot();
      profile.recordIndexMode(
          operatorId, metrics.mode() == null ? plannedMode : metrics.mode().name());
      profile.add(QueryProfile.Metric.PAGES_READ, operatorId, metrics.pagesRead());
      profile.add(QueryProfile.Metric.INDEX_REBUILD_DENIALS, operatorId, metrics.rebuildDenials());
      profile.add(QueryProfile.Metric.INDEX_SCAN_LOOKUPS, operatorId, metrics.scanLookups());
      if (offset < 0) {
        return false;
      }
      int position;
      if (rows == null) {
        chunk.reset(1);
        ids.openWriteView(0, 1).setId(0, table.tableId(), offset);
        position = 0;
      } else {
        position = readRow(offset);
        if (position < 0) {
          return false;
        }
      }
      chunk.setFlatSingleValue(position);
      chunk.setCount(1);
      profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, 1);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
      return true;
    }

    /** Scans the aligned window holding {@code offset} and returns the node's row, or -1. */
    private int readRow(long offset) {
      long group = offset / NativeFormat.NODE_GROUP_SIZE;
      long groupEnd = group * NativeFormat.NODE_GROUP_SIZE + table.numRowsInNodeGroup((int) group);
      long start = offset - offset % NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;
      rows.openRange(start, Math.min(groupEnd, start + NativeFormat.CHUNKED_NODE_GROUP_CAPACITY));
      while (rows.next(chunk)) {
        VectorView view = ids.view();
        for (int row = 0; row < chunk.rowCount(); row++) {
          if (view.offsetAt(row) == offset) {
            return row;
          }
        }
      }
      return -1;
    }

    @Override
    public void close() {
      RuntimeException failure = Cleanup.close(readContext, null);
      readContext = null;
      if (rows != null) {
        ScanNodeTable.recordStorage(profile, operatorId, rows.metrics());
        failure = Cleanup.close(rows, failure);
        rows = null;
      }
      failure = Cleanup.close(keyEvaluator, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
