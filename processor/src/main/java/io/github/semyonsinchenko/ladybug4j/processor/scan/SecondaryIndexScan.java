package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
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
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.util.List;
import java.util.Map;

/**
 * The secondary index scan source: native {@code PrimaryKeyScanNodeTable} with {@code
 * isIndexEquality} over a secondary ART index ({@code
 * src/processor/operator/scan/primary_key_scan_node_table.cpp}, mapped from {@code
 * SECONDARY_INDEX_SCAN} in {@code map_scan_node_table.cpp}). It has one morsel, so one worker runs
 * it. It evaluates the key once, looks up every visible row offset with that key in ascending
 * offset order, and emits the internal IDs and projected properties of exactly those rows, in
 * batches of at most one vector: the offsets mask a node scan of the table, which decodes only the
 * masked rows and skips windows without one. A null key yields no rows. An index whose rebuild was
 * denied answers the lookup by scanning its key column, reported as {@code SCAN} with the denial
 * and scan-lookup counters, instead of failing the query.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); each execution's shared state hands
 * out the single morsel once. The offset buffer is a worker-local primitive array sized by the
 * matches; the mask is governed off-heap scratch sized by the table, once per execution.
 */
public final class SecondaryIndexScan implements PhysicalOperator {

  /** The first offset buffer; it doubles until a lookup is not truncated. */
  static final int INITIAL_MATCHES = 1024;

  private final int id;
  private final String alias;
  private final NodeTableSource table;
  private final String indexName;
  private final List<Integer> columnIds;
  private final ExpressionDescription key;
  private final String plannedMode;
  private final int chunkPosition;
  private final int hash;

  public SecondaryIndexScan(
      int id,
      String alias,
      NodeTableSource table,
      String indexName,
      List<Integer> columnIds,
      ExpressionDescription key,
      String plannedMode,
      int chunkPosition) {
    this.id = id;
    this.alias = alias;
    this.table = table;
    this.indexName = indexName;
    this.columnIds = List.copyOf(columnIds);
    this.key = key;
    this.plannedMode = plannedMode;
    this.chunkPosition = chunkPosition;
    this.hash = 31 * id + PhysicalOperatorType.PRIMARY_KEY_SCAN_NODE_TABLE.stableCode() + 1;
  }

  @Override
  public int id() {
    return id;
  }

  /** Native maps both index scans to {@code PRIMARY_KEY_SCAN_NODE_TABLE}. */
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
    return new PrimaryKeyScanNodeTable.SingleMorsel();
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
        + " index="
        + indexName
        + " mode="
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

  private final class LocalState extends StreamingState {

    private final DataChunk chunk;
    private final PrimaryKeyScanNodeTable.SingleMorsel morsel;
    private final ExpressionEvaluator keyEvaluator;
    private final SemiMask mask;
    private long[] matches = HeapScratch.emptyLongs();
    private IndexProbeContext readContext;
    private NodeTableScan rows;
    // Whether this worker claimed the morsel and masked its matches; rows then streams them.
    private boolean streaming;

    LocalState(WorkerContext worker) {
      super(id, worker);
      this.morsel = (PrimaryKeyScanNodeTable.SingleMorsel) worker.execution().sharedState(id);
      this.chunk = worker.chunk(chunkPosition);
      this.mask = SemiMask.create(table.cardinality(), worker.governor(), worker.scope());
      this.keyEvaluator =
          ExpressionEvaluators.create(
              key, List.of(), worker.parameters(), worker.governor(), worker.scope());
      try {
        rows =
            table.scan(
                worker.snapshot(),
                columnIds,
                Map.of(),
                mask,
                null,
                new GovernedMemory(worker.governor(), worker.scope()));
        List<VectorLayout> layouts = rows.vectorLayouts();
        VectorLayouts.install(chunk, layouts, worker);
        readContext =
            table.newIndexReadContext(new GovernedMemory(worker.governor(), worker.scope()));
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
    }

    @Override
    public boolean next() {
      if (completedEarly()) {
        return false;
      }
      if (!streaming) {
        if (!morsel.claim()) {
          worker.morsels().sourceExhausted();
          return false;
        }
        profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        worker.morsels().morselClaimed(operatorId, 0, 1, rows.metrics());
        try {
          if (lookupMatches() == 0) {
            return false;
          }
        } finally {
          readContext.endWindow();
        }
        streaming = true;
      }
      if (!rows.next(chunk)) {
        return false;
      }
      int count = chunk.rowCount();
      profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, count);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, count);
      return true;
    }

    /** Looks the key up, growing the offset buffer while truncated; masks and returns matches. */
    private int lookupMatches() {
      keyEvaluator.evaluate();
      int position = keyEvaluator.resultVector().state().selection().positionAt(0);
      // A null key equals no indexed value.
      if (keyEvaluator.resultVector().isNull(position)) {
        return 0;
      }
      int found;
      int cap = (int) Math.min(Integer.MAX_VALUE - 8, Math.max(1, table.cardinality()));
      int size = Math.min(INITIAL_MATCHES, cap);
      while (true) {
        matches = HeapScratch.ensure(matches, size, cap);
        found =
            table.lookupSecondary(
                indexName, keyEvaluator.resultVector(), position, matches, size, readContext);
        if (!readContext.truncated() || size >= cap) {
          break;
        }
        size = (int) Math.min(cap, 2L * size);
        readContext.endWindow();
      }
      IndexMetrics.Snapshot metrics = readContext.metrics().snapshot();
      profile.recordIndexMode(
          operatorId, metrics.mode() == null ? plannedMode : metrics.mode().name());
      profile.add(QueryProfile.Metric.PAGES_READ, operatorId, metrics.pagesRead());
      profile.add(QueryProfile.Metric.INDEX_REBUILD_DENIALS, operatorId, metrics.rebuildDenials());
      profile.add(QueryProfile.Metric.INDEX_SCAN_LOOKUPS, operatorId, metrics.scanLookups());
      profile.add(QueryProfile.Metric.LOOKUPS, operatorId, 1);
      profile.add(QueryProfile.Metric.MATCHES, operatorId, found);
      for (int i = 0; i < found; i++) {
        mask.mask(matches[i]);
      }
      mask.enable();
      return found;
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
      failure = Cleanup.close(mask, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
